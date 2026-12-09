package com.hizeric.logincore.session;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.storage.Storage;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreAuthRestrictionListenerRestoreTest {

    private static final String UUID = "069a79f4-44e9-4726-a5be-fca90e38a0e1";
    private static final InetSocketAddress ADDRESS =
        new InetSocketAddress(InetAddress.getLoopbackAddress(), 25566);

    @TempDir
    Path temporaryDirectory;

    private Storage storage;
    private Connection connection;
    private AuthState state;
    private PreAuthRestrictionListener listener;
    private String squatterRawToken;

    @BeforeEach
    void setUp() throws Exception {
        Path database = temporaryDirectory.resolve("restore-listener.db");
        storage = new Storage(database);
        Class.forName("org.sqlite.JDBC");
        connection = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
        state = new AuthState();
        listener = new PreAuthRestrictionListener(TestPlugin.create(), state, storage, Runnable::run);

        storage.putLink("OldName", UUID, "OldName", "AUTO").get();
        storage.setClassification("OldName", "PREMIUM").get();
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO accounts (username, password, regdate, realname, account_token)
            VALUES ('squatter', 'squatter-hash', 77, 'Squatter', 'squatter-token')
            """)) {
            statement.executeUpdate();
        }
        storage.setClassification("squatter", "OFFLINE").get();
        squatterRawToken = storage.issueRestoreToken("squatter", ADDRESS).get().orElseThrow();
        assertEquals(Storage.RenameMigrationResult.COMMITTED,
            storage.migratePremiumRename("OldName", "squatter", UUID, "new-token").get());
    }

    @AfterEach
    void tearDown() throws Exception {
        connection.close();
        storage.close();
    }

    @Test
    void invalidTokenDoesNotRestoreButJoinStillProceeds() {
        Player fresh = player("FreshName", "stolen-token");
        listener.onJoin(fresh);

        assertFalse(storage.isRegistered("FreshName").join(), "a stolen token must not restore an account");
        assertFalse(state.isAuthenticated(TestUuids.of("FreshName")), "the player stays in password-only pre-auth");
        assertTrue(listener.isRestricted(fresh));
        assertTrue(storage.findEvicted(squatterRawToken, "Returning", ADDRESS).join().isPresent(),
            "the real archive is untouched");
    }

    @Test
    void validTokenRestoresOnceAndReplayReturnsNotFound() throws Exception {
        listener.onJoin(player("Returning", squatterRawToken));

        await(() -> storage.isRegistered("Returning").join());
        assertEquals("squatter-hash", storage.authmePassword("Returning").join().orElseThrow());
        assertTrue(storage.findEvicted(squatterRawToken, "Returning", ADDRESS).join().isEmpty(),
            "the token is consumed");
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted(squatterRawToken, "Returning", "Returning", ADDRESS).join(),
            "a replay must not restore again");
    }

    @Test
    void hardenedTokenRestoresToDifferentNameAfterPremiumRename() throws Exception {
        String premiumName = "SecondPremium";
        String squatterName = "HardenedSquatter";
        String premiumUuid = "11111111-1111-1111-1111-111111111111";
        storage.putLink(premiumName, premiumUuid, premiumName, "AUTO").get();
        storage.setClassification(premiumName, "PREMIUM").get();
        assertTrue(storage.registerPlayer(squatterName, "squatter-pass").get());
        String raw = storage.issueRestoreToken(squatterName, ADDRESS).get().orElseThrow();
        assertEquals(Storage.RenameMigrationResult.COMMITTED,
            storage.migratePremiumRename(premiumName, squatterName, premiumUuid, "premium-token").get());

        listener.onJoin(player("ReturningHardened", raw));

        await(() -> storage.isRegistered("ReturningHardened").join());
        assertTrue(storage.authmePassword("ReturningHardened").join().isPresent());
        assertTrue(storage.findEvicted(raw, "ReturningHardened", ADDRESS).join().isEmpty(), "token consumed");
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted(raw, "ReturningHardened", "ReturningHardened", ADDRESS).join(),
            "a replay must not restore again");
    }

    @Test
    void kickClearsPendingLoginAndAuthStateForStoredPremium() throws Exception {
        storage.setClassification("PremiumGuy", "PREMIUM").get();
        Player premium = player("PremiumGuy", null);
        listener.onJoin(premium);
        state.authenticate(TestUuids.of("premiumguy"));
        assertTrue(listener.hasPendingLogin("PremiumGuy"));

        listener.onKick(premium);

        assertFalse(listener.hasPendingLogin("PremiumGuy"));
        assertFalse(state.isAuthenticated(TestUuids.of("PremiumGuy")));
        assertTrue(listener.isRestricted(premium));
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2_000L;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
    }

    private static Player player(String name, String cookie) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (self, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getUniqueId" -> TestUuids.of(name);
                case "isOnline" -> Boolean.TRUE;
                case "retrieveCookie" -> CompletableFuture.completedFuture(AccountCookie.encode(cookie));
                case "getAddress" -> ADDRESS;
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "Player[" + name + "]";
                default -> defaultValue(method.getReturnType());
            });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return '\0';
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        return 0d;
    }
}

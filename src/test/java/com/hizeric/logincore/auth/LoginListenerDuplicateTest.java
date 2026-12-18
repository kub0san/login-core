package com.hizeric.logincore.auth;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.storage.Storage;
import org.bukkit.entity.Player;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Duplicate-name refusal at pre-login (no verified session: the cracked pending-empty path). */
class LoginListenerDuplicateTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void sameNameAlreadyOnlineIsRefused() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("duplicate.db"))) {
            LoginListener listener = listener(storage);
            listener.onlinePlayerLookup = name -> onlinePlayer("notch");
            AsyncPlayerPreLoginEvent event = event("Notch");

            listener.onAsyncPreLogin(event);

            assertNotEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
        }
    }

    @Test
    void differentNameOnlineIsUnaffected() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("different.db"))) {
            LoginListener listener = listener(storage);
            listener.onlinePlayerLookup = name -> onlinePlayer("SomeoneElse");
            AsyncPlayerPreLoginEvent event = event("Notch");

            listener.onAsyncPreLogin(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
        }
    }

    @Test
    void neverCompletingMainHopFailsClosedWithinBound() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("hop-timeout.db"))) {
            // onMain seam that never runs the task: the lookup hop must time out (fixed 1s
            // bound in LoginListener) and fail closed rather than allow a duplicate login.
            LoginListener listener = new LoginListener(TestPlugin.create(), new AuthState(), storage,
                new VerifiedSessions(), ignored -> { }, name -> { }, name -> true,
                (name, password) -> true, (name, address) -> false, task -> { });
            listener.onlinePlayerLookup = name -> onlinePlayer("Notch");
            AsyncPlayerPreLoginEvent event = event("Notch");

            long started = System.nanoTime();
            listener.onAsyncPreLogin(event);
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult(),
                "a stuck main hop must fail closed and refuse the duplicate login");
            assertTrue(elapsedMillis < 5_000, "bounded wait took " + elapsedMillis + "ms");
        }
    }

    private LoginListener listener(Storage storage) {
        List<String> grants = new ArrayList<>();
        return new LoginListener(TestPlugin.create(), new AuthState(), storage,
            new VerifiedSessions(), ignored -> { }, grants::add, name -> true,
            (name, password) -> true, (name, address) -> false, Runnable::run);
    }

    private static AsyncPlayerPreLoginEvent event(String name) throws Exception {
        UUID uniqueId = TestUuids.of(name);
        com.destroystokyo.paper.profile.PlayerProfile profile =
            (com.destroystokyo.paper.profile.PlayerProfile) Proxy.newProxyInstance(
                com.destroystokyo.paper.profile.PlayerProfile.class.getClassLoader(),
                new Class<?>[]{com.destroystokyo.paper.profile.PlayerProfile.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "getId" -> uniqueId;
                    default -> null;
                });
        return new AsyncPlayerPreLoginEvent(name, InetAddress.getByName("127.0.0.1"), uniqueId, true, profile);
    }

    private static Player onlinePlayer(String name) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
            new Class<?>[]{Player.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getUniqueId" -> TestUuids.of(name);
                case "getAddress" -> new InetSocketAddress("10.0.0.2", 25565);
                default -> null;
            });
    }
}

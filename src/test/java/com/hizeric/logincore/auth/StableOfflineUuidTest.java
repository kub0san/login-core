package com.hizeric.logincore.auth;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.session.VerifiedSessions.VerifiedSession;
import com.hizeric.logincore.storage.Storage;
import com.destroystokyo.paper.profile.PlayerProfile;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StableOfflineUuidTest {

    private static final UUID OLD_UUID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @TempDir
    Path temporaryDirectory;

    @Test
    void crackedLoginKeepsOriginalOfflineUuid() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("cracked.db"))) {
            AtomicReference<UUID> applied = new AtomicReference<>();
            LoginListener listener = listener(storage, applied);

            listener.onAsyncPreLoginProfile(event("OldName", offlineUuid("OldName")));

            assertEquals(offlineUuid("OldName"), applied.get());
        }
    }

    @Test
    void renamedLoginResolvesTransferredUuid() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("renamed.db"))) {
            storage.resolveOfflineIdentity("OldName", OLD_UUID).get();
            storage.registerOffline("OldName", "password123").get();
            assertEquals(Storage.OfflineTransferResult.COMMITTED,
                storage.transferOfflineIdentity("OldName", "NewName",
                    storage.authmePassword("OldName").get().orElseThrow()).get());

            AtomicReference<UUID> applied = new AtomicReference<>();
            LoginListener listener = listener(storage, applied);
            listener.onAsyncPreLoginProfile(event("NewName", offlineUuid("NewName")));

            assertEquals(OLD_UUID, applied.get());
        }
    }

    @Test
    void conflictingUuidFailsClosed() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("conflict.db"))) {
            storage.resolveOfflineIdentity("Alice", OLD_UUID).get();
            AtomicReference<UUID> applied = new AtomicReference<>();
            LoginListener listener = listener(storage, applied);

            AsyncPlayerPreLoginEvent event = event("Bob", OLD_UUID);
            listener.onAsyncPreLoginProfile(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            assertTrue(applied.get() == null);
        }
    }

    @Test
    void profileFailureFailsClosedInsteadOfLettingLoginContinue() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("profile-fails.db"))) {
            AtomicReference<UUID> applied = new AtomicReference<>();
            LoginListener listener = listener(storage, applied);
            listener.profileFactory = (uuid, name) -> {
                throw new IllegalStateException("profile boom");
            };

            AsyncPlayerPreLoginEvent event = event("OldName", offlineUuid("OldName"));
            listener.onAsyncPreLoginProfile(event);

            assertEquals(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, event.getLoginResult());
            assertTrue(applied.get() == null);
        }
    }

    @Test
    void configIsSnapshottedAtConstructionNotReadPerEvent() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("snapshot.db"))) {
            TestPlugin plugin = TestPlugin.create();
            plugin.getConfig().set("messages.identity-conflict", "<red>identity-conflict</red>");
            plugin.getConfig().set("stable-offline-uuid", true);
            plugin.getConfig().set("use-premium-uuid", true);
            AtomicReference<UUID> applied = new AtomicReference<>();
            LoginListener listener = new LoginListener(plugin, new AuthState(), storage, new VerifiedSessions(),
                ignored -> { }, ignored -> { }, name -> false, (name, password) -> true,
                (name, address) -> false, Runnable::run);
            listener.profileFactory = (uuid, name) -> {
                applied.set(uuid);
                return profile(name, uuid);
            };
            // Flipping the live config after construction must not affect the async handler.
            plugin.getConfig().set("stable-offline-uuid", false);

            listener.onAsyncPreLoginProfile(event("OldName", offlineUuid("OldName")));

            assertEquals(offlineUuid("OldName"), applied.get());
        }
    }

    private static final UUID MOJANG_UUID = UUID.fromString("44444444-4444-4444-4444-444444444444");

    @Test
    void premiumRenameWithPremiumUuidFalseResolvesPreviousStableIdentity() throws Exception {
        Path database = temporaryDirectory.resolve("premium-rename.db");
        try (Storage storage = new Storage(database)) {
            storage.commitPremiumIdentity("OldName", MOJANG_UUID.toString(), "OldName", "AUTO").get();
            storage.resolveOfflineIdentity("OldName", OLD_UUID).get();

            TestPlugin plugin = TestPlugin.create();
            plugin.getConfig().set("messages.identity-conflict", "<red>identity-conflict</red>");
            plugin.getConfig().set("stable-offline-uuid", true);
            plugin.getConfig().set("use-premium-uuid", false);
            VerifiedSessions sessions = new VerifiedSessions();
            sessions.put(new VerifiedSession("connection", "NewName", "127.0.0.1",
                MojangClient.SessionResult.verified(MOJANG_UUID, "NewName"),
                Optional.empty(), false, false, false, true, "AUTO"));
            AtomicReference<UUID> applied = new AtomicReference<>();
            LoginListener listener = new LoginListener(plugin, new AuthState(), storage, sessions,
                ignored -> { }, ignored -> { }, name -> false, (name, password) -> true,
                (name, address) -> false, Runnable::run);
            listener.profileFactory = (uuid, name) -> {
                applied.set(uuid);
                return profile(name, uuid);
            };

            listener.onAsyncPreLoginProfile(event("NewName", offlineUuid("NewName")));

            assertEquals(OLD_UUID, applied.get(),
                "the rename login must load under the previous stable identity, not a fresh temp UUID");
        }
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                 "SELECT current_name_lower FROM offline_player_identities ORDER BY current_name_lower")) {
            java.util.List<String> names = new java.util.ArrayList<>();
            while (result.next()) {
                names.add(result.getString(1));
            }
            assertEquals(java.util.List.of("oldname"), names,
                "LOWEST must not create a temp identity under the new name; HIGHEST migration moves the row");
        }
    }

    private static LoginListener listener(Storage storage, AtomicReference<UUID> applied) {
        LoginListener listener = new LoginListener(plugin(), new AuthState(), storage, new VerifiedSessions(),
            ignored -> { }, ignored -> { }, name -> false, (name, password) -> true,
            (name, address) -> false, Runnable::run);
        listener.profileFactory = (uuid, name) -> {
            applied.set(uuid);
            return profile(name, uuid);
        };
        return listener;
    }

    private static Plugin plugin() {
        TestPlugin plugin = TestPlugin.create();
        plugin.getConfig().set("messages.identity-conflict", "<red>identity-conflict</red>");
        plugin.getConfig().set("stable-offline-uuid", true);
        plugin.getConfig().set("use-premium-uuid", true);
        return plugin;
    }

    private static AsyncPlayerPreLoginEvent event(String name, UUID uniqueId) throws Exception {
        return new AsyncPlayerPreLoginEvent(name, InetAddress.getByName("127.0.0.1"), uniqueId, true,
            profile(name, uniqueId));
    }

    private static PlayerProfile profile(String name, UUID uniqueId) {
        return (PlayerProfile) Proxy.newProxyInstance(PlayerProfile.class.getClassLoader(),
            new Class<?>[]{PlayerProfile.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getId" -> uniqueId;
                default -> null;
            });
    }

    private static UUID offlineUuid(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }
}

package com.hizeric.logincore.auth;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.storage.Storage;
import com.destroystokyo.paper.profile.PlayerProfile;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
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
                storage.transferOfflineIdentity("OldName", "NewName").get());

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

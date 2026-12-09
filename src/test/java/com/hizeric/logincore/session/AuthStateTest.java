package com.hizeric.logincore.session;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthStateTest {

    @Test
    void sameNameWithDifferentUuidsStaysIndependent() {
        AuthState state = new AuthState();
        // Two connections may report the same name but never share a UUID.
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        Player first = player("Notch", firstId);
        Player second = player("Notch", secondId);

        state.authenticate(first);
        state.authenticate(second);

        assertTrue(state.isAuthenticated(firstId));
        assertTrue(state.isAuthenticated(secondId));

        state.logout(first);

        assertFalse(state.isAuthenticated(firstId));
        assertTrue(state.isAuthenticated(secondId), "logging out one UUID must not clear the other");
        assertFalse(state.isAuthenticated(first));
        assertTrue(state.isAuthenticated(second));
    }

    @Test
    void nullKeysAreIgnored() {
        AuthState state = new AuthState();

        assertDoesNotThrow(() -> state.authenticate((UUID) null));
        assertDoesNotThrow(() -> state.authenticate((Player) null));
        assertDoesNotThrow(() -> state.logout((UUID) null));
        assertDoesNotThrow(() -> state.logout((Player) null));
        assertFalse(state.isAuthenticated((UUID) null));
        assertFalse(state.isAuthenticated((Player) null));
    }

    @Test
    void concurrentAuthenticationsAreAllVisible() throws Exception {
        AuthState state = new AuthState();
        List<UUID> uuids = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            uuids.add(UUID.randomUUID());
        }
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CountDownLatch done = new CountDownLatch(uuids.size());
        try {
            for (UUID uuid : uuids) {
                workers.execute(() -> {
                    state.authenticate(uuid);
                    done.countDown();
                });
            }
            assertTrue(done.await(5, TimeUnit.SECONDS), "every worker must finish");
            for (UUID uuid : uuids) {
                assertTrue(state.isAuthenticated(uuid));
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private static Player player(String name, UUID uuid) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (self, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getUniqueId" -> uuid;
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "Player[" + name + "/" + uuid + "]";
                default -> null;
            });
    }
}

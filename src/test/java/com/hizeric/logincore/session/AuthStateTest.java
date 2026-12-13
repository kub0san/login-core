package com.hizeric.logincore.session;

import org.junit.jupiter.api.Test;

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

        state.authenticate(firstId);
        state.authenticate(secondId);

        assertTrue(state.isAuthenticated(firstId));
        assertTrue(state.isAuthenticated(secondId));

        state.logout(firstId);

        assertFalse(state.isAuthenticated(firstId));
        assertTrue(state.isAuthenticated(secondId), "logging out one UUID must not clear the other");
    }

    @Test
    void nullKeysAreIgnored() {
        AuthState state = new AuthState();

        assertDoesNotThrow(() -> state.authenticate((UUID) null));
        assertDoesNotThrow(() -> state.logout((UUID) null));
        assertFalse(state.isAuthenticated((UUID) null));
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
}

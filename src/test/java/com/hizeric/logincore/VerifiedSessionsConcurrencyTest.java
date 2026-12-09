package com.hizeric.logincore;

import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.session.VerifiedSessions.VerifiedSession;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerifiedSessionsConcurrencyTest {

    private static final UUID PREMIUM_UUID = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1");
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    @Test
    void concurrentConsumeHandsTheSessionToExactlyOneCaller() throws Exception {
        VerifiedSessions sessions = new VerifiedSessions();
        assertTrue(sessions.put(session()));

        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Optional<VerifiedSession>>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                results.add(workers.submit(() -> {
                    ready.countDown();
                    start.await();
                    return sessions.consume("Notch", LOOPBACK);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            int winners = 0;
            for (Future<Optional<VerifiedSession>> result : results) {
                if (result.get(5, TimeUnit.SECONDS).isPresent()) {
                    winners++;
                }
            }
            assertEquals(1, winners, "a session must be handed out once, never twice");
            assertEquals(0, sessions.size());
            assertFalse(sessions.hasLiveAlias("Notch", LOOPBACK.getHostAddress()));
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void expiredEntryCannotBeConsumed() throws Exception {
        VerifiedSessions sessions = new VerifiedSessions();
        assertTrue(sessions.put(session()));
        expireAll(sessions);

        assertTrue(sessions.consume("Notch", LOOPBACK).isEmpty());
        assertEquals(0, sessions.size());
    }

    @Test
    void purgeDropsExpiredEntriesFromBothIndexesAndIsIdempotent() throws Exception {
        VerifiedSessions sessions = new VerifiedSessions();
        assertTrue(sessions.put(session()));
        expireAll(sessions);
        assertEquals(1, aliasCount(sessions), "precondition: the alias index still points at the expired entry");

        assertEquals(0, sessions.size());
        assertEquals(0, aliasCount(sessions), "purge must clear the name@ip alias, not just the entry");
        assertTrue(sessions.find("Notch", LOOPBACK).isEmpty());
        assertFalse(sessions.hasLiveAlias("Notch", LOOPBACK.getHostAddress()));
        assertEquals(0, sessions.size(), "a second purge must be a no-op");
    }

    @Test
    void purgeRemovesEveryExpiredEntry() throws Exception {
        VerifiedSessions sessions = new VerifiedSessions();
        for (int i = 0; i < 5; i++) {
            assertTrue(sessions.put(session("connection-" + i, "Player" + i)));
        }
        expireAll(sessions);

        assertEquals(0, sessions.size());
        assertEquals(0, aliasCount(sessions));
    }

    @Test
    void purgeRetainsLiveEntries() {
        VerifiedSessions sessions = new VerifiedSessions();
        VerifiedSession live = session();
        assertTrue(sessions.put(live));

        assertEquals(1, sessions.size());
        assertEquals(Optional.of(live), sessions.find("Notch", LOOPBACK));
        assertTrue(sessions.hasLiveAlias("Notch", LOOPBACK.getHostAddress()));
    }

    @Test
    void concurrentSizeAndPutDoNotThrow() throws Exception {
        VerifiedSessions sessions = new VerifiedSessions();
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                int worker = i;
                results.add(workers.submit(() -> {
                    start.await();
                    int last = 0;
                    for (int n = 0; n < 200; n++) {
                        sessions.put(session("connection-" + worker + "-" + n, "Player" + worker));
                        last = sessions.size();
                    }
                    return last;
                }));
            }
            start.countDown();

            for (Future<Integer> result : results) {
                assertDoesNotThrow(() -> result.get(10, TimeUnit.SECONDS));
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private static VerifiedSession session() {
        return session("connection-a", "Notch");
    }

    private static VerifiedSession session(String connectionId, String name) {
        return new VerifiedSession(connectionId, name, LOOPBACK.getHostAddress(),
            MojangClient.SessionResult.verified(PREMIUM_UUID, name), Optional.empty(),
            false, false, false, false, "AUTO");
    }

    private static int aliasCount(VerifiedSessions sessions) throws Exception {
        Field field = VerifiedSessions.class.getDeclaredField("connectionByNameAndIp");
        field.setAccessible(true);
        return ((Map<?, ?>) field.get(sessions)).size();
    }

    private static void expireAll(VerifiedSessions sessions) throws Exception {
        Field byConnection = VerifiedSessions.class.getDeclaredField("byConnection");
        byConnection.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> entries = (Map<String, Object>) byConnection.get(sessions);
        if (entries.isEmpty()) {
            return;
        }
        Object sample = entries.values().iterator().next();
        var constructor = sample.getClass().getDeclaredConstructor(VerifiedSession.class, Instant.class);
        constructor.setAccessible(true);
        Field sessionField = sample.getClass().getDeclaredField("session");
        sessionField.setAccessible(true);

        for (Map.Entry<String, Object> entry : entries.entrySet()) {
            entries.put(entry.getKey(),
                constructor.newInstance(sessionField.get(entry.getValue()), Instant.now().minusSeconds(1)));
        }
    }
}

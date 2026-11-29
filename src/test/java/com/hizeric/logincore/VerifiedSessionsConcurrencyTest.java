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
        expire(sessions);

        assertTrue(sessions.consume("Notch", LOOPBACK).isEmpty());
        assertEquals(0, sessions.size());
    }

    private static VerifiedSession session() {
        return new VerifiedSession("connection-a", "Notch", LOOPBACK.getHostAddress(),
            MojangClient.SessionResult.verified(PREMIUM_UUID, "Notch"), Optional.empty(),
            false, false, false, false, "AUTO");
    }

    private static void expire(VerifiedSessions sessions) throws Exception {
        Field byConnection = VerifiedSessions.class.getDeclaredField("byConnection");
        byConnection.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> entries = (Map<String, Object>) byConnection.get(sessions);
        Object entry = entries.get("connection-a");
        var constructor = entry.getClass().getDeclaredConstructor(VerifiedSession.class, Instant.class);
        constructor.setAccessible(true);
        entries.put("connection-a", constructor.newInstance(session(), Instant.now().minusSeconds(1)));
    }
}

package com.hizeric.logincore.handshake;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PendingHandshakeThrottleTest {

    @Test
    void throttleCountsDistinctNamesPerIp() {
        PendingHandshakeThrottle throttle = new PendingHandshakeThrottle();

        assertTrue(throttle.reserve("10.0.0.1", "alpha", 2));
        assertTrue(throttle.reserve("10.0.0.1", "beta", 2));
        assertEquals(2, throttle.count("10.0.0.1"));
        assertFalse(throttle.reserve("10.0.0.1", "gamma", 2),
            "a third distinct name from one IP must be throttled");

        assertTrue(throttle.reserve("10.0.0.2", "gamma", 2), "other IPs keep their own budget");
        assertTrue(throttle.reserve("10.0.0.2", "gamma", 2), "the same name is not counted twice");
        assertTrue(throttle.reserve("10.0.0.2", "delta", 2));
        assertFalse(throttle.reserve("10.0.0.2", "epsilon", 2));
    }

    @Test
    void throttleReleasesNameOnDisconnect() {
        PendingHandshakeThrottle throttle = new PendingHandshakeThrottle();

        assertTrue(throttle.reserve("10.0.0.1", "alpha", 2));
        throttle.release("10.0.0.1", "alpha");

        assertEquals(0, throttle.count("10.0.0.1"));
        assertEquals(0, throttle.size(), "an empty IP entry must be dropped");
        assertTrue(throttle.reserve("10.0.0.1", "alpha", 2),
            "the released name is allowed to handshake again");
    }

    @Test
    void repeatedReserveNeedsMatchingReleasesBeforeReAdmission() {
        PendingHandshakeThrottle throttle = new PendingHandshakeThrottle();
        String ip = "10.0.0.3";

        assertTrue(throttle.reserve(ip, "alpha", 1));
        assertTrue(throttle.reserve(ip, "alpha", 1), "re-reservation is idempotent");
        assertEquals(1, throttle.count(ip), "two connections for one name occupy one slot");
        assertFalse(throttle.reserve(ip, "beta", 1), "the distinct-name budget is full");

        throttle.release(ip, "alpha");
        assertEquals(1, throttle.count(ip), "one pending connection still holds the name");
        assertFalse(throttle.reserve(ip, "beta", 1));

        throttle.release(ip, "alpha");
        assertEquals(0, throttle.count(ip));
        assertEquals(0, throttle.size(), "the empty IP entry must be dropped");
        assertTrue(throttle.reserve(ip, "beta", 1),
            "a new name is admitted only after every reference is released");
    }

    @Test
    void countTracksDistinctNamesNotConnections() {
        PendingHandshakeThrottle throttle = new PendingHandshakeThrottle();
        String ip = "10.0.0.4";

        assertTrue(throttle.reserve(ip, "alpha", 2));
        assertTrue(throttle.reserve(ip, "alpha", 2));
        assertFalse(throttle.reserve(ip, "alpha", 2),
            "same-name references are capped so one IP cannot flood handshakes for a single name");
        assertEquals(1, throttle.count(ip), "two connections for one name still count as one name");

        assertTrue(throttle.reserve(ip, "beta", 2));
        assertEquals(2, throttle.count(ip));
        assertFalse(throttle.reserve(ip, "gamma", 2), "the limit is on distinct names, not connections");

        assertFalse(throttle.reserve(ip, "alpha", 2),
            "re-reservation stays capped even when the distinct-name count is unchanged");
        assertEquals(2, throttle.count(ip));
    }

    @Test
    void concurrentReserveAndReleaseRespectPerIpLimit() throws Exception {
        int threads = 16;
        int limit = 4;
        String ip = "10.0.0.9";
        PendingHandshakeThrottle throttle = new PendingHandshakeThrottle();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger admitted = new AtomicInteger();
        try {
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                String name = "name-" + i;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        if (throttle.reserve(ip, name, limit)) {
                            admitted.incrementAndGet();
                        }
                        assertTrue(throttle.count(ip) <= limit, "the per-IP limit must never be exceeded");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    } finally {
                        done.countDown();
                    }
                }));
            }
            start.countDown();
            assertTrue(done.await(10, TimeUnit.SECONDS), "reserve tasks did not finish");
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
            assertEquals(limit, admitted.get(), "exactly the limit must be admitted under contention");
            assertEquals(limit, throttle.count(ip));

            CountDownLatch releaseDone = new CountDownLatch(threads);
            List<Future<?>> releases = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                String name = "name-" + i;
                releases.add(pool.submit(() -> {
                    try {
                        throttle.release(ip, name);
                    } finally {
                        releaseDone.countDown();
                    }
                }));
            }
            assertTrue(releaseDone.await(10, TimeUnit.SECONDS), "release tasks did not finish");
            for (Future<?> future : releases) {
                future.get(10, TimeUnit.SECONDS);
            }
            assertEquals(0, throttle.count(ip));
            assertEquals(0, throttle.size(), "an empty IP entry must be dropped");
        } finally {
            pool.shutdownNow();
        }
    }
}

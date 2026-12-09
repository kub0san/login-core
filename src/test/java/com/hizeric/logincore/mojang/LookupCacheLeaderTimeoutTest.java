package com.hizeric.logincore.mojang;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LookupCacheLeaderTimeoutTest {

    @Test
    void leaderTimeoutCompletesExceptionallyAndEvictsFlight() throws Exception {
        try (BlockingLookup lookup = new BlockingLookup()) {
            LookupCache cache = new LookupCache();
            MojangClient client = lookup.client(cache, Duration.ofMillis(500));

            lookup.startLeader(() -> client.lookupName("timeout-leader", "127.0.0.1"));
            assertTrue(lookup.entered.await(3, TimeUnit.SECONDS));

            CompletableFuture<LookupResult> flight = cache.getInFlight("timeout-leader");
            assertNotNull(flight);
            ExecutionException failure = assertThrows(ExecutionException.class,
                () -> flight.get(3, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, failure.getCause());
            awaitEviction(cache, "timeout-leader");
        }
    }

    @Test
    void followerReceivesUnknownLookupTimeoutWhenLeaderTimesOut() throws Exception {
        try (BlockingLookup lookup = new BlockingLookup()) {
            LookupCache cache = new LookupCache();
            MojangClient client = lookup.client(cache, Duration.ofSeconds(1));

            lookup.startLeader(() -> client.lookupName("timeout-follower", "127.0.0.1"));
            assertTrue(lookup.entered.await(3, TimeUnit.SECONDS));
            assertNotNull(cache.getInFlight("timeout-follower"));

            AtomicReference<LookupResult> followerResult = new AtomicReference<>();
            AtomicReference<Throwable> followerError = new AtomicReference<>();
            Thread follower = new Thread(() -> {
                try {
                    followerResult.set(client.lookupName("timeout-follower"));
                } catch (Throwable t) {
                    followerError.set(t);
                }
            });
            follower.start();
            follower.join(5_000);

            assertFalse(follower.isAlive(), "follower must not block indefinitely");
            assertNull(followerError.get(), "follower must not throw when the leader times out");
            assertNotNull(followerResult.get());
            assertEquals(LookupResult.Type.UNKNOWN, followerResult.get().type());
            assertEquals("lookup-timeout", followerResult.get().reason());
            awaitEviction(cache, "timeout-follower");
        }
    }

    @Test
    void timedOutLeaderReturnsUnknownWithoutCachingLateResult() throws Exception {
        try (BlockingLookup lookup = new BlockingLookup()) {
            LookupCache cache = new LookupCache();
            MojangClient client = lookup.client(cache, Duration.ofMillis(500));
            AtomicReference<LookupResult> lateResult = new AtomicReference<>();

            lookup.startLeader(() -> lateResult.set(client.lookupName("late-leader", "127.0.0.1")));
            assertTrue(lookup.entered.await(3, TimeUnit.SECONDS));

            CompletableFuture<LookupResult> flight = cache.getInFlight("late-leader");
            assertNotNull(flight);
            ExecutionException failure = assertThrows(ExecutionException.class,
                () -> flight.get(3, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, failure.getCause());

            lookup.release();
            assertTrue(lookup.awaitLeader(5_000), "leader must finish once released");
            assertNotNull(lateResult.get());
            assertEquals(LookupResult.Type.UNKNOWN, lateResult.get().type());
            assertEquals("lookup-timeout", lateResult.get().reason());
            assertTrue(cache.get("late-leader").isEmpty(), "late result must not be cached after timeout");
            awaitEviction(cache, "late-leader");
        }
    }

    @Test
    void leaderCompletionEvictsFlight() throws Exception {
        try (BlockingLookup lookup = new BlockingLookup()) {
            LookupCache cache = new LookupCache();
            MojangClient client = lookup.client(cache, Duration.ofSeconds(10));

            lookup.startLeader(() -> client.lookupName("timely-leader", "127.0.0.1"));
            assertTrue(lookup.entered.await(3, TimeUnit.SECONDS));
            lookup.release();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (cache.get("timely-leader").isEmpty() && System.nanoTime() < deadline) {
                Thread.yield();
            }
            assertTrue(cache.get("timely-leader").isPresent());
            assertEquals(LookupResult.Type.UNKNOWN, cache.get("timely-leader").orElseThrow().type());
            awaitEviction(cache, "timely-leader");
        }
    }

    private static void awaitEviction(LookupCache cache, String name) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (cache.getInFlight(name) != null && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertNull(cache.getInFlight(name), "in-flight entry must be evicted after completion");
    }

    /** Blocks the lookup HTTP handler until released, so the leader is reliably in flight. */
    private static final class BlockingLookup implements AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final HttpServer server;
        private Thread leader;

        BlockingLookup() throws IOException {
            server = HttpServer.create(new InetSocketAddress(0), 0);
            server.createContext("/lookup", exchange -> {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
                try {
                    exchange.sendResponseHeaders(200, payload.length);
                    try (OutputStream body = exchange.getResponseBody()) {
                        body.write(payload);
                    }
                } catch (IOException ignored) {
                    // The client may already have walked away; nothing to assert here.
                }
            });
            server.start();
        }

        MojangClient client(LookupCache cache, Duration leaderTimeout) {
            return new MojangClient(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(),
                "http://localhost:" + server.getAddress().getPort() + "/lookup/%s",
                null,
                "https://session.invalid/hasJoined",
                cache,
                new RateBudget(100, Duration.ofMinutes(10), 10, Duration.ofMinutes(1)),
                leaderTimeout);
        }

        void startLeader(Runnable work) {
            leader = new Thread(work);
            leader.start();
        }

        void release() {
            release.countDown();
        }

        boolean awaitLeader(long millis) throws InterruptedException {
            if (leader != null) {
                leader.join(millis);
                return !leader.isAlive();
            }
            return true;
        }

        @Override
        public void close() throws InterruptedException {
            release.countDown();
            if (leader != null) {
                leader.join(5_000);
            }
            server.stop(0);
        }
    }
}

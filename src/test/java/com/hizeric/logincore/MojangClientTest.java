package com.hizeric.logincore;

import com.sun.net.httpserver.HttpServer;
import com.hizeric.logincore.decision.LoginDecisionEngine;
import com.hizeric.logincore.mojang.LookupCache;
import com.hizeric.logincore.mojang.LookupResult;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.storage.Storage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Remaining real-time sleeps in this class, and why each is still needed (issue #33):
 * the 100 ms handler delay in {@code concurrentNameLookupsShareOneHttpRequestAndThenHitCache}
 * widens the single-flight window so 12 callers overlap — shortening it risks parallel
 * requests on a loaded CI box; the 1.5 s wait in {@code retryAfterHeaderSetsBackoff...}
 * must outlast the client's integral-seconds {@code Retry-After: 1} backoff (a Clock seam
 * in MojangClient could remove it, but that refactor is larger than the remaining ~1.5 s).
 * The per-request timeout path no longer sleeps 6 s: it uses the injected
 * {@code requestTimeout} seam (250 ms) against a 1 s handler delay.
 */
public class MojangClientTest {

    private final List<HttpServer> servers = new ArrayList<>();

    @TempDir
    Path temporaryDirectory;

    @AfterEach
    void stopServers() {
        servers.forEach(server -> server.stop(0));
    }

    @Test
    void lookupNameClassifiesPremiumUsers() throws Exception {
        HttpServer server = createServer(200, "{\"name\":\"Notch\",\"id\":\"069a79f444e94726a5befca90e38a0e1\"}");
        {
            MojangClient client = new MojangClient(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
                "http://localhost:" + server.getAddress().getPort() + "/lookup/%s",
                null,
                new LookupCache(),
                new RateBudget(100, Duration.ofMinutes(10), 10, Duration.ofMinutes(1))
            );

            LookupResult result = client.lookupName("Notch");

            assertEquals(LookupResult.Type.PREMIUM, result.type());
            assertEquals(UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1"), result.mojangUuid());
            assertEquals("Notch", result.canonicalName());
        }
    }

    @Test
    void lookupNameClassifiesNotPremiumResponses() throws Exception {
        HttpServer server = createServer(404, "not found");
        {
            MojangClient client = new MojangClient(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
                "http://localhost:" + server.getAddress().getPort() + "/lookup/%s",
                null,
                new LookupCache(),
                new RateBudget(100, Duration.ofMinutes(10), 10, Duration.ofMinutes(1))
            );

            LookupResult result = client.lookupName("someoneelse");

            assertEquals(LookupResult.Type.NOT_PREMIUM, result.type());
            assertTrue(result.isNotPremium());
        }
    }

    @Test
    void lookupNameClassifiesHttpErrorsAsUnknown() throws Exception {
        HttpServer server = createServer(429, "too many requests");
        {
            MojangClient client = new MojangClient(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
                "http://localhost:" + server.getAddress().getPort() + "/lookup/%s",
                null,
                new LookupCache(),
                new RateBudget(100, Duration.ofMinutes(10), 10, Duration.ofMinutes(1))
            );

            LookupResult result = client.lookupName("rate-limited");

            assertEquals(LookupResult.Type.UNKNOWN, result.type());
            assertFalse(result.isPremium());
        }
    }

    @Test
    void lookupNameTimeoutIsUnknownAndNeverOffline() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/lookup", exchange -> {
            // 1s exceeds the injected 250ms per-request timeout below, forcing the IOException-to-UNKNOWN path.
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            try {
                byte[] payload = "too slow".getBytes();
                exchange.sendResponseHeaders(200, payload.length);
                try (OutputStream body = exchange.getResponseBody()) {
                    body.write(payload);
                }
            } catch (IOException ignored) {
                // The client already timed out and closed the connection.
            }
        });
        server.start();
        try {
            MojangClient client = new MojangClient(
                HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .build(),
                "http://localhost:" + server.getAddress().getPort() + "/lookup/%s",
                null,
                "https://session.invalid/hasJoined",
                new LookupCache(),
                new RateBudget(100, Duration.ofMinutes(10), 10, Duration.ofMinutes(1)),
                new RateBudget(100, Duration.ofMinutes(10), 10, Duration.ofMinutes(1)),
                Duration.ofSeconds(10),
                Duration.ofMillis(250));

            LookupResult result = client.lookupName("TimeoutGuy", "127.0.0.1");

            assertEquals(LookupResult.Type.UNKNOWN, result.type());
            assertEquals("lookup-request-failed", result.reason());
            assertFalse(result.isPremium());
            assertFalse(result.isNotPremium());

            LoginDecisionEngine.Decision decision = LoginDecisionEngine.decide(
                new LoginDecisionEngine.DecisionInput("TimeoutGuy", true, result,
                    false, null, null, false, false, null));
            assertEquals(LoginDecisionEngine.Decision.KICK_VERIFY_FAILED, decision);
            assertFalse(LoginDecisionEngine.shouldClassifyOffline(decision, result, false));

            try (Storage storage = new Storage(temporaryDirectory.resolve("timeout.db"))) {
                assertTrue(storage.classification("TimeoutGuy").get().isEmpty());
                assertEquals(0, storage.summary().get().classifications());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void hasJoinedParsesVerifiedProfile() throws Exception {
        String body = "{\"name\":\"Notch\",\"id\":\"069a79f444e94726a5befca90e38a0e1\"}";
        HttpServer server = createServer("/session", 200, body);
        {
            MojangClient client = clientFor(server, "/lookup/%s", null,
                "http://localhost:" + server.getAddress().getPort() + "/session");

            MojangClient.SessionResult result = client.hasJoined("Notch", "server-hash");

            assertEquals(MojangClient.SessionStatus.VERIFIED, result.status());
            assertEquals(UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38a0e1"), result.uuid());
            assertEquals("Notch", result.canonicalName());
        }
    }

    @Test
    void hasJoinedClassifiesNoSessionAsNotVerified() throws Exception {
        HttpServer server = createServer("/session", 204, "");
        {
            MojangClient client = clientFor(server, "/lookup/%s", null,
                "http://localhost:" + server.getAddress().getPort() + "/session");

            MojangClient.SessionResult result = client.hasJoined("Notch", "server-hash");

            assertEquals(MojangClient.SessionStatus.NOT_VERIFIED, result.status());
        }
    }

    @Test
    void concurrentNameLookupsShareOneHttpRequestAndThenHitCache() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/lookup", exchange -> {
            requestCount.incrementAndGet();
            try {
                Thread.sleep(100);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            byte[] payload = "{\"name\":\"Notch\",\"id\":\"069a79f444e94726a5befca90e38a0e1\"}"
                .getBytes();
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream outputStream = exchange.getResponseBody()) {
                outputStream.write(payload);
            }
        });
        server.start();
        ExecutorService callers = Executors.newFixedThreadPool(12);
        try {
            MojangClient client = clientFor(server, "/lookup/%s", null,
                "https://session.invalid/hasJoined");
            CompletableFuture<?>[] lookups = new CompletableFuture<?>[12];
            for (int i = 0; i < lookups.length; i++) {
                lookups[i] = CompletableFuture.supplyAsync(() -> client.lookupName("Notch"), callers);
            }
            CompletableFuture.allOf(lookups).get(10, TimeUnit.SECONDS);
            client.lookupName("Notch");

            assertEquals(1, requestCount.get());
            assertEquals(1, client.metrics().cacheHits());
        } finally {
            callers.shutdownNow();
            server.stop(0);
        }
    }

    @Test
    void inFlightEntryRemovedAfterLookupCompletes() throws Exception {
        HttpServer server = createServer(200, "{\"name\":\"Notch\",\"id\":\"069a79f444e94726a5befca90e38a0e1\"}");
        LookupCache cache = new LookupCache();
        MojangClient client = new MojangClient(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
            "http://localhost:" + server.getAddress().getPort() + "/lookup/%s",
            null,
            cache,
            new RateBudget(100, Duration.ofMinutes(10), 10, Duration.ofMinutes(1)));

        assertEquals(LookupResult.Type.PREMIUM, client.lookupName("Notch").type());

        assertNull(cache.getInFlight("notch"));
    }

    @Test
    void lookupNameEscapesReservedCharactersInRequestPath() throws Exception {
        AtomicReference<String> rawPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/lookup", exchange -> {
            rawPath.set(exchange.getRequestURI().getRawPath());
            byte[] payload = "{\"name\":\"x\",\"id\":\"069a79f444e94726a5befca90e38a0e1\"}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream outputStream = exchange.getResponseBody()) {
                outputStream.write(payload);
            }
        });
        server.start();
        servers.add(server);
        MojangClient client = new MojangClient(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
            "http://localhost:" + server.getAddress().getPort() + "/lookup/%s",
            null,
            new LookupCache(),
            new RateBudget(100, Duration.ofMinutes(10), 10, Duration.ofMinutes(1)));

        LookupResult result = client.lookupName("a/b?c d%e");

        assertEquals(LookupResult.Type.PREMIUM, result.type());
        assertEquals("/lookup/a%2Fb%3Fc%20d%25e", rawPath.get());
    }

    @Test
    void nullAndBlankRemoteIpsShareTheUnknownRateBucket() throws Exception {
        HttpServer server = createServer(404, "not found");
        MojangClient client = new MojangClient(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
            "http://localhost:" + server.getAddress().getPort() + "/lookup/%s",
            null,
            new LookupCache(),
            new RateBudget(100, Duration.ofMinutes(10), 1, Duration.ofMinutes(1)));

        assertEquals(LookupResult.Type.NOT_PREMIUM, client.lookupName("first-name", null).type());
        LookupResult second = client.lookupName("second-name", "  ");

        assertEquals(LookupResult.Type.UNKNOWN, second.type());
        assertEquals("ip-budget-exhausted", second.reason());
        assertEquals(1, client.metrics().httpRequests());
        assertEquals(LookupResult.Type.NOT_PREMIUM,
            client.lookupName("third-name", "127.0.0.1").type());
    }

    @Test
    void ipBudgetExhaustionDoesNotPoisonSharedNameCache() throws Exception {
        HttpServer server = createServer(404, "not found");
        LookupCache cache = new LookupCache();
        MojangClient client = new MojangClient(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
            "http://localhost:" + server.getAddress().getPort() + "/lookup/%s",
            null,
            cache,
            new RateBudget(100, Duration.ofMinutes(10), 1, Duration.ofMinutes(1)));

        assertEquals(LookupResult.Type.NOT_PREMIUM, client.lookupName("first-name", "10.0.0.1").type());

        LookupResult exhausted = client.lookupName("shared-name", "10.0.0.1");
        assertEquals(LookupResult.Type.UNKNOWN, exhausted.type());
        assertEquals("ip-budget-exhausted", exhausted.reason());
        assertTrue(cache.get("shared-name").isEmpty(), "ip exhaustion must not write a cached UNKNOWN");

        LookupResult fromOtherIp = client.lookupName("shared-name", "10.0.0.2");
        assertEquals(LookupResult.Type.NOT_PREMIUM, fromOtherIp.type());
        assertEquals(2, client.metrics().httpRequests());
    }

    @Test
    void lookup429WithoutRetryAfterBacksOffLookupsAndSessionChecks() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer server = createRateLimitedServer(requestCount);
        MojangClient client = clientFor(server, "/lookup/%s", null, "/session");

        LookupResult first = client.lookupName("alpha");
        assertEquals(LookupResult.Type.UNKNOWN, first.type());
        assertEquals("http-status-429", first.reason());
        assertEquals(1, client.metrics().rateLimitedResponses());

        LookupResult second = client.lookupName("beta");
        assertEquals(LookupResult.Type.UNKNOWN, second.type());
        assertEquals("backoff", second.reason());

        MojangClient.SessionResult session = client.hasJoined("alpha", "hash");
        assertEquals(MojangClient.SessionStatus.UNKNOWN, session.status());
        assertEquals("backoff", session.reason());

        assertEquals(1, requestCount.get());
        assertEquals(1, client.metrics().httpRequests());
        assertEquals(1, client.metrics().rateLimitedResponses());
    }

    @Test
    void hasJoined429TriggersBackoffForLookups() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer server = createRateLimitedServer(requestCount);
        MojangClient client = clientFor(server, "/lookup/%s", null, "/session");

        MojangClient.SessionResult session = client.hasJoined("alpha", "hash");
        assertEquals(MojangClient.SessionStatus.UNKNOWN, session.status());
        assertEquals("http-status-429", session.reason());
        assertEquals(1, client.metrics().rateLimitedResponses());

        LookupResult lookup = client.lookupName("beta");
        assertEquals(LookupResult.Type.UNKNOWN, lookup.type());
        assertEquals("backoff", lookup.reason());
        assertEquals(1, requestCount.get());
        assertEquals(1, client.metrics().httpRequests());
    }

    @Test
    void retryAfterHeaderSetsBackoffAndLookupRetriesAfterExpiry() throws Exception {
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/lookup", exchange -> {
            int request = requestCount.incrementAndGet();
            byte[] payload;
            if (request == 1) {
                exchange.getResponseHeaders().set("Retry-After", "1");
                payload = "too many requests".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, payload.length);
            } else {
                payload = "{\"name\":\"Gamma\",\"id\":\"069a79f444e94726a5befca90e38a0e1\"}"
                    .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, payload.length);
            }
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(payload);
            }
        });
        server.start();
        servers.add(server);
        MojangClient client = new MojangClient(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
            "http://localhost:" + server.getAddress().getPort() + "/lookup/%s",
            null,
            new LookupCache(),
            new RateBudget(100, Duration.ofMinutes(10), 10, Duration.ofMinutes(1)));

        LookupResult first = client.lookupName("gamma");
        assertEquals(LookupResult.Type.UNKNOWN, first.type());
        assertEquals("http-status-429", first.reason());
        assertEquals(1, client.metrics().rateLimitedResponses());

        LookupResult duringBackoff = client.lookupName("delta");
        assertEquals(LookupResult.Type.UNKNOWN, duringBackoff.type());
        assertEquals("backoff", duringBackoff.reason());
        assertEquals(1, requestCount.get());

        Thread.sleep(1500);

        LookupResult afterExpiry = client.lookupName("delta");
        assertEquals(LookupResult.Type.PREMIUM, afterExpiry.type());
        assertEquals(2, requestCount.get());
        assertEquals(1, client.metrics().rateLimitedResponses());
    }

    @Test
    void repeatedHasJoinedFromOneIpIsThrottledBeforeAnyHttpCall() throws Exception {
        AtomicInteger sessionRequests = new AtomicInteger();
        HttpServer server = countingServer(sessionRequests, new AtomicInteger());
        MojangClient client = clientWithBudgets(server,
            new RateBudget(100, Duration.ofMinutes(10), 100, Duration.ofMinutes(1)),
            new RateBudget(100, Duration.ofMinutes(10), 2, Duration.ofMinutes(1)));

        // (c) a normal single handshake still verifies exactly as before.
        assertEquals(MojangClient.SessionStatus.VERIFIED,
            client.hasJoined("Notch", "hash", "10.0.0.1").status());
        assertEquals(MojangClient.SessionStatus.VERIFIED,
            client.hasJoined("Notch", "hash", "10.0.0.1").status());

        MojangClient.SessionResult throttled = client.hasJoined("Notch", "hash", "10.0.0.1");
        assertEquals(MojangClient.SessionStatus.UNKNOWN, throttled.status());
        assertEquals("budget-exhausted", throttled.reason());
        assertEquals(2, sessionRequests.get(), "throttled attempt must never reach HTTP");
        assertEquals(2, client.metrics().httpRequests());
    }

    @Test
    void sessionCheckExhaustionDoesNotDepleteLookupBudget() throws Exception {
        HttpServer server = countingServer(new AtomicInteger(), new AtomicInteger());
        MojangClient client = clientWithBudgets(server,
            new RateBudget(100, Duration.ofMinutes(10), 100, Duration.ofMinutes(1)),
            new RateBudget(1, Duration.ofMinutes(10), 100, Duration.ofMinutes(1)));

        assertEquals(MojangClient.SessionStatus.VERIFIED,
            client.hasJoined("Notch", "hash", "10.0.0.1").status());
        assertEquals(MojangClient.SessionStatus.UNKNOWN,
            client.hasJoined("Notch", "hash", "10.0.0.1").status(),
            "session global bucket is now exhausted");

        assertEquals(LookupResult.Type.PREMIUM, client.lookupName("LookupGuy", "10.0.0.1").type(),
            "exhausted session bucket must not starve legitimate Mojang lookups");
    }

    @Test
    void lookupExhaustionDoesNotDepleteSessionBudget() throws Exception {
        HttpServer server = countingServer(new AtomicInteger(), new AtomicInteger());
        MojangClient client = clientWithBudgets(server,
            new RateBudget(1, Duration.ofMinutes(10), 100, Duration.ofMinutes(1)),
            new RateBudget(100, Duration.ofMinutes(10), 100, Duration.ofMinutes(1)));

        assertEquals(LookupResult.Type.PREMIUM, client.lookupName("LookupGuy", "10.0.0.1").type());
        assertEquals(LookupResult.Type.UNKNOWN, client.lookupName("OtherGuy", "10.0.0.1").type(),
            "lookup global bucket is now exhausted");

        assertEquals(MojangClient.SessionStatus.VERIFIED,
            client.hasJoined("Notch", "hash", "10.0.0.1").status(),
            "exhausted lookup bucket must not starve legitimate session checks");
    }

    @Test
    void perIpSessionAllowancesAreIndependentAndNullIpSharesUnknownBucket() throws Exception {
        AtomicInteger sessionRequests = new AtomicInteger();
        HttpServer server = countingServer(sessionRequests, new AtomicInteger());
        MojangClient client = clientWithBudgets(server,
            new RateBudget(100, Duration.ofMinutes(10), 100, Duration.ofMinutes(1)),
            new RateBudget(100, Duration.ofMinutes(10), 1, Duration.ofMinutes(1)));

        assertEquals(MojangClient.SessionStatus.VERIFIED,
            client.hasJoined("Notch", "hash", "10.0.0.1").status());
        assertEquals(MojangClient.SessionStatus.UNKNOWN,
            client.hasJoined("Notch", "hash", "10.0.0.1").status());
        assertEquals(MojangClient.SessionStatus.VERIFIED,
            client.hasJoined("Notch", "hash", "10.0.0.2").status(),
            "a different IP keeps its own allowance");

        assertEquals(MojangClient.SessionStatus.VERIFIED,
            client.hasJoined("Notch", "hash", null).status());
        assertEquals(MojangClient.SessionStatus.UNKNOWN,
            client.hasJoined("Notch", "hash", "  ").status(),
            "null/blank IPs share the unknown bucket instead of bypassing throttling");
        assertEquals(3, sessionRequests.get());
    }

    private HttpServer countingServer(AtomicInteger sessionRequests, AtomicInteger lookupRequests)
        throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/session", exchange -> {
            sessionRequests.incrementAndGet();
            byte[] payload = "{\"name\":\"Notch\",\"id\":\"069a79f444e94726a5befca90e38a0e1\"}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(payload);
            }
        });
        server.createContext("/lookup", exchange -> {
            lookupRequests.incrementAndGet();
            byte[] payload = "{\"name\":\"LookupGuy\",\"id\":\"069a79f444e94726a5befca90e38a0e1\"}"
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(payload);
            }
        });
        server.start();
        servers.add(server);
        return server;
    }

    private MojangClient clientWithBudgets(HttpServer server, RateBudget lookupBudget, RateBudget sessionBudget) {
        String base = "http://localhost:" + server.getAddress().getPort();
        return new MojangClient(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
            base + "/lookup/%s",
            null,
            base + "/session",
            new LookupCache(),
            lookupBudget,
            sessionBudget
        );
    }

    private HttpServer createRateLimitedServer(AtomicInteger requestCount) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/", exchange -> {
            requestCount.incrementAndGet();
            byte[] payload = "too many requests".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(429, payload.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(payload);
            }
        });
        server.start();
        servers.add(server);
        return server;
    }

    @Test
    void rateBudgetStopsLookupsAfterLimit() {
        RateBudget rateBudget = new RateBudget(2, Duration.ofMinutes(10), 1, Duration.ofMinutes(1));

        assertTrue(rateBudget.tryConsumeGlobal());
        assertTrue(rateBudget.tryConsumeGlobal());
        assertFalse(rateBudget.tryConsumeGlobal());

        assertTrue(rateBudget.tryConsumeForIp("127.0.0.1"));
        assertFalse(rateBudget.tryConsumeForIp("127.0.0.1"));
    }

    private HttpServer createServer(int statusCode, String body) throws IOException {
        return createServer("/lookup", statusCode, body);
    }

    private HttpServer createServer(String path, int statusCode, String body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(path, exchange -> {
            byte[] payload = body.getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusCode, statusCode == 204 ? -1 : payload.length);
            try (OutputStream outputStream = exchange.getResponseBody()) {
                outputStream.write(payload);
            }
        });
        server.start();
        servers.add(server);
        return server;
    }

    private MojangClient clientFor(HttpServer server, String primaryPath, String fallbackPath, String sessionUrl) {
        String base = "http://localhost:" + server.getAddress().getPort();
        String resolvedSessionUrl = sessionUrl.startsWith("/") ? base + sessionUrl : sessionUrl;
        return new MojangClient(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
            base + primaryPath,
            fallbackPath == null ? null : base + fallbackPath,
            resolvedSessionUrl,
            new LookupCache(),
            new RateBudget(100, Duration.ofMinutes(10), 10, Duration.ofMinutes(1))
        );
    }
}

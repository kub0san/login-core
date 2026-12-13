package com.hizeric.logincore.mojang;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public final class MojangClient {

    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration POSITIVE_TTL = Duration.ofMinutes(60);
    private static final Duration NEGATIVE_TTL = Duration.ofMinutes(10);
    private static final Duration UNKNOWN_TTL = Duration.ofSeconds(30);
    private static final Duration DEFAULT_LEADER_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration DEFAULT_BACKOFF = Duration.ofSeconds(15);
    private static final long MAX_BACKOFF_SECONDS = 60;

    private final HttpClient httpClient;
    private final String primaryLookupUrl;
    private final String fallbackLookupUrl;
    private final String sessionUrl;
    private final LookupCache lookupCache;
    private final RateBudget rateBudget;
    private final RateBudget sessionBudget;
    private final Duration leaderTimeout;
    private final Duration requestTimeout;
    private final LongAdder lookupCalls = new LongAdder();
    private final LongAdder cacheHits = new LongAdder();
    private final LongAdder httpRequests = new LongAdder();
    private final LongAdder rateLimitedResponses = new LongAdder();
    private final AtomicLong backoffUntilNanos = new AtomicLong(System.nanoTime());

    public MojangClient() {
        this(
            HttpClient.newBuilder()
                .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
                .build(),
            "https://api.minecraftservices.com/minecraft/profile/lookup/name/%s",
            "https://api.mojang.com/users/profiles/minecraft/%s",
            "https://sessionserver.mojang.com/session/minecraft/hasJoined",
            new LookupCache(),
            new RateBudget(400, Duration.ofMinutes(10), 5, Duration.ofMinutes(1)),
            new RateBudget(400, Duration.ofMinutes(10), 5, Duration.ofMinutes(1))
        );
    }

    /** Session checks get their own bucket by default so fake handshakes cannot starve lookups. */
    private static RateBudget defaultSessionBudget() {
        return new RateBudget(400, Duration.ofMinutes(10), 5, Duration.ofMinutes(1));
    }

    public MojangClient(HttpClient httpClient, String primaryLookupUrl, String fallbackLookupUrl, LookupCache lookupCache, RateBudget rateBudget) {
        this(httpClient, primaryLookupUrl, fallbackLookupUrl, "https://sessionserver.mojang.com/session/minecraft/hasJoined",
            lookupCache, rateBudget, DEFAULT_LEADER_TIMEOUT);
    }

    public MojangClient(HttpClient httpClient, String primaryLookupUrl, String fallbackLookupUrl, String sessionUrl,
                        LookupCache lookupCache, RateBudget rateBudget) {
        this(httpClient, primaryLookupUrl, fallbackLookupUrl, sessionUrl, lookupCache, rateBudget, DEFAULT_LEADER_TIMEOUT);
    }

    public MojangClient(HttpClient httpClient, String primaryLookupUrl, String fallbackLookupUrl, String sessionUrl,
                        LookupCache lookupCache, RateBudget rateBudget, Duration leaderTimeout) {
        this(httpClient, primaryLookupUrl, fallbackLookupUrl, sessionUrl, lookupCache, rateBudget,
            defaultSessionBudget(), leaderTimeout);
    }

    public MojangClient(HttpClient httpClient, String primaryLookupUrl, String fallbackLookupUrl, String sessionUrl,
                        LookupCache lookupCache, RateBudget rateBudget, RateBudget sessionBudget) {
        this(httpClient, primaryLookupUrl, fallbackLookupUrl, sessionUrl, lookupCache, rateBudget, sessionBudget,
            DEFAULT_LEADER_TIMEOUT);
    }

    public MojangClient(HttpClient httpClient, String primaryLookupUrl, String fallbackLookupUrl, String sessionUrl,
                        LookupCache lookupCache, RateBudget rateBudget, RateBudget sessionBudget,
                        Duration leaderTimeout) {
        this(httpClient, primaryLookupUrl, fallbackLookupUrl, sessionUrl, lookupCache, rateBudget, sessionBudget,
            leaderTimeout, DEFAULT_REQUEST_TIMEOUT);
    }

    /** Full constructor; {@code requestTimeout} is a test seam so timeout paths need no multi-second sleeps. */
    public MojangClient(HttpClient httpClient, String primaryLookupUrl, String fallbackLookupUrl, String sessionUrl,
                        LookupCache lookupCache, RateBudget rateBudget, RateBudget sessionBudget,
                        Duration leaderTimeout, Duration requestTimeout) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.primaryLookupUrl = Objects.requireNonNull(primaryLookupUrl, "primaryLookupUrl");
        this.fallbackLookupUrl = fallbackLookupUrl;
        this.sessionUrl = Objects.requireNonNull(sessionUrl, "sessionUrl");
        this.lookupCache = Objects.requireNonNull(lookupCache, "lookupCache");
        this.rateBudget = Objects.requireNonNull(rateBudget, "rateBudget");
        this.sessionBudget = Objects.requireNonNull(sessionBudget, "sessionBudget");
        this.leaderTimeout = leaderTimeout == null ? DEFAULT_LEADER_TIMEOUT : leaderTimeout;
        this.requestTimeout = requestTimeout == null ? DEFAULT_REQUEST_TIMEOUT : requestTimeout;
    }

    public LookupResult lookupName(String inputName) {
        return lookupName(inputName, null);
    }

    public LookupResult lookupName(String inputName, String remoteIp) {
        lookupCalls.increment();
        String normalizedName = normalizeName(inputName);
        if (normalizedName.isBlank()) {
            return LookupResult.unknown("invalid-name");
        }

        Optional<LookupResult> cached = lookupCache.get(normalizedName);
        if (cached.isPresent()) {
            cacheHits.increment();
            return cached.get();
        }

        if (isBackingOff()) {
            return LookupResult.unknown("backoff");
        }

        CompletableFuture<LookupResult> existingFlight = lookupCache.getInFlight(normalizedName);
        if (existingFlight != null) {
            return joinFlight(existingFlight);
        }

        CompletableFuture<LookupResult> inFlight = new CompletableFuture<>();
        CompletableFuture<LookupResult> other = lookupCache.putIfAbsentInFlight(normalizedName, inFlight);
        if (other != null) {
            return joinFlight(other);
        }

        // Bound the shared flight so followers can never join a future the leader abandoned.
        inFlight.orTimeout(leaderTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .whenComplete((result, error) -> {
                if (error instanceof TimeoutException) {
                    lookupCache.removeInFlight(normalizedName, inFlight);
                }
            });

        try {
            String bucket = RateBudget.normalizeIp(remoteIp);
            if (!rateBudget.tryConsumeForIp(bucket)) {
                // Per-IP exhaustion must not poison the shared name cache; the finally completes/evicts the flight.
                return LookupResult.unknown("ip-budget-exhausted");
            }
            LookupResult result = performLookup(normalizedName);
            return completeAsLeader(normalizedName, inFlight, result, ttlFor(result));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            boolean timedOut = isTimedOut(inFlight);
            inFlight.completeExceptionally(e);
            if (timedOut) {
                return LookupResult.unknown("lookup-timeout");
            }
            // Never cache an interruption: one thread's interrupt must not poison the shared name.
            return LookupResult.unknown("interrupted");
        } catch (RuntimeException e) {
            return completeAsLeader(normalizedName, inFlight,
                LookupResult.unknown("lookup-error:" + e.getClass().getSimpleName()), UNKNOWN_TTL);
        } finally {
            // Safety net: no follower may be left joining an unfinished flight.
            inFlight.complete(LookupResult.unknown("lookup-incomplete"));
            lookupCache.removeInFlight(normalizedName, inFlight);
        }
    }

    /** A timed-out flight is already exceptional; its late result must not overwrite a successor's cache entry. */
    private LookupResult completeAsLeader(String normalizedName, CompletableFuture<LookupResult> inFlight,
                                          LookupResult result, Duration ttl) {
        if (isTimedOut(inFlight)) {
            return LookupResult.unknown("lookup-timeout");
        }
        if (!inFlight.complete(result)) {
            return LookupResult.unknown("lookup-timeout");
        }
        // Transient rate-limit outcomes are short-lived; caching them would outlive the backoff window.
        if (!"backoff".equals(result.reason()) && !"http-status-429".equals(result.reason())) {
            lookupCache.put(normalizedName, result, ttl);
        }
        return result;
    }

    /** Followers must see UNKNOWN, never the leader's timeout as a CompletionException. */
    private static LookupResult joinFlight(CompletableFuture<LookupResult> flight) {
        return flight.exceptionally(ex -> LookupResult.unknown("lookup-timeout")).join();
    }

    private boolean isBackingOff() {
        return System.nanoTime() - backoffUntilNanos.get() < 0;
    }

    private void triggerBackoff(String retryAfterHeader) {
        long until = System.nanoTime() + backoffDuration(retryAfterHeader).toNanos();
        backoffUntilNanos.accumulateAndGet(until, Math::max);
    }

    private static Duration backoffDuration(String retryAfterHeader) {
        if (retryAfterHeader != null) {
            try {
                long seconds = Long.parseLong(retryAfterHeader.trim());
                if (seconds >= 0) {
                    return Duration.ofSeconds(Math.min(seconds, MAX_BACKOFF_SECONDS));
                }
            } catch (NumberFormatException ignored) {
                // Non-numeric Retry-After (e.g. HTTP-date) falls back to the default.
            }
        }
        return DEFAULT_BACKOFF;
    }

    private static boolean isTimedOut(CompletableFuture<LookupResult> inFlight) {
        if (!inFlight.isCompletedExceptionally()) {
            return false;
        }
        try {
            inFlight.getNow(null);
            return false;
        } catch (CompletionException e) {
            return e.getCause() instanceof TimeoutException;
        } catch (CancellationException e) {
            return true;
        }
    }

    public CompletionStage<SessionResult> hasJoinedAsync(String name, String serverHash, String remoteIp, Executor executor) {
        return CompletableFuture.supplyAsync(() -> hasJoined(name, serverHash, remoteIp), executor);
    }

    public SessionResult hasJoined(String name, String serverHash) {
        return hasJoined(name, serverHash, null);
    }

    public SessionResult hasJoined(String name, String serverHash, String remoteIp) {
        if (name == null || name.isBlank() || serverHash == null || serverHash.isBlank()) {
            return SessionResult.unknown("invalid-request");
        }
        if (isBackingOff()) {
            return SessionResult.unknown("backoff");
        }
        // Per-IP + session-only global budget, acquired atomically before any HTTP call;
        // null/blank IPs share RateBudget's unknown bucket. Never touches the lookup budget.
        if (!sessionBudget.tryAcquireBoth(remoteIp)) {
            return SessionResult.unknown("budget-exhausted");
        }
        httpRequests.increment();

        String separator = sessionUrl.contains("?") ? "&" : "?";
        String url = sessionUrl + separator + "username=" + encodeQuery(name) + "&serverId=" + encodeQuery(serverHash);
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(url))
                .timeout(requestTimeout)
                .GET()
                .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 204) {
                return SessionResult.notVerified();
            }
            if (response.statusCode() != 200) {
                if (response.statusCode() == 429) {
                    rateLimitedResponses.increment();
                    triggerBackoff(response.headers().firstValue("Retry-After").orElse(null));
                }
                return SessionResult.unknown("http-status-" + response.statusCode());
            }
            return parseSession(response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return SessionResult.unknown("interrupted");
        } catch (IOException | IllegalArgumentException ex) {
            return SessionResult.unknown("session-request-failed");
        }
    }

    private LookupResult performLookup(String normalizedName) throws InterruptedException {
        LookupResult primaryResult = requestLookup(primaryLookupUrl, normalizedName);
        if (primaryResult.isPremium() || primaryResult.isNotPremium()) {
            return primaryResult;
        }
        if (fallbackLookupUrl == null || fallbackLookupUrl.isBlank()) {
            return primaryResult;
        }
        return requestLookup(fallbackLookupUrl, normalizedName);
    }

    private LookupResult requestLookup(String template, String normalizedName) throws InterruptedException {
        if (isBackingOff()) {
            return LookupResult.unknown("backoff");
        }
        if (!rateBudget.tryConsumeGlobal()) {
            return LookupResult.unknown("budget-exhausted");
        }
        httpRequests.increment();

        String resolvedUrl = template.formatted(encodePath(normalizedName));
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(resolvedUrl))
                .timeout(requestTimeout)
                .GET()
                .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int statusCode = response.statusCode();
            String body = response.body();

            // 404/204 = NOT_PREMIUM; 403/429/5xx/timeout/malformed = UNKNOWN
            if (statusCode == 200) {
                Optional<UUID> uuid = parseUuid(body);
                if (uuid.isPresent()) {
                    return LookupResult.premium(uuid.get(), parseCanonicalName(body).orElse(normalizedName));
                }
                return LookupResult.unknown("malformed-200");
            }
            if (statusCode == 404 || statusCode == 204) {
                return LookupResult.notPremium();
            }
            if (statusCode == 429) {
                rateLimitedResponses.increment();
                triggerBackoff(response.headers().firstValue("Retry-After").orElse(null));
            }
            return LookupResult.unknown("http-status-" + statusCode);
        } catch (IOException | IllegalArgumentException ex) {
            return LookupResult.unknown("lookup-request-failed");
        }
    }

    private SessionResult parseSession(String body) {
        try {
            JsonObject json = JsonParser.parseString(body).getAsJsonObject();
            JsonElement idElement = json.get("id");
            JsonElement nameElement = json.get("name");
            if (idElement == null || nameElement == null || idElement.isJsonNull() || nameElement.isJsonNull()) {
                return SessionResult.unknown("malformed-session-response");
            }
            UUID uuid = parseProfileUuid(idElement.getAsString());
            String canonicalName = nameElement.getAsString();
            return SessionResult.verified(uuid, canonicalName);
        } catch (RuntimeException ex) {
            return SessionResult.unknown("malformed-session-response");
        }
    }

    private Optional<UUID> parseUuid(String body) {
        try {
            JsonObject jsonObject = JsonParser.parseString(body).getAsJsonObject();
            JsonElement uuidElement = jsonObject.get("id");
            if (uuidElement == null || uuidElement.isJsonNull()) {
                return Optional.empty();
            }
            return Optional.of(parseProfileUuid(uuidElement.getAsString()));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    private Optional<String> parseCanonicalName(String body) {
        try {
            JsonObject jsonObject = JsonParser.parseString(body).getAsJsonObject();
            JsonElement nameElement = jsonObject.get("name");
            if (nameElement != null && !nameElement.isJsonNull()) {
                return Optional.of(nameElement.getAsString());
            }
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private UUID parseProfileUuid(String profileId) {
        String normalized = profileId.replace("-", "");
        if (!normalized.matches("[0-9a-fA-F]{32}")) {
            return UUID.fromString(profileId);
        }
        return UUID.fromString(normalized.substring(0, 8) + "-" + normalized.substring(8, 12) + "-"
            + normalized.substring(12, 16) + "-" + normalized.substring(16, 20) + "-" + normalized.substring(20));
    }

    private static String encodePath(String value) {
        return MojangEncoder.encodePath(value);
    }

    private static String encodeQuery(String value) {
        return MojangEncoder.encodeQuery(value);
    }

    public record SessionResult(SessionStatus status, UUID uuid, String canonicalName, String reason) {
        public static SessionResult verified(UUID uuid, String canonicalName) {
            return new SessionResult(SessionStatus.VERIFIED, uuid, canonicalName, null);
        }

        public static SessionResult notVerified() {
            return new SessionResult(SessionStatus.NOT_VERIFIED, null, null, "not-verified");
        }

        public static SessionResult unknown(String reason) {
            return new SessionResult(SessionStatus.UNKNOWN, null, null, reason);
        }
    }

    public enum SessionStatus {
        VERIFIED,
        NOT_VERIFIED,
        UNKNOWN
    }

    public Metrics metrics() {
        return new Metrics(lookupCalls.sum(), cacheHits.sum(), httpRequests.sum(), rateLimitedResponses.sum());
    }

    public record Metrics(long lookupCalls, long cacheHits, long httpRequests, long rateLimitedResponses) {
    }

    private Duration ttlFor(LookupResult result) {
        if (result.isPremium()) {
            return POSITIVE_TTL;
        }
        if (result.isNotPremium()) {
            return NEGATIVE_TTL;
        }
        return UNKNOWN_TTL;
    }

    private String normalizeName(String inputName) {
        if (inputName == null) {
            return "";
        }
        return inputName.trim().toLowerCase(Locale.ROOT);
    }
}

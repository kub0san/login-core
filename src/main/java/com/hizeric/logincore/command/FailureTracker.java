package com.hizeric.logincore.command;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/**
 * Shared per-key password-failure budget: {@value #MAX_FAILURES} failures within
 * {@value #WINDOW_SECONDS}s locks the key. Used per name by /login, /claim and
 * /changepassword, and per IP additionally by /changepassword. Keys are opaque
 * (normalized names or IPs); the caller chooses them.
 */
public final class FailureTracker {

    public static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofSeconds(60);
    private static final int FAILURES_SWEEP_THRESHOLD = 128;

    private final ConcurrentMap<String, Failures> failures = new ConcurrentHashMap<>();
    private final Supplier<Instant> clock;

    public FailureTracker() {
        this(Instant::now);
    }

    public FailureTracker(Supplier<Instant> clock) {
        this.clock = clock;
    }

    /** Records one failure for {@code key} and returns the count within the current window. */
    public int recordFailure(String key) {
        Instant now = clock.get();
        evictExpiredFailures(now);
        return failures.compute(key, (k, previous) -> {
            if (previous == null || !previous.firstAt().plus(WINDOW).isAfter(now)) {
                return new Failures(1, now);
            }
            return new Failures(previous.count() + 1, previous.firstAt());
        }).count();
    }

    /** True when {@code key} already reached the failure budget in the current window. */
    public boolean isLocked(String key) {
        Failures entry = failures.get(key);
        return entry != null && entry.count() >= MAX_FAILURES
            && entry.firstAt().plus(WINDOW).isAfter(clock.get());
    }

    public void reset(String key) {
        failures.remove(key);
    }

    /** Bound the map without a scheduler: sweep expired windows once it grows large. */
    private void evictExpiredFailures(Instant now) {
        if (failures.size() > FAILURES_SWEEP_THRESHOLD) {
            failures.entrySet().removeIf(
                entry -> !entry.getValue().firstAt().plus(WINDOW).isAfter(now));
        }
    }

    record Failures(int count, Instant firstAt) {
    }
}

package com.hizeric.logincore.command;

import com.hizeric.logincore.config.Settings;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/**
 * Shared per-key password-failure budget, read from the current {@link Settings.LoginSettings}
 * at check/record time (built-in fallback: the historical 5 failures per 60s). Used per name
 * by /login, /claim and /changepassword, and per IP additionally by /changepassword.
 * Keys are opaque (normalized names or IPs).
 */
public final class FailureTracker {
    private static final int FAILURES_SWEEP_THRESHOLD = 128;

    private final ConcurrentMap<String, Failures> failures = new ConcurrentHashMap<>();
    private final Supplier<Instant> clock;
    private volatile Supplier<Settings.LoginSettings> thresholds =
        () -> Settings.defaults().login();

    public FailureTracker() {
        this(Instant::now);
    }

    public FailureTracker(Supplier<Instant> clock) {
        this.clock = clock;
    }

    /** Live threshold source (production wiring points this at the plugin's Settings snapshot). */
    public void setThresholdsSupplier(Supplier<Settings.LoginSettings> thresholds) {
        if (thresholds != null) {
            this.thresholds = thresholds;
        }
    }

    public int currentMaxFailures() {
        Settings.LoginSettings login = thresholds.get();
        return login != null ? login.maxFailures() : Settings.defaults().login().maxFailures();
    }

    private Duration currentWindow() {
        Settings.LoginSettings login = thresholds.get();
        return login != null && login.failureWindow() != null ? login.failureWindow()
            : Settings.defaults().login().failureWindow();
    }

    /** Records one failure for {@code key} and returns the count within the current window. */
    public int recordFailure(String key) {
        Instant now = clock.get();
        Duration window = currentWindow();
        evictExpiredFailures(now, window);
        return failures.compute(key, (k, previous) -> {
            if (previous == null || !previous.firstAt().plus(window).isAfter(now)) {
                return new Failures(1, now);
            }
            return new Failures(previous.count() + 1, previous.firstAt());
        }).count();
    }

    /** Failures recorded for {@code key} in the current window (0 when none/expired); records nothing. */
    public int currentFailures(String key) {
        Failures entry = failures.get(key);
        if (entry == null || !entry.firstAt().plus(currentWindow()).isAfter(clock.get())) {
            return 0;
        }
        return entry.count();
    }

    /** True when {@code key} already reached the failure budget in the current window. */
    public boolean isLocked(String key) {
        Failures entry = failures.get(key);
        return entry != null && entry.count() >= currentMaxFailures()
            && entry.firstAt().plus(currentWindow()).isAfter(clock.get());
    }

    public void reset(String key) {
        failures.remove(key);
    }

    /** Bound the map without a scheduler: sweep expired windows once it grows large. */
    private void evictExpiredFailures(Instant now, Duration window) {
        if (failures.size() > FAILURES_SWEEP_THRESHOLD) {
            failures.entrySet().removeIf(
                entry -> !entry.getValue().firstAt().plus(window).isAfter(now));
        }
    }

    record Failures(int count, Instant firstAt) {
    }
}

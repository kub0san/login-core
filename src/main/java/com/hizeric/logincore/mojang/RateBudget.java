package com.hizeric.logincore.mojang;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

public final class RateBudget {

    /** Shared bucket for null/blank IPs; all unknown-IP callers throttle together (conservative). */
    public static final String GLOBAL_IP_BUCKET = "__unknown__";

    /** Dedicated per-IP bucket for admin-triggered lookups, so they never burn the shared unknown-IP bucket. */
    public static final String ADMIN_IP_BUCKET = "__admin__";

    private static final int MAX_TRACKED_IPS = 10_000;
    private final int globalLimit;
    private final Duration globalWindow;
    private final int perIpLimit;
    private final Duration perIpWindow;
    private final Deque<Long> globalTimestamps = new ArrayDeque<>();
    // Access order: the first iterator entry is the least-recently-used IP bucket.
    private final Map<String, Deque<Long>> perIpTimestamps = new LinkedHashMap<>(16, 0.75f, true);
    private final Object lock = new Object();

    public RateBudget(int globalLimit, Duration globalWindow, int perIpLimit, Duration perIpWindow) {
        if (globalLimit <= 0) {
            throw new IllegalArgumentException("globalLimit must be positive");
        }
        if (perIpLimit <= 0) {
            throw new IllegalArgumentException("perIpLimit must be positive");
        }
        java.util.Objects.requireNonNull(globalWindow, "globalWindow");
        java.util.Objects.requireNonNull(perIpWindow, "perIpWindow");
        if (globalWindow.isZero() || globalWindow.isNegative()) {
            throw new IllegalArgumentException("globalWindow must be positive");
        }
        if (perIpWindow.isZero() || perIpWindow.isNegative()) {
            throw new IllegalArgumentException("perIpWindow must be positive");
        }
        this.globalLimit = globalLimit;
        this.globalWindow = globalWindow;
        this.perIpLimit = perIpLimit;
        this.perIpWindow = perIpWindow;
    }

    public boolean tryConsumeGlobal() {
        synchronized (lock) {
            prune(globalTimestamps, globalWindow);
            if (globalTimestamps.size() >= globalLimit) {
                return false;
            }
            globalTimestamps.addLast(System.nanoTime());
            return true;
        }
    }

    /** Collapses null/blank IPs onto {@link #GLOBAL_IP_BUCKET} so callers never bypass throttling. */
    public static String normalizeIp(String ip) {
        return ip == null || ip.isBlank() ? GLOBAL_IP_BUCKET : ip;
    }

    public boolean tryConsumeForIp(String ip) {
        synchronized (lock) {
            Deque<Long> timestamps = bucketFor(normalizeIp(ip));
            prune(timestamps, perIpWindow);
            if (timestamps.size() >= perIpLimit) {
                return false;
            }
            timestamps.addLast(System.nanoTime());
            return true;
        }
    }

    /**
     * Consumes one global and one per-IP token atomically: a rejection on either
     * budget spends neither, so throttled IPs cannot burn global quota (and vice versa).
     */
    public boolean tryAcquireBoth(String ip) {
        synchronized (lock) {
            prune(globalTimestamps, globalWindow);
            Deque<Long> timestamps = bucketFor(normalizeIp(ip));
            prune(timestamps, perIpWindow);
            if (globalTimestamps.size() >= globalLimit || timestamps.size() >= perIpLimit) {
                return false;
            }
            long now = System.nanoTime();
            globalTimestamps.addLast(now);
            timestamps.addLast(now);
            return true;
        }
    }

    /** Caller must hold {@link #lock}. Creates the bucket, evicting expired/LRU buckets at capacity. */
    private Deque<Long> bucketFor(String bucket) {
        if (!perIpTimestamps.containsKey(bucket) && perIpTimestamps.size() >= MAX_TRACKED_IPS) {
            perIpTimestamps.entrySet().removeIf(entry -> {
                prune(entry.getValue(), perIpWindow);
                return entry.getValue().isEmpty();
            });
            // Expired buckets are gone; evict the LRU one rather than denying every new IP.
            if (perIpTimestamps.size() >= MAX_TRACKED_IPS) {
                Iterator<String> iterator = perIpTimestamps.keySet().iterator();
                iterator.next();
                iterator.remove();
            }
        }
        return perIpTimestamps.computeIfAbsent(bucket, ignored -> new ArrayDeque<>());
    }

    /** Drop idle per-IP buckets and stale global entries. Call from a periodic async task. */
    public void evictIdle() {
        synchronized (lock) {
            prune(globalTimestamps, globalWindow);
            perIpTimestamps.entrySet().removeIf(entry -> {
                prune(entry.getValue(), perIpWindow);
                return entry.getValue().isEmpty();
            });
        }
    }

    private void prune(Deque<Long> timestamps, Duration window) {
        // Monotonic clock: wall-clock jumps (NTP/admin) must not extend or erase windows.
        long cutoff = System.nanoTime() - window.toNanos();
        while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
            timestamps.removeFirst();
        }
    }
}

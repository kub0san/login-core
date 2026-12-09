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
            globalTimestamps.addLast(Instant.now().toEpochMilli());
            return true;
        }
    }

    /** Collapses null/blank IPs onto {@link #GLOBAL_IP_BUCKET} so callers never bypass throttling. */
    public static String normalizeIp(String ip) {
        return ip == null || ip.isBlank() ? GLOBAL_IP_BUCKET : ip;
    }

    public boolean tryConsumeForIp(String ip) {
        String bucket = normalizeIp(ip);
        synchronized (lock) {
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
            Deque<Long> timestamps = perIpTimestamps.computeIfAbsent(bucket, ignored -> new ArrayDeque<>());
            prune(timestamps, perIpWindow);
            if (timestamps.size() >= perIpLimit) {
                return false;
            }
            timestamps.addLast(Instant.now().toEpochMilli());
            return true;
        }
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
        long cutoff = Instant.now().minusMillis(window.toMillis()).toEpochMilli();
        while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
            timestamps.removeFirst();
        }
    }
}

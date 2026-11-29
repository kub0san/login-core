package com.hizeric.logincore.mojang;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateBudgetTest {

    private static final int MAX_TRACKED_IPS = 10_000;

    @Test
    void globalLimitIsEnforcedIndependentlyOfIps() {
        RateBudget budget = new RateBudget(2, Duration.ofMinutes(10), 10, Duration.ofMinutes(1));

        assertTrue(budget.tryConsumeGlobal());
        assertTrue(budget.tryConsumeGlobal());
        assertFalse(budget.tryConsumeGlobal());
        assertTrue(budget.tryConsumeForIp("127.0.0.1"));
    }

    @Test
    void perIpLimitIsEnforcedPerBucket() {
        RateBudget budget = new RateBudget(100, Duration.ofMinutes(10), 1, Duration.ofMinutes(1));

        assertTrue(budget.tryConsumeForIp("10.0.0.1"));
        assertFalse(budget.tryConsumeForIp("10.0.0.1"));
        assertTrue(budget.tryConsumeForIp("10.0.0.2"));
    }

    @Test
    void nullAndBlankIpsShareTheSentinelBucket() {
        RateBudget budget = new RateBudget(100, Duration.ofMinutes(10), 1, Duration.ofMinutes(1));

        assertTrue(budget.tryConsumeForIp(null));
        assertFalse(budget.tryConsumeForIp("  "));
        assertFalse(budget.tryConsumeForIp(RateBudget.GLOBAL_IP_BUCKET));
    }

    @Test
    void oldestIpBucketIsEvictedWhenTrackingIsFull() {
        // A long window keeps every bucket alive so pruning cannot free a slot.
        RateBudget budget = new RateBudget(MAX_TRACKED_IPS + 2, Duration.ofMinutes(10),
            1, Duration.ofMinutes(10));
        String first = ip(0);
        assertTrue(budget.tryConsumeForIp(first));

        for (int i = 1; i < MAX_TRACKED_IPS; i++) {
            assertTrue(budget.tryConsumeForIp(ip(i)), "distinct IP " + i + " must be tracked");
        }
        // One more distinct IP fills the map and evicts the least-recently-used first bucket.
        assertTrue(budget.tryConsumeForIp(ip(MAX_TRACKED_IPS)), "a new IP must not be hard-denied");
        assertTrue(budget.tryConsumeForIp(first), "the evicted first IP must be treated as fresh");
        assertFalse(budget.tryConsumeForIp(ip(MAX_TRACKED_IPS - 1)), "recent IPs stay tracked");
    }

    @Test
    void recentlyUsedIpSurvivesEvictionWhenTrackingIsFull() {
        RateBudget budget = new RateBudget(MAX_TRACKED_IPS + 2, Duration.ofMinutes(10),
            1, Duration.ofMinutes(10));
        String oldest = ip(0);
        String secondOldest = ip(1);
        assertTrue(budget.tryConsumeForIp(oldest));
        for (int i = 1; i < MAX_TRACKED_IPS; i++) {
            assertTrue(budget.tryConsumeForIp(ip(i)), "distinct IP " + i + " must be tracked");
        }
        // Rate-limited, but still promotes the bucket to most-recently-used.
        assertFalse(budget.tryConsumeForIp(oldest));
        // The new IP now evicts ip(1), not the just-accessed first IP.
        assertTrue(budget.tryConsumeForIp(ip(MAX_TRACKED_IPS)));
        assertTrue(budget.tryConsumeForIp(secondOldest), "the new LRU entry must be evicted");
        assertFalse(budget.tryConsumeForIp(oldest), "the recently used IP must stay tracked");
    }

    private static String ip(int index) {
        return "10." + (index / 65_536) + "." + ((index / 256) % 256) + "." + (index % 256);
    }
}

package com.hizeric.logincore.handshake;

import java.util.HashMap;
import java.util.Map;

/**
 * Bounds pending handshakes per IP by distinct normalized player names, not by connection count.
 * The limit applies to distinct names, so several connections for the same name share one slot.
 *
 * <p>Every successful {@link #reserve(String, String, int)} must be paired with exactly one
 * {@link #release(String, String)} per attempt (the caller flags ownership to avoid a double
 * release). Re-reserving a name that is already present is idempotent and reference-counted:
 * it bumps that name's count and returns {@code true} without re-checking the distinct-name
 * limit. A name is evicted only when its last reference is released, and an IP's entry is
 * dropped when it holds no names.
 */
public final class PendingHandshakeThrottle {

    private final Map<String, Map<String, Integer>> byIp = new HashMap<>();
    private final Object lock = new Object();

    /** Max concurrent attempts sharing one (ip, name) slot; bounds same-name floods. */
    private static final int MAX_REFERENCES_PER_NAME = 2;

    public boolean reserve(String ip, String normalizedName, int limit) {
        if (ip == null || normalizedName == null) {
            return false;
        }
        synchronized (lock) {
            Map<String, Integer> names = byIp.get(ip);
            if (names == null) {
                names = new HashMap<>();
                byIp.put(ip, names);
            } else {
                Integer references = names.get(normalizedName);
                if (references != null) {
                    if (references >= MAX_REFERENCES_PER_NAME) {
                        return false;
                    }
                    names.put(normalizedName, references + 1);
                    return true;
                }
                if (names.size() >= Math.max(1, limit)) {
                    return false;
                }
            }
            names.put(normalizedName, 1);
            return true;
        }
    }

    public void release(String ip, String normalizedName) {
        if (ip == null || normalizedName == null) {
            return;
        }
        synchronized (lock) {
            Map<String, Integer> names = byIp.get(ip);
            if (names == null) {
                return;
            }
            Integer references = names.get(normalizedName);
            if (references == null) {
                return;
            }
            if (references > 1) {
                names.put(normalizedName, references - 1);
                return;
            }
            names.remove(normalizedName);
            if (names.isEmpty()) {
                byIp.remove(ip);
            }
        }
    }

    /** Test-only: distinct pending names for the IP, for test assertions. */
    public int count(String ip) {
        synchronized (lock) {
            Map<String, Integer> names = byIp.get(ip);
            return names == null ? 0 : names.size();
        }
    }

    /** Test-only: tracked IP count, for test assertions that empty entries are dropped. */
    public int size() {
        synchronized (lock) {
            return byIp.size();
        }
    }
}

package com.hizeric.logincore.session;

import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.storage.Storage;

import java.net.InetSocketAddress;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

public final class VerifiedSessions {

    private static final Duration TTL = Duration.ofSeconds(60);
    /**
     * Password-once sessions never grant by themselves: they are only consumed after a
     * successful password check, so they may outlive the short handoff TTL. The 60s bound
     * would otherwise expire while the player is still in configuration or typing the
     * password, silently skipping the documented premium link commit (#54).
     *
     * <p>Trade-off: while the connection stays open, its attempt keeps the name reservation
     * and one per-IP pending slot for this window. That is a per-connection hold, not a
     * global one - a closed channel releases it immediately via the closeFuture listener.
     */
    private static final Duration PASSWORD_ONCE_TTL = Duration.ofMinutes(15);

    /** How long a verified handoff lives; password-once sessions get the longer bound (#54). */
    public static Duration ttlFor(boolean requiresPasswordOnce) {
        return requiresPasswordOnce ? PASSWORD_ONCE_TTL : TTL;
    }
    private final Map<String, Entry> byConnection = new ConcurrentHashMap<>();
    private final Map<String, String> connectionByNameAndIp = new ConcurrentHashMap<>();
    // Both maps are one logical index: every read/write holds this lock so put/consume cannot race.
    private final ReentrantLock lock = new ReentrantLock();

    public boolean put(VerifiedSession session) {
        String sessionKey = key(session.name(), session.remoteIp(), sessionUuid(session));
        lock.lock();
        try {
            String existing = connectionByNameAndIp.get(sessionKey);
            if (existing != null) {
                Entry live = byConnection.get(existing);
                if (live != null && !live.expiresAt().isBefore(Instant.now())) {
                    return false;
                }
                // Expired/missing predecessor: drop its byConnection entry so it cannot leak.
                byConnection.remove(existing);
            }
            Entry entry = new Entry(session, Instant.now().plus(ttlFor(session.requiresPasswordOnce())));
            byConnection.put(session.connectionId(), entry);
            connectionByNameAndIp.put(sessionKey, session.connectionId());
            return true;
        } finally {
            lock.unlock();
        }
    }

    public Optional<VerifiedSession> find(String name, InetSocketAddress remoteAddress) {
        if (remoteAddress == null) {
            return Optional.empty();
        }
        String remoteIp = remoteAddress.getAddress() == null
            ? remoteAddress.getHostString() : remoteAddress.getAddress().getHostAddress();
        return find(name, remoteIp);
    }

    public Optional<VerifiedSession> find(String name, InetAddress remoteAddress) {
        if (remoteAddress == null) {
            return Optional.empty();
        }
        return find(name, remoteAddress.getHostAddress());
    }

    private Optional<VerifiedSession> find(String name, String remoteIp) {
        lock.lock();
        try {
            return findByNameAndIpLocked(name, remoteIp);
        } finally {
            lock.unlock();
        }
    }

    /** Final-profile-UUID lookup (#40): only the session verified for exactly this UUID matches. */
    public Optional<VerifiedSession> find(String name, InetSocketAddress remoteAddress, UUID profileUuid) {
        if (remoteAddress == null || profileUuid == null) {
            return Optional.empty();
        }
        InetAddress inet = remoteAddress.getAddress();
        String remoteIp = inet == null ? remoteAddress.getHostString() : inet.getHostAddress();
        lock.lock();
        try {
            return findLocked(key(name, remoteIp, profileUuid.toString()));
        } finally {
            lock.unlock();
        }
    }

    public Optional<VerifiedSession> find(String name, InetAddress remoteAddress, UUID profileUuid) {
        if (remoteAddress == null || profileUuid == null) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return findLocked(key(name, remoteAddress.getHostAddress(), profileUuid.toString()));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Legacy name@IP lookup: with the UUID now in the key, several live sessions can share
     * name@IP (different Mojang UUIDs). Returning any of them would be a guess, so ambiguity
     * fails closed (empty); exactly one live candidate still resolves.
     */
    private Optional<VerifiedSession> findByNameAndIpLocked(String name, String remoteIp) {
        String prefix = key(name, remoteIp, "");
        VerifiedSession found = null;
        for (Map.Entry<String, String> alias : connectionByNameAndIp.entrySet()) {
            if (!alias.getKey().startsWith(prefix)) {
                continue;
            }
            Optional<VerifiedSession> candidate = findLocked(alias.getKey());
            if (candidate.isEmpty()) {
                continue;
            }
            if (found != null && !found.connectionId().equals(candidate.get().connectionId())) {
                return Optional.empty();
            }
            found = candidate.get();
        }
        return Optional.ofNullable(found);
    }

    private Optional<VerifiedSession> findLocked(String sessionKey) {
        String connectionId = connectionByNameAndIp.get(sessionKey);
        if (connectionId == null) {
            return Optional.empty();
        }
        Entry entry = byConnection.get(connectionId);
        if (entry == null) {
            connectionByNameAndIp.remove(sessionKey, connectionId);
            return Optional.empty();
        }
        if (entry.expiresAt().isBefore(Instant.now())) {
            removeLocked(connectionId);
            return Optional.empty();
        }
        return Optional.of(entry.session());
    }

    public boolean hasLiveAlias(String name, String remoteIp) {
        lock.lock();
        try {
            return findByNameAndIpLocked(name, remoteIp).isPresent();
        } finally {
            lock.unlock();
        }
    }

    public boolean hasLiveAlias(String name, String remoteIp, UUID profileUuid) {
        if (profileUuid == null) {
            return false;
        }
        lock.lock();
        try {
            return findLocked(key(name, remoteIp, profileUuid.toString())).isPresent();
        } finally {
            lock.unlock();
        }
    }

    public Optional<VerifiedSession> consume(String name, InetSocketAddress remoteAddress) {
        if (remoteAddress == null) {
            return Optional.empty();
        }
        InetAddress inet = remoteAddress.getAddress();
        return consume(name, inet == null ? remoteAddress.getHostString() : inet.getHostAddress());
    }

    public Optional<VerifiedSession> consume(String name, InetAddress remoteAddress) {
        if (remoteAddress == null) {
            return Optional.empty();
        }
        return consume(name, remoteAddress.getHostAddress());
    }

    public Optional<VerifiedSession> consume(String name, InetSocketAddress remoteAddress, UUID profileUuid) {
        if (remoteAddress == null || profileUuid == null) {
            return Optional.empty();
        }
        InetAddress inet = remoteAddress.getAddress();
        return consume(name, inet == null ? remoteAddress.getHostString() : inet.getHostAddress(),
            profileUuid.toString());
    }

    public Optional<VerifiedSession> consume(String name, InetAddress remoteAddress, UUID profileUuid) {
        if (remoteAddress == null || profileUuid == null) {
            return Optional.empty();
        }
        return consume(name, remoteAddress.getHostAddress(), profileUuid.toString());
    }

    private Optional<VerifiedSession> consume(String name, String remoteIp) {
        lock.lock();
        try {
            Optional<VerifiedSession> session = findByNameAndIpLocked(name, remoteIp);
            session.ifPresent(verifiedSession -> removeLocked(verifiedSession.connectionId()));
            return session;
        } finally {
            lock.unlock();
        }
    }

    private Optional<VerifiedSession> consume(String name, String remoteIp, String profileUuid) {
        lock.lock();
        try {
            Optional<VerifiedSession> session = findLocked(key(name, remoteIp, profileUuid));
            session.ifPresent(verifiedSession -> removeLocked(verifiedSession.connectionId()));
            return session;
        } finally {
            lock.unlock();
        }
    }

    public void remove(String connectionId) {
        lock.lock();
        try {
            removeLocked(connectionId);
        } finally {
            lock.unlock();
        }
    }

    private void removeLocked(String connectionId) {
        Entry removed = byConnection.remove(connectionId);
        if (removed != null) {
            connectionByNameAndIp.remove(
                key(removed.session().name(), removed.session().remoteIp(), sessionUuid(removed.session())),
                connectionId);
        }
    }

    /** Test-only: live session count, for test assertions. */
    public int size() {
        lock.lock();
        try {
            purgeExpired();
            return byConnection.size();
        } finally {
            lock.unlock();
        }
    }

    /** Periodic eviction hook; the lock keeps the two indexes consistent (see field note). */
    public void evictExpired() {
        lock.lock();
        try {
            purgeExpired();
        } finally {
            lock.unlock();
        }
    }

    private void purgeExpired() {
        Instant now = Instant.now();
        Iterator<Map.Entry<String, Entry>> entries = byConnection.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<String, Entry> entry = entries.next();
            if (entry.getValue().expiresAt().isBefore(now)) {
                entries.remove();
                VerifiedSession session = entry.getValue().session();
                connectionByNameAndIp.remove(
                    key(session.name(), session.remoteIp(), sessionUuid(session)), entry.getKey());
            }
        }
    }

    // shortcut: name@ip@uuid distinguishes simultaneous same-IP connections by their verified
    // Mojang UUID (#40); two connections claiming the same UUID still collide fail-closed in
    // put(). A channel-keyed handoff would be stronger if Bukkit ever exposes one.
    private static String key(String name, String remoteIp, String profileUuid) {
        return name.toLowerCase(Locale.ROOT) + "@" + RateBudget.normalizeIp(remoteIp)
            + "@" + (profileUuid == null ? "" : profileUuid);
    }

    private static String sessionUuid(VerifiedSession session) {
        if (session == null || session.mojangSession() == null
                || session.mojangSession().status() != MojangClient.SessionStatus.VERIFIED
                || session.mojangSession().uuid() == null) {
            return "";
        }
        return session.mojangSession().uuid().toString();
    }

    private record Entry(VerifiedSession session, Instant expiresAt) {
    }

    public record VerifiedSession(
        String connectionId,
        String name,
        String remoteIp,
        MojangClient.SessionResult mojangSession,
        Optional<Storage.Link> link,
        boolean registeredBeforeLogin,
        boolean shouldRegister,
        boolean requiresPasswordOnce,
        boolean autoLogin,
        String linkSource
    ) {
        public Optional<UUID> playerUuid(boolean usePremiumUuid) {
            if (!usePremiumUuid || mojangSession.status() != MojangClient.SessionStatus.VERIFIED) {
                return Optional.empty();
            }
            return Optional.ofNullable(mojangSession.uuid());
        }
    }
}

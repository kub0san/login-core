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
    private final Map<String, Entry> byConnection = new ConcurrentHashMap<>();
    private final Map<String, String> connectionByNameAndIp = new ConcurrentHashMap<>();
    // Both maps are one logical index: every read/write holds this lock so put/consume cannot race.
    private final ReentrantLock lock = new ReentrantLock();

    public boolean put(VerifiedSession session) {
        String sessionKey = key(session.name(), session.remoteIp());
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
            Entry entry = new Entry(session, Instant.now().plus(TTL));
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
            return findLocked(key(name, remoteIp));
        } finally {
            lock.unlock();
        }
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
            return findLocked(key(name, remoteIp)).isPresent();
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

    private Optional<VerifiedSession> consume(String name, String remoteIp) {
        lock.lock();
        try {
            Optional<VerifiedSession> session = findLocked(key(name, remoteIp));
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
            connectionByNameAndIp.remove(key(removed.session().name(), removed.session().remoteIp()), connectionId);
        }
    }

    public int size() {
        lock.lock();
        try {
            purgeExpired();
            return byConnection.size();
        } finally {
            lock.unlock();
        }
    }

    public int pendingCount() {
        return size();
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
                connectionByNameAndIp.remove(key(session.name(), session.remoteIp()), entry.getKey());
            }
        }
    }

    // shortcut: name@ip cannot distinguish two simultaneous connections from the same IP; fail closed instead. Upgrade to a channel-keyed handoff if Bukkit ever exposes one.
    private static String key(String name, String remoteIp) {
        return name.toLowerCase(Locale.ROOT) + "@" + RateBudget.normalizeIp(remoteIp);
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

package com.hizeric.logincore.session;

import com.hizeric.logincore.storage.Db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

/**
 * Persistent login sessions. Only the SHA-256 hash of the cookie token is stored. Requires the
 * {@code login_sessions} table from schema v7 (see the implementation guide).
 *
 * <p>Cookie restore is atomic: {@link #consumeAndRotate} revokes the presented row and inserts
 * its replacement in one transaction, granting only when the revoke rowcount is 1, so two
 * concurrent joins presenting one cookie cannot both restore. There is no touch-only restore
 * on the cookie path; {@link #touch} exists only to refresh {@code last_seen_at} after a
 * successful IP-mode (pre-login) restore.
 */
public final class SessionStore {

    private static final Logger LOGGER = Logger.getLogger(SessionStore.class.getName());

    /** A stored session plus the account it belongs to. */
    public record Stored(long id, String nameLower, SessionPolicy.Candidate candidate) {
    }

    /** Result of a successful atomic consume+rotate: the fresh raw token for the client cookie. */
    public record Rotated(String rawToken, String nameLower) {
    }

    /** Live-session projection for admin listing (never carries token or hash). */
    public record LiveSession(long id, String ipKey, String ipMatch, long createdAt,
                              long lastSeenAt, long expiresAt) {
    }

    private final Db db;

    public SessionStore(Db db) {
        this.db = db;
    }

    /**
     * Caller-side session eligibility (brief FAIL #5/#8): PREMIUM-classified accounts and
     * Bedrock players never get sessions issued or restored. {@code classification} is the
     * stored account classification ("PREMIUM"/"OFFLINE"/null when unclassified).
     */
    public static boolean eligibleForSession(String classification, boolean bedrockPlayer) {
        // Fail closed: only an explicitly OFFLINE-classified account is eligible. Null/unknown
        // classification (unclassified or unread) is never eligible; callers that just committed
        // a classification (register auto-auth) must re-fetch it before issuing.
        return !bedrockPlayer && "OFFLINE".equalsIgnoreCase(classification);
    }

    /**
     * Creates a session and returns the raw token for the client cookie. Enforces
     * {@code maxPerAccount} by revoking the least-recently-used live sessions first.
     */
    public CompletableFuture<String> create(String nameLower, String ipKey, SessionSettings.IpMatch match,
                                            long now, long expiresAt, int maxPerAccount) {
        String raw = AccountCookie.generate();
        String hash = AccountCookie.hash(raw);
        return db.runInTransaction(connection -> {
            evictExcess(connection, nameLower, now, maxPerAccount);
            insertRow(connection, hash, nameLower, ipKey, match, now, expiresAt);
            connection.commit();
            return raw;
        });
    }

    /**
     * Looks up a session by the raw cookie value AND the joining account name. The name filter is a
     * security requirement: without it, a valid cookie from the attacker's own account would restore
     * a session for any victim name from the same IP. Revoked rows are returned so the policy sees them.
     */
    public CompletableFuture<Optional<Stored>> findByCookie(String rawToken, String nameLower) {
        if (rawToken == null || rawToken.isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        String hash = AccountCookie.hash(rawToken);
        if (hash == null || nameLower == null || nameLower.isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return db.run(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_COLUMNS + """
                FROM login_sessions WHERE token_hash = ? AND account_name_lower = ?
                """)) {
                statement.setString(1, hash);
                statement.setString(2, nameLower);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? Optional.of(read(result)) : Optional.empty();
                }
            }
        });
    }

    /** IP-only mode (no cookie): newest live session for this name, exact IP key and match mode. */
    public CompletableFuture<Optional<Stored>> findByNameAndIp(String nameLower, String ipKey,
                                                               SessionSettings.IpMatch match) {
        if (nameLower == null || nameLower.isBlank() || ipKey == null || ipKey.isBlank() || match == null) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return db.run(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_COLUMNS + """
                FROM login_sessions
                WHERE account_name_lower = ? AND ip_key = ? AND ip_match = ? AND revoked_at IS NULL
                ORDER BY last_seen_at DESC LIMIT 1
                """)) {
                statement.setString(1, nameLower);
                statement.setString(2, ipKey);
                statement.setString(3, match.name());
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? Optional.of(read(result)) : Optional.empty();
                }
            }
        });
    }

    /**
     * Atomically consumes the presented cookie session and issues its replacement in one
     * transaction. The caller still runs {@link SessionPolicy#decide} on the read snapshot for
     * IP/expiry semantics; the grant gate here is the guarded revoke rowcount, so a second
     * concurrent (or replayed) presentation of the same cookie loses. The replacement keeps the
     * consumed row's IP key/match unless the caller revokes instead (IP_CHANGED handling).
     */
    public CompletableFuture<Optional<Rotated>> consumeAndRotate(String rawToken, String joiningNameLower,
                                                                 long now, long newExpiresAt,
                                                                 int maxPerAccount) {
        if (rawToken == null || rawToken.isBlank() || joiningNameLower == null || joiningNameLower.isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        String hash = AccountCookie.hash(rawToken);
        if (hash == null) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        String newRaw = AccountCookie.generate();
        String newHash = AccountCookie.hash(newRaw);
        return db.runInTransaction(connection -> {
            long id;
            long newExpiresAtPreserved = newExpiresAt;
            String ipKey;
            SessionSettings.IpMatch ipMatch;
            try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id, ip_key, ip_match, expires_at, revoked_at FROM login_sessions
                WHERE token_hash = ? AND account_name_lower = ?
                """)) {
                statement.setString(1, hash);
                statement.setString(2, joiningNameLower);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next() || result.getObject("revoked_at") != null
                            || result.getLong("expires_at") <= now) {
                        connection.rollback();
                        return Optional.empty();
                    }
                    id = result.getLong("id");
                    ipKey = result.getString("ip_key");
                    ipMatch = parseIpMatch(result.getString("ip_match"));
                    // Absolute expiry is fixed at issuance: rotation preserves the consumed
                    // row's expires_at regardless of the caller's newExpiresAt argument.
                    newExpiresAtPreserved = result.getLong("expires_at");
                    if (ipMatch == null) {
                        connection.rollback();
                        return Optional.empty();
                    }
                }
            }
            int consumed;
            try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE login_sessions SET revoked_at = ?, revoke_reason = 'ROTATED'
                WHERE id = ? AND revoked_at IS NULL AND expires_at > ?
                """)) {
                statement.setLong(1, now);
                statement.setLong(2, id);
                statement.setLong(3, now);
                consumed = statement.executeUpdate();
            }
            if (consumed != 1) {
                connection.rollback();
                return Optional.empty();
            }
            evictExcess(connection, joiningNameLower, now, maxPerAccount);
            insertRow(connection, newHash, joiningNameLower, ipKey, ipMatch, now, newExpiresAtPreserved);
            connection.commit();
            return Optional.of(new Rotated(newRaw, joiningNameLower));
        });
    }

    /** Refreshes last-seen after an IP-mode restore. Guarded: revoked/expired rows never revive.
     *  Completes true only when a row was actually updated, so a concurrent revoke refuses the grant. */
    public CompletableFuture<Boolean> touch(long id, long now) {
        return db.run(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE login_sessions SET last_seen_at = ? WHERE id = ? AND revoked_at IS NULL AND expires_at > ?")) {
                statement.setLong(1, now);
                statement.setLong(2, id);
                statement.setLong(3, now);
                return statement.executeUpdate() == 1;
            }
        });
    }

    public CompletableFuture<Void> revoke(long id, String reason, long now) {
        return db.run(connection -> {
            revokeRow(connection, id, reason, now);
            return null;
        });
    }

    /** Called on password change, rename/claim and unregister. Returns the number of sessions revoked. */
    public CompletableFuture<Integer> revokeAll(String nameLower, String reason, long now) {
        if (nameLower == null || nameLower.isBlank()) {
            return CompletableFuture.completedFuture(0);
        }
        return db.run(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE login_sessions SET revoked_at = ?, revoke_reason = ?
                WHERE account_name_lower = ? AND revoked_at IS NULL
                """)) {
                statement.setLong(1, now);
                statement.setString(2, reason);
                statement.setString(3, nameLower);
                return statement.executeUpdate();
            }
        });
    }

    /** Live (unrevoked, unexpired) sessions for an account; token hashes are never selected. */
    public CompletableFuture<List<LiveSession>> listLive(String nameLower, long now) {
        if (nameLower == null || nameLower.isBlank()) {
            return CompletableFuture.completedFuture(List.of());
        }
        return db.run(connection -> {
            List<LiveSession> sessions = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id, ip_key, ip_match, created_at, last_seen_at, expires_at FROM login_sessions
                WHERE account_name_lower = ? AND revoked_at IS NULL AND expires_at > ?
                ORDER BY last_seen_at DESC
                """)) {
                statement.setString(1, nameLower);
                statement.setLong(2, now);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        sessions.add(new LiveSession(
                            result.getLong("id"), result.getString("ip_key"), result.getString("ip_match"),
                            result.getLong("created_at"), result.getLong("last_seen_at"),
                            result.getLong("expires_at")));
                    }
                }
            }
            return List.copyOf(sessions);
        });
    }

    /** Live (unrevoked, unexpired) session count across all accounts; counts only, no tokens. */
    public CompletableFuture<Integer> countLive(long now) {
        return db.run(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM login_sessions WHERE revoked_at IS NULL AND expires_at > ?")) {
                statement.setLong(1, now);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getInt(1) : 0;
                }
            }
        });
    }

    /** Deletes sessions that expired or were revoked before {@code olderThanMillis}. Run from the async cleanup task. */
    public CompletableFuture<Integer> purge(long olderThanMillis) {
        return db.run(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM login_sessions
                WHERE (revoked_at IS NOT NULL AND revoked_at < ?) OR expires_at < ?
                """)) {
                statement.setLong(1, olderThanMillis);
                statement.setLong(2, olderThanMillis);
                return statement.executeUpdate();
            }
        });
    }

    private static void evictExcess(Connection connection, String nameLower, long now, int maxPerAccount)
            throws SQLException {
        List<Long> live = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT id FROM login_sessions
            WHERE account_name_lower = ? AND revoked_at IS NULL AND expires_at > ?
            ORDER BY last_seen_at ASC
            """)) {
            statement.setString(1, nameLower);
            statement.setLong(2, now);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    live.add(result.getLong(1));
                }
            }
        }
        int excess = live.size() - (Math.max(1, maxPerAccount) - 1);
        for (int i = 0; i < excess; i++) {
            revokeRow(connection, live.get(i), "MAX_SESSIONS", now);
        }
    }

    private static void insertRow(Connection connection, String hash, String nameLower, String ipKey,
                                  SessionSettings.IpMatch match, long now, long expiresAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO login_sessions
                (token_hash, account_name_lower, ip_key, ip_match, created_at, last_seen_at, expires_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """)) {
            statement.setString(1, hash);
            statement.setString(2, nameLower);
            statement.setString(3, ipKey);
            statement.setString(4, match.name());
            statement.setLong(5, now);
            statement.setLong(6, now);
            statement.setLong(7, expiresAt);
            statement.executeUpdate();
        }
    }

    private static void revokeRow(Connection connection, long id, String reason, long now)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE login_sessions SET revoked_at = ?, revoke_reason = ? WHERE id = ? AND revoked_at IS NULL
            """)) {
            statement.setLong(1, now);
            statement.setString(2, reason);
            statement.setLong(3, id);
            statement.executeUpdate();
        }
    }

    private static final String SELECT_COLUMNS = """
        SELECT id, account_name_lower, ip_key, ip_match, last_seen_at, expires_at, revoked_at
        """;

    private static Stored read(ResultSet result) throws SQLException {
        long id = result.getLong("id");
        SessionSettings.IpMatch ipMatch = parseIpMatch(result.getString("ip_match"));
        boolean revoked = result.getObject("revoked_at") != null;
        if (ipMatch == null) {
            // Corrupt stored match mode: fail closed as a revoked-equivalent candidate.
            LOGGER.warning("login_sessions row " + id + " has an unrecognised ip_match; treating it as revoked");
            ipMatch = SessionSettings.IpMatch.EXACT;
            revoked = true;
        }
        SessionPolicy.Candidate candidate = new SessionPolicy.Candidate(
            result.getString("ip_key"),
            ipMatch,
            result.getLong("last_seen_at"),
            result.getLong("expires_at"),
            revoked);
        return new Stored(id, result.getString("account_name_lower"), candidate);
    }

    private static SessionSettings.IpMatch parseIpMatch(String value) {
        if (value == null) {
            return null;
        }
        try {
            return SessionSettings.IpMatch.valueOf(value);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

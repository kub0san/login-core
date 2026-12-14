package com.hizeric.logincore.session;

import com.hizeric.logincore.storage.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SessionStore over an in-memory SQLite {@link Db} mirroring Storage's commit convention. */
class SessionStoreTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long EXPIRES = NOW + 7L * 24 * 3600 * 1000;

    private Connection connection;
    private ExecutorService executor;
    private SessionStore store;

    /** Test Db: work owns commit/rollback; the wrapper rolls back on throw (Storage convention). */
    private final class TestDb implements Db {
        @Override
        public <T> CompletableFuture<T> run(SqlWork<T> work) {
            return supply(() -> work.run(connection));
        }

        @Override
        public <T> CompletableFuture<T> runInTransaction(SqlWork<T> work) {
            return supply(() -> {
                boolean autoCommit = connection.getAutoCommit();
                connection.setAutoCommit(false);
                try {
                    return work.run(connection);
                } catch (Throwable t) {
                    connection.rollback();
                    if (t instanceof SQLException se) throw se;
                    if (t instanceof RuntimeException re) throw re;
                    throw new IllegalStateException(t);
                } finally {
                    connection.setAutoCommit(autoCommit);
                }
            });
        }

        private <T> CompletableFuture<T> supply(Callable<T> task) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return task.call();
                } catch (Exception ex) {
                    throw new java.util.concurrent.CompletionException(ex);
                }
            }, executor);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        Class.forName("org.sqlite.JDBC");
        connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                CREATE TABLE login_sessions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    token_hash TEXT NOT NULL UNIQUE,
                    account_name_lower TEXT NOT NULL,
                    ip_key TEXT,
                    ip_match TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    last_seen_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL,
                    revoked_at INTEGER,
                    revoke_reason TEXT
                )
                """);
            statement.executeUpdate("CREATE INDEX idx_sessions_account ON login_sessions(account_name_lower)");
        }
        executor = Executors.newSingleThreadExecutor();
        store = new SessionStore(new TestDb());
    }

    @AfterEach
    void tearDown() throws Exception {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
        connection.close();
    }

    private String create(String name, long now) throws Exception {
        return store.create(name, "1.2.3.4", SessionSettings.IpMatch.EXACT, now, EXPIRES, 3).join();
    }

    @Test
    void createStoresOnlyTheHash() throws Exception {
        String raw = create("alice", NOW);
        assertTrue(store.findByCookie(raw, "alice").join().isPresent());

        StringBuilder dump = new StringBuilder();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT * FROM login_sessions")) {
            while (result.next()) {
                dump.append(result.getString("token_hash")).append('|')
                    .append(result.getString("account_name_lower")).append('|')
                    .append(result.getString("ip_key"));
            }
        }
        assertFalse(dump.toString().contains(raw), "the raw token must never be stored: " + dump);
        assertTrue(dump.toString().contains(AccountCookie.hash(raw)), "only the SHA-256 hash is stored");
    }

    @Test
    void findByCookieRequiresMatchingNameAndNonBlankToken() throws Exception {
        String raw = create("alice", NOW);
        assertTrue(store.findByCookie(raw, "alice").join().isPresent());
        assertTrue(store.findByCookie(raw, "bob").join().isEmpty(),
            "a cookie issued for alice must not resolve for bob");
        assertTrue(store.findByCookie(null, "alice").join().isEmpty());
        assertTrue(store.findByCookie("", "alice").join().isEmpty());
        assertTrue(store.findByCookie("  ", "alice").join().isEmpty());
        assertTrue(store.findByCookie(raw, null).join().isEmpty());
        assertTrue(store.findByCookie(raw, " ").join().isEmpty());
    }

    @Test
    void capEvictionRevokesLeastRecentlyUsedBeyondMax() throws Exception {
        String first = create("alice", NOW);
        String second = create("alice", NOW + 1_000);
        // max 3: creating a third keeps all; the fourth evicts the LRU (first).
        String third = createAt("alice", NOW + 2_000, 3);
        String fourth = createAt("alice", NOW + 3_000, 3);
        assertTrue(store.findByCookie(first, "alice").join()
            .orElseThrow().candidate().revoked(), "the LRU session is revoked over the cap");
        assertFalse(store.findByCookie(second, "alice").join().orElseThrow().candidate().revoked());
        assertFalse(store.findByCookie(third, "alice").join().orElseThrow().candidate().revoked());
        assertFalse(store.findByCookie(fourth, "alice").join().orElseThrow().candidate().revoked());
        assertEquals(3, store.listLive("alice", NOW + 3_000).join().size());
    }

    private String createAt(String name, long now, int max) {
        return store.create(name, "1.2.3.4", SessionSettings.IpMatch.EXACT, now, EXPIRES, max).join();
    }

    @Test
    void consumeAndRotateGrantsExactlyOnce() throws Exception {
        String raw = create("alice", NOW);
        long now = NOW + 5_000;
        var rotated = store.consumeAndRotate(raw, "alice", now, EXPIRES + 5_000, 3).join();
        assertTrue(rotated.isPresent());
        assertFalse(rotated.orElseThrow().rawToken().equals(raw), "rotation must mint a fresh token");
        assertEquals("alice", rotated.orElseThrow().nameLower());

        assertTrue(store.findByCookie(raw, "alice").join().orElseThrow().candidate().revoked(),
            "the consumed row stays revoked (ROTATED)");
        assertTrue(store.findByCookie(rotated.orElseThrow().rawToken(), "alice").join().isPresent());

        var replay = store.consumeAndRotate(raw, "alice", now, EXPIRES + 5_000, 3).join();
        assertTrue(replay.isEmpty(), "double-consume of one cookie must fail");
        var wrongName = store.consumeAndRotate(rotated.orElseThrow().rawToken(), "bob", now,
            EXPIRES + 5_000, 3).join();
        assertTrue(wrongName.isEmpty(), "the name filter applies to rotation too");
    }

    @Test
    void consumeAndRotatePreservesAbsoluteExpiry() throws Exception {
        String raw = create("alice", NOW);
        long now = NOW + 5_000;
        // Even when the caller asks for a later expiry, rotation keeps the original bound.
        var rotated = store.consumeAndRotate(raw, "alice", now, EXPIRES + 999_000_000L, 3).join();
        assertTrue(rotated.isPresent());
        var stored = store.findByCookie(rotated.orElseThrow().rawToken(), "alice").join().orElseThrow();
        assertEquals(EXPIRES, stored.candidate().expiresAt(),
            "absolute expiry survives rotation");
        var settings = new SessionSettings(true, SessionSettings.Mode.IP_AND_COOKIE,
            java.time.Duration.ofMinutes(10), java.time.Duration.ofDays(7),
            SessionSettings.IpMatch.EXACT, true, 3, false);
        assertEquals(SessionPolicy.Verdict.EXPIRED,
            SessionPolicy.decide(settings, stored.candidate(), true, "1.2.3.4", EXPIRES));
    }

    @Test
    void consumeAndRotateRefusesRevokedAndExpiredRows() throws Exception {
        String raw = create("alice", NOW);
        store.revokeAll("alice", "PASSWORD_CHANGED", NOW + 1_000).join();
        assertTrue(store.consumeAndRotate(raw, "alice", NOW + 2_000, EXPIRES, 3).join().isEmpty());

        String expiring = store.create("bob", "1.2.3.4", SessionSettings.IpMatch.EXACT,
            NOW, NOW + 1_000, 3).join();
        assertTrue(store.consumeAndRotate(expiring, "bob", NOW + 1_000, EXPIRES, 3).join().isEmpty(),
            "an expired row (expires_at <= now) cannot rotate");
    }

    @Test
    void revokeAllRevokesOnlyThatAccount() throws Exception {
        String alice = create("alice", NOW);
        String bob = create("bob", NOW);
        assertEquals(1, store.revokeAll("alice", "ADMIN_REVOKE", NOW + 1_000).join());
        assertTrue(store.findByCookie(alice, "alice").join().orElseThrow().candidate().revoked());
        assertFalse(store.findByCookie(bob, "bob").join().orElseThrow().candidate().revoked());
        assertEquals(0, store.revokeAll("alice", "ADMIN_REVOKE", NOW + 2_000).join());
    }

    @Test
    void touchReportsWhetherARowWasActuallyRefreshed() throws Exception {
        String raw = create("alice", NOW);
        long id = store.findByCookie(raw, "alice").join().orElseThrow().id();

        assertTrue(store.touch(id, NOW + 1_000).join(), "a live row is refreshed");
        store.revokeAll("alice", "ADMIN_REVOKE", NOW + 2_000).join();

        assertFalse(store.touch(id, NOW + 3_000).join(),
            "a revoked row must not report a refresh, so callers can refuse the grant");
    }

    @Test
    void purgeDeletesExpiredRows() throws Exception {
        create("alice", NOW);
        store.create("bob", "1.2.3.4", SessionSettings.IpMatch.EXACT, NOW, NOW + 1_000, 3).join();
        assertEquals(1, store.purge(NOW + 2_000).join(), "only the expired row is purged");
        assertEquals(1, store.listLive("alice", NOW + 2_000).join().size());
    }

    @Test
    void corruptIpMatchFailsClosedAsRevoked() throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO login_sessions
                (token_hash, account_name_lower, ip_key, ip_match, created_at, last_seen_at, expires_at)
            VALUES (?, 'alice', '1.2.3.4', 'BOGUS', ?, ?, ?)
            """)) {
            statement.setString(1, AccountCookie.hash("corrupt-token"));
            statement.setLong(2, NOW);
            statement.setLong(3, NOW);
            statement.setLong(4, EXPIRES);
            statement.executeUpdate();
        }
        var found = store.findByCookie("corrupt-token", "alice").join();
        assertTrue(found.isPresent());
        assertTrue(found.orElseThrow().candidate().revoked(),
            "a corrupt ip_match must read as a non-restorable (revoked) candidate");
        assertTrue(store.consumeAndRotate("corrupt-token", "alice", NOW + 1_000, EXPIRES, 3)
            .join().isEmpty(), "a corrupt row cannot rotate either");
    }

    @Test
    void findByNameAndIpMatchesOnlyExactKeyAndLiveRows() throws Exception {
        String raw = create("alice", NOW);
        assertTrue(store.findByNameAndIp("alice", "1.2.3.4", SessionSettings.IpMatch.EXACT).join().isPresent());
        assertTrue(store.findByNameAndIp("alice", "9.9.9.9", SessionSettings.IpMatch.EXACT).join().isEmpty());
        assertTrue(store.findByNameAndIp("alice", null, SessionSettings.IpMatch.EXACT).join().isEmpty());
        store.revokeAll("alice", "ADMIN_REVOKE", NOW + 1_000).join();
        assertTrue(store.findByNameAndIp("alice", "1.2.3.4", SessionSettings.IpMatch.EXACT).join().isEmpty(),
            "revoked rows are invisible to IP lookup");
        assertTrue(store.findByCookie(raw, "alice").join().isPresent(), "cookie lookup still sees the row");
    }
}

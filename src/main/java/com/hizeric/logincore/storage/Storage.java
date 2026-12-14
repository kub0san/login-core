package com.hizeric.logincore.storage;

import com.hizeric.logincore.session.AccountCookie;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class Storage implements AutoCloseable, Db {

    private static final int CURRENT_SCHEMA_VERSION = 7;
    private static final Duration DEFAULT_RESTORE_TTL = Duration.ofDays(7);
    private static final Logger LOGGER = Logger.getLogger(Storage.class.getName());

    private final Executor workers;
    /** Non-null only when this instance created (and must shut down) the BCrypt workers. */
    private final ExecutorService ownedWorkers;
    /** Bounds queued SQL work so a login flood cannot grow memory without limit (#12). */
    private static final int SQL_QUEUE_CAPACITY = 256;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1,
        0L, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(SQL_QUEUE_CAPACITY),
        runnable -> {
            Thread thread = new Thread(runnable, "login-core-SQLite");
            thread.setDaemon(true);
            return thread;
        },
        new ThreadPoolExecutor.AbortPolicy());
    private final Path databasePath;
    private final Duration restoreTokenTtl;
    private final int backupsKeep;
    private Connection connection;

    public Storage(Path databasePath) throws SQLException, IOException {
        this(databasePath, DEFAULT_RESTORE_TTL, null, true);
    }

    /** TTL is injectable so token expiry can be tuned without a config-file change. */
    public Storage(Path databasePath, Duration restoreTokenTtl) throws SQLException, IOException {
        this(databasePath, restoreTokenTtl, null, true);
    }

    /** Workers run BCrypt password work off the single SQLite thread. */
    public Storage(Path databasePath, Duration restoreTokenTtl, Executor workers)
        throws SQLException, IOException {
        this(databasePath, restoreTokenTtl, workers, false, 5);
    }

    /** {@code backupsKeep} bounds migration backups (0 = keep all); see {@link #pruneBackups}. */
    public Storage(Path databasePath, Duration restoreTokenTtl, Executor workers, int backupsKeep)
        throws SQLException, IOException {
        this(databasePath, restoreTokenTtl, workers, false, backupsKeep);
    }

    private Storage(Path databasePath, Duration restoreTokenTtl, Executor workers, boolean ownWorkers)
        throws SQLException, IOException {
        this(databasePath, restoreTokenTtl, workers, ownWorkers, 5);
    }

    private Storage(Path databasePath, Duration restoreTokenTtl, Executor workers, boolean ownWorkers,
                    int backupsKeep)
        throws SQLException, IOException {
        this.backupsKeep = Math.max(0, backupsKeep);
        if (workers == null) {
            this.ownedWorkers = newBcryptExecutor(2);
            this.workers = this.ownedWorkers;
        } else {
            this.workers = workers;
            this.ownedWorkers = ownWorkers && workers instanceof ExecutorService service ? service : null;
        }
        this.restoreTokenTtl = restoreTokenTtl;
        this.databasePath = databasePath.toAbsolutePath();
        Path parent = databasePath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException ex) {
            throw new SQLException("SQLite JDBC driver is unavailable", ex);
        }
        // SQLite creates the file on connect; capture freshness first so a new install is not backed up.
        boolean databaseExisted = Files.exists(databasePath);
        try {
            connection = DriverManager.getConnection("jdbc:sqlite:" + databasePath.toAbsolutePath());
            try (Statement statement = connection.createStatement()) {
                // Reject a newer schema before any pragma or DDL writes to it.
                int schemaVersion = schemaVersion(statement);
                if (schemaVersion > CURRENT_SCHEMA_VERSION) {
                    throw new SQLException("Database was written by a newer login-core (user_version "
                        + schemaVersion + ", supported up to " + CURRENT_SCHEMA_VERSION
                        + "); refusing to open it");
                }
                boolean needsMigration = schemaVersion < CURRENT_SCHEMA_VERSION;

                // Durability pragmas stay idempotent across restarts; they precede all DDL.
                // journal_mode/busy_timeout/synchronous are connection settings SQLite does
                // not apply transactionally (journal_mode cannot change inside a transaction),
                // so they intentionally stay outside the migration transaction below.
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA busy_timeout=5000");
                statement.execute("PRAGMA synchronous=NORMAL");

                if (needsMigration && databaseExisted) {
                    backupDatabase();
                }

                if (needsMigration) {
                    boolean autoCommit = connection.getAutoCommit();
                    connection.setAutoCommit(false);
                    try {
                        // All migration DDL runs inside this transaction (the pragmas and the
                        // backup above are the only pre-transaction steps, and neither is
                        // transactional), so a crash or failure mid-migration rolls the rename,
                        // CREATEs and the version stamp back together instead of half-applying.
                        // v5: rename the legacy authme table before any CREATE.
                        if (tableExists(statement, "authme") && !tableExists(statement, "accounts")) {
                            statement.executeUpdate("ALTER TABLE authme RENAME TO accounts");
                        }

                        statement.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS links (
                                name_lower TEXT PRIMARY KEY,
                                mojang_uuid TEXT NOT NULL,
                                canonical_name TEXT,
                                linked_at INTEGER NOT NULL,
                                last_verified_at INTEGER NOT NULL,
                                source TEXT NOT NULL
                            )
                            """);
                        // Account columns keep the legacy AuthMe layout so imported rows slot in unchanged.
                        statement.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS accounts (
                                id INTEGER PRIMARY KEY AUTOINCREMENT,
                                username VARCHAR(255) NOT NULL UNIQUE,
                                password VARCHAR(255) NOT NULL,
                                totp VARCHAR(16),
                                ip VARCHAR(40),
                                lastlogin BIGINT,
                                regdate BIGINT NOT NULL,
                                regip VARCHAR(40),
                                x DOUBLE NOT NULL DEFAULT '0.0',
                                y DOUBLE NOT NULL DEFAULT '0.0',
                                z DOUBLE NOT NULL DEFAULT '0.0',
                                world VARCHAR(255) NOT NULL DEFAULT 'world',
                                yaw FLOAT,
                                pitch FLOAT,
                                email VARCHAR(255),
                                isLogged INT DEFAULT '0',
                                realname VARCHAR(255) NOT NULL DEFAULT 'Player',
                                salt varchar(255),
                                hasSession INT NOT NULL DEFAULT '0',
                                premiumUUID VARCHAR(36),
                                playerUUID VARCHAR(36)
                            )
                            """);
                        // Pre-existing legacy tables keep their old shape: CREATE IF NOT EXISTS
                        // above never alters them, so add any missing accounts column (#20).
                        // Definitions mirror the fresh schema, minus what ADD COLUMN cannot
                        // carry: UNIQUE (username) is dropped, NOT NULL gains a default, and
                        // id is omitted (a PRIMARY KEY cannot be added; AuthMe tables have one).
                        Map<String, String> accountColumnTypes = new java.util.LinkedHashMap<>();
                        accountColumnTypes.put("username", "VARCHAR(255) NOT NULL DEFAULT ''");
                        accountColumnTypes.put("password", "VARCHAR(255) NOT NULL DEFAULT ''");
                        accountColumnTypes.put("totp", "VARCHAR(16)");
                        accountColumnTypes.put("ip", "VARCHAR(40)");
                        accountColumnTypes.put("lastlogin", "BIGINT");
                        accountColumnTypes.put("regdate", "BIGINT NOT NULL DEFAULT 0");
                        accountColumnTypes.put("regip", "VARCHAR(40)");
                        accountColumnTypes.put("x", "DOUBLE NOT NULL DEFAULT '0.0'");
                        accountColumnTypes.put("y", "DOUBLE NOT NULL DEFAULT '0.0'");
                        accountColumnTypes.put("z", "DOUBLE NOT NULL DEFAULT '0.0'");
                        accountColumnTypes.put("world", "VARCHAR(255) NOT NULL DEFAULT 'world'");
                        accountColumnTypes.put("yaw", "FLOAT");
                        accountColumnTypes.put("pitch", "FLOAT");
                        accountColumnTypes.put("email", "VARCHAR(255)");
                        accountColumnTypes.put("isLogged", "INT DEFAULT '0'");
                        accountColumnTypes.put("realname", "VARCHAR(255) NOT NULL DEFAULT 'Player'");
                        accountColumnTypes.put("salt", "VARCHAR(255)");
                        accountColumnTypes.put("hasSession", "INT NOT NULL DEFAULT '0'");
                        accountColumnTypes.put("premiumUUID", "VARCHAR(36)");
                        accountColumnTypes.put("playerUUID", "VARCHAR(36)");
                        accountColumnTypes.put("account_token", "VARCHAR(36)");
                        java.util.Set<String> existingAccountColumns = new java.util.HashSet<>();
                        try (ResultSet result = statement.executeQuery("PRAGMA table_info(accounts)")) {
                            while (result.next()) {
                                existingAccountColumns.add(
                                    result.getString("name").toLowerCase(Locale.ROOT));
                            }
                        }
                        for (Map.Entry<String, String> column : accountColumnTypes.entrySet()) {
                            if (!existingAccountColumns.contains(column.getKey().toLowerCase(Locale.ROOT))) {
                                statement.executeUpdate("ALTER TABLE accounts ADD COLUMN "
                                    + column.getKey() + " " + column.getValue());
                            }
                        }
                        // Case-insensitive reads over the binary-UNIQUE username column make
                        // Alice/ALICE duplicates nondeterministic; refuse to start (#20).
                        rejectCaseVariantDuplicateUsernames();

                        // v6: stable offline identities.
                        statement.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS offline_player_identities (
                                stable_uuid TEXT PRIMARY KEY,
                                current_name_lower TEXT NOT NULL UNIQUE,
                                account_id INTEGER UNIQUE REFERENCES accounts(id) ON DELETE SET NULL,
                                created_at INTEGER NOT NULL,
                                updated_at INTEGER NOT NULL
                            )
                            """);
                        // links.mojang_uuid is NOT NULL, so OFFLINE accounts cannot live in links.
                        // Retire the old column (and its trigger) in favour of account_classification.
                        statement.executeUpdate("DROP TRIGGER IF EXISTS links_classification_immutable");
                        boolean hasLegacyClassification = false;
                        try (ResultSet result = statement.executeQuery("PRAGMA table_info(links)")) {
                            while (result.next()) {
                                if ("classification".equals(result.getString("name"))) {
                                    hasLegacyClassification = true;
                                    break;
                                }
                            }
                        }

                        statement.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS account_classification (
                                name_lower TEXT PRIMARY KEY,
                                classification TEXT NOT NULL CHECK (classification IN ('PREMIUM','OFFLINE')),
                                set_at INTEGER NOT NULL
                            )
                            """);
                        if (hasLegacyClassification) {
                            try (PreparedStatement copy = connection.prepareStatement("""
                                INSERT INTO account_classification (name_lower, classification, set_at)
                                SELECT name_lower, classification, ? FROM links WHERE classification IS NOT NULL
                                ON CONFLICT(name_lower) DO NOTHING
                                """)) {
                                copy.setLong(1, Instant.now().toEpochMilli());
                                copy.executeUpdate();
                            }
                            statement.executeUpdate("ALTER TABLE links DROP COLUMN classification");
                        }

                        try {
                            statement.executeUpdate("""
                                CREATE UNIQUE INDEX IF NOT EXISTS idx_links_mojang_uuid ON links (mojang_uuid)
                                """);
                        } catch (SQLException ex) {
                            List<String> duplicates = new ArrayList<>();
                            try (ResultSet result = statement.executeQuery("""
                                SELECT mojang_uuid FROM links GROUP BY mojang_uuid HAVING COUNT(*) > 1
                                """)) {
                                while (result.next()) {
                                    duplicates.add(result.getString(1));
                                }
                            }
                            throw new SQLException("Duplicate premium UUID(s) in links: " + duplicates
                                + ". Resolve them before starting login-core", ex);
                        }

                        statement.executeUpdate("""
                            CREATE TRIGGER IF NOT EXISTS account_classification_immutable
                            BEFORE UPDATE ON account_classification
                            WHEN OLD.classification <> NEW.classification
                            BEGIN
                                SELECT RAISE(ABORT, 'classification is immutable');
                            END
                            """);
                        // v3: stable account token on accounts + archive for evicted cracked accounts.
                        // (account_token itself is added by the column upgrade above.)
                        List<Long> missingTokens = new ArrayList<>();
                        try (ResultSet result = statement.executeQuery(
                            "SELECT id FROM accounts WHERE account_token IS NULL")) {
                            while (result.next()) {
                                missingTokens.add(result.getLong(1));
                            }
                        }
                        try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE accounts SET account_token = ? WHERE id = ?")) {
                            for (long id : missingTokens) {
                                update.setString(1, UUID.randomUUID().toString());
                                update.setLong(2, id);
                                update.executeUpdate();
                            }
                        }
                        statement.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS evicted_accounts (
                                token TEXT PRIMARY KEY,
                                old_username TEXT NOT NULL,
                                password TEXT NOT NULL,
                                regdate INTEGER NOT NULL,
                                realname TEXT,
                                evicted_at INTEGER NOT NULL,
                                reason TEXT
                            )
                            """);
                        // v4: high-entropy restore tokens; evicted_accounts.token holds the hash (foreign-ish key).
                        statement.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS restore_tokens (
                                token_hash TEXT PRIMARY KEY,
                                name_lower TEXT NOT NULL,
                                remote_ip TEXT,
                                created_at INTEGER NOT NULL,
                                expires_at INTEGER NOT NULL,
                                consumed_at INTEGER,
                                replaced_by TEXT
                            )
                            """);
                        statement.executeUpdate(
                            "DELETE FROM restore_tokens WHERE expires_at <= " + Instant.now().toEpochMilli());
                        // Exemptions are never re-imported: classification is the only identity signal.
                        statement.executeUpdate("DROP TABLE IF EXISTS exempt");
                        // v6: backfill stable identities for pre-existing offline accounts so a
                        // player who renamed before v6 can still /claim. Premium accounts (a
                        // link row, or PREMIUM classification) are excluded: their playerUUID
                        // column may hold a Mojang UUID and they must never get an offline identity.
                        // Very old legacy tables may lack the columns the backfill reads;
                        // the column upgrade above has already added any that were missing.
                        // v7: persistent login sessions (hash-only tokens; see SessionStore).
                        statement.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS login_sessions (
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
                        statement.executeUpdate("""
                            CREATE INDEX IF NOT EXISTS idx_sessions_account
                            ON login_sessions(account_name_lower)
                            """);
                        // Legacy premiumUUID identities import BEFORE the offline backfill, so
                        // imported accounts are classified PREMIUM and never get an offline identity (#17).
                        int premiumImported = importPremiumUuids();
                        int identitiesBackfilled = backfillOfflineIdentities();
                        LOGGER.info("login-core storage migration complete: "
                            + countRows("evicted_accounts") + " archived account(s), "
                            + countRows("restore_tokens") + " restore token(s), "
                            + countRows("login_sessions") + " login session(s), "
                            + premiumImported + " legacy premiumUUID identities imported, "
                            + identitiesBackfilled + " offline identity(ies) backfilled");
                        // Stamped last, inside the same transaction, so a partial migration is never marked done.
                        statement.execute("PRAGMA user_version = " + CURRENT_SCHEMA_VERSION);
                        connection.commit();
                    } catch (SQLException ex) {
                        try {
                            connection.rollback();
                        } catch (SQLException rollbackFailure) {
                            ex.addSuppressed(rollbackFailure);
                        }
                        throw ex;
                    } finally {
                        connection.setAutoCommit(autoCommit);
                    }
                }
                if (!needsMigration) {
                    // A database stamped by an older build may already carry case-variant
                    // duplicates the migration check never saw; startup still refuses (#20).
                    rejectCaseVariantDuplicateUsernames();
                }
                // Additive indexes are created unconditionally, outside the migration block:
                // a database already at v7 never re-runs it, and existing production
                // databases are exactly the ones needing them (#29). No version bump.
                statement.executeUpdate("""
                    CREATE INDEX IF NOT EXISTS idx_accounts_username_nocase
                    ON accounts (username COLLATE NOCASE)
                    """);
                statement.executeUpdate("""
                    CREATE INDEX IF NOT EXISTS idx_restore_tokens_name_lower
                    ON restore_tokens (name_lower)
                    """);
            }
        } catch (Throwable ex) {
            // Any init failure (checked or runtime) must not leak the open connection/WAL lock.
            if (connection != null) {
                try {
                    connection.close();
                } catch (Throwable closeFailure) {
                    ex.addSuppressed(closeFailure);
                }
            }
            if (ex instanceof SQLException) {
                throw new SQLException("Unable to initialize login-core SQLite storage", ex);
            }
            if (ex instanceof RuntimeException re) throw re;
            if (ex instanceof Error error) throw error;
            throw new SQLException("Unable to initialize login-core SQLite storage", ex);
        }
    }

    public CompletableFuture<AccountState> account(String name) {
        return submit(() -> new AccountState(findLink(normalize(name))));
    }

    /**
     * One queued read of link + registration + classification for a name (#40). Doing the
     * three reads in a single SQL-thread operation means a concurrent rename/write can never
     * land between them, so consumers never see a torn mix of generations. Deliberately no
     * password hash: admin/premium status readers do not need one.
     */
    public CompletableFuture<NameSnapshot> snapshot(String name) {
        if (name == null || name.isBlank()) {
            return CompletableFuture.completedFuture(
                new NameSnapshot(Optional.empty(), false, Optional.empty()));
        }
        String key = classificationKey(name);
        return submit(() -> new NameSnapshot(
            findLink(key),
            hasAccount(key),
            Optional.ofNullable(storedClassification(key))));
    }

    /** Test-only: direct link lookup for tests; production reads links via {@link #account}/{@link #nameSnapshot}. Never wire to commands, logs, or player-visible output. */
    public CompletableFuture<Optional<Link>> link(String name) {
        return submit(() -> findLink(normalize(name)));
    }

    /** Read-only lookup of the name linked to a premium UUID (name-keyed via links.name_lower). */
    public CompletableFuture<Optional<Link>> linkByUuid(String mojangUuid) {
        return submit(() -> findLinkByUuid(mojangUuid));
    }

    /**
     * Test-only: reads the stored account password hash; empty when the name has no account row.
     * Returns BCrypt hashes — never wire to commands, logs, or player-visible output; production
     * password proof goes through {@link #verifiedPasswordHash} / {@link #verifyPassword}.
     */
    public CompletableFuture<Optional<String>> authmePassword(String name) {
        if (name == null || name.isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return submit(() -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT password FROM accounts WHERE username = ? COLLATE NOCASE")) {
                statement.setString(1, normalize(name));
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? Optional.ofNullable(result.getString(1)) : Optional.empty();
                }
            }
        });
    }

    /** Reads the stable account token; empty when the name or its token is missing. */
    public CompletableFuture<Optional<String>> authmeToken(String name) {
        if (name == null || name.isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return submit(() -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT account_token FROM accounts WHERE username = ? COLLATE NOCASE")) {
                statement.setString(1, normalize(name));
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? Optional.ofNullable(result.getString(1)) : Optional.empty();
                }
            }
        });
    }

    /**
     * Mints a fresh high-entropy restore token bound to the account name and remote IP, records only
     * its SHA-256 hash, and returns the raw token for the client cookie. The previous live token for
     * the name is marked replaced so it can no longer restore.
     */
    public CompletableFuture<Optional<String>> issueRestoreToken(String name, InetSocketAddress address) {
        if (name == null || name.isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        String normalized = classificationKey(name);
        String remoteIp = remoteIp(address);
        String rawToken = AccountCookie.generate();
        String hash = AccountCookie.hash(rawToken);
        long now = Instant.now().toEpochMilli();
        long expiresAt = Instant.now().plus(restoreTokenTtl).toEpochMilli();
        return submit(() -> inTransaction(() -> {
            // No local account means there is nothing to restore; match authmeToken's empty result.
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM accounts WHERE username = ? COLLATE NOCASE")) {
                statement.setString(1, normalized);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) {
                        connection.rollback();
                        return Optional.empty();
                    }
                }
            }
            // Purge this name's dead tokens first (#29): expired, consumed and previously
            // replaced rows are all rejected by tokenState, so deleting them loses nothing.
            // The live token survives here and is marked replaced below.
            try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM restore_tokens
                WHERE name_lower = ? AND (expires_at <= ? OR consumed_at IS NOT NULL OR replaced_by IS NOT NULL)
                """)) {
                statement.setString(1, normalized);
                statement.setLong(2, now);
                statement.executeUpdate();
            }
            // Archived accounts keep their recovery token: it is their only way back, and a
            // premium owner's later joins must not invalidate it (#53).
            try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE restore_tokens SET replaced_by = ?
                WHERE name_lower = ? AND consumed_at IS NULL AND replaced_by IS NULL
                  AND token_hash NOT IN (SELECT token FROM evicted_accounts)
                """)) {
                statement.setString(1, hash);
                statement.setString(2, normalized);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO restore_tokens (token_hash, name_lower, remote_ip, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """)) {
                statement.setString(1, hash);
                statement.setString(2, normalized);
                statement.setString(3, remoteIp);
                statement.setLong(4, now);
                statement.setLong(5, expiresAt);
                statement.executeUpdate();
            }
            // A later premium-rename eviction archives this hash as evicted_accounts.token.
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE accounts SET account_token = ? WHERE username = ? COLLATE NOCASE")) {
                statement.setString(1, hash);
                statement.setString(2, normalized);
                statement.executeUpdate();
            }
            connection.commit();
            return Optional.of(rawToken);
        }));
    }

    /**
     * Deletes every dead restore token (expired, consumed or replaced, matching the
     * {@code tokenState} rejection cases); live tokens survive. Run from the periodic
     * cleanup task so names that never log in again still shed their rows (#29).
     */
    public CompletableFuture<Integer> purgeRestoreTokens(long nowMillis) {
        return submit(() -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM restore_tokens
                WHERE expires_at <= ? OR consumed_at IS NOT NULL OR replaced_by IS NOT NULL
                """)) {
                statement.setLong(1, nowMillis);
                return statement.executeUpdate();
            }
        });
    }

    private static String remoteIp(InetSocketAddress address) {
        if (address == null) {
            return null;
        }
        return address.getAddress() == null
            ? address.getHostString() : address.getAddress().getHostAddress();
    }

    /** True when an account row exists for the name, case-insensitively. */
    public CompletableFuture<Boolean> isRegistered(String name) {
        if (name == null || name.isBlank()) {
            return CompletableFuture.completedFuture(false);
        }
        return submit(() -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM accounts WHERE username = ? COLLATE NOCASE")) {
                statement.setString(1, normalize(name));
                try (ResultSet result = statement.executeQuery()) {
                    return result.next();
                }
            }
        });
    }

    /** Test-only: local projection of an account row; empty when the name is not registered. Never wire to commands, logs, or player-visible output. */
    public CompletableFuture<Optional<PlayerInfo>> playerInfo(String name) {
        if (name == null || name.isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return submit(() -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT lastlogin, ip, regdate FROM accounts WHERE username = ? COLLATE NOCASE")) {
                statement.setString(1, normalize(name));
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) {
                        return Optional.empty();
                    }
                    long lastLogin = result.getLong("lastlogin");
                    boolean hasLastLogin = !result.wasNull();
                    String lastIp = result.getString("ip");
                    long registeredAt = result.getLong("regdate");
                    return Optional.of(new PlayerInfo(
                        hasLastLogin ? Optional.of(Instant.ofEpochMilli(lastLogin)) : Optional.empty(),
                        lastIp == null ? Optional.empty() : Optional.of(lastIp),
                        Instant.ofEpochMilli(registeredAt)));
                }
            }
        });
    }

    /** Registers a new offline account with a BCrypt password hash. Returns false if the name is already registered. */
    public CompletableFuture<Boolean> registerPlayer(String name, String password) {
        if (name == null || name.isBlank() || password == null || password.isBlank()) {
            return CompletableFuture.completedFuture(false);
        }
        String normalized = normalize(name);
        // BCrypt off the caller thread; only the insert touches the SQL connection.
        return chain(CompletableFuture.supplyAsync(() -> hashPassword(password), workers),
            hashed -> submit(() -> inTransaction(() -> {
            if (!insertAccountRow(normalized, name, hashed)) {
                connection.rollback();
                return false;
            }
            connection.commit();
            return true;
        })));
    }

    /**
     * Atomically classifies the name as OFFLINE and registers it. Returns false when the name is
     * already registered or its classification conflicts with OFFLINE.
     */
    public CompletableFuture<Boolean> registerOffline(String name, String password) {
        if (name == null || name.isBlank() || password == null || password.isBlank()) {
            return CompletableFuture.completedFuture(false);
        }
        String normalized = classificationKey(name);
        return chain(CompletableFuture.supplyAsync(() -> hashPassword(password), workers),
            hashed -> submit(() -> inTransaction(() -> {
            int inserted = insertClassification(normalized, "OFFLINE");
            if (inserted == 0 && !"OFFLINE".equals(storedClassification(normalized))) {
                connection.rollback();
                return false;
            }
            if (!insertAccountRow(normalized, name, hashed)) {
                connection.rollback();
                return false;
            }
            connection.commit();
            return true;
        })));
    }

    /**
     * Dedicated bounded BCrypt executor: password hashing/verification must not share the
     * common pool (tiny and contended on small hosts) or the command worker pool (whose
     * threads block on these futures). Caller owns shutdown unless Storage created it.
     */
    public static java.util.concurrent.ThreadPoolExecutor newBcryptExecutor(int threads) {
        int poolSize = Math.max(1, threads);
        java.util.concurrent.atomic.AtomicInteger sequence =
            new java.util.concurrent.atomic.AtomicInteger(1);
        return new java.util.concurrent.ThreadPoolExecutor(poolSize, poolSize,
            0L, TimeUnit.MILLISECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(256),
            runnable -> {
                Thread thread = new Thread(runnable,
                    "login-core-bcrypt-" + sequence.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            });
    }

    /**
     * Deletes an account row only when its stored {@code account_token} matches, so a
     * rejected-then-succeeded registration is never removed by a stale marker. Returns
     * false (no-op) for a missing name or a wrong/blank token.
     */
    public CompletableFuture<Boolean> deleteAccountIfToken(String name, String token) {
        if (name == null || name.isBlank() || token == null || token.isBlank()) {
            return CompletableFuture.completedFuture(false);
        }
        String classKey = classificationKey(name);
        return submit(() -> {
            boolean deleted;
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM accounts WHERE username = ? COLLATE NOCASE AND account_token = ?")) {
                statement.setString(1, normalize(name));
                statement.setString(2, token);
                deleted = statement.executeUpdate() > 0;
            }
            if (deleted) {
                // Drop the now-orphaned OFFLINE classification so status of the
                // deleted name does not keep reporting a stale classification (#10).
                // Helper is a no-op for PREMIUM rows and for names still holding an account.
                deleteAccountlessOfflineClassification(classKey);
            }
            return deleted;
        });
    }

    private static String hashPassword(String password) {
        String salt = com.hizeric.logincore.auth.BCrypt.gensalt(
            com.hizeric.logincore.auth.PasswordHasher.CURRENT_ROUNDS);
        return com.hizeric.logincore.auth.BCrypt.hashpw(password, salt);
    }

    /** Inserts an account row; returns false on a unique/NOCASE collision (caller rolls back). */
    private boolean insertAccountRow(String normalized, String name, String hashedPassword) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
            INSERT INTO accounts (username, password, regdate, regip, realname, playerUUID, account_token, isLogged, hasSession)
            VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0)
            """)) {
            insert.setString(1, normalized);
            insert.setString(2, hashedPassword);
            insert.setLong(3, Instant.now().toEpochMilli());
            insert.setString(4, "127.0.0.1");
            insert.setString(5, name);
            insert.setString(6, offlineUuid(name));
            insert.setString(7, UUID.randomUUID().toString());
            insert.executeUpdate();
        } catch (SQLException ex) {
            if (isUniqueViolation(ex)) {
                return false;
            }
            throw ex;
        }
        int matches;
        try (PreparedStatement count = connection.prepareStatement(
                "SELECT COUNT(*) FROM accounts WHERE username = ? COLLATE NOCASE")) {
            count.setString(1, normalized);
            try (ResultSet result = count.executeQuery()) {
                matches = result.next() ? result.getInt(1) : 0;
            }
        }
        if (matches > 1) {
            return false;
        }
        // Bind a pre-login-created offline identity (if any) to the new account row.
        try (PreparedStatement bind = connection.prepareStatement("""
            UPDATE offline_player_identities
            SET account_id = (SELECT id FROM accounts WHERE username = ? COLLATE NOCASE),
                updated_at = ?
            WHERE current_name_lower = ? AND account_id IS NULL
            """)) {
            bind.setString(1, normalized);
            bind.setLong(2, Instant.now().toEpochMilli());
            bind.setString(3, normalized);
            bind.executeUpdate();
        }
        return true;
    }

    private static boolean isUniqueViolation(SQLException ex) {
        return ex.getMessage() != null && ex.getMessage().toLowerCase(Locale.ROOT).contains("unique");
    }

    /**
     * Verifies a plain password against the stored BCrypt hash. Returns false if no account or
     * unsupported hash — those paths run a dummy BCrypt verify at the current cost so their
     * timing matches a real verify (#32). A successful verify against a hash below the current
     * cost schedules a fire-and-forget rehash that never blocks or fails the login. Only the
     * hash lookup runs on the SQLite thread; BCrypt runs on workers.
     */
    public CompletableFuture<Boolean> verifyPassword(String name, String password) {
        if (name == null || name.isBlank() || password == null) {
            return CompletableFuture.completedFuture(false);
        }
        return storedPasswordHash(name).thenApplyAsync(hash -> {
            boolean verified = verifyStoredPassword(password, hash);
            if (verified) {
                maybeRehash(name, password, hash);
            }
            return verified;
        }, workers);
    }

    /**
     * Like {@link #verifyPassword}, but completes with the stored hash itself — only when the
     * password verifies against that exact fetched hash, empty otherwise ({@code #19} round 1).
     * Credential writes that were proofed outside their transaction (e.g. /claim) bind this
     * hash into the write so a hash changed after verification refuses instead of landing.
     * BCrypt runs on {@code workers}; the hash is never exposed without a successful proof.
     * Missing/unsupported accounts pay the dummy verify too (#32), but a success here does
     * NOT rehash: the hash-bound writes above would race a concurrent rehash and spuriously
     * refuse, so the upgrade lands on the next plain {@link #verifyPassword} login (and
     * /changepassword always writes a fresh current-cost hash itself).
     */
    public CompletableFuture<Optional<String>> verifiedPasswordHash(String name, String password) {
        if (name == null || name.isBlank() || password == null) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return storedPasswordHash(name).thenApplyAsync(
            hash -> verifyStoredPassword(password, hash) ? Optional.of(hash) : Optional.empty(),
            workers);
    }

    /**
     * Runs a dummy BCrypt verify on the workers pool and always completes false. Lets callers
     * that refuse before any password check (e.g. a PREMIUM-classified login, #32) pay the
     * same BCrypt cost as a real verify attempt, with no state change.
     */
    public CompletableFuture<Boolean> dummyVerify(String password) {
        String plain = password == null ? "" : password;
        return CompletableFuture.supplyAsync(
            () -> com.hizeric.logincore.auth.PasswordHasher.dummyVerify(plain), workers);
    }

    /** Real verify against a supported hash; dummy verify (discarded) when there is none (#32). */
    private static boolean verifyStoredPassword(String password, String hash) {
        if (hash == null || !com.hizeric.logincore.auth.PasswordHasher.isSupported(hash)) {
            com.hizeric.logincore.auth.PasswordHasher.dummyVerify(password);
            return false;
        }
        return com.hizeric.logincore.auth.PasswordHasher.verify(password, hash);
    }

    /**
     * Fire-and-forget upgrade of a just-verified legacy hash to the current cost (#32).
     * The UPDATE is bound to the verified hash, so a concurrent password change that landed
     * first makes it affect 0 rows and it is skipped silently. Only the password column is
     * touched. Failures are logged and never fail the login that triggered this.
     */
    private void maybeRehash(String name, String password, String verifiedHash) {
        if (com.hizeric.logincore.auth.PasswordHasher.roundsOf(verifiedHash)
                >= com.hizeric.logincore.auth.PasswordHasher.CURRENT_ROUNDS) {
            return;
        }
        try {
            CompletableFuture.supplyAsync(() -> hashPassword(password), workers)
                .thenCompose(newHash -> submit(() -> {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "UPDATE accounts SET password = ? WHERE username = ? COLLATE NOCASE AND password = ?")) {
                        statement.setString(1, newHash);
                        statement.setString(2, normalize(name));
                        statement.setString(3, verifiedHash);
                        statement.executeUpdate();
                        return null;
                    }
                }))
                .whenComplete((updated, error) -> {
                    if (error != null && !closed.get()) {
                        LOGGER.log(Level.WARNING,
                            "Rehash-on-login failed for " + normalize(name), error);
                    }
                });
        } catch (Throwable ex) {
            if (!closed.get()) {
                LOGGER.log(Level.WARNING, "Rehash-on-login failed for " + normalize(name), ex);
            }
        }
    }

    /** The stored hash for a name (null when no account row); fetched on the SQLite thread. */
    private CompletableFuture<String> storedPasswordHash(String name) {
        return submit(() -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT password FROM accounts WHERE username = ? COLLATE NOCASE")) {
                statement.setString(1, normalize(name));
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getString(1) : null;
                }
            }
        });
    }

    /** Marks an account as logged in. */
    public CompletableFuture<Void> setLoggedIn(String name) {
        return submit(() -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE accounts SET isLogged = 1, lastlogin = ? WHERE username = ? COLLATE NOCASE")) {
                statement.setLong(1, Instant.now().toEpochMilli());
                statement.setString(2, normalize(name));
                statement.executeUpdate();
                return null;
            }
        });
    }

    /** Marks an account as logged out. */
    public CompletableFuture<Void> setLoggedOut(String name) {
        return submit(() -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE accounts SET isLogged = 0 WHERE username = ? COLLATE NOCASE")) {
                statement.setString(1, normalize(name));
                statement.executeUpdate();
                return null;
            }
        });
    }

    /**
     * Changes password after verifying the old one. Returns false if the old password is wrong,
     * the account is missing, the stored hash changed after verification (#19), or the account
     * became PREMIUM-classified before the write. The password update, account-token clear and
     * live restore-token consumption commit together or not at all.
     */
    public CompletableFuture<Boolean> changePassword(String name, String oldPassword, String newPassword) {
        if (name == null || name.isBlank() || oldPassword == null || newPassword == null
                || newPassword.isBlank()) {
            return CompletableFuture.completedFuture(false);
        }
        // Bind the verified hash into the write (#19): the UPDATE only lands while the row
        // still carries the exact hash the old password was proofed against, so a concurrent
        // change that landed first makes this attempt affect 0 rows and refuse (false, the
        // same outcome as a wrong old password). The PREMIUM classification is likewise
        // re-read inside the transaction, not just by the command-layer pre-check.
        String key = classificationKey(name);
        CompletableFuture<String> verifiedHash =
            verifiedPasswordHash(name, oldPassword).thenApply(hash -> hash.orElse(null));
        return chain(verifiedHash, hash -> {
            if (hash == null) {
                return CompletableFuture.completedFuture(false);
            }
            return chain(CompletableFuture.supplyAsync(() -> hashPassword(newPassword), workers),
                hashed -> submit(() -> inTransaction(() -> {
                    if ("PREMIUM".equalsIgnoreCase(storedClassification(key))) {
                        connection.rollback();
                        return false;
                    }
                    long now = Instant.now().toEpochMilli();
                    int updated;
                    try (PreparedStatement statement = connection.prepareStatement(
                            "UPDATE accounts SET password = ?, account_token = NULL "
                                + "WHERE username = ? COLLATE NOCASE AND password = ?")) {
                        statement.setString(1, hashed);
                        statement.setString(2, normalize(name));
                        statement.setString(3, hash);
                        updated = statement.executeUpdate();
                    }
                    if (updated == 0) {
                        connection.rollback();
                        return false;
                    }
                    try (PreparedStatement statement = connection.prepareStatement("""
                        UPDATE restore_tokens SET consumed_at = ?
                        WHERE name_lower = ? AND consumed_at IS NULL AND replaced_by IS NULL
                        """)) {
                        statement.setLong(1, now);
                        statement.setString(2, classificationKey(name));
                        statement.executeUpdate();
                    }
                    revokeLiveSessions(classificationKey(name), "PASSWORD_CHANGED", now);
                    connection.commit();
                    return true;
                })));
        });
    }

    private static String offlineUuid(String name) {
        // Paper's offline UUID: UUID.nameUUIDFromBytes("OfflinePlayer:" + name)
        return java.util.UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    /** Stable UUID for a legacy account row: its stored playerUUID, else the name-derived offline UUID. */
    private static UUID legacyStableUuid(String playerUuid, String basisName) {
        if (playerUuid != null && !playerUuid.isBlank()) {
            try {
                return UUID.fromString(playerUuid.trim());
            } catch (IllegalArgumentException ignored) {
                // Fall through to the derived UUID below.
            }
        }
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + basisName).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Fails startup when {@code lower(username)} groups hold more than one accounts row
     * (#20): reads are case-insensitive, so Alice/ALICE would resolve nondeterministically
     * and the v6 backfill would pick an arbitrary winner. Mirrors the duplicate-UUID refusal.
     */
    private void rejectCaseVariantDuplicateUsernames() throws SQLException {
        List<String> duplicateNames = new ArrayList<>();
        try (PreparedStatement groups = connection.prepareStatement("""
                SELECT lower(username) FROM accounts
                WHERE username IS NOT NULL
                GROUP BY lower(username) HAVING COUNT(*) > 1
                ORDER BY lower(username)
                """);
             ResultSet result = groups.executeQuery()) {
            while (result.next()) {
                duplicateNames.add(result.getString(1));
            }
        }
        if (duplicateNames.isEmpty()) {
            return;
        }
        List<String> details = new ArrayList<>();
        try (PreparedStatement variants = connection.prepareStatement(
                 "SELECT username FROM accounts WHERE lower(username) = ? ORDER BY username")) {
            for (String name : duplicateNames) {
                variants.setString(1, name);
                List<String> group = new ArrayList<>();
                try (ResultSet result = variants.executeQuery()) {
                    while (result.next()) {
                        group.add(result.getString(1));
                    }
                }
                details.add(name + ": " + group);
            }
        }
        throw new SQLException("Case-variant duplicate account username(s) in accounts: " + details
            + ". Resolve them before starting login-core");
    }

    /**
     * Imports legacy AuthMe {@code premiumUUID} identities once, inside the migration
     * transaction (#17): each valid, non-conflicting row gets a PREMIUM classification and a
     * link, so the offline backfill below never hands a (formerly) premium name to a cracked
     * client. Malformed or conflicting rows are skipped with a WARNING naming the account —
     * never silently dropped — and any row carrying a premiumUUID is excluded from the
     * offline backfill either way, so a skipped premium name cannot become OFFLINE here.
     */
    private int importPremiumUuids() throws SQLException {
        Map<String, String> uuidByName = new HashMap<>();
        Map<String, String> nameByUuid = new HashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(
                 "SELECT name_lower, mojang_uuid FROM links");
             ResultSet result = statement.executeQuery()) {
            while (result.next()) {
                String name = result.getString(1).trim().toLowerCase(Locale.ROOT);
                String uuid = result.getString(2).trim().toLowerCase(Locale.ROOT);
                uuidByName.put(name, uuid);
                nameByUuid.put(uuid, name);
            }
        }
        List<String[]> legacyPremiums = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT username, premiumUUID FROM accounts
                WHERE premiumUUID IS NOT NULL AND TRIM(premiumUUID) <> ''
                ORDER BY id
                """);
             ResultSet result = statement.executeQuery()) {
            while (result.next()) {
                legacyPremiums.add(new String[]{result.getString(1), result.getString(2)});
            }
        }
        int imported = 0;
        int skipped = 0;
        for (String[] row : legacyPremiums) {
            String username = row[0];
            String rawUuid = row[1];
            String name = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
            String reason = null;
            UUID parsed = null;
            if (name.isBlank()) {
                reason = "blank account name";
            } else {
                try {
                    parsed = UUID.fromString(rawUuid.trim());
                } catch (IllegalArgumentException ex) {
                    reason = "malformed premiumUUID";
                }
            }
            String uuid = parsed == null ? null : parsed.toString();
            String classification = reason == null ? storedClassification(name) : null;
            if (reason == null && classification != null && !"PREMIUM".equals(classification)) {
                reason = "already classified " + classification;
            } else if (reason == null && nameByUuid.containsKey(uuid) && !name.equals(nameByUuid.get(uuid))) {
                reason = "premiumUUID already linked to '" + nameByUuid.get(uuid) + "'";
            } else if (reason == null && uuidByName.containsKey(name) && !uuid.equals(uuidByName.get(name))) {
                reason = "name already linked to a different premium UUID";
            }
            if (reason != null) {
                skipped++;
                LOGGER.log(Level.WARNING, "Skipping legacy premiumUUID import for account '"
                    + username + "' (premiumUUID=" + rawUuid + "): " + reason
                    + ". The account is NOT classified PREMIUM and got no offline identity; "
                    + "resolve the conflict manually before this name can be trusted.");
                continue;
            }
            if (!writeLink(name, uuid, username, "AUTHME_IMPORT")) {
                skipped++;
                LOGGER.log(Level.WARNING, "Skipping legacy premiumUUID import for account '"
                    + username + "' (premiumUUID=" + rawUuid + "): link write conflict"
                    + ". The account is NOT classified PREMIUM and got no offline identity; "
                    + "resolve the conflict manually before this name can be trusted.");
                continue;
            }
            insertClassification(name, "PREMIUM");
            // A premium account must never carry an offline identity (one backfilled by an
            // earlier migration before this import existed); drop any stale row (#17).
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM offline_player_identities WHERE current_name_lower = ?")) {
                delete.setString(1, name);
                delete.executeUpdate();
            }
            uuidByName.put(name, uuid);
            nameByUuid.put(uuid, name);
            imported++;
        }
        if (skipped > 0) {
            LOGGER.log(Level.WARNING, "Legacy premiumUUID import skipped " + skipped
                + " account(s); see warnings above.");
        }
        return imported;
    }

    /** One INSERT OR IGNORE per pre-existing offline account lacking an identity row. Runs inside the migration transaction. */
    private int backfillOfflineIdentities() throws SQLException {
        List<String[]> candidates = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
            SELECT a.id, a.username, a.realname, a.playerUUID FROM accounts a
            WHERE NOT EXISTS (SELECT 1 FROM links l WHERE l.name_lower = lower(a.username))
              AND COALESCE((SELECT classification FROM account_classification c
                            WHERE c.name_lower = lower(a.username)), 'OFFLINE') <> 'PREMIUM'
              AND (a.premiumUUID IS NULL OR TRIM(a.premiumUUID) = '')
              AND NOT EXISTS (SELECT 1 FROM offline_player_identities i
                              WHERE i.current_name_lower = lower(a.username))
            """);
             ResultSet result = query.executeQuery()) {
            while (result.next()) {
                candidates.add(new String[]{
                    result.getString(1), result.getString(2), result.getString(3), result.getString(4)});
            }
        }
        long now = Instant.now().toEpochMilli();
        int inserted = 0;
        try (PreparedStatement insert = connection.prepareStatement("""
            INSERT OR IGNORE INTO offline_player_identities
                (stable_uuid, current_name_lower, account_id, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?)
            """)) {
            for (String[] row : candidates) {
                String username = row[1];
                String realname = row[2];
                String basis = realname != null && !realname.isBlank() ? realname : username;
                insert.setString(1, legacyStableUuid(row[3], basis).toString());
                insert.setString(2, username.trim().toLowerCase(Locale.ROOT));
                insert.setLong(3, Long.parseLong(row[0]));
                insert.setLong(4, now);
                insert.setLong(5, now);
                inserted += insert.executeUpdate();
            }
        }
        return inserted;
    }

    /**
     * Resolves the stable offline UUID for a login name. An existing mapping wins (this is the
     * rename case: the name was repointed by {@link #transferOfflineIdentity}); otherwise the
     * Paper-generated offline UUID becomes the new stable identity, so existing player data
     * stays attached. {@code CONFLICT} means the UUID already belongs to another name (or the
     * identity is bound to a different live account) and callers must fail closed.
     */
    public CompletableFuture<OfflineIdentityResult> resolveOfflineIdentity(String name, UUID originalOfflineUuid) {
        if (name == null || name.isBlank() || originalOfflineUuid == null) {
            return CompletableFuture.completedFuture(
                new OfflineIdentityResult(OfflineResolveStatus.CONFLICT, Optional.empty()));
        }
        String key = classificationKey(name);
        return submit(() -> inTransaction(() -> {
            Long accountId = accountIdByName(key);
            Optional<OfflineIdentity> byName = findIdentityByName(key);
            if (byName.isPresent()) {
                OfflineIdentity identity = byName.orElseThrow();
                if (accountId != null && identity.accountId().isEmpty()) {
                    bindIdentityAccount(identity.stableUuid(), accountId);
                } else if (accountId != null && !accountId.equals(identity.accountId().orElseThrow())
                        && accountExists(identity.accountId().orElseThrow())) {
                    connection.rollback();
                    return new OfflineIdentityResult(OfflineResolveStatus.CONFLICT, Optional.empty());
                } else if (accountId != null && !accountId.equals(identity.accountId().orElse(null))) {
                    // Bound account row is gone (deleted/recreated): rebind to the live one.
                    bindIdentityAccount(identity.stableUuid(), accountId);
                }
                connection.commit();
                return new OfflineIdentityResult(OfflineResolveStatus.EXISTING,
                    Optional.of(identity.stableUuid()));
            }
            if (findIdentityByUuid(originalOfflineUuid).isPresent()) {
                connection.rollback();
                return new OfflineIdentityResult(OfflineResolveStatus.CONFLICT, Optional.empty());
            }
            long now = Instant.now().toEpochMilli();
            try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO offline_player_identities
                    (stable_uuid, current_name_lower, account_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?)
                """)) {
                insert.setString(1, originalOfflineUuid.toString());
                insert.setString(2, key);
                if (accountId == null) {
                    insert.setNull(3, java.sql.Types.INTEGER);
                } else {
                    insert.setLong(3, accountId);
                }
                insert.setLong(4, now);
                insert.setLong(5, now);
                insert.executeUpdate();
            } catch (SQLException ex) {
                if (isUniqueViolation(ex)) {
                    connection.rollback();
                    return new OfflineIdentityResult(OfflineResolveStatus.CONFLICT, Optional.empty());
                }
                throw ex;
            }
            connection.commit();
            return new OfflineIdentityResult(OfflineResolveStatus.CREATED, Optional.of(originalOfflineUuid));
        }));
    }

    /**
     * Transfers an offline account + its stable identity to a new name in one transaction.
     * Callers must verify the old account password before invoking this and pass the stored
     * hash that verification ran against as {@code expectedPasswordHash} (#19): the row is
     * re-read inside the transaction and a mismatch (the hash changed after verification)
     * refuses with {@code CONFLICT} before anything is written. A temporary identity
     * created for the new name during this session's pre-login (unbound to any account) is
     * deleted; a new name owned by any account/identity is a conflict. On commit the caller
     * must disconnect the player so Paper reconstructs them with the stable UUID.
     */
    public CompletableFuture<OfflineTransferResult> transferOfflineIdentity(String oldName, String newName,
                                                                            String expectedPasswordHash) {
        if (oldName == null || oldName.isBlank() || newName == null || newName.isBlank()
                || expectedPasswordHash == null || expectedPasswordHash.isBlank()) {
            return CompletableFuture.completedFuture(OfflineTransferResult.CONFLICT);
        }
        String oldKey = classificationKey(oldName);
        String newKey = classificationKey(newName);
        String canonicalNew = newName.trim();
        return submit(() -> inTransaction(() -> {
            if (oldKey.equals(newKey)) {
                connection.rollback();
                return OfflineTransferResult.CONFLICT;
            }
            Long accountId = accountIdByName(oldKey);
            if (accountId == null) {
                connection.rollback();
                return OfflineTransferResult.NOT_FOUND;
            }
            // #19: the password proof was verified against expectedPasswordHash outside this
            // transaction; refuse if the row no longer carries that exact hash.
            String storedHash;
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT password FROM accounts WHERE id = ?")) {
                statement.setLong(1, accountId);
                try (ResultSet result = statement.executeQuery()) {
                    storedHash = result.next() ? result.getString(1) : null;
                }
            }
            if (!expectedPasswordHash.equals(storedHash)) {
                connection.rollback();
                return OfflineTransferResult.CONFLICT;
            }
            Optional<OfflineIdentity> found = findIdentityByName(oldKey);
            // Accounts created outside pre-login (legacy rows the v6 backfill missed, restored
            // evicted accounts) may have no identity row yet: synthesize it from the account
            // row so /claim still works. The row is inserted below, inside this transaction.
            boolean synthesized = found.isEmpty();
            OfflineIdentity identity = synthesized
                ? new OfflineIdentity(legacyStableUuidForAccount(accountId), oldKey, Optional.of(accountId))
                : found.orElseThrow();
            if (identity.accountId().isPresent()
                    && !accountId.equals(identity.accountId().orElseThrow())) {
                connection.rollback();
                return OfflineTransferResult.CONFLICT;
            }
            if ("PREMIUM".equals(storedClassification(oldKey))) {
                connection.rollback();
                return OfflineTransferResult.CONFLICT;
            }
            if (accountIdByName(newKey) != null) {
                connection.rollback();
                return OfflineTransferResult.CONFLICT;
            }
            Optional<OfflineIdentity> atNew = findIdentityByName(newKey);
            if (atNew.isPresent() && atNew.orElseThrow().accountId().isPresent()) {
                connection.rollback();
                return OfflineTransferResult.CONFLICT;
            }
            String newClassification = storedClassification(newKey);
            if (newClassification != null && !"OFFLINE".equals(newClassification)) {
                connection.rollback();
                return OfflineTransferResult.CONFLICT;
            }
            long now = Instant.now().toEpochMilli();
            if (atNew.isPresent()) {
                try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM offline_player_identities WHERE stable_uuid = ?")) {
                    delete.setString(1, atNew.orElseThrow().stableUuid().toString());
                    delete.executeUpdate();
                }
            }
            try (PreparedStatement update = connection.prepareStatement("""
                UPDATE accounts SET username = ?, realname = ?, playerUUID = ? WHERE id = ?
                """)) {
                update.setString(1, newKey);
                update.setString(2, canonicalNew);
                update.setString(3, identity.stableUuid().toString());
                update.setLong(4, accountId);
                if (update.executeUpdate() == 0) {
                    connection.rollback();
                    return OfflineTransferResult.CONFLICT;
                }
            }
            try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM account_classification WHERE name_lower = ?")) {
                delete.setString(1, oldKey);
                delete.executeUpdate();
            }
            if (insertClassification(newKey, "OFFLINE") == 0
                    && !"OFFLINE".equals(storedClassification(newKey))) {
                connection.rollback();
                return OfflineTransferResult.CONFLICT;
            }
            if (synthesized) {
                try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO offline_player_identities
                        (stable_uuid, current_name_lower, account_id, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?)
                    """)) {
                    insert.setString(1, identity.stableUuid().toString());
                    insert.setString(2, newKey);
                    insert.setLong(3, accountId);
                    insert.setLong(4, now);
                    insert.setLong(5, now);
                    insert.executeUpdate();
                }
            } else {
                try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE offline_player_identities
                    SET current_name_lower = ?, account_id = ?, updated_at = ?
                    WHERE stable_uuid = ?
                    """)) {
                    update.setString(1, newKey);
                    update.setLong(2, accountId);
                    update.setLong(3, now);
                    update.setString(4, identity.stableUuid().toString());
                    update.executeUpdate();
                }
            }
            // Restore tokens are bound to the old name; they must not survive the rename.
            try (PreparedStatement consume = connection.prepareStatement("""
                UPDATE restore_tokens SET consumed_at = ?
                WHERE name_lower = ? AND consumed_at IS NULL AND replaced_by IS NULL
                """)) {
                consume.setLong(1, now);
                consume.setString(2, oldKey);
                consume.executeUpdate();
            }
            // Persistent sessions are bound to the old name; neither name may keep one (Phase C5 CLAIM).
            revokeLiveSessions(oldKey, "CLAIM", now);
            revokeLiveSessions(newKey, "CLAIM", now);
            connection.commit();
            return OfflineTransferResult.COMMITTED;
        }));
    }

    private Optional<OfflineIdentity> findIdentityByName(String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT stable_uuid, account_id FROM offline_player_identities WHERE current_name_lower = ?
            """)) {
            statement.setString(1, key);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(readIdentity(result, key)) : Optional.empty();
            }
        }
    }

    private Optional<OfflineIdentity> findIdentityByUuid(UUID stableUuid) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT current_name_lower, account_id FROM offline_player_identities WHERE stable_uuid = ?
            """)) {
            statement.setString(1, stableUuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                long accountId = result.getLong("account_id");
                boolean accountNull = result.wasNull();
                return Optional.of(new OfflineIdentity(stableUuid, result.getString(1),
                    accountNull ? Optional.empty() : Optional.of(accountId)));
            }
        }
    }

    private static OfflineIdentity readIdentity(ResultSet result, String key) throws SQLException {
        long accountId = result.getLong("account_id");
        boolean accountNull = result.wasNull();
        return new OfflineIdentity(UUID.fromString(result.getString("stable_uuid")), key,
            accountNull ? Optional.empty() : Optional.of(accountId));
    }

    private void bindIdentityAccount(UUID stableUuid, long accountId) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("""
            UPDATE offline_player_identities SET account_id = ?, updated_at = ? WHERE stable_uuid = ?
            """)) {
            update.setLong(1, accountId);
            update.setLong(2, Instant.now().toEpochMilli());
            update.setString(3, stableUuid.toString());
            update.executeUpdate();
        }
    }

    /** Derives the stable UUID for an account row that has no identity row yet. */
    private UUID legacyStableUuidForAccount(long accountId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT username, realname, playerUUID FROM accounts WHERE id = ?")) {
            statement.setLong(1, accountId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("Account row vanished during identity transfer: " + accountId);
                }
                String username = result.getString("username");
                String realname = result.getString("realname");
                String basis = realname != null && !realname.isBlank() ? realname : username;
                return legacyStableUuid(result.getString("playerUUID"), basis);
            }
        }
    }

    /** Revokes live {@code login_sessions} for a name inside the caller's transaction (Phase C5). */
    private void revokeLiveSessions(String nameLower, String reason, long now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE login_sessions SET revoked_at = ?, revoke_reason = ?
            WHERE account_name_lower = ? AND revoked_at IS NULL
            """)) {
            statement.setLong(1, now);
            statement.setString(2, reason);
            statement.setString(3, nameLower);
            statement.executeUpdate();
        }
    }

    private Long accountIdByName(String normalizedName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT id FROM accounts WHERE username = ? COLLATE NOCASE")) {
            statement.setString(1, normalizedName);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getLong(1) : null;
            }
        }
    }

    private boolean accountExists(long accountId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT 1 FROM accounts WHERE id = ?")) {
            statement.setLong(1, accountId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    public CompletableFuture<ClassificationResult> setClassification(String name, String classification) {
        String normalizedName = classificationKey(name);
        String normalizedClassification = classification == null ? "" : classification.trim().toUpperCase(Locale.ROOT);
        if (!"PREMIUM".equals(normalizedClassification) && !"OFFLINE".equals(normalizedClassification)) {
            throw new IllegalArgumentException("Unsupported classification: " + classification);
        }
        return submit(() -> applyClassification(normalizedName, normalizedClassification));
    }

    public CompletableFuture<Optional<String>> classification(String name) {
        String normalizedName = classificationKey(name);
        return submit(() -> Optional.ofNullable(storedClassification(normalizedName)));
    }

    private Path backupDatabase() throws SQLException {
        // WAL holds the most recent commits; checkpoint so the copied file stands alone.
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        }
        String timestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC).format(Instant.now());
        Path backup = databasePath.resolveSibling(databasePath.getFileName() + ".bak-" + timestamp);
        // Keep prior backups intact: a same-second collision gets a fresh sibling name.
        int attempt = 0;
        while (Files.exists(backup)) {
            backup = databasePath.resolveSibling(databasePath.getFileName() + ".bak-" + timestamp + "-" + (++attempt));
        }
        try {
            Files.copy(databasePath, backup);
        } catch (IOException ex) {
            throw new SQLException("Unable to back up login-core SQLite storage", ex);
        }
        pruneBackups(databasePath, backupsKeep);
        return backup;
    }

    /**
     * Deletes oldest {@code <db>.bak-*} siblings beyond {@code keep} (0 = keep all).
     * Filenames carry sortable UTC timestamps, so name order is age order. Best-effort:
     * a failed delete warns and never fails startup.
     */
    public static int pruneBackups(Path databasePath, int keep) {
        if (keep <= 0 || databasePath == null) {
            return 0;
        }
        Path parent = databasePath.toAbsolutePath().getParent();
        String prefix = databasePath.getFileName() + ".bak-";
        List<Path> backups = new ArrayList<>();
        try (var stream = Files.list(parent)) {
            stream.filter(path -> path.getFileName().toString().startsWith(prefix))
                .sorted((left, right) -> right.getFileName().toString()
                    .compareTo(left.getFileName().toString()))
                .forEach(backups::add);
        } catch (IOException ex) {
            LOGGER.warning("Could not list database backups for pruning: " + ex.getMessage());
            return 0;
        }
        int deleted = 0;
        for (int i = keep; i < backups.size(); i++) {
            try {
                Files.deleteIfExists(backups.get(i));
                deleted++;
            } catch (IOException ex) {
                LOGGER.warning("Could not prune old database backup " + backups.get(i).getFileName()
                    + ": " + ex.getMessage());
            }
        }
        return deleted;
    }

    public static int currentSchemaVersion() {
        return CURRENT_SCHEMA_VERSION;
    }

    /** Total account rows (counts only; used by the status JSON export). */
    public CompletableFuture<Integer> accountCount() {
        return submit(() -> countRows("accounts"));
    }

    private static boolean tableExists(Statement statement, String table) throws SQLException {
        try (PreparedStatement query = statement.getConnection().prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            query.setString(1, table);
            try (ResultSet result = query.executeQuery()) {
                return result.next();
            }
        }
    }

    private static int schemaVersion(Statement statement) throws SQLException {
        try (ResultSet result = statement.executeQuery("PRAGMA user_version")) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    /**
     * Test-only seeding helper: writes a premium link directly for tests; production writes go
     * through {@link #commitPremiumIdentity} (which calls the private write path). Never wire to
     * commands, logs, or player-visible output. Returns true when the requested UUID is stored
     * for the name; false when a different UUID is already linked (write-once conflict).
     */
    public CompletableFuture<Boolean> putLink(String name, String mojangUuid, String canonicalName, String source) {
        String normalized = normalize(name);
        return submit(() -> writeLink(normalized, mojangUuid, canonicalName, source));
    }

    /**
     * Commits the write-once PREMIUM classification and the link in one transaction: a link
     * failure (a duplicate premium UUID or a different UUID already linked to this name) rolls
     * the classification back, so a failed persistence can never leave a lockout behind. False
     * means a conflicting stored classification or a UUID conflict; SQL failures complete the
     * future exceptionally.
     */
    public CompletableFuture<Boolean> commitPremiumIdentity(String name, String mojangUuid,
                                                            String canonicalName, String source) {
        String normalizedName = classificationKey(name);
        return submit(() -> inTransaction(() -> {
            deleteAccountlessOfflineClassification(normalizedName);
            if (insertClassification(normalizedName, "PREMIUM") == 0
                && !"PREMIUM".equals(storedClassification(normalizedName))) {
                connection.rollback();
                return false;
            }
            if (!writeLink(normalizedName, mojangUuid, canonicalName, source)) {
                connection.rollback();
                return false;
            }
            connection.commit();
            return true;
        }));
    }

    /**
     * Moves a premium identity to a new name in one transaction: releases the old name,
     * archives any cracked squatter holding the new name, then writes the premium link,
     * classification and account row. Conflicts roll the whole migration back.
     */
    /**
     * Stable offline UUID for a pending premium rename (use-premium-uuid:false): when the
     * Mojang UUID is linked to a different (old) name and that name has an offline identity,
     * returns it so the rename login loads the premium player's existing offline data instead
     * of a fresh temp identity. Read-only; {@link #migratePremiumRename} moves the row.
     */
    public CompletableFuture<Optional<UUID>> premiumRenameStableUuid(String mojangUuid, String currentName) {
        return submit(() -> {
            Optional<Link> linked = findLinkByUuid(mojangUuid);
            if (linked.isEmpty() || linked.orElseThrow().name().equalsIgnoreCase(currentName)) {
                return Optional.empty();
            }
            return findIdentityByName(linked.orElseThrow().name())
                .map(OfflineIdentity::stableUuid);
        });
    }

    public CompletableFuture<RenameMigrationResult> migratePremiumRename(String oldName, String newName,
                                                                          String mojangUuid, String newToken) {
        String oldKey = classificationKey(oldName);
        String newKey = classificationKey(newName);
        String canonical = newName.trim();
        return submit(() -> inTransaction(() -> {
            // The premium player's stable offline identity under the old name (present when
            // they previously joined with use-premium-uuid:false). Captured before any deletes.
            Optional<OfflineIdentity> previousOfflineIdentity = findIdentityByName(oldKey);
            // Release the old name. Classification uses DELETE because it is immutable.
            try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM links WHERE name_lower = ?")) {
                statement.setString(1, oldKey);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM account_classification WHERE name_lower = ?")) {
                statement.setString(1, oldKey);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM accounts WHERE username = ? COLLATE NOCASE")) {
                statement.setString(1, oldKey);
                statement.executeUpdate();
            }

            // Evict a squatter, preserving its account data for a later restore.
            long now = Instant.now().toEpochMilli();
            int archived;
            if (hasAccount(newKey)) {
                // #16: the archive key must be matchable by findEvictedByKey. Align a NULL/diverged
                // account_token to the live restore-token hash; a UUID-shaped legacy token also
                // matches (legacyEvictedRow). With neither, refuse the whole rename loudly rather
                // than destroying the squatter account under a dead key.
                String archiveToken = liveRestoreTokenHash(newKey, now);
                if (archiveToken != null) {
                    try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE accounts SET account_token = ? WHERE username = ? COLLATE NOCASE")) {
                        statement.setString(1, archiveToken);
                        statement.setString(2, newKey);
                        statement.executeUpdate();
                    }
                } else if (isUuidShaped(accountToken(newKey))) {
                    archiveToken = accountToken(newKey);
                } else {
                    LOGGER.warning("premium rename refused for '" + newKey + "': squatter account has "
                        + "no live restore token and no legacy token, archiving would be unrestorable");
                    connection.rollback();
                    return RenameMigrationResult.CONFLICT;
                }
                try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO evicted_accounts
                        (token, old_username, password, regdate, realname, evicted_at, reason)
                    SELECT ?, username, password, regdate, realname, ?, 'premium-rename'
                    FROM accounts WHERE username = ? COLLATE NOCASE
                    """)) {
                    statement.setString(1, archiveToken);
                    statement.setLong(2, now);
                    statement.setString(3, newKey);
                    archived = statement.executeUpdate();
                }
            } else {
                archived = 0;
            }
            if (archived > 0) {
                try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM accounts WHERE username = ? COLLATE NOCASE")) {
                    statement.setString(1, newKey);
                    statement.executeUpdate();
                }
                try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM account_classification WHERE name_lower = ?")) {
                    statement.setString(1, newKey);
                    statement.executeUpdate();
                }
            }

            // #14: an account-less OFFLINE squat (no account to archive above) must not block
            // the verified premium identity forever; accounted rows stay write-once.
            deleteAccountlessOfflineClassification(newKey);

            // Write the premium identity. The old link is already gone, so the UUID is free.
            if (insertClassification(newKey, "PREMIUM") == 0
                && !"PREMIUM".equals(storedClassification(newKey))) {
                connection.rollback();
                return RenameMigrationResult.CONFLICT;
            }
            if (!writeLink(newKey, mojangUuid, canonical, "AUTO")) {
                connection.rollback();
                return RenameMigrationResult.CONFLICT;
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO accounts
                    (username, password, regdate, realname, playerUUID, account_token, isLogged, hasSession)
                VALUES (?, ?, ?, ?, ?, ?, 0, 0)
                """)) {
                statement.setString(1, newKey);
                // Premium has no local password; a random UUID is not a supported hash, so it cannot authenticate.
                statement.setString(2, UUID.randomUUID().toString());
                statement.setLong(3, now);
                statement.setString(4, canonical);
                statement.setString(5, mojangUuid);
                statement.setString(6, newToken);
                statement.executeUpdate();
            }
            // Offline identity continuity (use-premium-uuid:false): move the premium player's
            // previous stable identity to the new name so their offline-UUID data follows the
            // rename and the old name stops resolving to it. Any identity currently at the new
            // name is the squatter's (deleted) or this login's temp row from pre-login.
            Long premiumAccountId = accountIdByName(newKey);
            Optional<OfflineIdentity> atNewName = findIdentityByName(newKey);
            if (previousOfflineIdentity.isPresent()) {
                if (atNewName.isPresent()) {
                    try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM offline_player_identities WHERE stable_uuid = ?")) {
                        delete.setString(1, atNewName.orElseThrow().stableUuid().toString());
                        delete.executeUpdate();
                    }
                }
                try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE offline_player_identities
                    SET current_name_lower = ?, account_id = ?, updated_at = ?
                    WHERE stable_uuid = ?
                    """)) {
                    update.setString(1, newKey);
                    if (premiumAccountId == null) {
                        update.setNull(2, java.sql.Types.INTEGER);
                    } else {
                        update.setLong(2, premiumAccountId);
                    }
                    update.setLong(3, now);
                    update.setString(4, previousOfflineIdentity.orElseThrow().stableUuid().toString());
                    update.executeUpdate();
                }
            } else if (atNewName.isPresent() && archived == 0 && premiumAccountId != null) {
                // No previous identity: keep this login's fresh row at the new name, bound to
                // the new premium account. (With a squatter archived, that row was theirs.)
                try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE offline_player_identities SET account_id = ?, updated_at = ?
                    WHERE stable_uuid = ?
                    """)) {
                    update.setLong(1, premiumAccountId);
                    update.setLong(2, now);
                    update.setString(3, atNewName.orElseThrow().stableUuid().toString());
                    update.executeUpdate();
                }
            } else if (atNewName.isPresent() && archived > 0) {
                try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM offline_player_identities WHERE stable_uuid = ?")) {
                    delete.setString(1, atNewName.orElseThrow().stableUuid().toString());
                    delete.executeUpdate();
                }
            }
            // The premium identity now owns newKey: live restore tokens for it must not
            // restore over the premium account, except the evicted squatter's recovery token.
            try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE restore_tokens SET consumed_at = ?
                WHERE name_lower = ? AND consumed_at IS NULL AND replaced_by IS NULL
                  AND token_hash NOT IN (SELECT token FROM evicted_accounts)
                """)) {
                statement.setLong(1, now);
                statement.setString(2, newKey);
                statement.executeUpdate();
            }
            // Persistent sessions must not survive a premium rename on either name (Phase C5).
            revokeLiveSessions(oldKey, "PREMIUM_RENAME", now);
            revokeLiveSessions(newKey, "PREMIUM_RENAME", now);
            connection.commit();
            return RenameMigrationResult.COMMITTED;
        }));
    }

    /**
     * Hashes the cookie token and verifies its restore_tokens record before reading the archive:
     * the record must be unconsumed, unexpired, unreplaced and bound to this name and IP. Tokens
     * without a record may still restore via the hardened legacy fallback (see
     * {@link #legacyEvictedRow}): a UUID-shaped token archived before restore_tokens existed,
     * bound to the archived name and to {@code evicted_at + restoreTokenTtl}. evicted_accounts
     * has no IP column, so the legacy path cannot mirror the managed IP binding.
     */
    public CompletableFuture<Optional<EvictedAccount>> findEvicted(
        String token, String name, InetSocketAddress address) {
        return submit(() -> findEvictedRow(token, name, remoteIp(address)));
    }

    private Optional<EvictedAccount> findEvictedRow(String rawToken, String name, String remoteIp)
        throws SQLException {
        String hash = AccountCookie.hash(rawToken);
        if (tokenState(hash, rawToken, name, remoteIp) == TokenState.REJECTED) {
            return legacyEvictedRow(rawToken, name);
        }
        return findEvictedByKey(hash);
    }

    /**
     * Legacy fallback (#22): pre-restore_tokens accounts were archived under their raw UUID
     * account_token, which never got a restore_tokens record. Hardened to mirror the managed
     * path as far as the evicted_accounts schema allows: the presented token must be
     * UUID-shaped and constant-time match the archived token, must be within the same TTL the
     * managed tokens use ({@code evicted_at + restoreTokenTtl}; a NULL evicted_at — impossible
     * under the NOT NULL DDL, so only a foreign table shape can produce one — fails closed as
     * expired), and the joining name must match the archived old_username, or differ only when
     * a premium identity now holds that archived name (the tokenState premium-takeover
     * exception). There is no IP binding: evicted_accounts has no IP column.
     */
    private Optional<EvictedAccount> legacyEvictedRow(String rawToken, String name) throws SQLException {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        try {
            UUID.fromString(rawToken.trim());
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
        String oldUsername;
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT token, old_username, evicted_at FROM evicted_accounts WHERE token = ?")) {
            statement.setString(1, rawToken);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()
                    || result.getString("token") == null
                    || !MessageDigest.isEqual(
                        rawToken.getBytes(StandardCharsets.UTF_8),
                        result.getString("token").getBytes(StandardCharsets.UTF_8))) {
                    return Optional.empty();
                }
                Object evictedAt = result.getObject("evicted_at");
                if (evictedAt == null
                    || ((Number) evictedAt).longValue()
                        <= Instant.now().toEpochMilli() - restoreTokenTtl.toMillis()) {
                    return Optional.empty();
                }
                oldUsername = result.getString("old_username");
            }
        }
        if (name == null || oldUsername == null) {
            return Optional.empty();
        }
        String archivedKey = classificationKey(oldUsername);
        if (!classificationKey(name).equals(archivedKey)
            && !"PREMIUM".equals(storedClassification(archivedKey))) {
            return Optional.empty();
        }
        return findEvictedByKey(rawToken);
    }

    private Optional<EvictedAccount> findEvictedByKey(String token) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT token, old_username, password, regdate, realname FROM evicted_accounts WHERE token = ?
            """)) {
            statement.setString(1, token);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                return Optional.of(new EvictedAccount(result.getString("token"), result.getString("old_username"),
                    result.getString("password"), result.getLong("regdate"), result.getString("realname")));
            }
        }
    }

    /** REJECTED covers both a missing server record and a record that is unusable. */
    private TokenState tokenState(String hash, String rawToken, String name, String remoteIp) throws SQLException {
        String boundName;
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT token_hash, name_lower, remote_ip, consumed_at, expires_at, replaced_by
            FROM restore_tokens WHERE token_hash = ?
            """)) {
            statement.setString(1, hash);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return TokenState.REJECTED;
                }
                // Constant-time re-check of the fetched row (defence in depth over the SQL lookup).
                if (!AccountCookie.verify(rawToken, result.getString("token_hash"))) {
                    return TokenState.REJECTED;
                }
                if (result.getObject("consumed_at") != null || result.getString("replaced_by") != null
                    || result.getLong("expires_at") <= Instant.now().toEpochMilli()) {
                    return TokenState.REJECTED;
                }
                boundName = result.getString("name_lower");
                String boundIp = result.getString("remote_ip");
                if (remoteIp == null || boundIp == null || !boundIp.equals(remoteIp)) {
                    return TokenState.REJECTED;
                }
            }
        }
        if (name == null) {
            return TokenState.REJECTED;
        }
        if (classificationKey(name).equals(boundName)) {
            return TokenState.MANAGED;
        }
        // Premium rename: the original name is now owned by a premium account, so the cracked
        // user must join under a different name. Accept only when the archive's original name is
        // the bound name; a stolen cookie with an unrelated joining name still fails closed.
        return archivedOriginalNameMatches(hash, boundName) ? TokenState.MANAGED : TokenState.REJECTED;
    }

    /** True when this token archived the bound account and a premium identity now holds that name. */
    private boolean archivedOriginalNameMatches(String hash, String boundName) throws SQLException {
        String originalName;
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT old_username FROM evicted_accounts WHERE token = ?")) {
            statement.setString(1, hash);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return false;
                }
                originalName = result.getString("old_username");
            }
        }
        return originalName != null && classificationKey(originalName).equals(boundName)
            && "PREMIUM".equals(storedClassification(boundName));
    }

    /**
     * Restores an archived cracked account into a new name: consumes the token, inserts the
     * account and deletes the archive in one transaction. Fails closed without touching the
     * archive when the name is already classified or already registered.
     */
    public CompletableFuture<RestoreResult> restoreEvicted(
        String rawToken, String newName, String joiningName, InetSocketAddress address) {
        String normalized = classificationKey(newName);
        String hash = AccountCookie.hash(rawToken);
        String remoteIp = remoteIp(address);
        return submit(() -> inTransaction(() -> {
            TokenState state = tokenState(hash, rawToken, joiningName, remoteIp);
            Optional<EvictedAccount> archived = state == TokenState.REJECTED
                ? legacyEvictedRow(rawToken, joiningName)
                : findEvictedByKey(hash);
            if (archived.isEmpty()) {
                connection.rollback();
                return RestoreResult.NOT_FOUND;
            }
            if ("PREMIUM".equals(storedClassification(normalized)) || hasAccount(normalized)) {
                connection.rollback();
                return RestoreResult.COLLISION;
            }
            EvictedAccount row = archived.orElseThrow();
            try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO accounts
                    (username, password, regdate, realname, playerUUID, account_token, isLogged, hasSession)
                VALUES (?, ?, ?, ?, ?, ?, 0, 0)
                """)) {
                statement.setString(1, normalized);
                statement.setString(2, row.password());
                statement.setLong(3, row.regdate());
                statement.setString(4, newName.trim());
                statement.setString(5, offlineUuid(newName));
                statement.setString(6, row.token());
                statement.executeUpdate();
            }
            // A pre-existing classification without an account row still means the name is taken.
            if (insertClassification(normalized, "OFFLINE") == 0) {
                connection.rollback();
                return RestoreResult.COLLISION;
            }
            try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM evicted_accounts WHERE token = ?")) {
                statement.setString(1, row.token());
                statement.executeUpdate();
            }
            long now = Instant.now().toEpochMilli();
            try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE restore_tokens SET consumed_at = ?
                WHERE token_hash = ? AND consumed_at IS NULL
                """)) {
                statement.setLong(1, now);
                statement.setString(2, hash);
                statement.executeUpdate();
            }
            connection.commit();
            return RestoreResult.RESTORED;
        }));
    }

    private enum TokenState { MANAGED, REJECTED }

    /**
     * Deletes an OFFLINE classification only when no account row backs it (#14): a cracked
     * pass-through writes classification-only rows that must not permanently block the verified
     * premium owner. Accounted classifications stay write-once (immutability trigger untouched).
     */
    private void deleteAccountlessOfflineClassification(String normalizedName) throws SQLException {
        if ("OFFLINE".equals(storedClassification(normalizedName)) && !hasAccount(normalizedName)) {
            try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM account_classification WHERE name_lower = ?")) {
                statement.setString(1, normalizedName);
                statement.executeUpdate();
            }
        }
    }

    /** Newest live (unconsumed, unreplaced, unexpired) restore-token hash for the name, or null. */
    private String liveRestoreTokenHash(String normalizedName, long now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT token_hash FROM restore_tokens
            WHERE name_lower = ? AND consumed_at IS NULL AND replaced_by IS NULL AND expires_at > ?
            ORDER BY created_at DESC LIMIT 1
            """)) {
            statement.setString(1, normalizedName);
            statement.setLong(2, now);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private String accountToken(String normalizedName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT account_token FROM accounts WHERE username = ? COLLATE NOCASE")) {
            statement.setString(1, normalizedName);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private static boolean isUuidShaped(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        try {
            UUID.fromString(token.trim());
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private boolean hasAccount(String normalizedName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT 1 FROM accounts WHERE username = ? COLLATE NOCASE")) {
            statement.setString(1, normalizedName);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    // Test-only: deletes a premium link for tests; classification is immutable in production.
    // Never wire this to a command, log, or player-visible output.
    public CompletableFuture<Boolean> unlink(String name) {
        return submit(() -> {
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM links WHERE name_lower = ?")) {
                statement.setString(1, normalize(name));
                return statement.executeUpdate() > 0;
            }
        });
    }

    /**
     * Admin account recovery (#23): in one transaction, deletes every row bound to the
     * normalized name — account, link, classification, offline identity (by current name
     * and by bound account id), restore tokens, and evicted archives whose OLD username
     * is the target (an archive of another name that merely references one of the
     * target's restore tokens is that other account's recovery path, not the target's,
     * and stays). Live login sessions are revoked in the same transaction. A name with
     * no row in any of those tables is {@link ResetResult#NOT_FOUND} and nothing is
     * deleted; any failure mid-delete rolls the whole reset back.
     */
    public CompletableFuture<ResetResult> resetAccount(String name) {
        String key = classificationKey(name);
        return submit(() -> inTransaction(() -> {
            Long accountId = accountIdByName(key);
            boolean found = accountId != null
                || rowExists("SELECT 1 FROM links WHERE name_lower = ?", key)
                || rowExists("SELECT 1 FROM account_classification WHERE name_lower = ?", key)
                || findIdentityByName(key).isPresent()
                || rowExists("SELECT 1 FROM restore_tokens WHERE name_lower = ?", key)
                || rowExists("SELECT 1 FROM evicted_accounts WHERE old_username = ? COLLATE NOCASE", key);
            if (!found) {
                connection.rollback();
                return ResetResult.NOT_FOUND;
            }
            long now = Instant.now().toEpochMilli();
            deleteByNameOrId(key, accountId);
            deleteRow("DELETE FROM restore_tokens WHERE name_lower = ?", key);
            revokeLiveSessions(key, "ADMIN_RESET", now);
            deleteRow("DELETE FROM evicted_accounts WHERE old_username = ? COLLATE NOCASE", key);
            deleteRow("DELETE FROM links WHERE name_lower = ?", key);
            deleteRow("DELETE FROM account_classification WHERE name_lower = ?", key);
            deleteRow("DELETE FROM accounts WHERE username = ? COLLATE NOCASE", key);
            connection.commit();
            return ResetResult.RESET;
        }));
    }

    /** Deletes the offline identity bound to the reset name and/or its account row (identity first: it references accounts). */
    private void deleteByNameOrId(String key, Long accountId) throws SQLException {
        // current_name_lower is the target key by construction of the caller-visible name;
        // the account_id arm also catches an identity whose current name drifted.
        try (PreparedStatement statement = connection.prepareStatement(
            "DELETE FROM offline_player_identities WHERE current_name_lower = ?")) {
            statement.setString(1, key);
            statement.executeUpdate();
        }
        if (accountId != null) {
            try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM offline_player_identities WHERE account_id = ?")) {
            statement.setLong(1, accountId);
            statement.executeUpdate();
            }
        }
    }

    private boolean rowExists(String sql, String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private void deleteRow(String sql, String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key);
            statement.executeUpdate();
        }
    }

    public CompletableFuture<Summary> summary() {
        return submit(() -> new Summary(countRows("links"), countRows("account_classification")));
    }

    private int countRows(String table) throws SQLException {
        if (!"links".equals(table) && !"account_classification".equals(table)
            && !"accounts".equals(table)
            && !"evicted_accounts".equals(table) && !"restore_tokens".equals(table)
            && !"login_sessions".equals(table)) {
            throw new IllegalArgumentException("Unsupported table name");
        }
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    private ClassificationResult applyClassification(String normalizedName, String classification)
        throws SQLException {
        int inserted = insertClassification(normalizedName, classification);
        if (inserted > 0) {
            return ClassificationResult.SET;
        }
        return classification.equals(storedClassification(normalizedName))
            ? ClassificationResult.ALREADY_SAME
            : ClassificationResult.ALREADY_DIFFERENT;
    }

    private int insertClassification(String normalizedName, String classification) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO account_classification (name_lower, classification, set_at)
            VALUES (?, ?, ?)
            ON CONFLICT(name_lower) DO NOTHING
            """)) {
            statement.setString(1, normalizedName);
            statement.setString(2, classification);
            statement.setLong(3, Instant.now().toEpochMilli());
            return statement.executeUpdate();
        }
    }

    /** Returns false when a different UUID is already stored for the name (write-once link). */
    private boolean writeLink(String normalizedName, String mojangUuid, String canonicalName, String source)
        throws SQLException {
        long now = Instant.now().toEpochMilli();
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO links (name_lower, mojang_uuid, canonical_name, linked_at, last_verified_at, source)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(name_lower) DO UPDATE SET
                mojang_uuid = excluded.mojang_uuid,
                canonical_name = excluded.canonical_name,
                last_verified_at = excluded.last_verified_at,
                source = excluded.source
            WHERE links.mojang_uuid = excluded.mojang_uuid
            """)) {
            statement.setString(1, normalizedName);
            statement.setString(2, mojangUuid);
            statement.setString(3, canonicalName);
            statement.setLong(4, now);
            statement.setLong(5, now);
            statement.setString(6, source);
            // A conflicting UUID makes the DO UPDATE predicate false, so zero rows change.
            return statement.executeUpdate() > 0;
        }
    }

    private String storedClassification(String normalizedName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT classification FROM account_classification WHERE name_lower = ?")) {
            statement.setString(1, normalizedName);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private Optional<Link> findLink(String normalizedName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT mojang_uuid, canonical_name, source FROM links WHERE name_lower = ?
            """)) {
            statement.setString(1, normalizedName);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Link(normalizedName, result.getString(1), result.getString(2), result.getString(3)));
            }
        }
    }

    private Optional<Link> findLinkByUuid(String mojangUuid) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT name_lower, canonical_name, source FROM links WHERE mojang_uuid = ?")) {
            statement.setString(1, mojangUuid);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Link(result.getString(1), mojangUuid, result.getString(2), result.getString(3)));
            }
        }
    }

    /**
     * {@link Db} seam on the single SQLite thread. Commit convention (see {@link Db}): the work
     * itself calls {@code connection.commit()}/{@code rollback()}; {@link #inTransaction} rolls
     * back on any throw and restores auto-commit, and never commits.
     */
    @Override
    public <T> CompletableFuture<T> run(SqlWork<T> work) {
        return submit(() -> work.run(connection));
    }

    @Override
    public <T> CompletableFuture<T> runInTransaction(SqlWork<T> work) {
        return submit(() -> inTransaction(() -> work.run(connection)));
    }

    /** Rolls back on any Throwable, then restores the prior auto-commit state. */
    private <T> T inTransaction(SqlOperation<T> operation) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        T result = null;
        Throwable primary = null;
        try {
            result = operation.run();
        } catch (Throwable t) {
            primary = t;
            try {
                connection.rollback();
            } catch (SQLException rb) {
                t.addSuppressed(rb);
            }
        }
        try {
            connection.setAutoCommit(autoCommit);
        } catch (SQLException restore) {
            // Never swallow this: a failed restore leaves the connection in a phantom
            // transaction that would silently enlist later writes.
            LOGGER.warning("Failed to restore auto-commit state on login-core SQLite storage: "
                + restore.getMessage());
            if (primary != null) {
                primary.addSuppressed(restore);
            } else {
                throw restore;
            }
        }
        if (primary != null) {
            if (primary instanceof SQLException se) throw se;
            if (primary instanceof RuntimeException re) throw re;
            if (primary instanceof Error e) throw e;
            throw new IllegalStateException(primary);
        }
        return result;
    }

    private <T> CompletableFuture<T> submit(SqlOperation<T> operation) {
        CompletableFuture<T> future = new CompletableFuture<>();
        if (closed.get()) {
            future.completeExceptionally(new RejectedExecutionException("login-core storage is closed"));
            return future;
        }
        try {
            executor.execute(new QueuedSql<>(future, operation));
        } catch (RejectedExecutionException ex) {
            // Queue saturated (AbortPolicy): fail the future, never run on the caller thread.
            future.completeExceptionally(ex);
        }
        return future;
    }

    /**
     * Like {@code thenCompose}, but cancellation propagates: cancelling the returned future
     * before the prior stage completes skips the next stage, and cancelling it while the next
     * stage is queued cancels that stage (whose {@link #submit} then skips its write) (#12).
     * Plain {@code thenCompose} does neither for an already-created inner future.
     */
    private <A, T> CompletableFuture<T> chain(CompletableFuture<A> prior,
                                              Function<A, CompletableFuture<T>> next) {
        CompletableFuture<T> result = new CompletableFuture<>();
        AtomicReference<CompletableFuture<T>> inner = new AtomicReference<>();
        prior.whenComplete((value, error) -> {
            if (error != null) {
                result.completeExceptionally(error);
                return;
            }
            if (result.isDone()) {
                return; // cancelled while the prior stage ran: never create the write
            }
            CompletableFuture<T> nextFuture;
            try {
                nextFuture = next.apply(value);
            } catch (Throwable ex) {
                result.completeExceptionally(ex);
                return;
            }
            inner.set(nextFuture);
            if (result.isCancelled()) {
                nextFuture.cancel(true);
                return;
            }
            nextFuture.whenComplete((nextValue, nextError) -> {
                if (nextError != null) {
                    result.completeExceptionally(nextError);
                } else {
                    result.complete(nextValue);
                }
            });
        });
        result.whenComplete((value, error) -> {
            if (result.isCancelled()) {
                CompletableFuture<T> nextFuture = inner.get();
                if (nextFuture != null) {
                    nextFuture.cancel(true);
                }
            }
        });
        return result;
    }

    private static String normalize(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Player name must not be blank");
        }
        return name.toLowerCase(Locale.ROOT);
    }

    /**
     * Classification/session/restore-token key space: trimmed + lowercased. Deliberately
     * NOT merged with {@link #normalize} (#37): the accounts/links tables key on the exact
     * lowercased name while classification and token rows key on the trimmed form, and
     * existing rows were written under these separate derivations. Real player names never
     * carry surrounding whitespace, so the derivations agree on production data; unifying
     * them needs a data migration, not just a code change.
     */
    private static String classificationKey(String name) {
        return normalize(name).trim();
    }

    /** Completes futures of queued SQL work drained by {@code shutdownNow} so they never hang. */
    private static void failDroppedQueued(List<Runnable> dropped) {
        for (Runnable task : dropped) {
            if (task instanceof QueuedSql<?> queued) {
                queued.failDropped();
            }
        }
    }

    @Override
    public void close() {
        closed.set(true);
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                failDroppedQueued(executor.shutdownNow());
                // Bounded second wait: do not touch the connection while the interrupted
                // task may still be running against it.
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    LOGGER.warning("login-core SQLite executor still running after shutdown; "
                        + "closing the storage connection anyway");
                }
            }
        } catch (InterruptedException ex) {
            failDroppedQueued(executor.shutdownNow());
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // The interrupt flag is restored below.
            }
            Thread.currentThread().interrupt();
        }
        if (connection != null) {
            // A stray open transaction must not be committed by the JDBC driver on close.
            try {
                if (!connection.isClosed() && !connection.getAutoCommit()) {
                    connection.rollback();
                }
            } catch (SQLException ignored) { }
            try {
                connection.close();
            } catch (SQLException ex) {
                throw new IllegalStateException("Unable to close login-core SQLite storage", ex);
            }
        }
        if (ownedWorkers != null) {
            ownedWorkers.shutdown();
            try {
                if (!ownedWorkers.awaitTermination(5, TimeUnit.SECONDS)) {
                    ownedWorkers.shutdownNow();
                }
            } catch (InterruptedException ex) {
                ownedWorkers.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    @FunctionalInterface
    private interface SqlOperation<T> {
        T run() throws SQLException;
    }

    /** SQL work queued on the single SQLite thread; {@link #failDropped} completes its future on shutdown. */
    private static final class QueuedSql<T> implements Runnable {

        private final CompletableFuture<T> future;
        private final SqlOperation<T> operation;

        private QueuedSql(CompletableFuture<T> future, SqlOperation<T> operation) {
            this.future = future;
            this.operation = operation;
        }

        @Override
        public void run() {
            // Cancellation check at execution time: a future cancelled while queued
            // must skip its write entirely, not merely discard the result (#12).
            if (future.isCancelled()) {
                return;
            }
            try {
                future.complete(operation.run());
            } catch (SQLException ex) {
                future.completeExceptionally(new CompletionException(
                    new IllegalStateException("login-core storage operation failed", ex)));
            } catch (Throwable ex) {
                future.completeExceptionally(ex);
            }
        }

        private void failDropped() {
            future.completeExceptionally(
                new RejectedExecutionException("login-core storage is closed"));
        }
    }

    public record Link(String name, String mojangUuid, String canonicalName, String source) {
    }

    /** Local projection of legacy AuthMe account data so callers never depend on a vendor type. */
    public record PlayerInfo(Optional<Instant> lastLogin, Optional<String> lastIp, Instant registeredAt) {
    }

    public record AccountState(Optional<Link> link) {
    }

    /**
     * Consistent single-read view of a name: {@code link} is the premium identity link,
     * {@code registered} whether an account row exists, {@code classification} the stored
     * PREMIUM/OFFLINE value. Exactly the fields the premium-login and admin-status readers
     * need; never a password hash (#40).
     */
    public record NameSnapshot(Optional<Link> link, boolean registered, Optional<String> classification) {
    }

    public record Summary(int links, int classifications) {
    }

    public enum ClassificationResult { SET, ALREADY_SAME, ALREADY_DIFFERENT }

    public enum RenameMigrationResult { COMMITTED, CONFLICT }

    public enum RestoreResult { RESTORED, COLLISION, NOT_FOUND }

    /** One persistent offline identity: a stable UUID owned by exactly one current name. */
    public record OfflineIdentity(UUID stableUuid, String currentNameLower, Optional<Long> accountId) {
    }

    public enum OfflineResolveStatus { EXISTING, CREATED, CONFLICT }

    public record OfflineIdentityResult(OfflineResolveStatus status, Optional<UUID> stableUuid) {
    }

    public enum OfflineTransferResult { COMMITTED, CONFLICT, NOT_FOUND }

    public enum ResetResult { RESET, NOT_FOUND }

    /** Archived cracked account data, keyed by the stable account token. */
    public record EvictedAccount(String token, String oldUsername, String password,
                                 long regdate, String realname) {
    }
}

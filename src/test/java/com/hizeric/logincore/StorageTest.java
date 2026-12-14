package com.hizeric.logincore;

import com.hizeric.logincore.auth.BCrypt;
import com.hizeric.logincore.session.AccountCookie;
import com.hizeric.logincore.storage.Storage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageTest {

    private static final String UUID = "069a79f4-44e9-4726-a5be-fca90e38a0e1";
    private static final InetSocketAddress ADDRESS =
        new InetSocketAddress(InetAddress.getLoopbackAddress(), 25566);

    @TempDir
    Path temporaryDirectory;

    @Test
    void persistsNormalizedLinks() throws Exception {
        Path database = temporaryDirectory.resolve("accounts.db");
        try (Storage storage = new Storage(database)) {
            storage.putLink("NoTcH", UUID, "Notch", "AUTO").get();

            Storage.AccountState account = storage.account("NOTCH").get();
            Storage.Summary summary = storage.summary().get();

            assertTrue(account.link().isPresent());
            assertEquals("notch", account.link().orElseThrow().name());
            assertEquals("AUTO", account.link().orElseThrow().source());
            assertEquals(1, summary.links());
            assertTrue(storage.unlink("NOTCH").get());
            assertEquals(0, storage.summary().get().links());
        }
        assertFalse(hasTable(database, "exempt"), "the exempt table must not survive opening storage");
    }

    @Test
    void startupEnablesDurabilityPragmas() throws Exception {
        Path database = temporaryDirectory.resolve("pragmas.db");
        try (Storage storage = new Storage(database);
             Statement statement = storageConnection(storage).createStatement()) {
            // busy_timeout and synchronous are per-connection, so read them on Storage's own connection.
            assertEquals("wal", pragma(statement, "journal_mode"));
            assertEquals("5000", pragma(statement, "busy_timeout"));
            assertEquals("1", pragma(statement, "synchronous"));
        }
    }

    @Test
    void classificationIsWrittenOnce() throws Exception {
        Path database = temporaryDirectory.resolve("write-once.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            assertEquals(Storage.ClassificationResult.SET,
                storage.setClassification("Notch", "OFFLINE").get());
            assertEquals(Storage.ClassificationResult.ALREADY_DIFFERENT,
                storage.setClassification("notch", "PREMIUM").get());
            assertEquals("OFFLINE", classification(connection, "notch"));
        }
    }

    @Test
    void snapshotMatchesSeparateReadsForLinkedPremiumAccount() throws Exception {
        Path database = temporaryDirectory.resolve("snapshot-linked.db");
        try (Storage storage = new Storage(database)) {
            storage.putLink("Notch", UUID, "Notch", "AUTO").get();
            storage.setClassification("Notch", "PREMIUM").get();
            assertTrue(storage.registerPlayer("Notch", "secret12").get());

            Storage.NameSnapshot snapshot = storage.snapshot("NOTCH").get();

            assertTrue(snapshot.registered());
            assertEquals(Optional.of("PREMIUM"), snapshot.classification());
            assertEquals(UUID.toString(), snapshot.link().orElseThrow().mojangUuid());
            assertEquals(storage.account("notch").get().link(), snapshot.link());
            assertEquals(storage.classification("notch").get(), snapshot.classification());
            assertEquals(storage.isRegistered("notch").get(), snapshot.registered());
        }
    }

    @Test
    void snapshotForUnknownAndBlankNamesIsEmpty() throws Exception {
        Path database = temporaryDirectory.resolve("snapshot-unknown.db");
        try (Storage storage = new Storage(database)) {
            Storage.NameSnapshot unknown = storage.snapshot("Nobody").get();
            assertFalse(unknown.registered());
            assertTrue(unknown.link().isEmpty());
            assertTrue(unknown.classification().isEmpty());

            Storage.NameSnapshot blank = storage.snapshot("  ").get();
            assertFalse(blank.registered());
            assertTrue(blank.link().isEmpty());
            assertTrue(blank.classification().isEmpty());
        }
    }

    @Test
    void snapshotCarriesNoPasswordHashField() {
        List<String> components = new ArrayList<>();
        for (var component : Storage.NameSnapshot.class.getRecordComponents()) {
            components.add(component.getName());
        }
        assertEquals(List.of("link", "registered", "classification"), components,
            "the snapshot must never expose a password hash to admin/premium readers (#40)");
    }

    @Test
    void snapshotIsOneQueuedOperationNotThreeReads() throws Exception {
        Path database = temporaryDirectory.resolve("snapshot-single-submit.db");
        try (Storage storage = new Storage(database)) {
            storage.putLink("Queued", UUID, "Queued", "AUTO").get();
            CountDownLatch blockerStarted = new CountDownLatch(1);
            CountDownLatch releaseBlocker = new CountDownLatch(1);
            CompletableFuture<Object> blocker = storage.run(connection -> {
                blockerStarted.countDown();
                try {
                    if (!releaseBlocker.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test blocker was never released");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return null;
            });
            try {
                assertTrue(blockerStarted.await(10, TimeUnit.SECONDS),
                    "the SQL thread must be held by the blocker");
                CompletableFuture<Storage.NameSnapshot> snapshot = storage.snapshot("queued");
                Field executorField = Storage.class.getDeclaredField("executor");
                executorField.setAccessible(true);
                ThreadPoolExecutor executor = (ThreadPoolExecutor) executorField.get(storage);
                assertEquals(1, executor.getQueue().size(),
                    "snapshot() must queue exactly one operation on the SQL thread (#40)");
                releaseBlocker.countDown();
                Storage.NameSnapshot result = snapshot.get(10, TimeUnit.SECONDS);
                assertTrue(result.link().isPresent());
                blocker.get(10, TimeUnit.SECONDS);
            } finally {
                releaseBlocker.countDown();
            }
        }
    }

    @Test
    void settingTheSameClassificationIsIdempotent() throws Exception {
        Path database = temporaryDirectory.resolve("idempotent.db");
        try (Storage storage = new Storage(database)) {
            assertEquals(Storage.ClassificationResult.SET,
                storage.setClassification(" Notch ", "premium").get());
            assertEquals(Storage.ClassificationResult.ALREADY_SAME,
                storage.setClassification("notch", "PREMIUM").get());
            assertEquals("PREMIUM", storage.classification("NOTCH").get().orElseThrow());
        }
    }

    @Test
    void classificationSurvivesWithoutALinkRow() throws Exception {
        Path database = temporaryDirectory.resolve("no-link.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            assertEquals(Storage.ClassificationResult.SET,
                storage.setClassification("OfflineGuy", "OFFLINE").get());
            assertTrue(storage.link("OfflineGuy").get().isEmpty());
            assertEquals("OFFLINE", classification(connection, "offlineguy"));
            assertEquals("OFFLINE", storage.classification("OFFLINEGUY").get().orElseThrow());
            assertEquals(1, storage.summary().get().classifications());
        }
    }

    @Test
    void authoritativeNotFoundClassifiesOffline() throws Exception {
        Path database = temporaryDirectory.resolve("offline.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            storage.setClassification("OfflineGuy", "OFFLINE").get();

            assertEquals("OFFLINE", storage.classification("OFFLINEGUY").get().orElseThrow());
            assertEquals("OFFLINE", classification(connection, "offlineguy"),
                "the persisted row, not just the setter call, must read OFFLINE");
            assertTrue(storage.link("OfflineGuy").get().isEmpty(),
                "OFFLINE is recorded without a premium link row");
            assertEquals(1, storage.summary().get().classifications());
        }
    }

    @Test
    void offlineClassificationIsWriteOnce() throws Exception {
        Path database = temporaryDirectory.resolve("offline-lock.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            assertEquals(Storage.ClassificationResult.SET,
                storage.setClassification("OfflineGuy", "OFFLINE").get());
            // Accounted OFFLINE stays write-once: a real account row behind the classification
            // means the premium commit must still conflict. (Classification-only squats are the
            // #14 case and are replaced instead; see commitPremiumIdentityReplacesClassificationOnlySquat.)
            insertAccount(connection, "OfflineGuy", "offline-hash", 42L, "OfflineGuy", "offline-token");
            assertEquals(Storage.ClassificationResult.ALREADY_DIFFERENT,
                storage.setClassification("OFFLINEGUY", "PREMIUM").get());
            assertFalse(storage.commitPremiumIdentity("OfflineGuy", UUID, "OfflineGuy", "AUTO").get());

            assertEquals("OFFLINE", storage.classification("offlineguy").get().orElseThrow());
            assertTrue(storage.link("OfflineGuy").get().isEmpty(),
                "a later PREMIUM attempt must not add a link to an OFFLINE account");
            assertEquals("offline-hash", accountString(connection, "offlineguy", "password"),
                "the accounted row is untouched");
        }
    }

    @Test
    void commitPremiumIdentityReplacesClassificationOnlySquat() throws Exception {
        Path database = temporaryDirectory.resolve("classification-only-commit.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            // Cracked pass-through wrote OFFLINE with no account (OfflineClassification).
            storage.setClassification("SquatName", "OFFLINE").get();
            assertFalse(storage.isRegistered("SquatName").get());

            assertTrue(storage.commitPremiumIdentity("SquatName", UUID, "SquatName", "AUTO").get(),
                "a verified premium owner replaces an account-less OFFLINE squat");

            assertEquals("PREMIUM", storage.classification("squatname").get().orElseThrow());
            assertEquals(UUID, storage.link("SquatName").get().orElseThrow().mojangUuid());
            assertEquals(1, countClassifications(connection, "squatname"),
                "exactly one classification row survives");
        }
    }

    @Test
    void migratePremiumRenameReplacesClassificationOnlySquat() throws Exception {
        Path database = temporaryDirectory.resolve("classification-only-rename.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            storage.putLink("OldName", UUID, "OldName", "AUTO").get();
            storage.setClassification("OldName", "PREMIUM").get();
            insertAccount(connection, "OldName", "premium-hash", 11L, "OldName", "old-token");
            // Classification-only squat at the new name: OFFLINE row, no account, nothing to archive.
            storage.setClassification("NewName", "OFFLINE").get();

            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get(),
                "archived==0 must not leave the squat blocking the PREMIUM insert forever");

            assertEquals("PREMIUM", storage.classification("NewName").get().orElseThrow());
            assertEquals(1, countClassifications(connection, "newname"));
            assertEquals(UUID, storage.link("NewName").get().orElseThrow().mojangUuid());
            assertTrue(storage.isRegistered("NewName").get());
            assertEquals(0, countEvicted(connection), "no account existed, so nothing is archived");
            assertTrue(storage.link("OldName").get().isEmpty(), "the old premium link is released");
        }
    }

    @Test
    void invalidClassificationValueIsRejected() throws Exception {
        Path database = temporaryDirectory.resolve("invalid.db");
        try (Storage storage = new Storage(database)) {
            assertEquals(Storage.ClassificationResult.SET,
                storage.setClassification("Notch", "premium").get());
            assertThrows(IllegalArgumentException.class, () -> storage.setClassification("Notch", "MAYBE"));
            assertEquals("PREMIUM", storage.classification("notch").get().orElseThrow());
        }
    }

    @Test
    void linksClassificationColumnIsGone() throws Exception {
        Path database = temporaryDirectory.resolve("schema.db");
        try (Storage first = new Storage(database)) {
            assertFalse(hasColumn(database, "links", "classification"));
            assertTrue(hasColumn(database, "account_classification", "classification"));
        }
        try (Storage second = new Storage(database)) {
            assertFalse(hasColumn(database, "links", "classification"));
            assertTrue(hasColumn(database, "account_classification", "classification"));
        }
    }

    @Test
    void legacyLinksClassificationIsMigrated() throws Exception {
        Path database = temporaryDirectory.resolve("legacy.db");
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                CREATE TABLE links (
                    name_lower TEXT PRIMARY KEY,
                    mojang_uuid TEXT NOT NULL,
                    canonical_name TEXT,
                    linked_at INTEGER NOT NULL,
                    last_verified_at INTEGER NOT NULL,
                    source TEXT NOT NULL,
                    classification TEXT
                )
                """);
            statement.executeUpdate("""
                CREATE TRIGGER links_classification_immutable
                BEFORE UPDATE ON links
                WHEN OLD.classification IS NOT NULL
                  AND (NEW.classification IS NULL OR OLD.classification <> NEW.classification)
                BEGIN
                    SELECT RAISE(ABORT, 'classification is immutable');
                END
                """);
        }

        try (Storage storage = new Storage(database)) {
            assertFalse(hasColumn(database, "links", "classification"));
            assertTrue(hasColumn(database, "account_classification", "classification"));
        }
    }

    @Test
    void newerSchemaVersionIsRejected() throws Exception {
        Path database = temporaryDirectory.resolve("newer-schema.db");
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA user_version = 8");
        }

        SQLException failure = assertThrows(SQLException.class, () -> new Storage(database));
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        assertTrue(messages.toString().contains("user_version 8"));
        assertTrue(messages.toString().contains("newer login-core"));
    }

    @Test
    void startupCreatesABackupBeforeDdl() throws Exception {
        Path database = temporaryDirectory.resolve("startup-backup.db");
        createLegacyDatabase(database, "PREMIUM");

        try (Storage storage = new Storage(database)) {
            assertEquals("PREMIUM", storage.classification("notch").get().orElseThrow());
            assertFalse(hasColumn(database, "links", "classification"));
            assertEquals(7, userVersion(database));
            assertEquals(1, backups(database).size(), "startup takes exactly one backup before the migration DDL");
        }
    }

    @Test
    void freshInstallSkipsBackup() throws Exception {
        Path database = temporaryDirectory.resolve("fresh-no-backup.db");
        try (Storage storage = new Storage(database)) {
            assertEquals(0, storage.summary().get().links());
        }
        assertTrue(backups(database).isEmpty(), "no pre-existing file means nothing to back up");
        assertEquals(7, userVersion(database));
    }

    @Test
    void secondStartupIsIdempotent() throws Exception {
        Path database = temporaryDirectory.resolve("second-startup.db");
        createLegacyDatabase(database, "PREMIUM");

        try (Storage first = new Storage(database)) {
            assertEquals("PREMIUM", first.classification("notch").get().orElseThrow());
        }
        List<Path> afterFirst = backups(database);
        assertEquals(1, afterFirst.size());

        try (Storage second = new Storage(database)) {
            assertEquals("PREMIUM", second.classification("notch").get().orElseThrow());
        }
        assertEquals(afterFirst, backups(database), "a second startup must not take another backup");
        assertEquals(7, userVersion(database));
    }

    @Test
    void storedClassificationCannotBeChangedDirectly() throws Exception {
        Path database = temporaryDirectory.resolve("immutable.db");
        try (Storage storage = new Storage(database);
             Connection connection = open(database);
             Statement statement = connection.createStatement()) {
            storage.setClassification("Notch", "PREMIUM").get();
            assertThrows(SQLException.class, () -> statement.executeUpdate(
                "UPDATE account_classification SET classification = 'OFFLINE' WHERE name_lower = 'notch'"));
            assertEquals("PREMIUM", classification(connection, "notch"));
        }
    }

    @Test
    void duplicatePremiumUuidIsRejected() throws Exception {
        Path legacyDatabase = temporaryDirectory.resolve("duplicates.db");
        try (Connection connection = open(legacyDatabase); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                CREATE TABLE links (
                    name_lower TEXT PRIMARY KEY,
                    mojang_uuid TEXT NOT NULL,
                    canonical_name TEXT,
                    linked_at INTEGER NOT NULL,
                    last_verified_at INTEGER NOT NULL,
                    source TEXT NOT NULL
                )
                """);
            for (String name : new String[]{"alpha", "beta"}) {
                statement.executeUpdate("INSERT INTO links (name_lower, mojang_uuid, canonical_name, linked_at, last_verified_at, source) "
                    + "VALUES ('" + name + "', '" + UUID + "', 'x', 0, 0, 'AUTO')");
            }
        }

        SQLException failure = assertThrows(SQLException.class, () -> new Storage(legacyDatabase));
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        assertTrue(messages.toString().contains(UUID));

        Path cleanDatabase = temporaryDirectory.resolve("clean.db");
        try (Storage storage = new Storage(cleanDatabase)) {
            storage.putLink("Alpha", UUID, "Alpha", "AUTO").get();
            assertThrows(Exception.class, () -> storage.putLink("Beta", UUID, "Beta", "AUTO").get());
            assertEquals(1, storage.summary().get().links());
        }
    }

    @Test
    void caseVariantDuplicateAccountsFailStartupNamingThem() throws Exception {
        Path database = temporaryDirectory.resolve("case-variant-duplicates.db");
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            // Binary UNIQUE lets Alice and ALICE coexist, as in a legacy AuthMe table.
            statement.executeUpdate("""
                CREATE TABLE accounts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username VARCHAR(255) NOT NULL UNIQUE,
                    password VARCHAR(255) NOT NULL,
                    regdate BIGINT NOT NULL
                )
                """);
            statement.executeUpdate("INSERT INTO accounts (username, password, regdate) "
                + "VALUES ('Alice', 'alice-hash', 1), ('ALICE', 'other-hash', 2)");
        }

        SQLException failure = assertThrows(SQLException.class, () -> new Storage(database));
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        assertTrue(messages.toString().contains("Case-variant duplicate"),
            "the refusal must say why, got: " + messages);
        assertTrue(messages.toString().contains("Alice"), "the variants must be named: " + messages);
        assertTrue(messages.toString().contains("ALICE"), "the variants must be named: " + messages);
        assertEquals(0, userVersion(database), "a refused migration must not stamp the schema");

        // Removing the duplicate lets the same database migrate on the next start.
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM accounts WHERE username = 'ALICE'");
        }
        try (Storage storage = new Storage(database)) {
            assertTrue(storage.isRegistered("alice").get());
        }
    }

    @Test
    void minimalLegacyTableCanRegisterAndLogInAfterMigration() throws Exception {
        Path database = temporaryDirectory.resolve("minimal-legacy.db");
        String legacyHash = BCrypt.hashpw("hunter2", BCrypt.gensalt(6));
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            // Missing regip/hasSession/isLogged (and most other fresh-schema columns).
            statement.executeUpdate("""
                CREATE TABLE authme (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username VARCHAR(255) NOT NULL UNIQUE,
                    password VARCHAR(255) NOT NULL,
                    regdate BIGINT NOT NULL
                )
                """);
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO authme (username, password, regdate) VALUES ('oldguy', ?, 42)")) {
                insert.setString(1, legacyHash);
                insert.executeUpdate();
            }
        }

        try (Storage storage = new Storage(database)) {
            for (String column : new String[]{
                    "regip", "hasSession", "isLogged", "lastlogin", "realname",
                    "premiumUUID", "playerUUID", "account_token"}) {
                assertTrue(hasColumn(database, "accounts", column),
                    "migration must add the missing column " + column);
            }
            // The pre-existing row survived and can still log in.
            assertTrue(storage.verifyPassword("oldguy", "hunter2").get());
            assertFalse(storage.verifyPassword("oldguy", "wrongpass").get());
            // Register + login exercise every added column the old table lacked.
            assertTrue(storage.registerPlayer("NewGuy", "secret12").get());
            assertTrue(storage.isRegistered("newguy").get());
            assertTrue(storage.verifyPassword("NewGuy", "secret12").get());
            storage.setLoggedIn("newguy").get();
            storage.setLoggedOut("newguy").get();
        }
        assertEquals(7, userVersion(database));
    }

    @Test
    void failedMigrationLeavesDatabaseUnstampedAndWithoutHalfAppliedDdl() throws Exception {
        Path legacyDatabase = temporaryDirectory.resolve("half-migration.db");
        try (Connection connection = open(legacyDatabase); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                CREATE TABLE links (
                    name_lower TEXT PRIMARY KEY,
                    mojang_uuid TEXT NOT NULL,
                    canonical_name TEXT,
                    linked_at INTEGER NOT NULL,
                    last_verified_at INTEGER NOT NULL,
                    source TEXT NOT NULL
                )
                """);
            for (String name : new String[]{"alpha", "beta"}) {
                statement.executeUpdate("INSERT INTO links (name_lower, mojang_uuid, canonical_name, linked_at, last_verified_at, source) "
                    + "VALUES ('" + name + "', '" + UUID + "', 'x', 0, 0, 'AUTO')");
            }
        }

        // Duplicate premium UUIDs fail the migration after DDL has run; the whole migration
        // (renames, CREATEs, version stamp) must roll back together, not half-commit.
        assertThrows(SQLException.class, () -> new Storage(legacyDatabase));

        try (Connection connection = open(legacyDatabase);
             Statement statement = connection.createStatement();
             ResultSet links = statement.executeQuery("SELECT COUNT(*) FROM links")) {
            assertEquals(0, userVersion(legacyDatabase), "a failed migration must not claim the new schema");
            assertFalse(hasTable(legacyDatabase, "accounts"),
                "accounts CREATE from the failed migration must be rolled back");
            assertFalse(hasTable(legacyDatabase, "offline_player_identities"),
                "identity CREATE from the failed migration must be rolled back");
            assertFalse(hasTable(legacyDatabase, "account_classification"));
            assertTrue(links.next());
            assertEquals(2, links.getInt(1), "the pre-migration links rows must survive intact");
        }

        // Fixing the duplicates lets the same database migrate cleanly on the next start.
        try (Connection connection = open(legacyDatabase); Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM links WHERE name_lower = 'beta'");
        }
        try (Storage storage = new Storage(legacyDatabase)) {
            assertEquals(7, userVersion(legacyDatabase));
            assertTrue(hasTable(legacyDatabase, "accounts"));
        }
    }

    @Test
    void putLinkNeverOverwritesAnExistingUuid() throws Exception {
        String otherUuid = "00000000-0000-0000-0000-000000000001";
        try (Storage storage = new Storage(temporaryDirectory.resolve("uuid-write-once.db"))) {
            assertTrue(storage.putLink("NoTcH", UUID, "Notch", "AUTO").get());
            assertFalse(storage.putLink("notch", otherUuid, "Notch", "AUTO").get(),
                "a different UUID for an existing name must be reported as a conflict");
            assertEquals(UUID, storage.link("Notch").get().orElseThrow().mojangUuid(),
                "the stored UUID must not change");
        }
    }

    @Test
    void concurrentPremiumCommitsKeepOneWriteOnceLink() throws Exception {
        String uuidA = "00000000-0000-0000-0000-0000000000a1";
        String uuidB = "00000000-0000-0000-0000-0000000000b2";
        try (Storage storage = new Storage(temporaryDirectory.resolve("concurrent-commits.db"))) {
            CompletableFuture<Boolean> first =
                storage.commitPremiumIdentity("Notch", uuidA, "Notch", "AUTO");
            CompletableFuture<Boolean> second =
                storage.commitPremiumIdentity("Notch", uuidB, "Notch", "AUTO");

            boolean firstCommitted = first.join();
            boolean secondCommitted = second.join();

            assertTrue(firstCommitted ^ secondCommitted,
                "exactly one concurrent commit for the same name may win");
            String winner = firstCommitted ? uuidA : uuidB;
            String loser = firstCommitted ? uuidB : uuidA;
            assertEquals("PREMIUM", storage.classification("NOTCH").get().orElseThrow());
            assertEquals(winner, storage.link("Notch").get().orElseThrow().mojangUuid());
            assertNotEquals(loser, storage.link("Notch").get().orElseThrow().mojangUuid());
            assertEquals(1, storage.summary().get().links());
            assertEquals(1, storage.summary().get().classifications());
        }
    }

    @Test
    void onePremiumUuidCannotBeAdoptedByTwoNames() throws Exception {
        String uuid = "00000000-0000-0000-0000-0000000000c3";
        try (Storage storage = new Storage(temporaryDirectory.resolve("one-uuid-two-names.db"))) {
            CompletableFuture<Boolean> alpha =
                storage.commitPremiumIdentity("Alpha", uuid, "Alpha", "AUTO");
            CompletableFuture<Boolean> beta =
                storage.commitPremiumIdentity("Beta", uuid, "Beta", "AUTO");

            boolean alphaCommitted = committed(alpha);
            boolean betaCommitted = committed(beta);

            assertTrue(alphaCommitted ^ betaCommitted,
                "a single premium UUID may be linked to exactly one name");
            String winner = alphaCommitted ? "Alpha" : "Beta";
            String loser = alphaCommitted ? "Beta" : "Alpha";
            assertEquals(uuid, storage.link(winner).get().orElseThrow().mojangUuid());
            assertTrue(storage.link(loser).get().isEmpty(), "the losing name must not adopt the UUID");
            assertTrue(storage.classification(loser).get().isEmpty(),
                "the rolled-back commit must not leave a classification lockout");
            assertEquals(1, storage.summary().get().links());
            assertEquals(1, storage.summary().get().classifications());
        }
    }

    private static boolean committed(CompletableFuture<Boolean> future) {
        try {
            return future.join();
        } catch (CompletionException conflict) {
            return false; // the unique UUID index rejects the second name; its transaction rolls back
        }
    }

    @Test
    void linkByUuidIsAReadOnlyNameLookup() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("by-uuid.db"))) {
            assertTrue(storage.linkByUuid(UUID).get().isEmpty());
            storage.putLink("NoTcH", UUID, "Notch", "AUTO").get();

            Storage.Link found = storage.linkByUuid(UUID).get().orElseThrow();
            assertEquals("notch", found.name());
            assertEquals(UUID, found.mojangUuid());
            assertEquals(1, storage.summary().get().links());
        }
    }

    @Test
    void renameReleasesOldNameEvictsSquatterAndWritesPremium() throws Exception {
        Path database = temporaryDirectory.resolve("premium-rename.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            storage.putLink("OldName", UUID, "OldName", "AUTO").get();
            storage.setClassification("OldName", "PREMIUM").get();
            insertAccount(connection, "OldName", "premium-hash", 11L, "OldName", "old-token");
            // Legacy register-path token shape (UUID): matchable via the legacy restore path (#16).
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", "123e4567-e89b-12d3-a456-426614174000");
            storage.setClassification("NewName", "OFFLINE").get();

            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get());

            assertTrue(storage.link("OldName").get().isEmpty(), "the old premium link must be released");
            assertTrue(storage.classification("OldName").get().isEmpty(), "the old name must be declassified");
            assertFalse(storage.isRegistered("OldName").get(), "the old account row must be gone");
            assertEquals(UUID, storage.link("NewName").get().orElseThrow().mojangUuid());
            assertEquals("PREMIUM", storage.classification("NewName").get().orElseThrow());
            assertTrue(storage.isRegistered("NewName").get());
            assertEquals("new-token", accountString(connection, "newname", "account_token"));
            assertEquals(UUID, accountString(connection, "newname", "playerUUID"));
            assertNotEquals(77L, accountRegdate(connection, "newname"), "the premium row is new, not the squat");

            try (Statement statement = connection.createStatement();
                 ResultSet evicted = statement.executeQuery(
                     "SELECT token, old_username, password, regdate, realname FROM evicted_accounts")) {
                assertTrue(evicted.next(), "the squatter account must be archived");
                assertEquals("123e4567-e89b-12d3-a456-426614174000", evicted.getString("token"));
                assertEquals("newname", evicted.getString("old_username"));
                assertEquals("squatter-hash", evicted.getString("password"));
                assertEquals(77L, evicted.getLong("regdate"));
                assertEquals("NewName", evicted.getString("realname"));
            }
        }
    }

    @Test
    void renameRollsBackEverythingOnEvictedTokenConflict() throws Exception {
        Path database = temporaryDirectory.resolve("rename-rollback.db");
        try (Storage storage = new Storage(database);
             Connection connection = open(database);
             Statement statement = connection.createStatement()) {
            storage.putLink("OldName", UUID, "OldName", "AUTO").get();
            storage.setClassification("OldName", "PREMIUM").get();
            insertAccount(connection, "OldName", "premium-hash", 11L, "OldName", "old-token");
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", "123e4567-e89b-12d3-a456-426614174000");
            storage.setClassification("NewName", "OFFLINE").get();
            // The token is already archived elsewhere, so the eviction INSERT hits the PK.
            statement.executeUpdate("INSERT INTO evicted_accounts "
                + "(token, old_username, password, regdate, realname, evicted_at, reason) "
                + "VALUES ('123e4567-e89b-12d3-a456-426614174000', 'Elsewhere', 'x', 1, 'Elsewhere', 0, 'premium-rename')");

            assertThrows(Exception.class,
                () -> storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get());

            assertEquals(UUID, storage.link("OldName").get().orElseThrow().mojangUuid());
            assertEquals("PREMIUM", storage.classification("OldName").get().orElseThrow());
            assertTrue(storage.isRegistered("OldName").get());
            assertEquals("squatter-hash", accountString(connection, "newname", "password"));
            assertEquals("123e4567-e89b-12d3-a456-426614174000", accountString(connection, "newname", "account_token"));
            assertEquals("OFFLINE", storage.classification("NewName").get().orElseThrow());
            assertTrue(storage.link("NewName").get().isEmpty());
            assertEquals(1, countEvicted(connection),
                "the forced failure must not add to the archive");
        }
    }

    @Test
    void renameRollsBackOnRuntimeError() throws Exception {
        assertRenameRollsBackOn(new IllegalStateException("forced runtime failure"));
    }

    @Test
    void renameRollsBackOnError() throws Exception {
        // An Error is not a RuntimeException; only a Throwable catch-all rolls this back.
        assertRenameRollsBackOn(new AssertionError("forced error"));
    }

    private void assertRenameRollsBackOn(Throwable failure) throws Exception {
        Path database = temporaryDirectory.resolve("rollback-" + failure.getClass().getSimpleName() + ".db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            storage.putLink("OldName", UUID, "OldName", "AUTO").get();
            storage.setClassification("OldName", "PREMIUM").get();
            insertAccount(connection, "OldName", "premium-hash", 11L, "OldName", "old-token");
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", "123e4567-e89b-12d3-a456-426614174000");
            storage.setClassification("NewName", "OFFLINE").get();

            Connection real = storageConnection(storage);
            Connection failing = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if ("commit".equals(method.getName())) {
                        throw failure;
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException ex) {
                        throw ex.getCause();
                    }
                });
            Field field = Storage.class.getDeclaredField("connection");
            field.setAccessible(true);
            field.set(storage, failing);

            CompletionException thrown = assertThrows(CompletionException.class,
                () -> storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").join());
            assertSame(failure, thrown.getCause(), "the original throwable must be rethrown unchanged");
            field.set(storage, real); // let close() operate on the real connection

            assertEquals(UUID, storage.link("OldName").get().orElseThrow().mojangUuid());
            assertEquals("PREMIUM", storage.classification("OldName").get().orElseThrow());
            assertEquals("premium-hash", accountString(connection, "oldname", "password"));
            assertEquals("squatter-hash", accountString(connection, "newname", "password"));
            assertEquals("OFFLINE", storage.classification("NewName").get().orElseThrow());
            assertTrue(storage.link("NewName").get().isEmpty());
            assertEquals(0, countEvicted(connection), "the forced failure must not add to the archive");
            assertTrue(real.getAutoCommit(), "the wrapper must restore the prior auto-commit state");
        }
    }

    @Test
    void restoreEvictedBringsBackPasswordAndRegdate() throws Exception {
        Path database = temporaryDirectory.resolve("restore.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", "placeholder-token");
            storage.setClassification("NewName", "OFFLINE").get();
            String raw = storage.issueRestoreToken("NewName", ADDRESS).get().orElseThrow();
            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get());

            assertEquals(Storage.RestoreResult.RESTORED,
                storage.restoreEvicted(raw, "Returning", "Returning", ADDRESS).get());

            assertEquals("squatter-hash", accountString(connection, "returning", "password"));
            assertEquals(77L, accountRegdate(connection, "returning"));
            assertEquals(AccountCookie.hash(raw), accountString(connection, "returning", "account_token"));
            assertEquals(offlineUuid("Returning"), accountString(connection, "returning", "playerUUID"));
            assertEquals("OFFLINE", storage.classification("Returning").get().orElseThrow());
            assertTrue(storage.findEvicted(raw, "Returning", ADDRESS).get().isEmpty(),
                "the archive row must be consumed");
        }
    }

    @Test
    void restoreEvictedFailsClosedOnCollisionAndUnknownToken() throws Exception {
        Path database = temporaryDirectory.resolve("restore-collision.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", "123e4567-e89b-12d3-a456-426614174000");
            insertAccount(connection, "Taken", "taken-hash", 12L, "Taken", "taken-token");
            storage.setClassification("NewName", "OFFLINE").get();
            storage.setClassification("PremiumName", "PREMIUM").get();
            String raw = storage.issueRestoreToken("NewName", ADDRESS).get().orElseThrow();
            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get());

            assertEquals(Storage.RestoreResult.COLLISION,
                storage.restoreEvicted(raw, "Taken", "Taken", ADDRESS).get());
            assertEquals(Storage.RestoreResult.COLLISION,
                storage.restoreEvicted(raw, "PremiumName", "PremiumName", ADDRESS).get());
            assertTrue(storage.findEvicted(raw, "Returning", ADDRESS).get().isPresent(),
                "a collision must keep the archived account intact");
            assertEquals("taken-hash", accountString(connection, "taken", "password"));

            assertEquals(Storage.RestoreResult.NOT_FOUND,
                storage.restoreEvicted("unknown-token", "FreshName", "FreshName", ADDRESS).get());
            assertFalse(storage.isRegistered("FreshName").get());
        }
    }

    @Test
    void restoreEvictedTreatsClassificationWithoutAuthmeAsCollision() throws Exception {
        Path database = temporaryDirectory.resolve("restore-classification-only.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", "placeholder-token");
            storage.setClassification("NewName", "OFFLINE").get();
            String raw = storage.issueRestoreToken("NewName", ADDRESS).get().orElseThrow();
            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get());

            storage.setClassification("Returning", "OFFLINE").get();
            assertEquals(Storage.RestoreResult.COLLISION,
                storage.restoreEvicted(raw, "Returning", "Returning", ADDRESS).get());

            assertFalse(storage.isRegistered("Returning").get(), "the rolled-back account insert must not persist");
            assertEquals("OFFLINE", storage.classification("Returning").get().orElseThrow());
            assertTrue(storage.findEvicted(raw, "Returning", ADDRESS).get().isPresent(),
                "the archive must survive");
        }
    }

    @Test
    void renameEvictionAlignsNullAccountTokenToLiveRestoreTokenAndRestores() throws Exception {
        Path database = temporaryDirectory.resolve("rename-null-token.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", "placeholder-token");
            storage.setClassification("NewName", "OFFLINE").get();
            String raw = storage.issueRestoreToken("NewName", ADDRESS).get().orElseThrow();
            // Post-changepassword divergence (#16): account_token cleared while a live
            // restore_tokens record for the name still exists.
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE accounts SET account_token = NULL WHERE username = 'newname'");
            }
            assertNull(accountString(connection, "newname", "account_token"));

            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get());

            assertEquals(AccountCookie.hash(raw), evictedToken(connection),
                "the archive key must be the live restore-token hash, not NULL");
            assertEquals(Storage.RestoreResult.RESTORED,
                storage.restoreEvicted(raw, "Returning", "Returning", ADDRESS).get());
            assertEquals("squatter-hash", accountString(connection, "returning", "password"),
                "the evicted account survives intact");
            assertEquals(77L, accountRegdate(connection, "returning"));
        }
    }

    @Test
    void renameEvictionRefusesWhenNoMatchableTokenExists() throws Exception {
        Path database = temporaryDirectory.resolve("rename-dead-token.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            storage.putLink("OldName", UUID, "OldName", "AUTO").get();
            storage.setClassification("OldName", "PREMIUM").get();
            insertAccount(connection, "OldName", "premium-hash", 11L, "OldName", "old-token");
            // Squatter after /changepassword: account_token NULL and no live restore token.
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", null);
            storage.setClassification("NewName", "OFFLINE").get();

            Logger logger = Logger.getLogger(Storage.class.getName());
            List<String> warnings = new ArrayList<>();
            java.util.logging.Handler capture = new java.util.logging.Handler() {
                @Override public void publish(java.util.logging.LogRecord record) {
                    warnings.add(record.getMessage());
                }
                @Override public void flush() { }
                @Override public void close() { }
            };
            logger.addHandler(capture);
            Storage.RenameMigrationResult result;
            try {
                result = storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get();
            } finally {
                logger.removeHandler(capture);
            }

            assertEquals(Storage.RenameMigrationResult.CONFLICT, result,
                "eviction refuses loudly instead of archiving an unrestorable NULL key");
            assertTrue(warnings.stream().anyMatch(m -> m.contains("newname")),
                "the refusal is logged, got: " + warnings);
            assertEquals(0, countEvicted(connection), "no dead archive row is written");
            // Nothing was destroyed: both accounts and the old premium identity are intact.
            assertEquals("squatter-hash", accountString(connection, "newname", "password"));
            assertEquals("premium-hash", accountString(connection, "oldname", "password"));
            assertEquals(UUID, storage.link("OldName").get().orElseThrow().mojangUuid());
            assertEquals("PREMIUM", storage.classification("OldName").get().orElseThrow());
            assertEquals("OFFLINE", storage.classification("NewName").get().orElseThrow());
            assertTrue(storage.link("NewName").get().isEmpty());
        }
    }

    @Test
    void resetAccountDeletesAllRowsForTargetAndLeavesOthers() throws Exception {
        Path database = temporaryDirectory.resolve("reset-account.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            // Alice: account + link + classification + identity + restore token + live
            // session + an evicted archive under her old name.
            insertAccount(connection, "Alice", "alice-hash", 42L, "Alice",
                "123e4567-e89b-12d3-a456-426614174001");
            storage.putLink("Alice", UUID, "Alice", "AUTO").get();
            storage.setClassification("Alice", "PREMIUM").get();
            assertEquals(Storage.OfflineResolveStatus.CREATED,
                storage.resolveOfflineIdentity("Alice",
                    java.util.UUID.fromString("123e4567-e89b-12d3-a456-426614174002")).get().status());
            String aliceRawToken = storage.issueRestoreToken("Alice", ADDRESS).get().orElseThrow();
            insertLiveSession(connection, "alice-session-hash", "alice");
            insertEvicted(connection, "alice-evicted-token", "Alice");
            // Bob's archive merely references Alice's restore token as its key; it is NOT
            // Alice's archive (old_username is Bob) and must survive.
            insertEvicted(connection, AccountCookie.hash(aliceRawToken), "Bob");
            // Bob: everything Alice has, untouched.
            insertAccount(connection, "Bob", "bob-hash", 43L, "Bob",
                "123e4567-e89b-12d3-a456-426614174003");
            storage.setClassification("Bob", "OFFLINE").get();
            assertEquals(Storage.OfflineResolveStatus.CREATED,
                storage.resolveOfflineIdentity("Bob",
                    java.util.UUID.fromString("123e4567-e89b-12d3-a456-426614174004")).get().status());
            storage.issueRestoreToken("Bob", ADDRESS).get();
            insertLiveSession(connection, "bob-session-hash", "bob");

            assertEquals(Storage.ResetResult.RESET, storage.resetAccount("ALICE").get());

            assertFalse(storage.isRegistered("alice").get());
            assertTrue(storage.classification("alice").get().isEmpty());
            assertTrue(storage.link("alice").get().isEmpty());
            assertEquals(0, countMatching(connection,
                "SELECT COUNT(*) FROM accounts WHERE username = 'alice' COLLATE NOCASE"));
            assertEquals(0, countMatching(connection,
                "SELECT COUNT(*) FROM offline_player_identities WHERE current_name_lower = 'alice'"));
            assertEquals(0, countMatching(connection,
                "SELECT COUNT(*) FROM restore_tokens WHERE name_lower = 'alice'"));
            assertEquals(0, countMatching(connection,
                "SELECT COUNT(*) FROM login_sessions WHERE account_name_lower = 'alice' AND revoked_at IS NULL"),
                "no live session may survive a reset");
            assertEquals(0, countMatching(connection,
                "SELECT COUNT(*) FROM evicted_accounts WHERE old_username = 'Alice' COLLATE NOCASE"),
                "archives whose OLD name is the target are deleted");
            assertEquals(1, countMatching(connection,
                "SELECT COUNT(*) FROM evicted_accounts WHERE old_username = 'Bob'"),
                "another name's archive survives even though its token referenced Alice's token");
            // Bob untouched.
            assertTrue(storage.isRegistered("bob").get());
            assertEquals("OFFLINE", storage.classification("bob").get().orElseThrow());
            assertEquals("bob-hash", accountString(connection, "bob", "password"));
            assertEquals(1, countMatching(connection,
                "SELECT COUNT(*) FROM offline_player_identities WHERE current_name_lower = 'bob'"));
            assertEquals(1, countMatching(connection,
                "SELECT COUNT(*) FROM restore_tokens WHERE name_lower = 'bob'"));
            assertEquals(1, countMatching(connection,
                "SELECT COUNT(*) FROM login_sessions WHERE account_name_lower = 'bob' AND revoked_at IS NULL"));
        }
    }

    @Test
    void resetAccountNotFoundDeletesNothing() throws Exception {
        Path database = temporaryDirectory.resolve("reset-not-found.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            insertAccount(connection, "Alice", "alice-hash", 42L, "Alice", null);
            storage.setClassification("Alice", "OFFLINE").get();

            assertEquals(Storage.ResetResult.NOT_FOUND, storage.resetAccount("Nobody").get());

            assertTrue(storage.isRegistered("alice").get(), "a miss must delete nothing");
            assertEquals("OFFLINE", storage.classification("alice").get().orElseThrow());
        }
    }

    @Test
    void resetAccountClearsClassificationOnlySquat() throws Exception {
        Path database = temporaryDirectory.resolve("reset-classification-only.db");
        try (Storage storage = new Storage(database)) {
            storage.setClassification("Ghost", "OFFLINE").get();

            assertEquals(Storage.ResetResult.RESET, storage.resetAccount("ghost").get());
            assertTrue(storage.classification("ghost").get().isEmpty(),
                "a classification-only squat is a found account to reset");
        }
    }

    @Test
    void resetAccountRollsBackWhenDeleteFailsMidway() throws Exception {
        Path database = temporaryDirectory.resolve("reset-rollback.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            insertAccount(connection, "Alice", "alice-hash", 42L, "Alice", null);
            storage.setClassification("Alice", "OFFLINE").get();
            storage.issueRestoreToken("Alice", ADDRESS).get();
            assertEquals(Storage.OfflineResolveStatus.CREATED,
                storage.resolveOfflineIdentity("Alice",
                    java.util.UUID.fromString("123e4567-e89b-12d3-a456-426614174002")).get().status());
            // Force the accounts delete (the last step) to abort: every earlier delete in
            // the transaction must roll back with it.
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("""
                    CREATE TRIGGER fail_reset_delete BEFORE DELETE ON accounts
                    BEGIN SELECT RAISE(ABORT, 'forced reset failure'); END
                    """);
            }
            try {
                storage.resetAccount("alice").get();
                org.junit.jupiter.api.Assertions.fail("expected the forced failure to surface");
            } catch (ExecutionException expected) {
                // surfaced, not swallowed
            }
            assertTrue(storage.isRegistered("alice").get(), "rollback: account intact");
            assertEquals("OFFLINE", storage.classification("alice").get().orElseThrow());
            assertEquals(1, countMatching(connection,
                "SELECT COUNT(*) FROM restore_tokens WHERE name_lower = 'alice'"),
                "rollback: restore token intact");
            assertEquals(1, countMatching(connection,
                "SELECT COUNT(*) FROM offline_player_identities WHERE current_name_lower = 'alice'"),
                "rollback: identity intact");

            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("DROP TRIGGER fail_reset_delete");
            }
            assertEquals(Storage.ResetResult.RESET, storage.resetAccount("alice").get(),
                "storage is not poisoned after the rollback");
        }
    }

    // #16 residue pin: the refusal in renameEvictionRefusesWhenNoMatchableTokenExists
    // blocks the premium owner until an admin resets the squatter; /logincore reset is
    // that recovery path.
    @Test
    void resetAccountUnblocksBlockedPremiumRename() throws Exception {
        Path database = temporaryDirectory.resolve("reset-unblocks-rename.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            storage.putLink("OldName", UUID, "OldName", "AUTO").get();
            storage.setClassification("OldName", "PREMIUM").get();
            insertAccount(connection, "OldName", "premium-hash", 11L, "OldName", "old-token");
            // Squatter after /changepassword: account_token NULL and no live restore token.
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", null);
            storage.setClassification("NewName", "OFFLINE").get();

            assertEquals(Storage.RenameMigrationResult.CONFLICT,
                storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get(),
                "B1 semantics: eviction refuses while the squatter has no matchable token");
            assertEquals("squatter-hash", accountString(connection, "newname", "password"));

            assertEquals(Storage.ResetResult.RESET, storage.resetAccount("newname").get());

            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get(),
                "after the reset the premium rename must succeed (squatter row gone)");
            assertEquals("PREMIUM", storage.classification("NewName").get().orElseThrow());
            assertEquals(UUID, storage.link("NewName").get().orElseThrow().mojangUuid());
            assertEquals(0, countEvicted(connection), "no squatter archive was written");
            String password = accountString(connection, "newname", "password");
            assertNotEquals("squatter-hash", password, "the premium account replaces the squatter");
        }
    }

    @Test
    void registerPlayerAssignsAnAccountToken() throws Exception {
        Path database = temporaryDirectory.resolve("register-token.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            assertTrue(storage.registerPlayer("Fresh", "hunter2").get());
            String token = accountString(connection, "fresh", "account_token");
            assertEquals(token, java.util.UUID.fromString(token).toString(),
                "new accounts need a token so a later eviction can be restored");
        }
    }

    @Test
    void concurrentRegistrationsLeaveExactlyOneRow() throws Exception {
        Path database = temporaryDirectory.resolve("concurrent-register.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            CompletableFuture<Boolean> first = storage.registerPlayer("SameName", "hunter2");
            CompletableFuture<Boolean> second = storage.registerPlayer("samename", "hunter2");

            boolean firstWon = first.join();
            boolean secondWon = second.join();

            assertTrue(firstWon ^ secondWon, "exactly one registration for a name may win");
            assertEquals(1, countAccounts(connection));
            assertTrue(storage.verifyPassword("SAMENAME", "hunter2").get());
        }
    }

    @Test
    void registerRejectsCaseVariantOfLegacyRow() throws Exception {
        Path database = temporaryDirectory.resolve("mixedcase-legacy.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            // Legacy imports can keep the original case even though new inserts are normalized.
            assertTrue(storage.registerPlayer("Seed", "legacy12").get());
            try (Statement update = connection.createStatement()) {
                assertEquals(1, update.executeUpdate(
                    "UPDATE accounts SET username = 'MixedCase' WHERE username = 'seed'"));
            }

            assertFalse(storage.registerPlayer("mixedcase", "hunter2").get(),
                "a case-variant legacy row must block registration");
            assertEquals(1, countAccounts(connection));
            try (Statement query = connection.createStatement();
                 ResultSet result = query.executeQuery("SELECT username FROM accounts")) {
                assertTrue(result.next());
                assertEquals("MixedCase", result.getString(1), "the pre-existing row must survive");
                assertFalse(result.next(), "the just-inserted duplicate must be gone");
            }
            assertFalse(storage.verifyPassword("mixedcase", "hunter2").get());
            assertTrue(storage.verifyPassword("mixedcase", "legacy12").get());
        }
    }

    @Test
    void authmePasswordIsCaseInsensitiveAndBlankSafe() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("account-password.db"))) {
            assertTrue(storage.registerPlayer("NoTcH", "hunter2").get());
            assertTrue(storage.authmePassword("NOTCH").get().isPresent());
            assertTrue(storage.authmePassword("").get().isEmpty());
        }
    }

    @Test
    void backupCollisionProducesAFreshCopy() throws Exception {
        Path database = temporaryDirectory.resolve("backup-collision.db");
        try (Storage storage = new Storage(database)) {
            Path first = invokeBackup(storage);
            Path second = invokeBackup(storage);

            assertNotEquals(first, second, "a same-second collision must not overwrite the first backup");
            assertArrayEquals(Files.readAllBytes(database), Files.readAllBytes(first));
            assertArrayEquals(Files.readAllBytes(database), Files.readAllBytes(second));
        }
    }

    @Test
    void closeRollsBackBeforeClosingConnection() throws Exception {
        Storage storage = new Storage(temporaryDirectory.resolve("close-rollback.db"));
        Connection real = storageConnection(storage);
        real.setAutoCommit(false);
        List<String> calls = new ArrayList<>();
        Connection tracking = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
            new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                calls.add(method.getName());
                try {
                    return method.invoke(real, args);
                } catch (InvocationTargetException ex) {
                    throw ex.getCause();
                }
            });
        Field field = Storage.class.getDeclaredField("connection");
        field.setAccessible(true);
        field.set(storage, tracking);

        storage.close();

        assertTrue(calls.indexOf("rollback") >= 0 && calls.indexOf("rollback") < calls.indexOf("close"),
            "rollback must happen before close: " + calls);
    }

    @Test
    void upgradeBackfillsAccountTokenAndCreatesArchiveTable() throws Exception {
        Path database = temporaryDirectory.resolve("v3-upgrade.db");
        createLegacyDatabase(database, "PREMIUM");
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                CREATE TABLE authme (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username VARCHAR(255) NOT NULL UNIQUE,
                    password VARCHAR(255) NOT NULL,
                    regdate BIGINT NOT NULL,
                    realname VARCHAR(255) NOT NULL DEFAULT 'Player'
                )
                """);
            statement.executeUpdate("INSERT INTO authme (username, password, regdate, realname) "
                + "VALUES ('oldguy', 'hash', 42, 'OldGuy')");
        }

        String token;
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            assertTrue(hasColumn(database, "accounts", "account_token"));
            assertFalse(hasTable(database, "authme"), "the legacy table must be renamed to accounts");
            assertTrue(hasTable(database, "evicted_accounts"));
            token = accountString(connection, "oldguy", "account_token");
            assertTrue(token != null && !token.isBlank());
            assertEquals(token, java.util.UUID.fromString(token).toString(),
                "the backfilled token must be a random UUID");
            assertEquals(7, userVersion(database));
        }
        try (Storage second = new Storage(database); Connection connection = open(database)) {
            assertEquals(token, accountString(connection, "oldguy", "account_token"),
                "a second startup must not overwrite the token");
        }
        assertEquals(1, backups(database).size(), "a second startup must not take another backup");
    }

    @Test
    void v4DatabaseIsMigratedToAccountsTableAtVersion7() throws Exception {
        Path database = temporaryDirectory.resolve("v4-to-v5.db");
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                CREATE TABLE authme (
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
                    playerUUID VARCHAR(36),
                    account_token VARCHAR(36)
                )
                """);
            statement.executeUpdate("INSERT INTO authme (username, password, regdate, realname, account_token) "
                + "VALUES ('veteran', 'veteran-hash', 42, 'Veteran', 'veteran-token')");
            statement.execute("PRAGMA user_version = 4");
        }

        try (Storage storage = new Storage(database)) {
            assertEquals(7, userVersion(database));
            assertTrue(hasTable(database, "accounts"));
            assertFalse(hasTable(database, "authme"), "the v4 table must be renamed, not copied");
            assertEquals(java.util.Optional.of("veteran-hash"), storage.authmePassword("VETERAN").get());
            assertEquals(java.util.Optional.of("veteran-token"), storage.authmeToken("veteran").get());
            assertTrue(storage.isRegistered("veteran").get());
            assertEquals(42L, storage.playerInfo("veteran").get().orElseThrow().registeredAt().toEpochMilli());
        }
        assertEquals(1, backups(database).size(), "the v4 upgrade takes exactly one backup");
    }

    @Test
    void v5MigrationImportsPremiumUuidAndSkipsOfflineBackfillForIt() throws Exception {
        Path database = temporaryDirectory.resolve("v5-premium-uuid.db");
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                CREATE TABLE authme (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username VARCHAR(255) NOT NULL UNIQUE,
                    password VARCHAR(255) NOT NULL,
                    regdate BIGINT NOT NULL,
                    realname VARCHAR(255) NOT NULL DEFAULT 'Player',
                    premiumUUID VARCHAR(36),
                    playerUUID VARCHAR(36),
                    account_token VARCHAR(36)
                )
                """);
            statement.executeUpdate("INSERT INTO authme (username, password, regdate, realname, premiumUUID) "
                + "VALUES ('Veteran', 'veteran-hash', 42, 'Veteran', '" + UUID + "')");
            statement.executeUpdate("INSERT INTO authme (username, password, regdate, realname) "
                + "VALUES ('Cracked', 'cracked-hash', 42, 'Cracked')");
            // Same premiumUUID as Veteran: conflict, must be skipped loudly, never OFFLINE.
            statement.executeUpdate("INSERT INTO authme (username, password, regdate, realname, premiumUUID) "
                + "VALUES ('Dupe', 'dupe-hash', 42, 'Dupe', '" + UUID + "')");
            statement.executeUpdate("INSERT INTO authme (username, password, regdate, realname, premiumUUID) "
                + "VALUES ('Broken', 'broken-hash', 42, 'Broken', 'not-a-uuid')");
            statement.execute("PRAGMA user_version = 5");
        }

        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            assertEquals(7, userVersion(database));
            assertEquals(java.util.Optional.of("PREMIUM"), storage.classification("veteran").get());
            Storage.Link link = storage.link("VETERAN").get().orElseThrow();
            assertEquals(UUID, link.mojangUuid());
            assertEquals("Veteran", link.canonicalName());
            assertEquals("AUTHME_IMPORT", link.source());
            assertEquals(0, countMatching(connection,
                "SELECT COUNT(*) FROM offline_player_identities WHERE current_name_lower = 'veteran'"),
                "a premiumUUID account must never get an offline identity");
            assertEquals(1, countMatching(connection,
                "SELECT COUNT(*) FROM offline_player_identities WHERE current_name_lower = 'cracked'"),
                "a plain legacy account still gets its offline identity backfilled");
            for (String skipped : new String[]{"dupe", "broken"}) {
                assertTrue(storage.classification(skipped).get().isEmpty(),
                    skipped + " must not be classified");
                assertTrue(storage.link(skipped).get().isEmpty(),
                    skipped + " must not be linked");
                assertEquals(0, countMatching(connection,
                    "SELECT COUNT(*) FROM offline_player_identities WHERE current_name_lower = '" + skipped + "'"),
                    skipped + " must not be backfilled as OFFLINE");
            }
        }
    }

    @Test
    void v6DatabaseGainsLoginSessionsTableAtVersion7() throws Exception {
        Path database = temporaryDirectory.resolve("v6-to-v7.db");
        try (Storage storage = new Storage(database)) {
            assertTrue(storage.registerPlayer("Veteran", "hunter2").get());
        }
        // Rewind to a v6-shaped database: drop the v7 table and stamp version 6.
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            statement.executeUpdate("DROP TABLE login_sessions");
            statement.execute("PRAGMA user_version = 6");
        }
        assertFalse(hasTable(database, "login_sessions"));

        try (Storage storage = new Storage(database)) {
            assertEquals(7, userVersion(database));
            assertTrue(hasTable(database, "login_sessions"));
            assertTrue(storage.isRegistered("veteran").get(), "existing accounts survive the v7 migration");
            assertTrue(storage.verifyPassword("veteran", "hunter2").get());
        }
        try (Storage second = new Storage(database)) {
            assertTrue(hasTable(database, "login_sessions"), "a second startup keeps the table");
        }
    }

    @Test
    void nocaseAccountLookupUsesUsernameIndex() throws Exception {
        Path database = temporaryDirectory.resolve("nocase-index.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO accounts (username, password, regdate) VALUES (?, 'hash', 1)")) {
                for (int i = 0; i < 200; i++) {
                    insert.setString(1, "user" + i);
                    insert.executeUpdate();
                }
            }
            String plan = planText(connection,
                "SELECT password FROM accounts WHERE username = ? COLLATE NOCASE", "USER42");
            assertTrue(plan.contains("SEARCH accounts USING INDEX idx_accounts_username_nocase"),
                "dominant NOCASE lookup must SEARCH via the nocase index, plan was: " + plan);
            assertFalse(plan.contains("SCAN accounts"), "NOCASE lookup must not scan, plan was: " + plan);

            String tokenPlan = planText(connection, """
                SELECT token_hash FROM restore_tokens
                WHERE name_lower = ? AND consumed_at IS NULL AND replaced_by IS NULL AND expires_at > ?
                ORDER BY created_at DESC LIMIT 1
                """, "alice", System.currentTimeMillis());
            assertTrue(tokenPlan.contains("SEARCH restore_tokens USING INDEX idx_restore_tokens_name_lower"),
                "restore-token lookup by name must SEARCH via its index, plan was: " + tokenPlan);
        }
    }

    @Test
    void indexesAreCreatedOnExistingVersion7Database() throws Exception {
        Path database = temporaryDirectory.resolve("v7-indexes.db");
        try (Storage storage = new Storage(database)) {
            assertTrue(storage.registerPlayer("Alice", "hunter2").get());
        }
        // Simulate production: a v7-stamped database written before these indexes existed.
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            statement.executeUpdate("DROP INDEX IF EXISTS idx_accounts_username_nocase");
            statement.executeUpdate("DROP INDEX IF EXISTS idx_restore_tokens_name_lower");
        }
        assertEquals(7, userVersion(database));
        assertFalse(hasIndex(database, "idx_accounts_username_nocase"));

        try (Storage storage = new Storage(database)) {
            assertTrue(hasIndex(database, "idx_accounts_username_nocase"),
                "the nocase index must be created unconditionally at startup");
            assertTrue(hasIndex(database, "idx_restore_tokens_name_lower"),
                "the restore-token index must be created unconditionally at startup");
            assertEquals(7, userVersion(database), "index creation must not bump the schema version");
            assertTrue(storage.isRegistered("ALICE").get(), "existing accounts survive");
        }
    }

    @Test
    void issueRestoreTokenPurgesDeadTokensForThatNameOnly() throws Exception {
        Path database = temporaryDirectory.resolve("issue-purge.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            insertAccount(connection, "Alice", "alice-hash", 1L, "Alice", "alice-token");
            insertAccount(connection, "Bob", "bob-hash", 1L, "Bob", "bob-token");
            long now = System.currentTimeMillis();
            insertRestoreToken(connection, "alice-live", "alice", now - 1000, now + 86_400_000L, null, null);
            insertRestoreToken(connection, "alice-expired", "alice", now - 2000, now - 1000, null, null);
            insertRestoreToken(connection, "alice-consumed", "alice", now - 2000, now + 86_400_000L, now - 500, null);
            insertRestoreToken(connection, "alice-replaced", "alice", now - 3000, now + 86_400_000L, null, "alice-live");
            insertRestoreToken(connection, "bob-expired", "bob", now - 2000, now - 1000, null, null);
            insertRestoreToken(connection, "bob-live", "bob", now - 1000, now + 86_400_000L, null, null);

            String raw = storage.issueRestoreToken("Alice", ADDRESS).get().orElseThrow();

            assertFalse(restoreTokenExists(connection, "alice-expired"), "expired token purged on issue");
            assertFalse(restoreTokenExists(connection, "alice-consumed"), "consumed token purged on issue");
            assertFalse(restoreTokenExists(connection, "alice-replaced"),
                "previously replaced token purged on issue");
            assertTrue(restoreTokenExists(connection, "alice-live"),
                "the token superseded by this issue keeps its row (marked replaced)");
            assertTrue(restoreTokenExists(connection, AccountCookie.hash(raw)), "the new token is recorded");
            assertTrue(restoreTokenExists(connection, "bob-expired"),
                "issuance purge is per-name; Bob's expired token waits for the periodic purge");
            assertTrue(restoreTokenExists(connection, "bob-live"), "Bob's live token is untouched");
        }
    }

    @Test
    void purgeRestoreTokensDeletesDeadTokensAcrossNames() throws Exception {
        Path database = temporaryDirectory.resolve("periodic-purge.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            long now = System.currentTimeMillis();
            insertRestoreToken(connection, "alice-live", "alice", now - 1000, now + 86_400_000L, null, null);
            insertRestoreToken(connection, "alice-expired", "alice", now - 2000, now - 1000, null, null);
            insertRestoreToken(connection, "alice-consumed", "alice", now - 2000, now + 86_400_000L, now - 500, null);
            insertRestoreToken(connection, "alice-replaced", "alice", now - 3000, now + 86_400_000L, null, "alice-live");
            insertRestoreToken(connection, "bob-expired", "bob", now - 2000, now - 1000, null, null);
            insertRestoreToken(connection, "bob-live", "bob", now - 1000, now + 86_400_000L, null, null);

            assertEquals(4, storage.purgeRestoreTokens(now).get(), "all dead tokens across names are deleted");
            assertTrue(restoreTokenExists(connection, "alice-live"), "live tokens survive the purge");
            assertTrue(restoreTokenExists(connection, "bob-live"), "live tokens survive the purge");
            assertEquals(0, storage.purgeRestoreTokens(now).get(), "a second purge finds nothing");
        }
    }

    @Test
    void verifyPasswordRunsBcryptOffTheSqliteThread() throws Exception {
        List<String> threads = Collections.synchronizedList(new ArrayList<>());
        Executor recording = runnable -> ForkJoinPool.commonPool().execute(() -> {
            threads.add(Thread.currentThread().getName());
            runnable.run();
        });
        try (Storage storage = new Storage(temporaryDirectory.resolve("verify-thread.db"),
             Duration.ofDays(7), recording)) {
            assertTrue(storage.registerPlayer("ThreadGuy", "hunter2").get());
            threads.clear();

            assertTrue(storage.verifyPassword("ThreadGuy", "hunter2").get());
            assertFalse(storage.verifyPassword("ThreadGuy", "wrongpass").get());
            assertTrue(storage.changePassword("ThreadGuy", "hunter2", "newsecret").get());

            assertFalse(threads.isEmpty(), "BCrypt must run on the injected workers executor");
            assertTrue(threads.stream().noneMatch("login-core-SQLite"::equals),
                "BCrypt must not run on the SQLite thread: " + threads);
            assertTrue(storage.verifyPassword("ThreadGuy", "newsecret").get());
        }
    }

    @Test
    void verifiedPasswordHashReturnsHashOnlyOnMatchAndVerifiesOffSqliteThread() throws Exception {
        List<String> threads = Collections.synchronizedList(new ArrayList<>());
        Executor recording = runnable -> ForkJoinPool.commonPool().execute(() -> {
            threads.add(Thread.currentThread().getName());
            runnable.run();
        });
        try (Storage storage = new Storage(temporaryDirectory.resolve("verified-hash.db"),
             Duration.ofDays(7), recording)) {
            assertTrue(storage.registerPlayer("HashGuy", "hunter2").get());
            String stored = storage.authmePassword("HashGuy").get().orElseThrow();

            assertEquals(java.util.Optional.of(stored), storage.verifiedPasswordHash("HashGuy", "hunter2").get(),
                "a correct password yields the exact stored hash it was verified against");
            assertTrue(storage.verifiedPasswordHash("HashGuy", "wrongpass").get().isEmpty());
            assertTrue(storage.verifiedPasswordHash("NoSuchGuy", "hunter2").get().isEmpty());
            assertTrue(storage.verifiedPasswordHash("HashGuy", null).get().isEmpty());
            assertTrue(storage.verifiedPasswordHash(null, "hunter2").get().isEmpty());

            assertFalse(threads.isEmpty(), "BCrypt must run on the injected workers executor");
            assertTrue(threads.stream().noneMatch("login-core-SQLite"::equals),
                "BCrypt must not run on the SQLite thread: " + threads);
        }
    }

    @Test
    void missingOrUnsupportedAccountVerifyRunsDummyBcryptWork() throws Exception {
        // #32: a missing/unsupported account must pay the same BCrypt cost as a real
        // verify, so response timing cannot enumerate accounts. Counting workers
        // submissions plus a cost floor on elapsed time proves the dummy verify ran
        // (an instant null-hash return submits no work and takes ~0ms).
        AtomicInteger bcryptTasks = new AtomicInteger();
        Executor counting = runnable -> {
            bcryptTasks.incrementAndGet();
            ForkJoinPool.commonPool().execute(runnable);
        };
        Path database = temporaryDirectory.resolve("dummy-verify.db");
        try (Storage storage = new Storage(database, Duration.ofDays(7), counting);
             Connection connection = open(database)) {
            assertTrue(storage.registerPlayer("RealGuy", "hunter2").get());
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE accounts SET password = ? WHERE username = 'realguy' COLLATE NOCASE")) {
                update.setString(1, "not-a-bcrypt-hash");
                assertEquals(1, update.executeUpdate());
            }

            bcryptTasks.set(0);
            long started = System.nanoTime();
            assertFalse(storage.verifyPassword("NoSuchGuy", "hunter2").get(),
                "a missing account must not verify");
            long missingMillis = (System.nanoTime() - started) / 1_000_000;
            assertEquals(1, bcryptTasks.get(), "missing-account verify must submit BCrypt work");
            assertTrue(missingMillis >= 40,
                "missing-account verify must pay dummy BCrypt cost, took " + missingMillis + "ms");

            bcryptTasks.set(0);
            started = System.nanoTime();
            assertFalse(storage.verifyPassword("RealGuy", "hunter2").get(),
                "an unsupported stored hash must not verify");
            long unsupportedMillis = (System.nanoTime() - started) / 1_000_000;
            assertEquals(1, bcryptTasks.get(), "unsupported-hash verify must submit BCrypt work");
            assertTrue(unsupportedMillis >= 40,
                "unsupported-hash verify must pay dummy BCrypt cost, took " + unsupportedMillis + "ms");

            bcryptTasks.set(0);
            started = System.nanoTime();
            assertTrue(storage.verifiedPasswordHash("NoSuchGuy", "hunter2").get().isEmpty());
            long verifiedHashMillis = (System.nanoTime() - started) / 1_000_000;
            assertEquals(1, bcryptTasks.get(), "verifiedPasswordHash must submit dummy BCrypt work");
            assertTrue(verifiedHashMillis >= 40,
                "verifiedPasswordHash for a missing account must pay dummy cost, took " + verifiedHashMillis + "ms");
        }
    }

    @Test
    void dummyVerifySeamRunsBcryptWorkAndAlwaysReturnsFalse() throws Exception {
        AtomicInteger bcryptTasks = new AtomicInteger();
        Executor counting = runnable -> {
            bcryptTasks.incrementAndGet();
            ForkJoinPool.commonPool().execute(runnable);
        };
        try (Storage storage = new Storage(temporaryDirectory.resolve("dummy-seam.db"),
             Duration.ofDays(7), counting)) {
            long started = System.nanoTime();
            assertFalse(storage.dummyVerify("hunter2").get(), "the dummy seam never grants a login");
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            assertEquals(1, bcryptTasks.get(), "the dummy seam must run on the BCrypt workers");
            assertTrue(elapsedMillis >= 40,
                "the dummy seam must pay BCrypt cost, took " + elapsedMillis + "ms");
            assertFalse(storage.dummyVerify(null).get(), "a null password must not verify either");
        }
    }

    @Test
    void successfulVerifyRehashesLegacyLowCostHashToCurrentCost() throws Exception {
        Path database = temporaryDirectory.resolve("rehash-on-login.db");
        try (GatedWorkers workers = new GatedWorkers();
             Storage storage = new Storage(database, Duration.ofDays(7), workers);
             Connection connection = open(database)) {
            assertTrue(storage.registerPlayer("LegacyGuy", "hunter2").get());
            String legacyHash = BCrypt.hashpw("hunter2", BCrypt.gensalt(6));
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE accounts SET password = ? WHERE username = 'legacyguy' COLLATE NOCASE")) {
                update.setString(1, legacyHash);
                assertEquals(1, update.executeUpdate());
            }
            workers.arm();

            CompletableFuture<Boolean> attempt = storage.verifyPassword("LegacyGuy", "hunter2");
            assertTrue(workers.awaitStarted(0), "verification must be running");
            workers.releaseTask(0);
            assertTrue(attempt.get(10, TimeUnit.SECONDS),
                "the login completes on the proof alone, without waiting for the rehash");
            assertTrue(workers.awaitStarted(1), "the rehash must be queued on the workers pool");
            workers.releaseTask(1);
            workers.releaseAll();

            // Poll the SQL-thread read until the fire-and-forget rehash lands (deadline, not a blind sleep).
            String upgraded = storage.authmePassword("LegacyGuy").get().orElseThrow();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!upgraded.startsWith("$2a$12$") && System.nanoTime() < deadline) {
                Thread.sleep(10);
                upgraded = storage.authmePassword("LegacyGuy").get().orElseThrow();
            }
            assertTrue(upgraded.startsWith("$2a$12$"),
                "a successful login must upgrade a cost-6 hash to the current cost, got: " + upgraded);
            assertNotEquals(legacyHash, upgraded);
            assertTrue(storage.verifyPassword("LegacyGuy", "hunter2").get(),
                "the upgraded hash must still verify the same password");
            assertFalse(storage.verifyPassword("LegacyGuy", "wrongpass").get(),
                "a wrong password must still fail against the upgraded hash");
        }
    }

    @Test
    void verifyDoesNotRehashCurrentCostHashOrAfterFailedVerify() throws Exception {
        Path database = temporaryDirectory.resolve("no-rehash.db");
        try (GatedWorkers workers = new GatedWorkers();
             Storage storage = new Storage(database, Duration.ofDays(7), workers);
             Connection connection = open(database)) {
            assertTrue(storage.registerPlayer("CurrentGuy", "hunter2").get());
            String currentHash = storage.authmePassword("CurrentGuy").get().orElseThrow();
            assertTrue(storage.registerPlayer("LegacyGuy", "hunter2").get());
            String legacyHash = BCrypt.hashpw("hunter2", BCrypt.gensalt(6));
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE accounts SET password = ? WHERE username = 'legacyguy' COLLATE NOCASE")) {
                update.setString(1, legacyHash);
                assertEquals(1, update.executeUpdate());
            }

            workers.arm();
            CompletableFuture<Boolean> currentAttempt = storage.verifyPassword("CurrentGuy", "hunter2");
            assertTrue(workers.awaitStarted(0), "current-cost verification must be running");
            workers.releaseTask(0);
            assertTrue(currentAttempt.get(10, TimeUnit.SECONDS));
            assertEquals(1, workers.submitted.get(),
                "an already-current hash must not schedule a rehash");
            assertEquals(currentHash, storage.authmePassword("CurrentGuy").get().orElseThrow(),
                "an already-current hash must be left byte-identical");

            workers.arm();
            CompletableFuture<Boolean> failedAttempt = storage.verifyPassword("LegacyGuy", "wrongpass");
            assertTrue(workers.awaitStarted(0), "failed verification must be running");
            workers.releaseTask(0);
            assertFalse(failedAttempt.get(10, TimeUnit.SECONDS));
            assertEquals(1, workers.submitted.get(),
                "a failed verify must not schedule a rehash");
            assertEquals(legacyHash, storage.authmePassword("LegacyGuy").get().orElseThrow(),
                "a failed verify must leave the legacy hash untouched");
            workers.releaseAll();
        }
    }

    @Test
    void verifiedPasswordHashDoesNotRehash() throws Exception {
        // Rehash-on-login lives in verifyPassword only: verifiedPasswordHash also feeds the
        // hash-bound /changepassword and /claim writes, which a racing rehash would spuriously refuse.
        Path database = temporaryDirectory.resolve("verified-hash-no-rehash.db");
        try (Storage storage = new Storage(database, Duration.ofDays(7));
             Connection connection = open(database)) {
            assertTrue(storage.registerPlayer("LegacyGuy", "hunter2").get());
            String legacyHash = BCrypt.hashpw("hunter2", BCrypt.gensalt(6));
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE accounts SET password = ? WHERE username = 'legacyguy' COLLATE NOCASE")) {
                update.setString(1, legacyHash);
                assertEquals(1, update.executeUpdate());
            }

            assertEquals(Optional.of(legacyHash),
                storage.verifiedPasswordHash("LegacyGuy", "hunter2").get());
            assertEquals(legacyHash, storage.authmePassword("LegacyGuy").get().orElseThrow(),
                "verifiedPasswordHash must return the stored hash without rewriting it");
        }
    }

    @Test
    void concurrentBlockingPasswordChecksCompleteWithoutDeadlock() throws Exception {
        // Regression: command handlers occupy the worker pool's core threads and block on Storage
        // futures. Storage BCrypt must not run on that same pool, or both BCrypt tasks queue behind
        // the blocked threads forever (bounded pool never spawns threads 3-4 below 256 queued tasks).
        ThreadPoolExecutor commandPool =
            LoginCore.newWorkerPool(Logger.getLogger("storage-deadlock-test"));
        try (Storage storage = new Storage(temporaryDirectory.resolve("blocking-callers.db"),
             Duration.ofDays(7), LoginCore.storageWorkers())) {
            assertTrue(storage.registerPlayer("GuyA", "hunter2a").get());
            assertTrue(storage.registerPlayer("GuyB", "hunter2b").get());

            CountDownLatch bothInside = new CountDownLatch(2);
            Callable<Boolean> verify = () -> {
                bothInside.countDown();
                assertTrue(bothInside.await(5, TimeUnit.SECONDS), "both handlers must be inside");
                return storage.verifyPassword("GuyA", "hunter2a").get();
            };
            Callable<Boolean> change = () -> {
                bothInside.countDown();
                assertTrue(bothInside.await(5, TimeUnit.SECONDS), "both handlers must be inside");
                return storage.changePassword("GuyB", "hunter2b", "newsecret").get();
            };
            Future<Boolean> verified = commandPool.submit(verify);
            Future<Boolean> changed = commandPool.submit(change);

            assertTrue(verified.get(10, TimeUnit.SECONDS), "concurrent verify must complete");
            assertTrue(changed.get(10, TimeUnit.SECONDS), "concurrent password change must complete");
            assertTrue(storage.verifyPassword("GuyB", "newsecret").get());
        } finally {
            commandPool.shutdownNow(); // interrupts any handler still blocked on a deadlocked future
        }
    }

    @Test
    void deleteAccountIfTokenOnlyDeletesTheTokenMatchedRow() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("delete-token.db"))) {
            assertTrue(storage.registerPlayer("Victim", "secret12").get());
            assertTrue(storage.registerPlayer("Bystander", "secret12").get());
            String token = storage.authmeToken("Victim").get().orElseThrow();
            String bystanderToken = storage.authmeToken("Bystander").get().orElseThrow();

            assertFalse(storage.deleteAccountIfToken("Victim", "wrong-token").get(),
                "a wrong token must be a no-op");
            assertTrue(storage.isRegistered("Victim").get());

            assertFalse(storage.deleteAccountIfToken("Bystander", token).get(),
                "another account's token must not delete this row");
            assertTrue(storage.isRegistered("Bystander").get());

            assertFalse(storage.deleteAccountIfToken("Victim", "").get(), "blank token is a no-op");
            assertFalse(storage.deleteAccountIfToken("Ghost", token).get(), "unknown name is a no-op");

            assertTrue(storage.deleteAccountIfToken("victim", token).get(),
                "the token minted at row creation deletes the row (case-insensitive name)");
            assertFalse(storage.isRegistered("Victim").get());
            assertTrue(storage.isRegistered("Bystander").get());
            assertEquals(bystanderToken, storage.authmeToken("Bystander").get().orElseThrow());

            assertFalse(storage.deleteAccountIfToken("Victim", token).get(),
                "a second delete finds no row");
        }
    }

    @Test
    void deletingAccountClearsStaleOfflineClassificationFromSnapshot() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("delete-token-classification.db"))) {
            assertTrue(storage.registerOffline("Victim", "secret12").get());
            assertTrue(storage.registerOffline("Bystander", "secret12").get());

            Storage.NameSnapshot before = storage.snapshot(" Victim ").get();
            assertTrue(before.registered(), "padded snapshot key must agree across reads (#10)");
            assertEquals(Optional.of("OFFLINE"), before.classification());

            String token = storage.authmeToken("Victim").get().orElseThrow();

            assertFalse(storage.deleteAccountIfToken("Victim", "wrong-token").get());
            assertTrue(storage.snapshot("Victim").get().registered());
            assertEquals(Optional.of("OFFLINE"), storage.snapshot("Victim").get().classification(),
                "a failed delete must not clear the classification");

            assertTrue(storage.deleteAccountIfToken("Victim", token).get());

            Storage.NameSnapshot after = storage.snapshot("Victim").get();
            assertFalse(after.registered());
            assertTrue(after.classification().isEmpty(),
                "snapshot must not report a stale OFFLINE classification for a deleted account (#10)");
            assertTrue(after.link().isEmpty());

            Storage.NameSnapshot bystander = storage.snapshot("Bystander").get();
            assertTrue(bystander.registered(), "another account's classification must stay");
            assertEquals(Optional.of("OFFLINE"), bystander.classification());
        }
    }

    @Test
    void bcryptExecutorUsesBoundedNamedDaemonThreads() throws Exception {
        java.util.concurrent.ThreadPoolExecutor pool = Storage.newBcryptExecutor(2);
        try {
            assertEquals(2, pool.getMaximumPoolSize());
            Thread thread = pool.getThreadFactory().newThread(() -> { });
            assertTrue(thread.getName().matches("login-core-bcrypt-\\d+"), thread.getName());
            assertTrue(thread.isDaemon());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sqlQueueSaturationRejectsOverflowExceptionallyWhileThreadBlocked() throws Exception {
        Path database = temporaryDirectory.resolve("sql-saturation.db");
        Storage storage = new Storage(database);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CompletableFuture<Object> blocker = storage.run(connection -> {
                started.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("blocked SQL work interrupted", ex);
                }
                return null;
            });
            assertTrue(started.await(5, TimeUnit.SECONDS), "blocking SQL work should be running");

            List<CompletableFuture<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < 600; i++) {
                futures.add(storage.isRegistered("OverflowGuy"));
            }
            CompletableFuture<Boolean> rejected = futures.stream()
                .filter(CompletableFuture::isCompletedExceptionally)
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                    "overflow must complete exceptionally while the SQL thread is blocked, not queue unbounded"));
            ExecutionException ex = assertThrows(ExecutionException.class,
                () -> rejected.get(1, TimeUnit.SECONDS));
            assertTrue(ex.getCause() instanceof RejectedExecutionException,
                "overflow cause must be RejectedExecutionException, was " + ex.getCause());
            assertFalse(blocker.isDone(), "blocker is still holding the SQL thread");
        } finally {
            release.countDown();
            storage.close();
        }
    }

    @Test
    void cancelledRegistrationAttemptWritesNoRow() throws Exception {
        // registerOffline chains BCrypt (workers) into the SQL insert via a derived future:
        // cancelling the returned future must stop the queued SQL write, not just discard it.
        Path database = temporaryDirectory.resolve("cancelled-write.db");
        CountDownLatch hashRelease = new CountDownLatch(1);
        CountDownLatch hashDone = new CountDownLatch(1);
        java.util.concurrent.ExecutorService backing = java.util.concurrent.Executors.newSingleThreadExecutor();
        Executor blockingWorkers = task -> backing.execute(() -> {
            try {
                hashRelease.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            try {
                task.run();
            } finally {
                hashDone.countDown();
            }
        });
        Storage storage = new Storage(database, Duration.ofDays(7), blockingWorkers);
        CountDownLatch sqlStarted = new CountDownLatch(1);
        CountDownLatch sqlRelease = new CountDownLatch(1);
        try {
            // Occupy the single SQL thread so the registration insert stays queued behind it.
            storage.run(connection -> {
                sqlStarted.countDown();
                try {
                    sqlRelease.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("blocked SQL work interrupted", ex);
                }
                return null;
            });
            assertTrue(sqlStarted.await(5, TimeUnit.SECONDS), "blocking SQL work should be running");

            CompletableFuture<Boolean> attempt = storage.registerOffline("GhostReg", "secret12");
            hashRelease.countDown();
            assertTrue(hashDone.await(10, TimeUnit.SECONDS), "BCrypt task should have run");
            // The insert is now queued on the blocked SQL thread; cancelling the attempt must
            // stop that queued write when it is eventually dequeued.
            assertTrue(attempt.cancel(true), "attempt should cancel while its insert is queued");
            sqlRelease.countDown();
            // Barrier: any SQL work enqueued by the (pre-fix) chain is ahead of this in the
            // single-threaded FIFO queue, so completing it means the write had its chance.
            storage.summary().get(10, TimeUnit.SECONDS);

            assertTrue(attempt.isCancelled());
            assertFalse(storage.isRegistered("GhostReg").get(), "cancelled attempt must write no account row");
            try (Connection connection = open(database)) {
                assertEquals(0, countAccounts(connection), "cancelled attempt must write no account row");
                assertNull(classification(connection, "ghostreg"),
                    "cancelled attempt must write no classification row");
            }
        } finally {
            hashRelease.countDown();
            sqlRelease.countDown();
            backing.shutdownNow();
            storage.close();
        }
    }

    @Test
    void submitAfterCloseFailsExceptionally() throws Exception {
        Storage storage = new Storage(temporaryDirectory.resolve("submit-after-close.db"));
        storage.close();

        CompletableFuture<Boolean> future = storage.isRegistered("LateGuy");
        assertTrue(future.isCompletedExceptionally(), "submit after close must fail exceptionally, not enqueue");
        ExecutionException ex = assertThrows(ExecutionException.class,
            () -> future.get(1, TimeUnit.SECONDS));
        assertTrue(ex.getCause() instanceof RejectedExecutionException,
            "closed-storage cause must be RejectedExecutionException, was " + ex.getCause());
    }

    @Test
    void closeFailsQueuedWorkInsteadOfLeavingItHanging() throws Exception {
        Path database = temporaryDirectory.resolve("close-dropped-queue.db");
        Storage storage = new Storage(database);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Object> blocker = storage.run(connection -> {
            started.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new SQLException("blocked SQL work interrupted", ex);
            }
            return null;
        });
        assertTrue(started.await(5, TimeUnit.SECONDS), "blocking SQL work should be running");
        // Queued behind the blocker on the single SQL thread; it cannot start before shutdownNow drains it.
        CompletableFuture<Boolean> queued = storage.isRegistered("QueuedGuy");
        assertFalse(queued.isDone(), "queued work waits behind the blocker");

        storage.close();

        assertTrue(blocker.isCompletedExceptionally(), "interrupted blocker must not complete normally");
        assertTrue(queued.isCompletedExceptionally(),
            "work dropped by shutdownNow must complete exceptionally, not hang forever");
        ExecutionException ex = assertThrows(ExecutionException.class,
            () -> queued.get(1, TimeUnit.SECONDS));
        assertTrue(ex.getCause() instanceof RejectedExecutionException,
            "dropped-queue cause must be RejectedExecutionException, was " + ex.getCause());
    }

    @Test
    void autoCommitRestoreFailureAfterSuccessSurfacesAndIsLogged() throws Exception {
        Path database = temporaryDirectory.resolve("autocommit-restore-success.db");
        Storage storage = new Storage(database);
        Connection real = storageConnection(storage);
        installAutoCommitRestoreFailure(storage, real);
        Logger logger = Logger.getLogger(Storage.class.getName());
        List<LogRecord> records = Collections.synchronizedList(new ArrayList<>());
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        logger.addHandler(handler);
        try {
            ExecutionException ex = assertThrows(ExecutionException.class,
                () -> storage.runInTransaction(connection -> {
                    connection.commit();
                    return "ok";
                }).get(5, TimeUnit.SECONDS));
            assertNotNull(findCause(ex, "restore boom"),
                "a failed auto-commit restore after success must surface, not be swallowed: " + ex);
        } finally {
            logger.removeHandler(handler);
            restoreRealConnection(storage, real);
            storage.close();
        }
        assertTrue(records.stream().anyMatch(record -> record.getMessage() != null
                && record.getMessage().contains("auto-commit")),
            "the restore failure must be logged loudly: " + records);
    }

    @Test
    void autoCommitRestoreFailureIsSuppressedOntoPrimaryFailure() throws Exception {
        Path database = temporaryDirectory.resolve("autocommit-restore-primary.db");
        Storage storage = new Storage(database);
        Connection real = storageConnection(storage);
        installAutoCommitRestoreFailure(storage, real);
        try {
            ExecutionException ex = assertThrows(ExecutionException.class,
                () -> storage.runInTransaction(connection -> {
                    throw new SQLException("primary boom");
                }).get(5, TimeUnit.SECONDS));
            Throwable primary = findCause(ex, "primary boom");
            assertNotNull(primary, "the primary failure must remain the reported cause: " + ex);
            assertTrue(java.util.Arrays.stream(primary.getSuppressed())
                    .anyMatch(suppressed -> String.valueOf(suppressed.getMessage()).contains("restore boom")),
                "the restore failure must be suppressed onto the primary failure");
        } finally {
            restoreRealConnection(storage, real);
            storage.close();
        }
    }

    @Test
    void changePasswordClearsAccountTokenAndConsumesLiveTokens() throws Exception {
        Path database = temporaryDirectory.resolve("change-password-atomic.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            assertTrue(storage.registerPlayer("Changer", "secret12").get());
            String raw = storage.issueRestoreToken("Changer", ADDRESS).get().orElseThrow();
            String tokenHash = AccountCookie.hash(raw);

            assertFalse(storage.changePassword("Changer", "wrongold", "newsecret").get(),
                "a wrong old password changes nothing");
            assertTrue(storage.verifyPassword("Changer", "secret12").get());
            assertEquals(tokenHash, accountString(connection, "changer", "account_token"));
            assertFalse(tokenConsumed(connection, tokenHash), "the live token survives a rejected change");

            assertTrue(storage.changePassword("Changer", "secret12", "newsecret").get());

            assertFalse(storage.verifyPassword("Changer", "secret12").get());
            assertTrue(storage.verifyPassword("Changer", "newsecret").get());
            assertNull(accountString(connection, "changer", "account_token"),
                "the stable account token is cleared");
            assertTrue(tokenConsumed(connection, tokenHash), "the live restore token is consumed");
        }
    }

    @Test
    void changePasswordRollsBackEverythingOnSqlFailure() throws Exception {
        Path database = temporaryDirectory.resolve("change-password-rollback.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            assertTrue(storage.registerPlayer("Changer", "secret12").get());
            String raw = storage.issueRestoreToken("Changer", ADDRESS).get().orElseThrow();
            String tokenHash = AccountCookie.hash(raw);

            Connection real = storageConnection(storage);
            Connection failing = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if ("commit".equals(method.getName())) {
                        throw new SQLException("forced commit failure");
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException ex) {
                        throw ex.getCause();
                    }
                });
            Field field = Storage.class.getDeclaredField("connection");
            field.setAccessible(true);
            field.set(storage, failing);

            assertThrows(CompletionException.class,
                () -> storage.changePassword("Changer", "secret12", "newsecret").join());
            field.set(storage, real); // let the assertions and close() use the real connection

            assertTrue(storage.verifyPassword("Changer", "secret12").get(),
                "the rolled-back change must keep the old password");
            assertFalse(storage.verifyPassword("Changer", "newsecret").get());
            assertEquals(tokenHash, accountString(connection, "changer", "account_token"),
                "the rolled-back change must keep the account token");
            assertFalse(tokenConsumed(connection, tokenHash),
                "the rolled-back change must not consume the restore token");
            assertTrue(real.getAutoCommit(), "the wrapper must restore the prior auto-commit state");
        }
    }

    /** Freezes each workers task in submission order so tests can interleave a concurrent write deterministically. */
    private static final class GatedWorkers implements Executor, AutoCloseable {
        private static final int MAX_TASKS = 16;
        private final ExecutorService backing = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "gated-workers");
            thread.setDaemon(true);
            return thread;
        });
        private final AtomicInteger submitted = new AtomicInteger();
        private volatile boolean armed;
        private CountDownLatch[] started = new CountDownLatch[MAX_TASKS];
        private CountDownLatch[] release = new CountDownLatch[MAX_TASKS];
        private CountDownLatch[] submission = new CountDownLatch[MAX_TASKS];

        void arm() {
            for (int i = 0; i < MAX_TASKS; i++) {
                started[i] = new CountDownLatch(1);
                release[i] = new CountDownLatch(1);
                submission[i] = new CountDownLatch(1);
            }
            submitted.set(0);
            armed = true;
        }

        void releaseTask(int index) {
            release[index].countDown();
        }

        void releaseAll() {
            armed = false;
            for (CountDownLatch latch : release) {
                if (latch != null) {
                    latch.countDown();
                }
            }
        }

        boolean awaitStarted(int index) throws InterruptedException {
            return started[index].await(10, TimeUnit.SECONDS);
        }

        boolean awaitSubmitted(int count) throws InterruptedException {
            return submission[count - 1].await(10, TimeUnit.SECONDS);
        }

        @Override
        public void execute(Runnable task) {
            if (!armed) {
                backing.execute(task);
                return;
            }
            int index = submitted.getAndIncrement();
            submission[index].countDown();
            backing.execute(() -> {
                started[index].countDown();
                try {
                    release[index].await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                task.run();
            });
        }

        @Override
        public void close() {
            releaseAll();
            backing.shutdownNow();
        }
    }

    @Test
    void changePasswordRefusesWhenHashChangedAfterVerification() throws Exception {
        Path database = temporaryDirectory.resolve("change-password-stale-hash.db");
        try (GatedWorkers workers = new GatedWorkers();
             Storage storage = new Storage(database, Duration.ofDays(7), workers);
             Connection connection = open(database)) {
            assertTrue(storage.registerPlayer("Changer", "secret12").get());
            workers.arm();

            CompletableFuture<Boolean> attempt = storage.changePassword("Changer", "secret12", "newsecret");
            assertTrue(workers.awaitStarted(0), "old-password verification must be running");
            workers.releaseTask(0);
            assertTrue(workers.awaitStarted(1), "new-password hashing must be running before the write");

            // A concurrent changepassword lands a new hash after verification but before the write.
            String winnerHash = BCrypt.hashpw("winnerpass", BCrypt.gensalt(4));
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE accounts SET password = ? WHERE username = 'changer' COLLATE NOCASE")) {
                update.setString(1, winnerHash);
                assertEquals(1, update.executeUpdate());
            }
            workers.releaseTask(1);

            assertFalse(attempt.get(10, TimeUnit.SECONDS),
                "a write bound to a superseded hash must be refused");
            workers.releaseAll();
            assertTrue(storage.verifyPassword("Changer", "winnerpass").get(),
                "the newer password remains the valid one");
            assertFalse(storage.verifyPassword("Changer", "newsecret").get());
            assertFalse(storage.verifyPassword("Changer", "secret12").get());
        }
    }

    @Test
    void concurrentChangePasswordsWithSameOldPasswordExactlyOneSucceeds() throws Exception {
        Path database = temporaryDirectory.resolve("change-password-concurrent.db");
        try (GatedWorkers workers = new GatedWorkers();
             Storage storage = new Storage(database, Duration.ofDays(7), workers)) {
            assertTrue(storage.registerPlayer("Racer", "secret12").get());
            workers.arm();

            CompletableFuture<Boolean> first = storage.changePassword("Racer", "secret12", "newpass-a");
            CompletableFuture<Boolean> second = storage.changePassword("Racer", "secret12", "newpass-b");

            assertTrue(workers.awaitStarted(0), "first verification must be running");
            assertTrue(workers.awaitSubmitted(2), "second verification must queue while the first is frozen");
            workers.releaseTask(0);
            assertTrue(workers.awaitStarted(1), "second verification must run next");
            assertTrue(workers.awaitSubmitted(3), "first new-password hash must queue behind the second verification");
            workers.releaseTask(1);
            assertTrue(workers.awaitStarted(2), "first hash must run next");
            assertTrue(workers.awaitSubmitted(4), "second hash must queue behind the first");
            workers.releaseTask(2);
            assertTrue(first.get(10, TimeUnit.SECONDS), "the first verified write wins");
            workers.releaseTask(3);
            assertFalse(second.get(10, TimeUnit.SECONDS),
                "the second write, verified against the superseded hash, must be refused");
            workers.releaseAll();

            assertTrue(storage.verifyPassword("Racer", "newpass-a").get());
            assertFalse(storage.verifyPassword("Racer", "newpass-b").get());
            assertFalse(storage.verifyPassword("Racer", "secret12").get());
        }
    }

    @Test
    void changePasswordRefusesWhenClassificationBecamePremiumBeforeWrite() throws Exception {
        Path database = temporaryDirectory.resolve("change-password-premium-race.db");
        try (GatedWorkers workers = new GatedWorkers();
             Storage storage = new Storage(database, Duration.ofDays(7), workers);
             Connection connection = open(database)) {
            assertTrue(storage.registerPlayer("Changer", "secret12").get());
            workers.arm();

            CompletableFuture<Boolean> attempt = storage.changePassword("Changer", "secret12", "newsecret");
            assertTrue(workers.awaitStarted(0), "old-password verification must be running");
            workers.releaseTask(0);
            assertTrue(workers.awaitStarted(1), "new-password hashing must be running before the write");

            // The account becomes PREMIUM after the command-layer pre-check, before the write tx.
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE account_classification SET classification = 'PREMIUM' WHERE name_lower = 'changer'")) {
                if (update.executeUpdate() == 0) {
                    try (PreparedStatement insert = connection.prepareStatement("""
                        INSERT INTO account_classification (name_lower, classification, set_at)
                        VALUES ('changer', 'PREMIUM', 0)
                        """)) {
                        assertEquals(1, insert.executeUpdate());
                    }
                }
            }
            workers.releaseTask(1);

            assertFalse(attempt.get(10, TimeUnit.SECONDS),
                "the in-transaction classification re-check must refuse a now-PREMIUM account");
            workers.releaseAll();
            assertTrue(storage.verifyPassword("Changer", "secret12").get(),
                "the refused change keeps the old password");
            assertFalse(storage.verifyPassword("Changer", "newsecret").get());
        }
    }

    @Test
    void renameConsumesLiveNewNameTokensExceptEvictedRecoveryToken() throws Exception {
        Path database = temporaryDirectory.resolve("rename-token-cleanup.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            storage.putLink("OldName", UUID, "OldName", "AUTO").get();
            storage.setClassification("OldName", "PREMIUM").get();
            insertAccount(connection, "OldName", "premium-hash", 11L, "OldName", "old-token");
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", "placeholder-token");
            storage.setClassification("NewName", "OFFLINE").get();
            String oldRaw = storage.issueRestoreToken("OldName", ADDRESS).get().orElseThrow();
            String recoveryRaw = storage.issueRestoreToken("NewName", ADDRESS).get().orElseThrow();
            // A second live token for the new name that does not back the eviction archive.
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO restore_tokens "
                    + "(token_hash, name_lower, remote_ip, created_at, expires_at) "
                    + "VALUES ('extra-live-token-hash', 'newname', '127.0.0.1', 0, 9999999999999)");
            }

            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get());

            assertFalse(tokenConsumed(connection, AccountCookie.hash(recoveryRaw)),
                "the evicted squatter's recovery token must survive the rename");
            assertTrue(storage.findEvicted(recoveryRaw, "Returning", ADDRESS).get().isPresent(),
                "the recovery token must still restore the evicted account");
            assertTrue(tokenConsumed(connection, "extra-live-token-hash"),
                "other live tokens for the new name are consumed");
            assertFalse(tokenConsumed(connection, AccountCookie.hash(oldRaw)),
                "tokens for the old name are untouched");
        }
    }

    @Test
    void laterJoinDoesNotReplaceTheEvictedRecoveryToken() throws Exception {
        Path database = temporaryDirectory.resolve("rename-token-survives-join.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            storage.putLink("OldName", UUID, "OldName", "AUTO").get();
            storage.setClassification("OldName", "PREMIUM").get();
            insertAccount(connection, "OldName", "premium-hash", 11L, "OldName", "old-token");
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", "placeholder-token");
            storage.setClassification("NewName", "OFFLINE").get();
            String recoveryRaw = storage.issueRestoreToken("NewName", ADDRESS).get().orElseThrow();

            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").get());
            // A live token that does not back the archive: the next join must still replace it.
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO restore_tokens "
                    + "(token_hash, name_lower, remote_ip, created_at, expires_at) "
                    + "VALUES ('extra-live-token-hash', 'newname', '127.0.0.1', 0, 9999999999999)");
            }
            // The premium owner joins: a fresh token is issued for the same name.
            assertTrue(storage.issueRestoreToken("NewName", ADDRESS).get().isPresent());

            assertTrue(storage.findEvicted(recoveryRaw, "Returning", ADDRESS).get().isPresent(),
                "the archived account's recovery token must survive the premium owner's later joins");
            assertTrue(tokenReplaced(connection, "extra-live-token-hash"),
                "a non-archived live token for the name must still be replaced");
        }
    }

    @Test
    void renameRollbackLeavesRestoreTokensUntouched() throws Exception {
        Path database = temporaryDirectory.resolve("rename-token-rollback.db");
        try (Storage storage = new Storage(database); Connection connection = open(database)) {
            storage.putLink("OldName", UUID, "OldName", "AUTO").get();
            storage.setClassification("OldName", "PREMIUM").get();
            insertAccount(connection, "OldName", "premium-hash", 11L, "OldName", "old-token");
            insertAccount(connection, "NewName", "squatter-hash", 77L, "NewName", "placeholder-token");
            storage.setClassification("NewName", "OFFLINE").get();
            String oldRaw = storage.issueRestoreToken("OldName", ADDRESS).get().orElseThrow();
            String recoveryRaw = storage.issueRestoreToken("NewName", ADDRESS).get().orElseThrow();

            Connection real = storageConnection(storage);
            Connection failing = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if ("commit".equals(method.getName())) {
                        throw new SQLException("forced commit failure");
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException ex) {
                        throw ex.getCause();
                    }
                });
            Field field = Storage.class.getDeclaredField("connection");
            field.setAccessible(true);
            field.set(storage, failing);

            assertThrows(CompletionException.class,
                () -> storage.migratePremiumRename("OldName", "NewName", UUID, "new-token").join());
            field.set(storage, real); // let the assertions and close() use the real connection

            assertEquals(0, countConsumedTokens(connection),
                "a rolled-back rename must not consume any restore token");
            assertFalse(tokenConsumed(connection, AccountCookie.hash(oldRaw)));
            assertFalse(tokenConsumed(connection, AccountCookie.hash(recoveryRaw)));
            assertEquals(UUID, storage.link("OldName").get().orElseThrow().mojangUuid());
            assertEquals("squatter-hash", accountString(connection, "newname", "password"));
        }
    }

    private static boolean tokenConsumed(Connection connection, String tokenHash) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT consumed_at FROM restore_tokens WHERE token_hash = ?")) {
            statement.setString(1, tokenHash);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && result.getObject(1) != null;
            }
        }
    }

    private static boolean tokenReplaced(Connection connection, String tokenHash) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT replaced_by FROM restore_tokens WHERE token_hash = ?")) {
            statement.setString(1, tokenHash);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && result.getObject(1) != null;
            }
        }
    }

    private static int countConsumedTokens(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                 "SELECT COUNT(*) FROM restore_tokens WHERE consumed_at IS NOT NULL")) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    private static void insertAccount(Connection connection, String name, String password, long regdate,
                                     String realname, String token) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO accounts (username, password, regdate, realname, playerUUID, account_token)
            VALUES (?, ?, ?, ?, ?, ?)
            """)) {
            statement.setString(1, name.toLowerCase(java.util.Locale.ROOT));
            statement.setString(2, password);
            statement.setLong(3, regdate);
            statement.setString(4, realname);
            statement.setString(5, offlineUuid(name));
            statement.setString(6, token);
            statement.executeUpdate();
        }
    }

    private static String offlineUuid(String name) {
        return java.util.UUID.nameUUIDFromBytes(
            ("OfflinePlayer:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private static String accountString(Connection connection, String name, String column) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT " + column + " FROM accounts WHERE username = ? COLLATE NOCASE")) {
            statement.setString(1, name);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private static long accountRegdate(Connection connection, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT regdate FROM accounts WHERE username = ? COLLATE NOCASE")) {
            statement.setString(1, name);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getLong(1) : -1L;
            }
        }
    }

    private static int countClassifications(Connection connection, String nameLower) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT COUNT(*) FROM account_classification WHERE name_lower = ?")) {
            statement.setString(1, nameLower);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getInt(1) : 0;
            }
        }
    }

    private static String evictedToken(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT token FROM evicted_accounts")) {
            return result.next() ? result.getString(1) : null;
        }
    }

    private static void insertLiveSession(Connection connection, String tokenHash, String nameLower)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO login_sessions
                (token_hash, account_name_lower, ip_key, ip_match, created_at, last_seen_at, expires_at)
            VALUES (?, ?, '127.0.0.1', 'EXACT', 0, 0, 9999999999999)
            """)) {
            statement.setString(1, tokenHash);
            statement.setString(2, nameLower);
            statement.executeUpdate();
        }
    }

    private static void insertEvicted(Connection connection, String token, String oldUsername)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO evicted_accounts (token, old_username, password, regdate, realname, evicted_at, reason)
            VALUES (?, ?, 'archived-hash', 5, ?, 10, 'premium-rename')
            """)) {
            statement.setString(1, token);
            statement.setString(2, oldUsername);
            statement.setString(3, oldUsername);
            statement.executeUpdate();
        }
    }

    private static int countMatching(Connection connection, String countSql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(countSql)) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    private static int countEvicted(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM evicted_accounts")) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    private static int countAccounts(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM accounts")) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    private static Path invokeBackup(Storage storage) throws Exception {
        Method method = Storage.class.getDeclaredMethod("backupDatabase");
        method.setAccessible(true);
        try {
            return (Path) method.invoke(storage);
        } catch (InvocationTargetException ex) {
            throw (Exception) ex.getCause();
        }
    }

    private static void createLegacyDatabase(Path database, String classification) throws Exception {
        try (Connection connection = open(database); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                CREATE TABLE links (
                    name_lower TEXT PRIMARY KEY,
                    mojang_uuid TEXT NOT NULL,
                    canonical_name TEXT,
                    linked_at INTEGER NOT NULL,
                    last_verified_at INTEGER NOT NULL,
                    source TEXT NOT NULL,
                    classification TEXT
                )
                """);
        }
        try (Connection connection = open(database);
             PreparedStatement insert = connection.prepareStatement("""
                 INSERT INTO links (name_lower, mojang_uuid, canonical_name, linked_at, last_verified_at, source, classification)
                 VALUES (?, ?, ?, ?, ?, ?, ?)
                 """)) {
            insert.setString(1, "notch");
            insert.setString(2, UUID);
            insert.setString(3, "Notch");
            insert.setLong(4, 0);
            insert.setLong(5, 0);
            insert.setString(6, "AUTO");
            insert.setString(7, classification);
            insert.executeUpdate();
        }
    }

    private static List<Path> backups(Path database) throws IOException {
        List<Path> found = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(database.getParent(),
            database.getFileName() + ".bak-*")) {
            for (Path entry : entries) {
                found.add(entry);
            }
        }
        found.sort(null);
        return found;
    }

    private static int userVersion(Path database) throws Exception {
        try (Connection connection = open(database); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("PRAGMA user_version")) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    private static Connection open(Path database) throws Exception {
        Class.forName("org.sqlite.JDBC");
        return DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
    }

    private static boolean hasTable(Path database, String table) throws Exception {
        try (Connection connection = open(database);
             PreparedStatement statement = connection.prepareStatement(
                 "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            statement.setString(1, table);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private static boolean hasIndex(Path database, String index) throws Exception {
        try (Connection connection = open(database);
             PreparedStatement statement = connection.prepareStatement(
                 "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?")) {
            statement.setString(1, index);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private static String planText(Connection connection, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
            for (int i = 0; i < params.length; i++) {
                if (params[i] instanceof Number number) {
                    statement.setLong(i + 1, number.longValue());
                } else {
                    statement.setString(i + 1, String.valueOf(params[i]));
                }
            }
            StringBuilder plan = new StringBuilder();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    plan.append(result.getString("detail")).append("; ");
                }
            }
            return plan.toString();
        }
    }

    private static void insertRestoreToken(Connection connection, String hash, String nameLower,
                                           long createdAt, long expiresAt, Long consumedAt,
                                           String replacedBy) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO restore_tokens (token_hash, name_lower, remote_ip, created_at, expires_at, consumed_at, replaced_by)
            VALUES (?, ?, '127.0.0.1', ?, ?, ?, ?)
            """)) {
            statement.setString(1, hash);
            statement.setString(2, nameLower);
            statement.setLong(3, createdAt);
            statement.setLong(4, expiresAt);
            if (consumedAt == null) {
                statement.setNull(5, java.sql.Types.INTEGER);
            } else {
                statement.setLong(5, consumedAt);
            }
            statement.setString(6, replacedBy);
            statement.executeUpdate();
        }
    }

    private static boolean restoreTokenExists(Connection connection, String hash) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT 1 FROM restore_tokens WHERE token_hash = ?")) {
            statement.setString(1, hash);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private static boolean hasColumn(Path database, String table, String column) throws Exception {
        try (Connection connection = open(database);
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (result.next()) {
                if (column.equals(result.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Proxy connection that delegates everything except restoring auto-commit, which fails. */
    private static void installAutoCommitRestoreFailure(Storage storage, Connection real) throws Exception {
        Connection failing = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
            new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                if ("setAutoCommit".equals(method.getName()) && Boolean.TRUE.equals(args[0])) {
                    throw new SQLException("restore boom");
                }
                try {
                    return method.invoke(real, args);
                } catch (InvocationTargetException ex) {
                    throw ex.getCause();
                }
            });
        Field field = Storage.class.getDeclaredField("connection");
        field.setAccessible(true);
        field.set(storage, failing);
    }

    private static void restoreRealConnection(Storage storage, Connection real) throws Exception {
        Field field = Storage.class.getDeclaredField("connection");
        field.setAccessible(true);
        field.set(storage, real);
        real.setAutoCommit(true);
    }

    private static Throwable findCause(Throwable start, String messagePart) {
        for (Throwable cause = start; cause != null; cause = cause.getCause()) {
            if (String.valueOf(cause.getMessage()).contains(messagePart)) {
                return cause;
            }
        }
        return null;
    }

    private static Connection storageConnection(Storage storage) throws Exception {
        Field field = Storage.class.getDeclaredField("connection");
        field.setAccessible(true);
        return (Connection) field.get(storage);
    }

    private static String pragma(Statement statement, String name) throws SQLException {
        try (ResultSet result = statement.executeQuery("PRAGMA " + name)) {
            return result.next() ? result.getString(1) : null;
        }
    }

    private static String classification(Connection connection, String normalizedName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT classification FROM account_classification WHERE name_lower = ?")) {
            statement.setString(1, normalizedName);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }
}

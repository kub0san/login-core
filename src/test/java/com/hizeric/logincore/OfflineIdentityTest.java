package com.hizeric.logincore;

import com.hizeric.logincore.auth.BCrypt;
import com.hizeric.logincore.storage.Storage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OfflineIdentityTest {

    private static final UUID FIRST = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OTHER = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID THIRD = UUID.fromString("33333333-3333-3333-3333-333333333333");

    @TempDir
    Path temporaryDirectory;

    @Test
    void firstResolveCreatesThenExistingIsCaseInsensitive() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("create.db"))) {
            Storage.OfflineIdentityResult created = storage.resolveOfflineIdentity("OldName", FIRST).get();
            assertEquals(Storage.OfflineResolveStatus.CREATED, created.status());
            assertEquals(FIRST, created.stableUuid().orElseThrow());

            Storage.OfflineIdentityResult again = storage.resolveOfflineIdentity("oldNAME", OTHER).get();
            assertEquals(Storage.OfflineResolveStatus.EXISTING, again.status());
            assertEquals(FIRST, again.stableUuid().orElseThrow());
        }
    }

    @Test
    void uuidOwnedByAnotherNameConflicts() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("conflict.db"))) {
            storage.resolveOfflineIdentity("Alice", FIRST).get();
            Storage.OfflineIdentityResult result = storage.resolveOfflineIdentity("Bob", FIRST).get();
            assertEquals(Storage.OfflineResolveStatus.CONFLICT, result.status());
            assertTrue(result.stableUuid().isEmpty());
        }
    }

    @Test
    void transferMovesAccountAndPreservesUuidAndKillsOldAlias() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("transfer.db"))) {
            storage.resolveOfflineIdentity("OldName", FIRST).get();
            assertTrue(storage.registerOffline("OldName", "password123").get());
            // Temporary session under the new name creates an unbound identity at pre-login.
            storage.resolveOfflineIdentity("NewName", OTHER).get();
            assertTrue(storage.verifyPassword("OldName", "password123").get());

            Storage.OfflineTransferResult transfer =
                storage.transferOfflineIdentity("OldName", "NewName", storedHash(storage, "OldName")).get();
            assertEquals(Storage.OfflineTransferResult.COMMITTED, transfer, "transfer result");

            assertTrue(storage.isRegistered("NewName").get());
            assertFalse(storage.isRegistered("OldName").get());
            assertTrue(storage.verifyPassword("NewName", "password123").get());

            Storage.OfflineIdentityResult after = storage.resolveOfflineIdentity("NewName", THIRD).get();
            assertEquals(FIRST, after.stableUuid().orElseThrow());

            // The old name must not keep loading the transferred identity.
            Storage.OfflineIdentityResult oldAlias = storage.resolveOfflineIdentity("OldName", FIRST).get();
            assertEquals(Storage.OfflineResolveStatus.CONFLICT, oldAlias.status());
        }
    }

    @Test
    void transferConflictsWhenTargetAccountExistsAndRollsBack() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("rollback.db"))) {
            storage.resolveOfflineIdentity("Alice", FIRST).get();
            assertTrue(storage.registerOffline("Alice", "password123").get());
            assertTrue(storage.registerOffline("Bob", "password456").get());

            assertEquals(Storage.OfflineTransferResult.CONFLICT,
                storage.transferOfflineIdentity("Alice", "Bob", storedHash(storage, "Alice")).get());

            assertTrue(storage.verifyPassword("Alice", "password123").get());
            assertEquals(FIRST,
                storage.resolveOfflineIdentity("Alice", THIRD).get().stableUuid().orElseThrow());
        }
    }

    @Test
    void transferWithoutAccountOrIdentityIsNotFound() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("notfound.db"))) {
            assertEquals(Storage.OfflineTransferResult.NOT_FOUND,
                storage.transferOfflineIdentity("Ghost", "NewName", "missing-hash").get());
        }
    }

    @Test
    void v6MigrationBackfillsLegacyOfflineAccountsButNotPremium() throws Exception {
        Path database = temporaryDirectory.resolve("legacy-v5.db");
        createLegacyV5Database(database);
        try (Storage storage = new Storage(database)) {
            // The renamed player never joined under the old name since v6: /claim must still work.
            storage.resolveOfflineIdentity("NewName", OTHER).get();
            assertTrue(storage.verifyPassword("OldName", "password123").get());
            assertEquals(Storage.OfflineTransferResult.COMMITTED,
                storage.transferOfflineIdentity("OldName", "NewName", storedHash(storage, "OldName")).get());
        }
        assertEquals(List.of("11111111-1111-1111-1111-111111111111:newname"),
            identityRows(database), "only the offline account is backfilled/transferred; premium gets none");
    }

    @Test
    void transferSynthesizesMissingIdentityRow() throws Exception {
        Path database = temporaryDirectory.resolve("legacy-synthesize.db");
        createLegacyV5Database(database);
        try (Storage storage = new Storage(database)) {
            // Migration backfilled the row; delete it to exercise the synthesis path.
        }
        try (Connection connection = open(database);
             PreparedStatement delete = connection.prepareStatement(
                 "DELETE FROM offline_player_identities WHERE current_name_lower = 'oldname'")) {
            delete.executeUpdate();
        }
        try (Storage storage = new Storage(database)) {
            storage.resolveOfflineIdentity("NewName", OTHER).get();
            assertEquals(Storage.OfflineTransferResult.COMMITTED,
                storage.transferOfflineIdentity("OldName", "NewName", storedHash(storage, "OldName")).get());
            assertEquals(FIRST,
                storage.resolveOfflineIdentity("NewName", THIRD).get().stableUuid().orElseThrow());
        }
    }

    private static String storedHash(Storage storage, String name) throws Exception {
        return storage.authmePassword(name).get().orElseThrow();
    }

    @Test
    void transferWithStaleExpectedHashRefusesAndLeavesRowsUntouched() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("transfer-stale-hash.db"))) {
            storage.resolveOfflineIdentity("OldName", FIRST).get();
            assertTrue(storage.registerOffline("OldName", "password123").get());
            String verifiedHash = storedHash(storage, "OldName");

            // A concurrent changepassword lands after the caller's verification, before the transfer.
            assertTrue(storage.changePassword("OldName", "password123", "newpass999").get());

            assertEquals(Storage.OfflineTransferResult.CONFLICT,
                storage.transferOfflineIdentity("OldName", "NewName", verifiedHash).get(),
                "a hash superseded after verification must refuse the transfer");
            assertTrue(storage.isRegistered("OldName").get());
            assertFalse(storage.isRegistered("NewName").get());
            assertTrue(storage.verifyPassword("OldName", "newpass999").get(),
                "the account keeps the newer password");
            assertEquals(FIRST,
                storage.resolveOfflineIdentity("OldName", OTHER).get().stableUuid().orElseThrow(),
                "the identity row still belongs to the old name");

            assertEquals(Storage.OfflineTransferResult.CONFLICT,
                storage.transferOfflineIdentity("OldName", "NewName", null).get(),
                "a missing expected hash fails closed");
            assertEquals(Storage.OfflineTransferResult.CONFLICT,
                storage.transferOfflineIdentity("OldName", "NewName", "  ").get(),
                "a blank expected hash fails closed");

            // The currently stored hash proceeds.
            assertEquals(Storage.OfflineTransferResult.COMMITTED,
                storage.transferOfflineIdentity("OldName", "NewName", storedHash(storage, "OldName")).get());
            assertTrue(storage.verifyPassword("NewName", "newpass999").get());
        }
    }

    /** A v5 database: one offline account (OldName) and one premium account (PremiumGuy, linked). */
    private static void createLegacyV5Database(Path database) throws Exception {
        Class.forName("org.sqlite.JDBC");
        String hash = BCrypt.hashpw("password123", BCrypt.gensalt(12));
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                CREATE TABLE accounts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username VARCHAR(255) NOT NULL UNIQUE,
                    password VARCHAR(255) NOT NULL,
                    regdate BIGINT NOT NULL,
                    realname VARCHAR(255) NOT NULL DEFAULT 'Player',
                    playerUUID VARCHAR(36)
                )
                """);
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
            try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO accounts (username, password, regdate, realname, playerUUID)
                VALUES (?, ?, 1, ?, ?)
                """)) {
                insert.setString(1, "oldname");
                insert.setString(2, hash);
                insert.setString(3, "OldName");
                insert.setString(4, FIRST.toString());
                insert.executeUpdate();
                insert.clearParameters();
                insert.setString(1, "premiumguy");
                insert.setString(2, hash);
                insert.setString(3, "PremiumGuy");
                insert.setString(4, OTHER.toString());
                insert.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO links (name_lower, mojang_uuid, canonical_name, linked_at, last_verified_at, source)
                VALUES ('premiumguy', ?, 'PremiumGuy', 0, 0, 'AUTO')
                """)) {
                insert.setString(1, OTHER.toString());
                insert.executeUpdate();
            }
            statement.execute("PRAGMA user_version = 5");
        }
    }

    private static Connection open(Path database) throws Exception {
        Class.forName("org.sqlite.JDBC");
        return DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
    }

    private static List<String> identityRows(Path database) throws Exception {
        List<String> rows = new ArrayList<>();
        try (Connection connection = open(database);
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                 "SELECT stable_uuid, current_name_lower FROM offline_player_identities ORDER BY current_name_lower")) {
            while (result.next()) {
                rows.add(result.getString(1) + ":" + result.getString(2));
            }
        }
        return rows;
    }

    private static final UUID MOJANG = UUID.fromString("44444444-4444-4444-4444-444444444444");

    @Test
    void premiumRenameMovesOfflineIdentityAndRetiresOldName() throws Exception {
        Path database = temporaryDirectory.resolve("premium-rename.db");
        try (Storage storage = new Storage(database)) {
            // Premium player previously joined with use-premium-uuid:false: identity + account.
            storage.commitPremiumIdentity("OldName", MOJANG.toString(), "OldName", "AUTO").get();
            storage.resolveOfflineIdentity("OldName", FIRST).get();
            assertTrue(storage.registerPlayer("OldName", "password123").get());
            // Cracked squatter holding the new name.
            storage.resolveOfflineIdentity("NewName", OTHER).get();
            assertTrue(storage.registerOffline("NewName", "password999").get());

            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", MOJANG.toString(), "new-token").get());

            // Exactly one identity survives: the premium player's, now under the new name.
            assertEquals(List.of(FIRST + ":newname"), identityRows(database));
            assertEquals(FIRST,
                storage.resolveOfflineIdentity("NewName", THIRD).get().stableUuid().orElseThrow());
            // The released old name must not keep resolving to the premium player's UUID.
            assertEquals(Storage.OfflineResolveStatus.CONFLICT,
                storage.resolveOfflineIdentity("OldName", FIRST).get().status());
        }
    }

    @Test
    void premiumRenameWithoutPreviousIdentityBindsFreshIdentity() throws Exception {
        Path database = temporaryDirectory.resolve("premium-rename-fresh.db");
        try (Storage storage = new Storage(database)) {
            storage.commitPremiumIdentity("OldName", MOJANG.toString(), "OldName", "AUTO").get();
            assertTrue(storage.registerPlayer("OldName", "password123").get());
            // No identity for OldName (always used premium UUID mode). LOWEST created a temp
            // identity for this rename login under the new name.
            storage.resolveOfflineIdentity("NewName", OTHER).get();

            assertEquals(Storage.RenameMigrationResult.COMMITTED,
                storage.migratePremiumRename("OldName", "NewName", MOJANG.toString(), "new-token").get());

            assertEquals(List.of(OTHER + ":newname"), identityRows(database));
            assertEquals(OTHER,
                storage.resolveOfflineIdentity("NewName", THIRD).get().stableUuid().orElseThrow());
        }
    }

    @Test
    void concurrentFirstResolveStaysConsistent() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("race.db"))) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<Storage.OfflineIdentityResult> a =
                    pool.submit(() -> storage.resolveOfflineIdentity("Racer", FIRST).get());
                Future<Storage.OfflineIdentityResult> b =
                    pool.submit(() -> storage.resolveOfflineIdentity("Racer", OTHER).get());
                assertEquals(a.get().stableUuid(), b.get().stableUuid());
                assertTrue(a.get().status() == Storage.OfflineResolveStatus.CREATED
                    || b.get().status() == Storage.OfflineResolveStatus.CREATED);
            } finally {
                pool.shutdownNow();
            }
        }
    }
}

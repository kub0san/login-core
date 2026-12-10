package com.hizeric.logincore;

import com.hizeric.logincore.storage.Storage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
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
                storage.transferOfflineIdentity("OldName", "NewName").get();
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
                storage.transferOfflineIdentity("Alice", "Bob").get());

            assertTrue(storage.verifyPassword("Alice", "password123").get());
            assertEquals(FIRST,
                storage.resolveOfflineIdentity("Alice", THIRD).get().stableUuid().orElseThrow());
        }
    }

    @Test
    void transferWithoutAccountOrIdentityIsNotFound() throws Exception {
        try (Storage storage = new Storage(temporaryDirectory.resolve("notfound.db"))) {
            assertEquals(Storage.OfflineTransferResult.NOT_FOUND,
                storage.transferOfflineIdentity("Ghost", "NewName").get());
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

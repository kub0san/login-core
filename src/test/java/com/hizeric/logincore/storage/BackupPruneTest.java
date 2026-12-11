package com.hizeric.logincore.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackupPruneTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void pruneKeepsNewestBackupsAndZeroDisablesPruning() throws Exception {
        Path database = temporaryDirectory.resolve("logincore.db");
        Files.writeString(database, "db", StandardCharsets.UTF_8);
        for (int day = 1; day <= 7; day++) {
            Files.writeString(temporaryDirectory.resolve("logincore.db.bak-2026010" + day + "-000000"),
                "backup " + day, StandardCharsets.UTF_8);
        }
        Files.writeString(temporaryDirectory.resolve("unrelated.txt"), "keep", StandardCharsets.UTF_8);

        assertEquals(0, Storage.pruneBackups(database, 0), "0 disables pruning");
        assertEquals(2, Storage.pruneBackups(database, 5));
        assertTrue(Files.exists(temporaryDirectory.resolve("logincore.db.bak-20260107-000000")));
        assertTrue(Files.exists(temporaryDirectory.resolve("logincore.db.bak-20260103-000000")));
        assertFalse(Files.exists(temporaryDirectory.resolve("logincore.db.bak-20260101-000000")));
        assertFalse(Files.exists(temporaryDirectory.resolve("logincore.db.bak-20260102-000000")));
        assertTrue(Files.exists(temporaryDirectory.resolve("unrelated.txt")));
    }
}

package com.hizeric.logincore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class LegacyDataMigrationTest {

    private static final Logger LOGGER = Logger.getLogger(LegacyDataMigrationTest.class.getName());

    @TempDir
    Path temporaryDirectory;

    @Test
    void legacyFolderFilesMoveIntoCurrentFolderAndDatabaseIsRenamed() throws Exception {
        Path legacy = temporaryDirectory.resolve("AuthMe");
        Path current = temporaryDirectory.resolve("LoginCore");
        Files.createDirectories(legacy);
        Files.createDirectories(current);
        write(legacy.resolve("config.yml"), "legacy-config");
        write(legacy.resolve("authme.db"), "db");
        write(legacy.resolve("authme.db-wal"), "wal");
        write(legacy.resolve("authme.db-shm"), "shm");
        write(legacy.resolve("notes.txt"), "notes");
        Files.createDirectories(legacy.resolve("nested"));
        write(legacy.resolve("nested").resolve("deep.txt"), "deep");

        LoginCore.migrateLegacyDataFolder(current, LOGGER);

        assertEquals("legacy-config", read(current.resolve("config.yml")));
        assertEquals("db", read(current.resolve("logincore.db")));
        assertEquals("wal", read(current.resolve("logincore.db-wal")));
        assertEquals("shm", read(current.resolve("logincore.db-shm")));
        assertEquals("notes", read(current.resolve("notes.txt")));
        assertEquals("deep", read(current.resolve("nested").resolve("deep.txt")));
        assertFalse(Files.exists(legacy.resolve("config.yml")), "moved files leave the legacy folder");
        assertFalse(Files.exists(legacy.resolve("authme.db")), "the database is renamed, not copied");
        assertFalse(Files.exists(current.resolve("authme.db")));
    }

    @Test
    void existingTargetFilesAreNeverOverwrittenOrDeleted() throws Exception {
        Path legacy = temporaryDirectory.resolve("AuthMe");
        Path current = temporaryDirectory.resolve("LoginCore");
        Files.createDirectories(legacy);
        Files.createDirectories(current);
        write(legacy.resolve("config.yml"), "legacy-config");
        write(legacy.resolve("authme.db"), "legacy-db");
        write(current.resolve("config.yml"), "current-config");
        write(current.resolve("logincore.db"), "current-db");

        LoginCore.migrateLegacyDataFolder(current, LOGGER);

        assertEquals("current-config", read(current.resolve("config.yml")));
        assertEquals("current-db", read(current.resolve("logincore.db")));
        assertEquals("legacy-config", read(legacy.resolve("config.yml")),
            "a skipped file stays in the legacy folder");
        assertEquals("legacy-db", read(current.resolve("authme.db")),
            "the legacy database is preserved under its old name when logincore.db already exists");
    }

    @Test
    void authmeDatabaseIsRenamedOnlyWhenLogincoreDatabaseIsAbsent() throws Exception {
        Path current = temporaryDirectory.resolve("LoginCore");
        Files.createDirectories(current);
        write(current.resolve("authme.db"), "db");
        write(current.resolve("authme.db-wal"), "wal");

        LoginCore.migrateLegacyDataFolder(current, LOGGER);

        assertEquals("db", read(current.resolve("logincore.db")));
        assertEquals("wal", read(current.resolve("logincore.db-wal")));
        assertFalse(Files.exists(current.resolve("authme.db")));

        Path both = temporaryDirectory.resolve("both").resolve("LoginCore");
        Files.createDirectories(both);
        write(both.resolve("authme.db"), "old");
        write(both.resolve("logincore.db"), "new");

        LoginCore.migrateLegacyDataFolder(both, LOGGER);

        assertEquals("old", read(both.resolve("authme.db")), "nothing is overwritten when both exist");
        assertEquals("new", read(both.resolve("logincore.db")));
    }

    private static void write(Path file, String content) throws Exception {
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}

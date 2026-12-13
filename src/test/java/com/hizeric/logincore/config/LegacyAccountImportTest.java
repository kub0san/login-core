package com.hizeric.logincore.config;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyAccountImportTest {

    private static final Path BUNDLED = Path.of("src", "main", "resources", "config.yml");
    private static final Logger LOGGER = Logger.getLogger(LegacyAccountImportTest.class.getName());
    private static final String LEGACY_CONFIG = """
        DataSource:
          backend: MYSQL
          mySQLDatabase: authme
          username: root
        settings:
          foo: bar
        Security:
          password: secret
        mode: SHADOW
        """;

    @TempDir
    Path temporaryDirectory;

    @Test
    void currentConfigIsNotImported() throws Exception {
        Path folder = temporaryDirectory.resolve("current");
        Files.createDirectories(folder);
        Path config = folder.resolve("config.yml");
        byte[] bundled = Files.readAllBytes(BUNDLED);
        Files.write(config, bundled);

        LegacyAccountImport.ImportResult result = importIfNeeded(folder);

        assertFalse(result.imported());
        assertEquals(0, result.droppedLegacyKeys());
        assertFalse(result.databaseCopied());
        assertNull(result.backup());
        assertArrayEquals(bundled, Files.readAllBytes(config));
        assertEquals(0, filesMatching(folder, ".legacy-"));
    }

    @Test
    void nonSqliteBackendSkipsImportAndLeavesConfigUntouched() throws Exception {
        Path folder = temporaryDirectory.resolve("mysql");
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("config.yml"), LEGACY_CONFIG, StandardCharsets.UTF_8);
        byte[] existing = "existing-db".getBytes(StandardCharsets.UTF_8);
        Files.write(folder.resolve("logincore.db"), existing);

        LegacyAccountImport.ImportResult result = importIfNeeded(folder);

        assertFalse(result.imported());
        assertFalse(result.databaseCopied());
        assertNull(result.backup());
        assertArrayEquals(existing, Files.readAllBytes(folder.resolve("logincore.db")));
        assertEquals(LEGACY_CONFIG, Files.readString(folder.resolve("config.yml"), StandardCharsets.UTF_8));
    }

    @Test
    void sqliteFilenameHandoffCopiesOnlyWhenTargetAbsent() throws Exception {
        Path absent = temporaryDirectory.resolve("absent-target");
        Files.createDirectories(absent);
        byte[] payload = "legacy-data".getBytes(StandardCharsets.UTF_8);
        Files.write(absent.resolve("logincore.db"), "should-not-be-touched".getBytes(StandardCharsets.UTF_8));
        Files.write(absent.resolve("custom.db"), payload);
        Files.write(absent.resolve("custom.db-wal"), "wal".getBytes(StandardCharsets.UTF_8));
        Files.write(absent.resolve("custom.db-shm"), "shm".getBytes(StandardCharsets.UTF_8));
        String sqliteConfig = LEGACY_CONFIG.replace("MYSQL", "SQLITE").replace("mySQLDatabase: authme",
            "mySQLDatabase: custom");
        Files.writeString(absent.resolve("config.yml"), sqliteConfig, StandardCharsets.UTF_8);

        LegacyAccountImport.ImportResult first = importIfNeeded(absent);

        assertTrue(first.imported());
        assertFalse(first.databaseCopied(), "logincore.db already exists, so no handoff");
        assertArrayEquals("should-not-be-touched".getBytes(StandardCharsets.UTF_8),
            Files.readAllBytes(absent.resolve("logincore.db")));

        Path fresh = temporaryDirectory.resolve("fresh-target");
        Files.createDirectories(fresh);
        Files.writeString(fresh.resolve("config.yml"), sqliteConfig, StandardCharsets.UTF_8);
        Files.write(fresh.resolve("custom.db"), payload);
        Files.write(fresh.resolve("custom.db-wal"), "wal".getBytes(StandardCharsets.UTF_8));
        Files.write(fresh.resolve("custom.db-shm"), "shm".getBytes(StandardCharsets.UTF_8));

        LegacyAccountImport.ImportResult second = importIfNeeded(fresh);

        assertTrue(second.imported());
        assertTrue(second.databaseCopied());
        assertArrayEquals(payload, Files.readAllBytes(fresh.resolve("logincore.db")));
        assertArrayEquals("wal".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(fresh.resolve("logincore.db-wal")));
        assertArrayEquals("shm".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(fresh.resolve("logincore.db-shm")));
        assertTrue(Files.exists(fresh.resolve("custom.db")), "the legacy file is never deleted");
    }

    @Test
    void partialImportRestartRecoversMissingWalWithoutSilentLoss() throws Exception {
        Path folder = temporaryDirectory.resolve("partial-import");
        Files.createDirectories(folder);
        byte[] payload = "legacy-data".getBytes(StandardCharsets.UTF_8);
        byte[] wal = "newest-wal-only-commits".getBytes(StandardCharsets.UTF_8);
        // Simulate a crash after the main DB was copied but before the WAL: legacy config
        // still on disk, logincore.db present, logincore.db-wal/-shm missing.
        Files.write(folder.resolve("logincore.db"), payload);
        Files.write(folder.resolve("custom.db"), payload);
        Files.write(folder.resolve("custom.db-wal"), wal);
        Files.write(folder.resolve("custom.db-shm"), "shm".getBytes(StandardCharsets.UTF_8));
        String sqliteConfig = LEGACY_CONFIG.replace("MYSQL", "SQLITE").replace("mySQLDatabase: authme",
            "mySQLDatabase: custom");
        Files.writeString(folder.resolve("config.yml"), sqliteConfig, StandardCharsets.UTF_8);

        LegacyAccountImport.ImportResult result = importIfNeeded(folder);

        assertTrue(result.imported(), "import must complete rather than silently skip the WAL");
        assertFalse(result.databaseCopied(), "main file already existed; only missing siblings were recovered");
        assertArrayEquals(payload, Files.readAllBytes(folder.resolve("logincore.db")));
        assertArrayEquals(wal, Files.readAllBytes(folder.resolve("logincore.db-wal")),
            "WAL-only (newest) commits must survive the restart");
        assertArrayEquals("shm".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(folder.resolve("logincore.db-shm")));
        assertFalse(importIfNeeded(folder).imported(), "one-time semantics: a completed import must not re-run");
    }

    @Test
    void conflictingExistingWalRefusesImportAndLeavesConfigUntouched() throws Exception {
        Path folder = temporaryDirectory.resolve("conflicting-wal");
        Files.createDirectories(folder);
        Files.write(folder.resolve("logincore.db"), "current".getBytes(StandardCharsets.UTF_8));
        Files.write(folder.resolve("logincore.db-wal"), "current-wal".getBytes(StandardCharsets.UTF_8));
        Files.write(folder.resolve("custom.db"), "legacy-data".getBytes(StandardCharsets.UTF_8));
        Files.write(folder.resolve("custom.db-wal"), "legacy-wal".getBytes(StandardCharsets.UTF_8));
        String sqliteConfig = LEGACY_CONFIG.replace("MYSQL", "SQLITE").replace("mySQLDatabase: authme",
            "mySQLDatabase: custom");
        Files.writeString(folder.resolve("config.yml"), sqliteConfig, StandardCharsets.UTF_8);

        IOException failure = assertThrows(IOException.class, () -> importIfNeeded(folder));

        assertTrue(failure.getMessage().contains("Conflicting legacy WAL/SHM sibling"));
        assertEquals(sqliteConfig, Files.readString(folder.resolve("config.yml"), StandardCharsets.UTF_8),
            "config must stay untouched so the conflict is retried loudly, not marked done");
        assertArrayEquals("current-wal".getBytes(StandardCharsets.UTF_8),
            Files.readAllBytes(folder.resolve("logincore.db-wal")), "existing WAL must never be overwritten");
        assertEquals(0, filesMatching(folder, ".legacy-"));
    }

    @Test
    void pathTraversalDatabaseNameIsRejectedBeforeAnyWrite() throws Exception {
        Path folder = temporaryDirectory.resolve("traversal");
        Files.createDirectories(folder);
        String traversalConfig = LEGACY_CONFIG.replace("MYSQL", "SQLITE")
            .replace("mySQLDatabase: authme", "mySQLDatabase: ../../evil");
        Files.writeString(folder.resolve("config.yml"), traversalConfig, StandardCharsets.UTF_8);

        IOException failure = assertThrows(IOException.class, () -> importIfNeeded(folder));

        assertTrue(failure.getMessage().contains("Invalid legacy database name"));
        assertArrayEquals(traversalConfig.getBytes(StandardCharsets.UTF_8),
            Files.readAllBytes(folder.resolve("config.yml")), "config must stay untouched for retry");
        assertFalse(Files.exists(folder.resolve("logincore.db")));
        assertFalse(Files.exists(folder.resolve("../../evil.db")), "nothing may be written outside the data folder");
        assertEquals(0, filesMatching(folder, ".legacy-"));
    }

    @Test
    void droppedKeyCountCountsOnlyLeavesUnderLegacyPrefixes() throws Exception {
        Path folder = temporaryDirectory.resolve("counts");
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("config.yml"),
            LEGACY_CONFIG.replace("MYSQL", "SQLITE"), StandardCharsets.UTF_8);

        LegacyAccountImport.ImportResult result = importIfNeeded(folder);

        assertTrue(result.imported());
        // DataSource.backend, DataSource.mySQLDatabase, DataSource.username, settings.foo, Security.password.
        assertEquals(5, result.droppedLegacyKeys());
    }

    @Test
    void legacyConfigIsNotImportedTwice() throws Exception {
        Path folder = temporaryDirectory.resolve("once");
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("config.yml"),
            LEGACY_CONFIG.replace("MYSQL", "SQLITE"), StandardCharsets.UTF_8);

        assertTrue(importIfNeeded(folder).imported());
        LegacyAccountImport.ImportResult second = importIfNeeded(folder);
        assertFalse(second.imported());
    }

    private LegacyAccountImport.ImportResult importIfNeeded(Path folder) throws IOException {
        try (InputStream defaults = Files.newInputStream(BUNDLED)) {
            return LegacyAccountImport.importIfNeeded(folder, defaults, LOGGER);
        }
    }

    private static long filesMatching(Path folder, String fragment) throws IOException {
        try (var stream = Files.list(folder)) {
            return stream.filter(path -> path.getFileName().toString().contains(fragment)).count();
        }
    }

    private static YamlConfiguration parse(Path file) throws IOException, InvalidConfigurationException {
        YamlConfiguration config = new YamlConfiguration();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            config.load(reader);
        }
        return config;
    }
}

package com.hizeric.logincore.config;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.logging.Logger;

/** One-time, enable-time conversion of an AuthMe-shaped config into a login-core config. */
public final class LegacyAccountImport {

    public record ImportResult(boolean imported, int droppedLegacyKeys, boolean databaseCopied, Path backup) {}

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private LegacyAccountImport() {
    }

    public static ImportResult importIfNeeded(Path dataFolder, InputStream bundledDefaults, Logger logger) throws IOException {
        Path configFile = dataFolder.resolve("config.yml");
        if (!Files.exists(configFile)) {
            return new ImportResult(false, 0, false, null);
        }

        YamlConfiguration disk = new YamlConfiguration();
        try (Reader reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            disk.load(reader);
        } catch (InvalidConfigurationException ex) {
            // ConfigUpdater owns recovery of unparseable files.
            return new ImportResult(false, 0, false, null);
        }

        int dropped = 0;
        for (String key : disk.getKeys(true)) {
            if (!disk.isConfigurationSection(key) && ConfigUpdater.isObsolete(key)) {
                dropped++;
            }
        }
        if (disk.get("config-version") != null || dropped == 0) {
            return new ImportResult(false, 0, false, null);
        }

        // Read the legacy pointers before anything is rewritten.
        String backend = disk.getString("DataSource.backend", "SQLITE");
        String databaseName = disk.getString("DataSource.mySQLDatabase", "authme");
        if (!isValidDatabaseName(databaseName)) {
            logger.severe("Invalid legacy database name: " + databaseName);
            throw new IOException("Invalid legacy database name: " + databaseName);
        }

        Path logincoreDb = dataFolder.resolve("logincore.db");
        boolean databaseCopied = false;
        if ("SQLITE".equalsIgnoreCase(backend)) {
            Path legacyDb = dataFolder.resolve(databaseName + ".db");
            Path normalizedFolder = dataFolder.toAbsolutePath().normalize();
            if (!legacyDb.toAbsolutePath().normalize().startsWith(normalizedFolder)) {
                logger.severe("Legacy database path escapes the data folder: " + databaseName);
                throw new IOException("Invalid legacy database name: " + databaseName);
            }
            if (!legacyDb.toAbsolutePath().normalize().equals(logincoreDb.toAbsolutePath().normalize())
                && Files.exists(legacyDb)) {
                if (Files.exists(logincoreDb)) {
                    logger.info("logincore.db already exists; legacy " + legacyDb.getFileName()
                        + " main file was not copied. Checking for missing legacy siblings from a partial import.");
                    copyMissingSiblings(legacyDb, logincoreDb, logger);
                } else {
                    Path logincoreWal = logincoreDb.resolveSibling(logincoreDb.getFileName() + "-wal");
                    Path logincoreShm = logincoreDb.resolveSibling(logincoreDb.getFileName() + "-shm");
                    try {
                        // Siblings first: the main file is the commit marker, so a crash before it stays retryable.
                        copySibling(legacyDb, logincoreDb, "-wal");
                        copySibling(legacyDb, logincoreDb, "-shm");
                        Files.copy(legacyDb, logincoreDb);
                        databaseCopied = true;
                        logger.info("Imported legacy SQLite database " + legacyDb.getFileName() + " as logincore.db.");
                    } catch (IOException ex) {
                        Files.deleteIfExists(logincoreDb);
                        Files.deleteIfExists(logincoreWal);
                        Files.deleteIfExists(logincoreShm);
                        logger.severe("Could not copy " + legacyDb + " to " + logincoreDb
                            + "; leaving config.yml untouched for retry: " + ex.getMessage());
                        throw ex;
                    }
                }
            }
        } else {
            // No data migration is possible for this backend; leave config.yml untouched
            // (ConfigUpdater still reconciles login-core keys) rather than overwriting it
            // with bundled defaults pointing at an empty SQLite database.
            logger.warning("Legacy backend '" + backend + "' is not SQLite; legacy import skipped, config left untouched.");
            return new ImportResult(false, 0, false, null);
        }

        String stamp = LocalDateTime.now().format(STAMP);
        Path backup = configFile.resolveSibling(configFile.getFileName() + ".legacy-" + stamp);
        ConfigUpdater.safeWrite(configFile, bundledDefaults.readAllBytes(), backup, logger);
        logger.info("Converted legacy config: " + dropped + " obsolete key(s) dropped; original saved as "
            + backup.getFileName() + ".");
        return new ImportResult(true, dropped, databaseCopied, backup);
    }

    // Partial-import recovery: finish copying siblings a crashed import missed, but never
    // overwrite a differing existing sibling — refuse loudly and leave the config untouched.
    private static void copyMissingSiblings(Path legacyDb, Path logincoreDb, Logger logger) throws IOException {
        for (String suffix : List.of("-wal", "-shm")) {
            Path source = legacyDb.resolveSibling(legacyDb.getFileName() + suffix);
            Path target = logincoreDb.resolveSibling(logincoreDb.getFileName() + suffix);
            if (!Files.exists(source)) {
                continue;
            }
            if (!Files.exists(target)) {
                try {
                    Files.copy(source, target);
                } catch (IOException ex) {
                    Files.deleteIfExists(target);
                    logger.severe("Could not copy missing legacy sibling " + source + " to " + target
                        + "; leaving config.yml untouched for retry: " + ex.getMessage());
                    throw ex;
                }
                logger.info("Copied missing legacy sibling " + source.getFileName() + " to " + target.getFileName()
                    + " (partial import recovery).");
            } else if (Files.mismatch(source, target) != -1L) {
                logger.severe("Legacy sibling " + source + " differs from existing " + target
                    + "; refusing to mark the import complete. Resolve manually — config.yml left untouched.");
                throw new IOException("Conflicting legacy WAL/SHM sibling: " + source.getFileName()
                    + " differs from existing " + target.getFileName());
            }
        }
    }

    private static void copySibling(Path legacyDb, Path logincoreDb, String suffix) throws IOException {
        Path source = legacyDb.resolveSibling(legacyDb.getFileName() + suffix);
        if (Files.exists(source)) {
            Files.copy(source, logincoreDb.resolveSibling(logincoreDb.getFileName() + suffix),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isValidDatabaseName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        if (name.contains("/") || name.contains("\\") || name.contains("..")) {
            return false;
        }
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9_.-]*")) {
            return false;
        }
        try {
            return Path.of(name).getFileName().toString().equals(name);
        } catch (InvalidPathException ex) {
            return false;
        }
    }
}

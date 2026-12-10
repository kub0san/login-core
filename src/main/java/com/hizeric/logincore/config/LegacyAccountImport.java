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
                    logger.info("logincore.db already exists; legacy " + legacyDb.getFileName() + " was not copied.");
                } else {
                    Path logincoreWal = logincoreDb.resolveSibling(logincoreDb.getFileName() + "-wal");
                    Path logincoreShm = logincoreDb.resolveSibling(logincoreDb.getFileName() + "-shm");
                    try {
                        Files.copy(legacyDb, logincoreDb);
                        copySibling(legacyDb, logincoreDb, "-wal");
                        copySibling(legacyDb, logincoreDb, "-shm");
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

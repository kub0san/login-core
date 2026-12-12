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
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigUpdaterTest {

    private static final Path BUNDLED = Path.of("src", "main", "resources", "config.yml");
    private static final Logger LOGGER = Logger.getLogger(ConfigUpdaterTest.class.getName());

    @TempDir
    Path temporaryDirectory;

    @Test
    void freshExtractCopiesBundledBytesVerbatim() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        ConfigUpdater.UpdateResult result = reconcile(config);

        assertTrue(result.changed());
        assertArrayEquals(Files.readAllBytes(BUNDLED), Files.readAllBytes(config));
        assertTrue(backups(config).isEmpty(), "fresh extract takes no backup");
        assertEquals(2, parse(config).getInt("config-version"));
    }

    @Test
    void missingKeyIsAdded() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        Files.writeString(config, "config-version: 1\nmode: ENFORCE\n", StandardCharsets.UTF_8);

        ConfigUpdater.UpdateResult result = reconcile(config);

        assertTrue(result.changed());
        assertTrue(result.added() >= 1, "bundled leaves should be filled in");
        YamlConfiguration yaml = parse(config);
        assertEquals(BUNDLED_DEFAULT.get("debug"), yaml.get("debug"));
        assertEquals("https://sessionserver.mojang.com/session/minecraft/hasJoined",
            yaml.getString("mojang.session-url"));
        assertEquals("ENFORCE", yaml.getString("mode"));
        assertFalse(yaml.contains("on-lookup-failure"),
            "on-lookup-failure is no longer a shipped key and must not be re-added");
    }

    @Test
    void obsoleteLeafIsRemoved() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        Files.writeString(config, """
            config-version: 1
            mode: SHADOW
            DataSource:
              backend: SQLITE
              mySQLDatabase: authme
            settings:
              foo: bar
            Security:
              password: secret
            """, StandardCharsets.UTF_8);

        ConfigUpdater.UpdateResult result = reconcile(config);

        assertEquals(4, result.removed());
        YamlConfiguration yaml = parse(config);
        assertFalse(yaml.contains("DataSource.backend"));
        assertFalse(yaml.contains("DataSource.mySQLDatabase"));
        assertFalse(yaml.contains("settings.foo"));
        assertFalse(yaml.contains("Security.password"));
        assertEquals("SHADOW", yaml.getString("mode"));
    }

    @Test
    void adminValueIsPreserved() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        Files.writeString(config, """
            config-version: 1
            mode: SHADOW
            custom:
              admin-note: keep-me
            """, StandardCharsets.UTF_8);

        reconcile(config);

        YamlConfiguration yaml = parse(config);
        assertEquals("SHADOW", yaml.getString("mode"));
        assertEquals("keep-me", yaml.getString("custom.admin-note"));
    }

    @Test
    void obsoleteOnLookupFailureIsRemoved() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        Files.writeString(config, """
            config-version: 1
            mode: SHADOW
            on-lookup-failure: ALLOW
            custom:
              admin-note: keep-me
            """, StandardCharsets.UTF_8);

        ConfigUpdater.UpdateResult result = reconcile(config);

        assertTrue(result.removed() >= 1, "on-lookup-failure must be pruned as obsolete");
        YamlConfiguration yaml = parse(config);
        assertFalse(yaml.contains("on-lookup-failure"),
            "dead ALLOW/DENY key is pruned; UNKNOWN lookups are always denied");
        assertEquals("SHADOW", yaml.getString("mode"));
        assertEquals("keep-me", yaml.getString("custom.admin-note"));
    }

    @Test
    void currentConfigIsNoOp() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        byte[] bundled = Files.readAllBytes(BUNDLED);
        Files.write(config, bundled);

        ConfigUpdater.UpdateResult result = reconcile(config);

        assertFalse(result.changed());
        assertEquals(0, result.added());
        assertEquals(0, result.removed());
        assertArrayEquals(bundled, Files.readAllBytes(config));
        assertTrue(backups(config).isEmpty(), "no-change reconcile must not rewrite or back up");
    }

    @Test
    void commentsAndCustomValuesSurviveTextMerge() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        Files.writeString(config, """
            # LoginCore operator config -- do not remove
            config-version: 1 # bumped by plugin updates
            mode: SHADOW # operator choice
            on-lookup-failure: ALLOW # legacy toggle (pruned)
            # keep this note
            custom:
              admin-note: keep-me
            login:
              timeout: 45s # operator timeout
              # a login comment
              max-failures: 9
            backups:
              keep: 2
            """, StandardCharsets.UTF_8);

        ConfigUpdater.UpdateResult result = reconcile(config);

        assertTrue(result.changed());
        String text = Files.readString(config, StandardCharsets.UTF_8);
        assertTrue(text.contains("# LoginCore operator config -- do not remove"), text);
        assertTrue(text.contains("config-version: 2 # bumped by plugin updates"),
            "stamp updated in place, trailing comment preserved:\n" + text);
        assertTrue(text.contains("mode: SHADOW # operator choice"), text);
        assertFalse(text.contains("on-lookup-failure"), "obsolete leaf line removed:\n" + text);
        assertTrue(text.contains("# keep this note"), text);
        assertTrue(text.contains("admin-note: keep-me"), text);
        assertTrue(text.contains("# a login comment"), text);
        assertTrue(text.contains("max-failures: 9"), text);
        assertTrue(text.contains("When false, /register is refused"),
            "bundled comment copied for an added key:\n" + text);
        int loginHeader = text.indexOf("login:");
        assertTrue(loginHeader >= 0, text);
        int failureWindow = text.indexOf("failure-window:");
        assertTrue(failureWindow > loginHeader, "added key lands inside its section:\n" + text);
        assertTrue(failureWindow < text.indexOf("backups:"), "added key before next section:\n" + text);
        assertTrue(text.indexOf("admin-note") < text.indexOf("login:"), "ordering preserved:\n" + text);

        YamlConfiguration yaml = parse(config);
        assertEquals("SHADOW", yaml.getString("mode"));
        assertEquals("45s", yaml.getString("login.timeout"));
        assertEquals(9, yaml.getInt("login.max-failures"));
        assertEquals("60s", yaml.getString("login.failure-window"));
        assertTrue(yaml.getBoolean("registration.enabled"));
        assertEquals(2, yaml.getInt("backups.keep"));
        assertEquals("keep-me", yaml.getString("custom.admin-note"));
        assertTrue(result.removed() >= 1);
    }

    @Test
    void twoSequentialUpdatesKeepTwoTimestampedBackups() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        String original = "config-version: 1\nmode: ENFORCE\n";
        Files.writeString(config, original, StandardCharsets.UTF_8);

        reconcile(config);
        Files.writeString(config, "on-lookup-failure: ALLOW\n", StandardCharsets.UTF_8,
            StandardOpenOption.APPEND);
        String beforeSecond = Files.readString(config, StandardCharsets.UTF_8);

        reconcile(config);

        List<Path> found = backups(config);
        assertEquals(2, found.size(), "two updates -> two backups: " + found);
        List<String> contents = new ArrayList<>();
        for (Path backup : found) {
            contents.add(Files.readString(backup, StandardCharsets.UTF_8));
        }
        assertTrue(contents.contains(original), "first backup is the pre-first-update file: " + contents);
        assertTrue(contents.contains(beforeSecond), "second backup is the pre-second-update file: " + contents);
        assertFalse(parse(config).contains("on-lookup-failure"));
    }

    @Test
    void backupsPrunedToKeepFromConfig() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        Files.writeString(config, "config-version: 1\nmode: ENFORCE\nbackups:\n  keep: 2\n",
            StandardCharsets.UTF_8);
        List<String> preUpdate = new ArrayList<>();

        for (int update = 0; update < 4; update++) {
            if (update > 0) {
                Files.writeString(config, "on-lookup-failure: ALLOW\n", StandardCharsets.UTF_8,
                    StandardOpenOption.APPEND);
            }
            preUpdate.add(Files.readString(config, StandardCharsets.UTF_8));
            reconcile(config);
            assertTrue(backups(config).size() <= 2,
                "after update " + (update + 1) + " backups=" + backups(config));
        }

        List<Path> found = backups(config);
        assertEquals(2, found.size());
        List<String> contents = new ArrayList<>();
        for (Path backup : found) {
            contents.add(Files.readString(backup, StandardCharsets.UTF_8));
        }
        assertTrue(contents.contains(preUpdate.get(3)), String.valueOf(contents));
        assertTrue(contents.contains(preUpdate.get(2)), String.valueOf(contents));
        assertFalse(contents.contains(preUpdate.get(0)), "oldest generations pruned: " + contents);
    }

    @Test
    void flowStyleSectionAbortsUpdateLeavingOriginalIntact() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        String original = "config-version: 1\nmode: ENFORCE\nlogin: {timeout: 60s, max-failures: 5}\n";
        Files.writeString(config, original, StandardCharsets.UTF_8);

        ConfigUpdater.UpdateResult result = reconcile(config);

        assertFalse(result.changed(), "unspliceable parent section aborts the update");
        assertEquals(original, Files.readString(config, StandardCharsets.UTF_8));
        assertTrue(backups(config).isEmpty());
    }

    @Test
    void unparseableConfigRecoversFromBundled() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        String broken = "mode: [unclosed\n";
        Files.writeString(config, broken, StandardCharsets.UTF_8);

        ConfigUpdater.UpdateResult result = reconcile(config);

        assertTrue(result.changed());
        List<Path> found = backups(config);
        assertEquals(1, found.size(), "recovery keeps a timestamped backup: " + found);
        assertEquals(broken, Files.readString(found.get(0), StandardCharsets.UTF_8));
        YamlConfiguration yaml = parse(config);
        assertEquals(2, yaml.getInt("config-version"));
        assertNotNull(yaml.getString("mojang.lookup-url"));
        assertEquals("ENFORCE", yaml.getString("mode"));
    }

    @Test
    void oldV1ConfigGainsNewKeysAndKeepsValues() throws Exception {
        Path config = temporaryDirectory.resolve("config.yml");
        Files.writeString(config, """
            config-version: 1
            mode: SHADOW
            login:
              timeout: 45s
            restrictions:
              cancel-teleport-events: false
            """, StandardCharsets.UTF_8);

        reconcile(config);

        YamlConfiguration yaml = parse(config);
        assertEquals(2, yaml.getInt("config-version"));
        assertEquals("SHADOW", yaml.getString("mode"), "existing values are kept");
        assertEquals("45s", yaml.getString("login.timeout"), "existing values are kept");
        assertFalse(yaml.getBoolean("restrictions.cancel-teleport-events"),
            "existing restrictions keys keep working");
        assertTrue(yaml.getBoolean("registration.enabled"));
        assertEquals(List.of("password", "123456", "qwerty"), yaml.getStringList("passwords.forbidden"));
        assertEquals("60s", yaml.getString("login.failure-window"));
        assertEquals(5, yaml.getInt("backups.keep"));
        assertTrue(yaml.contains("restrictions.allow-chat"));
        assertEquals("en", yaml.getString("messages.language"));
    }

    private ConfigUpdater.UpdateResult reconcile(Path config) throws IOException {
        try (InputStream defaults = Files.newInputStream(BUNDLED)) {
            return ConfigUpdater.reconcile(config, defaults, LOGGER);
        }
    }

    private static List<Path> backups(Path config) throws IOException {
        try (Stream<Path> stream = Files.list(config.toAbsolutePath().getParent())) {
            return stream.filter(path -> path.getFileName().toString().startsWith("config.yml.backup-"))
                .sorted().toList();
        }
    }

    private static final YamlConfiguration BUNDLED_DEFAULT;

    static {
        try {
            BUNDLED_DEFAULT = parse(BUNDLED);
        } catch (Exception ex) {
            throw new ExceptionInInitializerError(ex);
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

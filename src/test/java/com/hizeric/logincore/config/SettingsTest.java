package com.hizeric.logincore.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsTest {

    private static final Path BUNDLED = Path.of("src", "main", "resources", "config.yml");
    private static final Logger LOGGER = Logger.getLogger(SettingsTest.class.getName());

    @TempDir
    Path temporaryDirectory;

    @Test
    void shippedDefaultsPreserveHistoricalBehaviour() throws Exception {
        Settings settings = Settings.from(bundled(), null, LOGGER);

        assertEquals("ENFORCE", settings.mode());
        assertEquals(6, settings.passwords().minLength());
        assertEquals(72, settings.passwords().maxLength());
        assertEquals(List.of("password", "123456", "qwerty"), settings.passwords().forbidden());
        assertEquals(Duration.ofSeconds(60), settings.login().timeout());
        assertEquals(5, settings.login().maxFailures());
        assertEquals(Duration.ofSeconds(60), settings.login().failureWindow());
        assertEquals(Settings.OnMaxFailures.KICK, settings.login().onMaxFailures());
        assertTrue(settings.registration().enabled());
        assertEquals(0, settings.registration().maxPerIp());
        assertFalse(settings.registration().requireConfirm());
        assertFalse(settings.restrictions().allowChat());
        assertFalse(settings.restrictions().allowMove());
        assertEquals(java.util.Set.of("login", "register", "claim"),
            settings.restrictions().allowCommands());
        assertFalse(settings.restrictions().hideJoinQuit(), "join/quit were historically broadcast");
        assertTrue(settings.restrictions().hideChat());
        assertFalse(settings.restrictions().allowTeleportWhenUnauth());
        assertTrue(settings.restrictions().cancelTeleportEvents());
        assertEquals(5, settings.backupsKeep());
        assertEquals("en", settings.messagesLanguage());
    }

    @Test
    void invalidRegexAndBoundsFailValidation() throws Exception {
        YamlConfiguration badRegex = bundled();
        badRegex.set("passwords.regex", "[unclosed");
        assertThrows(IllegalArgumentException.class, () -> Settings.from(badRegex, null, LOGGER));

        YamlConfiguration badBounds = bundled();
        badBounds.set("passwords.min-length", 10);
        badBounds.set("passwords.max-length", 5);
        assertThrows(IllegalArgumentException.class, () -> Settings.from(badBounds, null, LOGGER));

        YamlConfiguration badFailures = bundled();
        badFailures.set("login.max-failures", 0);
        assertThrows(IllegalArgumentException.class, () -> Settings.from(badFailures, null, LOGGER));

        YamlConfiguration badBackups = bundled();
        badBackups.set("backups.keep", -1);
        assertThrows(IllegalArgumentException.class, () -> Settings.from(badBackups, null, LOGGER));
    }

    @Test
    void mojangThrottleAndRateLimitNumericsRejectNonPositiveValuesByKey() throws Exception {
        Object[][] cases = {
            {"mojang.global-lookups-per-10min", 0},
            {"mojang.global-lookups-per-10min", -1},
            {"throttle.per-ip-new-names-per-minute", 0},
            {"throttle.per-ip-new-names-per-minute", -5},
            {"throttle.max-pending-handshakes-per-ip", 0},
            {"throttle.max-pending-handshakes-per-ip", -2},
            {"rate-limit.ip-attempts-per-minute", 0},
            {"rate-limit.ip-attempts-per-minute", -1},
            {"rate-limit.cleanup-interval-seconds", 0},
            {"rate-limit.cleanup-interval-seconds", -30},
            {"handshake-timeout-seconds", 0},
            {"handshake-timeout-seconds", -1},
        };
        for (Object[] c : cases) {
            String key = (String) c[0];
            Object value = c[1];
            YamlConfiguration bad = bundled();
            bad.set(key, value);
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> Settings.from(bad, null, LOGGER), key + "=" + value);
            assertTrue(ex.getMessage().contains(key),
                "message must name " + key + ": " + ex.getMessage());
            assertTrue(ex.getMessage().contains(String.valueOf(value)),
                "message must name rejected value for " + key + ": " + ex.getMessage());
        }
    }

    @Test
    void pearlMaxAgeRejectsNonPositiveValuesByKey() throws Exception {
        for (int value : new int[]{0, -24}) {
            YamlConfiguration bad = bundled();
            bad.set("persistence.ender-pearls.max-age-hours", value);
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> Settings.from(bad, null, LOGGER), "max-age-hours=" + value);
            assertTrue(ex.getMessage().contains("persistence.ender-pearls.max-age-hours"),
                ex.getMessage());
            assertTrue(ex.getMessage().contains(String.valueOf(value)), ex.getMessage());
        }
    }

    @Test
    void lookupUrlsRequireHttpsByKey() throws Exception {
        YamlConfiguration badLookup = bundled();
        badLookup.set("mojang.lookup-url", "http://api.minecraftservices.com/minecraft/profile/lookup/name/%s");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> Settings.from(badLookup, null, LOGGER));
        assertTrue(ex.getMessage().contains("mojang.lookup-url"), ex.getMessage());
        assertTrue(ex.getMessage().contains("https"), ex.getMessage());

        YamlConfiguration badFallback = bundled();
        badFallback.set("mojang.lookup-fallback-url", "http://api.mojang.com/users/profiles/minecraft/%s");
        ex = assertThrows(IllegalArgumentException.class,
            () -> Settings.from(badFallback, null, LOGGER));
        assertTrue(ex.getMessage().contains("mojang.lookup-fallback-url"), ex.getMessage());
        assertTrue(ex.getMessage().contains("https"), ex.getMessage());
    }

    @Test
    void tempbanFallsBackToKickAtBuildTime() throws Exception {
        YamlConfiguration config = bundled();
        config.set("login.on-max-failures", "TEMPBAN");
        assertEquals(Settings.OnMaxFailures.KICK,
            Settings.from(config, null, LOGGER).login().onMaxFailures());
    }

    @Test
    void reloadableChangesProduceNoRestartOnlyDiffButModeDoes() throws Exception {
        Settings current = Settings.from(bundled(), null, LOGGER);

        YamlConfiguration reloadable = bundled();
        reloadable.set("login.timeout", "30s");
        reloadable.set("login.max-failures", 3);
        reloadable.set("passwords.min-length", 8);
        reloadable.set("registration.enabled", false);
        Settings reloaded = Settings.from(reloadable, null, LOGGER);
        assertTrue(Settings.restartOnlyChanges(current, reloaded).isEmpty(),
            Settings.restartOnlyChanges(current, reloaded).toString());
        assertEquals(Duration.ofSeconds(30), reloaded.login().timeout());
        assertEquals(3, reloaded.login().maxFailures());

        YamlConfiguration restartOnly = bundled();
        restartOnly.set("mode", "SHADOW");
        restartOnly.set("bedrock.trusted-addresses", List.of("10.0.0.1"));
        List<String> changed = Settings.restartOnlyChanges(current,
            Settings.from(restartOnly, null, LOGGER));
        assertTrue(changed.contains("mode"), changed.toString());
        assertTrue(changed.contains("bedrock.trusted-addresses"), changed.toString());
    }

    @Test
    void languageOverridesWinAndMissingKeysFallBackInline() throws Exception {
        Path messages = temporaryDirectory.resolve("messages");
        Files.createDirectories(messages);
        Files.writeString(messages.resolve("de.yml"),
            "throttled: \"<red>DE: zu viele Versuche.\"\n", StandardCharsets.UTF_8);
        YamlConfiguration config = bundled();
        config.set("messages.language", "de");

        Settings settings = Settings.from(config, temporaryDirectory, LOGGER);

        assertEquals("<red>DE: zu viele Versuche.", settings.message("throttled"));
        assertTrue(settings.message("invalid-name").contains("username is invalid"),
            "missing override keys fall back to the inline shipped strings");
    }

    private static YamlConfiguration bundled() throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        try (Reader reader = Files.newBufferedReader(BUNDLED, StandardCharsets.UTF_8)) {
            config.load(reader);
        }
        return config;
    }
}

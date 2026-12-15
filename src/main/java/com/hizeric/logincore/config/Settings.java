package com.hizeric.logincore.config;

import com.hizeric.logincore.bedrock.BedrockSettings;
import com.hizeric.logincore.session.SessionSettings;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Immutable snapshot of the whole {@code config.yml}, built once on the main thread at startup
 * (and on {@code /logincore reload}). Worker/Netty threads must never read
 * {@code FileConfiguration} directly; reloadable components read {@link LoginCore#getSettings()}
 * at use-time through a supplier, restart-only components keep the instance they were
 * constructed with.
 *
 * <p>Restart-only keys (a reload changing any of them is refused wholesale):
 * {@code mode}, {@code existing-account-policy}, {@code use-premium-uuid},
 * {@code stable-offline-uuid}, {@code migration-enabled}, {@code cookie-enabled}, {@code debug},
 * {@code handshake-timeout-seconds}, {@code security.bcrypt-threads} (pool sized at startup),
 * {@code security.cookie-ttl}, all {@code mojang.*} URLs/limits (client built once),
 * {@code throttle.*} and {@code rate-limit.*} (budgets built once), all {@code bedrock.*}
 * (listener built once with the snapshot), all {@code session.*} (store/service wiring built
 * once), {@code persistence.ender-pearls.*}, and {@code messages.*} overrides/language
 * (kick-message maps are snapshotted by the handshake listeners at construction).
 * The SQLite path has no config key and is always restart-only.
 *
 * <p>Reloadable keys: {@code registration.*}, {@code passwords.*}, {@code login.*},
 * {@code restrictions.*}, {@code backups.keep}.
 */
public record Settings(
    String mode,
    String existingAccountPolicy,
    boolean usePremiumUuid,
    boolean stableOfflineUuid,
    boolean migrationConfigured,
    boolean cookieEnabled,
    boolean debug,
    int handshakeTimeoutSeconds,
    int bcryptThreads,
    Duration cookieTtl,
    String mojangLookupUrl,
    String mojangLookupFallbackUrl,
    String mojangSessionUrl,
    int mojangGlobalLookupsPer10Min,
    int throttlePerIpNewNamesPerMinute,
    int throttleMaxPendingHandshakesPerIp,
    int rateLimitIpAttemptsPerMinute,
    long rateLimitCleanupSeconds,
    BedrockSettings bedrock,
    SessionSettings session,
    boolean enderPearlsEnabled,
    String enderPearlRestoreTiming,
    int enderPearlMaxAgeHours,
    boolean enderPearlPersistAcrossRestarts,
    RegistrationSettings registration,
    PasswordSettings passwords,
    LoginSettings login,
    RestrictionsSettings restrictions,
    int backupsKeep,
    String messagesLanguage,
    Map<String, String> inlineMessages,
    Map<String, String> messageOverrides
) {

    /** Kick-message keys that {@code messages/<language>.yml} may override. */
    public static final List<String> MESSAGE_KEYS = List.of(
        "invalid-name", "name-reserved", "verify-failed", "lookup-unavailable",
        "account-conflict", "identity-conflict", "throttled", "version-unsupported");

    public record RegistrationSettings(boolean enabled, int maxPerIp, boolean requireConfirm,
                                       boolean allowUnregister) {
    }

    /** Lengths are UTF-8 byte counts (BCrypt truncates at 72 bytes), matching today's policy. */
    public record PasswordSettings(int minLength, int maxLength, List<String> forbidden, String regex) {
        public PasswordSettings {
            List<String> lowered = new ArrayList<>();
            if (forbidden != null) {
                for (String entry : forbidden) {
                    if (entry != null && !entry.isBlank()) {
                        lowered.add(entry.toLowerCase(Locale.ROOT));
                    }
                }
            }
            forbidden = List.copyOf(lowered);
            regex = regex == null ? "" : regex;
        }
    }

    public enum OnMaxFailures { KICK, TEMPBAN }

    public record LoginSettings(Duration timeout, int maxFailures, Duration failureWindow,
                                OnMaxFailures onMaxFailures, Duration tempbanDuration) {
    }

    public record RestrictionsSettings(boolean allowChat, boolean allowMove, Set<String> allowCommands,
                                       boolean hideJoinQuit, boolean hideChat,
                                       boolean allowTeleportWhenUnauth, boolean cancelTeleportEvents,
                                       boolean allowEnderPearlTeleport) {
        public RestrictionsSettings {
            Set<String> normalized = new LinkedHashSet<>();
            if (allowCommands != null) {
                for (String command : allowCommands) {
                    if (command != null && !command.isBlank()) {
                        String label = command.trim().toLowerCase(Locale.ROOT);
                        if (label.startsWith("/")) {
                            label = label.substring(1);
                        }
                        int colon = label.indexOf(':');
                        if (colon >= 0) {
                            label = label.substring(colon + 1);
                        }
                        if (!label.isBlank()) {
                            normalized.add(label);
                        }
                    }
                }
            }
            allowCommands = Set.copyOf(normalized);
        }
    }

    public Settings {
        inlineMessages = inlineMessages == null ? Map.of() : Map.copyOf(inlineMessages);
        messageOverrides = messageOverrides == null ? Map.of() : Map.copyOf(messageOverrides);
        bedrock = bedrock != null ? bedrock : BedrockSettings.disabled();
        session = session != null ? session : SessionSettings.disabled();
    }

    /** Effective premium-rename migration: needs both flags (eviction without a cookie strands accounts). */
    public boolean migrationEnabled() {
        return migrationConfigured && cookieEnabled;
    }

    /** Override ({@code messages/<language>.yml}) wins over the inline {@code config.yml} value. */
    public String message(String key) {
        String override = messageOverrides.get(key);
        return override != null ? override : inlineMessages.get(key);
    }

    /** Pre-Phase-D behaviour; used by test seams that build components without a config file. */
    public static Settings defaults() {
        return new Settings("ENFORCE", "REQUIRE_PASSWORD_ONCE", true, true, true, true, false, 10, 2,
            Duration.ofDays(7),
            "https://api.minecraftservices.com/minecraft/profile/lookup/name/%s",
            "https://api.mojang.com/users/profiles/minecraft/%s",
            "https://sessionserver.mojang.com/session/minecraft/hasJoined", 400, 5, 2, 20, 300,
            BedrockSettings.disabled(), SessionSettings.disabled(),
            true, "ON_POST_AUTH", 168, true,
            new RegistrationSettings(true, 0, false, false),
            new PasswordSettings(6, 72, List.of(), ""),
            new LoginSettings(Duration.ofSeconds(60), 5, Duration.ofSeconds(60),
                OnMaxFailures.KICK, Duration.ofMinutes(10)),
            new RestrictionsSettings(false, false, Set.of("login", "register", "claim"),
                false, true, false, true, false),
            5, "en", Map.of(), Map.of());
    }

    /**
     * Builds and validates a snapshot from the live config (main thread only).
     *
     * @throws IllegalArgumentException on any invalid value (startup/reload refuse it)
     */
    public static Settings from(FileConfiguration config, Path dataFolder, Logger logger) {
        String mode = config.getString("mode", "ENFORCE");
        if (!"ENFORCE".equalsIgnoreCase(mode) && !"SHADOW".equalsIgnoreCase(mode)) {
            throw new IllegalArgumentException("Invalid mode '" + mode + "'. Expected ENFORCE or SHADOW.");
        }
        String lookupFailure = config.getString("on-lookup-failure", "DENY");
        if (!com.hizeric.logincore.LoginCore.validLookupFailurePolicy(lookupFailure)) {
            throw new IllegalArgumentException("Invalid on-lookup-failure value '" + lookupFailure
                + "'. Expected ALLOW or DENY.");
        }
        if ("ALLOW".equalsIgnoreCase(lookupFailure) && logger != null) {
            logger.warning("on-lookup-failure: ALLOW is deprecated and ignored; UNKNOWN lookups are denied.");
        }
        int bcryptThreads = config.getInt("security.bcrypt-threads", 2);
        if (bcryptThreads < 1) {
            throw new IllegalArgumentException("Invalid security.bcrypt-threads value '" + bcryptThreads
                + "'. Expected >= 1.");
        }
        String policy = config.getString("existing-account-policy", "REQUIRE_PASSWORD_ONCE");
        if (!com.hizeric.logincore.LoginCore.validExistingAccountPolicy(policy)) {
            throw new IllegalArgumentException("Invalid existing-account-policy value '" + policy + "'.");
        }
        boolean cookieEnabled = config.getBoolean("cookie-enabled", true);
        boolean migrationConfigured = config.getBoolean("migration-enabled", true);
        if (migrationConfigured && !cookieEnabled && logger != null) {
            logger.warning("migration-enabled requires cookie-enabled: premium-rename migration is disabled.");
        }
        String lookupUrl = config.getString("mojang.lookup-url");
        String fallbackUrl = config.getString("mojang.lookup-fallback-url");
        String sessionUrl = config.getString("mojang.session-url");
        for (Map.Entry<String, String> url : Map.of(
                "mojang.lookup-url", lookupUrl == null ? "" : lookupUrl,
                "mojang.lookup-fallback-url", fallbackUrl == null ? "" : fallbackUrl,
                "mojang.session-url", sessionUrl == null ? "" : sessionUrl).entrySet()) {
            if (url.getValue().isBlank()) {
                throw new IllegalArgumentException("Missing required configuration value: " + url.getKey());
            }
        }
        if (!com.hizeric.logincore.LoginCore.validSessionUrl(lookupUrl)) {
            throw new IllegalArgumentException("Invalid mojang.lookup-url value '" + lookupUrl
                + "'. Expected an https:// URL with exactly one %s placeholder.");
        }
        if (!com.hizeric.logincore.LoginCore.validLookupTemplate(lookupUrl)) {
            throw new IllegalArgumentException("Invalid mojang.lookup-url value '" + lookupUrl
                + "'. Expected exactly one %s placeholder and no other % characters.");
        }
        if (!com.hizeric.logincore.LoginCore.validSessionUrl(fallbackUrl)) {
            throw new IllegalArgumentException("Invalid mojang.lookup-fallback-url value '" + fallbackUrl
                + "'. Expected an https:// URL with exactly one %s placeholder.");
        }
        if (!com.hizeric.logincore.LoginCore.validLookupTemplate(fallbackUrl)) {
            throw new IllegalArgumentException("Invalid mojang.lookup-fallback-url value '" + fallbackUrl
                + "'. Expected exactly one %s placeholder and no other % characters.");
        }
        if (!com.hizeric.logincore.LoginCore.validSessionUrl(sessionUrl)) {
            throw new IllegalArgumentException("Invalid mojang.session-url value '" + sessionUrl
                + "'. Expected an https:// URL.");
        }

        int handshakeTimeoutSeconds = config.getInt("handshake-timeout-seconds", 10);
        if (handshakeTimeoutSeconds < 1) {
            throw new IllegalArgumentException("Invalid handshake-timeout-seconds value '"
                + handshakeTimeoutSeconds + "'. Expected >= 1.");
        }
        int globalLookupsPer10Min = config.getInt("mojang.global-lookups-per-10min", 400);
        if (globalLookupsPer10Min < 1) {
            throw new IllegalArgumentException("Invalid mojang.global-lookups-per-10min value '"
                + globalLookupsPer10Min + "'. Expected >= 1.");
        }
        int perIpNewNamesPerMinute = config.getInt("throttle.per-ip-new-names-per-minute", 5);
        if (perIpNewNamesPerMinute < 1) {
            throw new IllegalArgumentException("Invalid throttle.per-ip-new-names-per-minute value '"
                + perIpNewNamesPerMinute + "'. Expected >= 1.");
        }
        int maxPendingHandshakesPerIp = config.getInt("throttle.max-pending-handshakes-per-ip", 2);
        if (maxPendingHandshakesPerIp < 1) {
            throw new IllegalArgumentException("Invalid throttle.max-pending-handshakes-per-ip value '"
                + maxPendingHandshakesPerIp + "'. Expected >= 1.");
        }
        int ipAttemptsPerMinute = config.getInt("rate-limit.ip-attempts-per-minute", 20);
        if (ipAttemptsPerMinute < 1) {
            throw new IllegalArgumentException("Invalid rate-limit.ip-attempts-per-minute value '"
                + ipAttemptsPerMinute + "'. Expected >= 1.");
        }
        long cleanupIntervalSeconds = config.getLong("rate-limit.cleanup-interval-seconds", 300);
        if (cleanupIntervalSeconds < 1) {
            throw new IllegalArgumentException("Invalid rate-limit.cleanup-interval-seconds value '"
                + cleanupIntervalSeconds + "'. Expected >= 1.");
        }

        ConfigurationSection bedrockSection = config.getConfigurationSection("bedrock");
        List<String> trusted = bedrockSection != null && bedrockSection.contains("trusted-addresses")
            ? bedrockSection.getStringList("trusted-addresses") : List.of("127.0.0.1", "::1");
        BedrockSettings bedrock = BedrockSettings.from(
            bedrockSection != null && bedrockSection.getBoolean("enabled", false),
            bedrockSection == null ? "PASSWORD" : bedrockSection.getString("auth-mode", "PASSWORD"),
            bedrockSection == null || bedrockSection.getBoolean("linked-only", true),
            trusted,
            bedrockSection == null || bedrockSection.getBoolean("forms", true),
            bedrockSection == null ? 5 : bedrockSection.getInt("reshow-limit", 5),
            logger);
        SessionSettings session = SessionSettings.from(config.getConfigurationSection("session"), logger);

        ConfigurationSection reg = config.getConfigurationSection("registration");
        boolean requireConfirm = reg != null && reg.getBoolean("require-confirm", false);
        if (requireConfirm && logger != null) {
            logger.warning("registration.require-confirm is not supported in this build (no confirm "
                + "flow exists); the setting is ignored.");
        }
        int maxPerIp = reg == null ? 0 : reg.getInt("max-per-ip", 0);
        if (maxPerIp < 0) {
            throw new IllegalArgumentException("Invalid registration.max-per-ip value '" + maxPerIp
                + "'. Expected >= 0.");
        }
        RegistrationSettings registration = new RegistrationSettings(
            reg == null || reg.getBoolean("enabled", true), maxPerIp, requireConfirm,
            reg != null && reg.getBoolean("allow-unregister", false));

        ConfigurationSection pw = config.getConfigurationSection("passwords");
        int minLength = pw == null ? 6 : pw.getInt("min-length", 6);
        int maxLength = pw == null ? 72 : pw.getInt("max-length", 72);
        if (minLength < 1 || maxLength < minLength || maxLength > 72) {
            throw new IllegalArgumentException("Invalid passwords length bounds min-length=" + minLength
                + ", max-length=" + maxLength + ". Expected 1 <= min <= max <= 72 (BCrypt byte limit).");
        }
        List<String> forbidden = pw != null && pw.contains("forbidden")
            ? pw.getStringList("forbidden") : List.of("password", "123456", "qwerty");
        String regex = pw == null ? "" : pw.getString("regex", "");
        if (regex == null) {
            regex = "";
        }
        if (!regex.isEmpty()) {
            try {
                Pattern.compile(regex);
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException("Invalid passwords.regex '" + regex + "': " + ex.getMessage());
            }
        }
        PasswordSettings passwords = new PasswordSettings(minLength, maxLength, forbidden, regex);

        ConfigurationSection loginSection = config.getConfigurationSection("login");
        int maxFailures = loginSection == null ? 5 : loginSection.getInt("max-failures", 5);
        if (maxFailures < 1) {
            throw new IllegalArgumentException("Invalid login.max-failures value '" + maxFailures
                + "'. Expected >= 1.");
        }
        String onMaxRaw = loginSection == null ? "KICK" : loginSection.getString("on-max-failures", "KICK");
        OnMaxFailures onMax;
        try {
            onMax = OnMaxFailures.valueOf((onMaxRaw == null ? "KICK" : onMaxRaw).trim()
                .toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid login.on-max-failures value '" + onMaxRaw
                + "'. Expected KICK or TEMPBAN.");
        }
        if (onMax == OnMaxFailures.TEMPBAN) {
            // No ban infrastructure exists to reuse in this build; refuse to invent one silently.
            if (logger != null) {
                logger.warning("login.on-max-failures: TEMPBAN is unavailable in this build "
                    + "(no ban storage); falling back to KICK behaviour.");
            }
            onMax = OnMaxFailures.KICK;
        }
        LoginSettings login = new LoginSettings(
            SessionSettings.parseDuration(loginSection == null ? null : loginSection.getString("timeout"),
                Duration.ofSeconds(60), logger),
            maxFailures,
            SessionSettings.parseDuration(
                loginSection == null ? null : loginSection.getString("failure-window"),
                Duration.ofSeconds(60), logger),
            onMax,
            SessionSettings.parseDuration(
                loginSection == null ? null : loginSection.getString("tempban-duration"),
                Duration.ofMinutes(10), logger));

        ConfigurationSection restrictions = config.getConfigurationSection("restrictions");
        Set<String> allowCommands = restrictions != null && restrictions.contains("allow-commands")
            ? new LinkedHashSet<>(restrictions.getStringList("allow-commands"))
            : Set.of("login", "register", "claim");
        RestrictionsSettings restrictionsSettings = new RestrictionsSettings(
            restrictions != null && restrictions.getBoolean("allow-chat", false),
            restrictions != null && restrictions.getBoolean("allow-move", false),
            allowCommands,
            // Today's behaviour broadcasts join/quit messages, so the shipped default is false.
            restrictions != null && restrictions.getBoolean("hide-join-quit", false),
            restrictions == null || restrictions.getBoolean("hide-chat", true),
            restrictions != null && restrictions.getBoolean("allow-teleport-when-unauth", false),
            restrictions == null || restrictions.getBoolean("cancel-teleport-events", true),
            restrictions != null && restrictions.getBoolean("allow-ender-pearl-teleport", false));

        int backupsKeep = config.getInt("backups.keep", 5);
        if (backupsKeep < 0) {
            throw new IllegalArgumentException("Invalid backups.keep value '" + backupsKeep
                + "'. Expected >= 0 (0 disables pruning).");
        }

        String language = config.getString("messages.language", "en");
        if (language == null || !language.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Invalid messages.language value '" + language
                + "'. Expected a plain language tag like en.");
        }
        Map<String, String> inline = new LinkedHashMap<>();
        ConfigurationSection messages = config.getConfigurationSection("messages");
        if (messages != null) {
            for (String key : MESSAGE_KEYS) {
                String value = messages.getString(key);
                if (value != null) {
                    inline.put(key, value);
                }
            }
        }
        Map<String, String> overrides = loadMessageOverrides(dataFolder, language, logger);

        ConfigurationSection pearls = config.getConfigurationSection("persistence.ender-pearls");
        int pearlMaxAgeHours = pearls == null ? 168 : pearls.getInt("max-age-hours", 168);
        if (pearlMaxAgeHours < 1) {
            throw new IllegalArgumentException("Invalid persistence.ender-pearls.max-age-hours value '"
                + pearlMaxAgeHours + "'. Expected >= 1.");
        }
        return new Settings(
            mode.trim().toUpperCase(Locale.ROOT), policy.trim().toUpperCase(Locale.ROOT),
            config.getBoolean("use-premium-uuid", true),
            config.getBoolean("stable-offline-uuid", true),
            migrationConfigured, cookieEnabled,
            config.getBoolean("debug", false),
            handshakeTimeoutSeconds,
            bcryptThreads,
            SessionSettings.parseDuration(config.getString("security.cookie-ttl"), Duration.ofDays(7), logger),
            lookupUrl, fallbackUrl, sessionUrl,
            globalLookupsPer10Min,
            perIpNewNamesPerMinute,
            maxPendingHandshakesPerIp,
            ipAttemptsPerMinute,
            cleanupIntervalSeconds,
            bedrock, session,
            pearls == null || pearls.getBoolean("enabled", true),
            pearls == null ? "ON_POST_AUTH" : pearls.getString("restore-timing", "ON_POST_AUTH"),
            pearlMaxAgeHours,
            pearls == null || pearls.getBoolean("persist-across-restarts", true),
            registration, passwords, login, restrictionsSettings,
            backupsKeep, language, inline, overrides);
    }

    private static Map<String, String> loadMessageOverrides(Path dataFolder, String language, Logger logger) {
        if (dataFolder == null || "en".equals(language)) {
            // en falls back to the inline shipped strings; an en override file is still honoured below.
            if (dataFolder == null) {
                return Map.of();
            }
        }
        File file = dataFolder.resolve("messages").resolve(language + ".yml").toFile();
        if (!file.isFile()) {
            return Map.of();
        }
        try {
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
            Map<String, String> overrides = new LinkedHashMap<>();
            for (String key : MESSAGE_KEYS) {
                String value = yaml.getString(key);
                if (value != null) {
                    overrides.put(key, value);
                }
            }
            return overrides;
        } catch (RuntimeException ex) {
            if (logger != null) {
                logger.warning("Could not load messages/" + language + ".yml; using inline messages: "
                    + ex.getMessage());
            }
            return Map.of();
        }
    }

    /** Restart-only keys whose values differ between {@code current} and {@code candidate}. */
    public static List<String> restartOnlyChanges(Settings current, Settings candidate) {
        List<String> changed = new ArrayList<>();
        if (!current.mode.equalsIgnoreCase(candidate.mode)) changed.add("mode");
        if (!current.existingAccountPolicy.equalsIgnoreCase(candidate.existingAccountPolicy)) {
            changed.add("existing-account-policy");
        }
        if (current.usePremiumUuid != candidate.usePremiumUuid) changed.add("use-premium-uuid");
        if (current.stableOfflineUuid != candidate.stableOfflineUuid) changed.add("stable-offline-uuid");
        if (current.migrationConfigured != candidate.migrationConfigured) changed.add("migration-enabled");
        if (current.cookieEnabled != candidate.cookieEnabled) changed.add("cookie-enabled");
        if (current.debug != candidate.debug) changed.add("debug");
        if (current.handshakeTimeoutSeconds != candidate.handshakeTimeoutSeconds) {
            changed.add("handshake-timeout-seconds");
        }
        if (current.bcryptThreads != candidate.bcryptThreads) changed.add("security.bcrypt-threads");
        if (!current.cookieTtl.equals(candidate.cookieTtl)) changed.add("security.cookie-ttl");
        if (!current.mojangLookupUrl.equals(candidate.mojangLookupUrl)) changed.add("mojang.lookup-url");
        if (!current.mojangLookupFallbackUrl.equals(candidate.mojangLookupFallbackUrl)) {
            changed.add("mojang.lookup-fallback-url");
        }
        if (!current.mojangSessionUrl.equals(candidate.mojangSessionUrl)) changed.add("mojang.session-url");
        if (current.mojangGlobalLookupsPer10Min != candidate.mojangGlobalLookupsPer10Min) {
            changed.add("mojang.global-lookups-per-10min");
        }
        if (current.throttlePerIpNewNamesPerMinute != candidate.throttlePerIpNewNamesPerMinute) {
            changed.add("throttle.per-ip-new-names-per-minute");
        }
        if (current.throttleMaxPendingHandshakesPerIp != candidate.throttleMaxPendingHandshakesPerIp) {
            changed.add("throttle.max-pending-handshakes-per-ip");
        }
        if (current.rateLimitIpAttemptsPerMinute != candidate.rateLimitIpAttemptsPerMinute) {
            changed.add("rate-limit.ip-attempts-per-minute");
        }
        if (current.rateLimitCleanupSeconds != candidate.rateLimitCleanupSeconds) {
            changed.add("rate-limit.cleanup-interval-seconds");
        }
        BedrockSettings a = current.bedrock;
        BedrockSettings b = candidate.bedrock;
        if (a.enabled() != b.enabled()) changed.add("bedrock.enabled");
        if (a.authMode() != b.authMode()) changed.add("bedrock.auth-mode");
        if (a.linkedOnly() != b.linkedOnly()) changed.add("bedrock.linked-only");
        if (!a.trustedAddresses().equals(b.trustedAddresses())) changed.add("bedrock.trusted-addresses");
        if (a.forms() != b.forms()) changed.add("bedrock.forms");
        if (a.reshowLimit() != b.reshowLimit()) changed.add("bedrock.reshow-limit");
        SessionSettings s = current.session;
        SessionSettings t = candidate.session;
        if (s.enabled() != t.enabled()) changed.add("session.enabled");
        if (s.mode() != t.mode()) changed.add("session.mode");
        if (!s.timeout().equals(t.timeout())) changed.add("session.timeout");
        if (!s.maxLifetime().equals(t.maxLifetime())) changed.add("session.max-lifetime");
        if (s.ipMatch() != t.ipMatch()) changed.add("session.ip-match");
        if (s.revokeOnIpChange() != t.revokeOnIpChange()) changed.add("session.revoke-on-ip-change");
        if (s.maxSessionsPerAccount() != t.maxSessionsPerAccount()) {
            changed.add("session.max-sessions-per-account");
        }
        if (s.allowIpOnly() != t.allowIpOnly()) changed.add("session.allow-ip-only");
        if (current.enderPearlsEnabled != candidate.enderPearlsEnabled) {
            changed.add("persistence.ender-pearls.enabled");
        }
        if (!current.enderPearlRestoreTiming.equalsIgnoreCase(candidate.enderPearlRestoreTiming)) {
            changed.add("persistence.ender-pearls.restore-timing");
        }
        if (current.enderPearlMaxAgeHours != candidate.enderPearlMaxAgeHours) {
            changed.add("persistence.ender-pearls.max-age-hours");
        }
        if (current.enderPearlPersistAcrossRestarts != candidate.enderPearlPersistAcrossRestarts) {
            changed.add("persistence.ender-pearls.persist-across-restarts");
        }
        if (!current.messagesLanguage.equals(candidate.messagesLanguage)) changed.add("messages.language");
        if (!current.inlineMessages.equals(candidate.inlineMessages)) changed.add("messages (inline)");
        if (!current.messageOverrides.equals(candidate.messageOverrides)) {
            changed.add("messages/<language>.yml overrides");
        }
        return List.copyOf(changed);
    }
}

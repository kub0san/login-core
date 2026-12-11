package com.hizeric.logincore.session;

import org.bukkit.configuration.ConfigurationSection;

import java.time.Duration;
import java.util.Locale;
import java.util.logging.Logger;

/** Immutable snapshot of the {@code session:} config section. Read once, never from worker threads. */
public record SessionSettings(boolean enabled, Mode mode, Duration timeout, Duration maxLifetime,
                              IpMatch ipMatch, boolean revokeOnIpChange, int maxSessionsPerAccount,
                              boolean allowIpOnly) {

    /** IP = IP only (weak, needs allow-ip-only); IP_AND_COOKIE = recommended; COOKIE_ONLY = roaming players. */
    public enum Mode { OFF, IP, IP_AND_COOKIE, COOKIE_ONLY }

    public enum IpMatch { EXACT, SUBNET }

    private static final Duration MIN_TIMEOUT = Duration.ofSeconds(30);

    public static SessionSettings disabled() {
        return new SessionSettings(false, Mode.OFF, Duration.ofMinutes(10), Duration.ofDays(7),
            IpMatch.EXACT, true, 3, false);
    }

    public boolean requiresCookie() {
        return enabled && (mode == Mode.IP_AND_COOKIE || mode == Mode.COOKIE_ONLY);
    }

    public boolean checksIp() {
        return enabled && (mode == Mode.IP || mode == Mode.IP_AND_COOKIE);
    }

    public static SessionSettings from(ConfigurationSection section, Logger logger) {
        if (section == null || !section.getBoolean("enabled", false)) {
            return disabled();
        }
        Mode mode = parseEnum(Mode.class, section.getString("mode"), Mode.IP_AND_COOKIE, logger, "session.mode");
        boolean allowIpOnly = section.getBoolean("allow-ip-only", false);
        if (mode == Mode.IP && !allowIpOnly) {
            logger.warning("session.mode IP is name+IP only and can be abused behind shared IPs; "
                + "using IP_AND_COOKIE. Set session.allow-ip-only: true to accept the risk.");
            mode = Mode.IP_AND_COOKIE;
        }
        if (mode == Mode.OFF) {
            return disabled();
        }
        Duration maxLifetime = parseDuration(section.getString("max-lifetime"), Duration.ofDays(7), logger);
        Duration timeout = parseDuration(section.getString("timeout"), Duration.ofMinutes(10), logger);
        if (timeout.compareTo(MIN_TIMEOUT) < 0) {
            timeout = MIN_TIMEOUT;
        }
        if (timeout.compareTo(maxLifetime) > 0) {
            timeout = maxLifetime;
        }
        IpMatch ipMatch = parseEnum(IpMatch.class, section.getString("ip-match"), IpMatch.EXACT, logger, "session.ip-match");
        return new SessionSettings(true, mode, timeout, maxLifetime, ipMatch,
            section.getBoolean("revoke-on-ip-change", true),
            Math.max(1, section.getInt("max-sessions-per-account", 3)), allowIpOnly);
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> type, String value, E fallback, Logger logger, String key) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            logger.warning("Invalid " + key + " '" + value + "'; using " + fallback);
            return fallback;
        }
    }

    /** Parses 45s / 10m / 12h / 7d; falls back (with a warning) on anything else. */
    public static Duration parseDuration(String value, Duration fallback, Logger logger) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String v = value.trim().toLowerCase(Locale.ROOT);
        try {
            long amount = Long.parseLong(v.substring(0, v.length() - 1));
            if (amount <= 0) {
                throw new NumberFormatException("non-positive");
            }
            return switch (v.charAt(v.length() - 1)) {
                case 's' -> Duration.ofSeconds(amount);
                case 'm' -> Duration.ofMinutes(amount);
                case 'h' -> Duration.ofHours(amount);
                case 'd' -> Duration.ofDays(amount);
                default -> throw new NumberFormatException("unit");
            };
        } catch (RuntimeException ex) {
            logger.warning("Invalid duration '" + value + "'; using " + fallback);
            return fallback;
        }
    }
}

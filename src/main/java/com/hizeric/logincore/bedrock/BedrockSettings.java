package com.hizeric.logincore.bedrock;

import com.hizeric.logincore.mojang.RateBudget;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Immutable snapshot of the {@code bedrock:} config section, parsed once on the main thread at
 * startup. Packet and worker threads only read this snapshot.
 */
public record BedrockSettings(
    boolean enabled,
    AuthMode authMode,
    boolean linkedOnly,
    Set<String> trustedAddresses,
    boolean forms,
    int reshowLimit
) {

    public enum AuthMode {
        PASSWORD, TRUSTED
    }

    public BedrockSettings {
        trustedAddresses = Set.copyOf(trustedAddresses);
        reshowLimit = Math.max(0, reshowLimit);
    }

    /** Everything off; also the snapshot used by test seams that predate Bedrock wiring. */
    public static BedrockSettings disabled() {
        return new BedrockSettings(false, AuthMode.PASSWORD, true, Set.of(), true, 5);
    }

    /**
     * Parses and validates raw config values. {@code TRUSTED} without {@code linked-only} is
     * downgraded to {@code PASSWORD} with a warning; an effective {@code TRUSTED} warns at startup.
     * Unparseable trusted addresses are dropped with a warning (fail closed: dropping an entry can
     * only narrow trust).
     *
     * @throws IllegalArgumentException on an unknown auth-mode value
     */
    public static BedrockSettings from(boolean enabled, String authModeValue, boolean linkedOnly,
                                       Collection<String> trustedAddresses, boolean forms,
                                       int reshowLimit, Logger logger) {
        AuthMode mode;
        try {
            mode = AuthMode.valueOf((authModeValue == null ? "PASSWORD" : authModeValue)
                .trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid bedrock.auth-mode value '" + authModeValue
                + "'. Expected PASSWORD or TRUSTED.");
        }
        if (mode == AuthMode.TRUSTED && !linkedOnly) {
            if (logger != null) {
                logger.warning("bedrock.auth-mode: TRUSTED requires bedrock.linked-only: true; "
                    + "falling back to PASSWORD.");
            }
            mode = AuthMode.PASSWORD;
        }
        if (enabled && mode == AuthMode.TRUSTED && logger != null) {
            logger.warning("bedrock.auth-mode: TRUSTED is enabled. Floodgate-linked Bedrock players "
                + "will be authenticated without a password.");
        }
        Set<String> trusted = new LinkedHashSet<>();
        if (trustedAddresses != null) {
            for (String entry : trustedAddresses) {
                if (entry == null || entry.isBlank()) {
                    continue;
                }
                String trimmed = entry.trim();
                // Keep the literal (normalized) form so "::1" matches a "::1" remote string, and
                // the canonical form so an expanded-IPv6 remote host address matches too.
                trusted.add(RateBudget.normalizeIp(trimmed));
                try {
                    String canonical = InetAddress.getByName(trimmed).getHostAddress();
                    if (canonical != null) {
                        trusted.add(RateBudget.normalizeIp(canonical));
                    }
                } catch (UnknownHostException ex) {
                    if (logger != null) {
                        logger.warning("bedrock.trusted-addresses: '" + trimmed
                            + "' is not a parseable IP address and will be ignored.");
                    }
                    trusted.remove(RateBudget.normalizeIp(trimmed));
                }
            }
        }
        return new BedrockSettings(enabled, mode, linkedOnly, trusted, forms, reshowLimit);
    }

    /** True when TRUSTED may skip the password prompt: enabled, TRUSTED, and linked-only. */
    public boolean trustedMode() {
        return enabled && authMode == AuthMode.TRUSTED && linkedOnly;
    }

    public boolean isTrustedAddress(String remoteIp) {
        return remoteIp != null && trustedAddresses.contains(RateBudget.normalizeIp(remoteIp));
    }
}

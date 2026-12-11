package com.hizeric.logincore.session;

/** Pure decision for a presented session. No I/O, no Bukkit types: unit-test every row. */
public final class SessionPolicy {

    public enum Verdict { RESTORE, NONE, IP_CHANGED, EXPIRED }

    /**
     * The stored session as the policy sees it.
     *
     * @param ipKey      key computed with {@code ipMatch} when the session was created
     * @param ipMatch    EXACT or SUBNET at creation time
     * @param lastSeenAt epoch millis of the last successful restore
     * @param expiresAt  absolute epoch millis (created + max-lifetime)
     * @param revoked    true when revoked, consumed or replaced
     */
    public record Candidate(String ipKey, SessionSettings.IpMatch ipMatch,
                            long lastSeenAt, long expiresAt, boolean revoked) {
    }

    private SessionPolicy() {
    }

    /**
     * @param candidate         stored session, or null when nothing matched
     * @param cookiePresented   true when the client sent a session cookie
     * @param presentedIpKey    key of the joining address computed with the configured ip-match, or null
     * @param now               epoch millis
     */
    public static Verdict decide(SessionSettings settings, Candidate candidate, boolean cookiePresented,
                                 String presentedIpKey, long now) {
        if (!settings.enabled() || candidate == null || candidate.revoked()) {
            return Verdict.NONE;
        }
        if (settings.requiresCookie() && !cookiePresented) {
            return Verdict.NONE;
        }
        // A config change between EXACT and SUBNET makes old keys incomparable: require a new login.
        if (settings.checksIp() && candidate.ipMatch() != settings.ipMatch()) {
            return Verdict.NONE;
        }
        // Unknown address: fail closed, but do not revoke on a lookup we could not make.
        if (settings.checksIp() && presentedIpKey == null) {
            return Verdict.NONE;
        }
        if (settings.checksIp() && !presentedIpKey.equals(candidate.ipKey())) {
            return settings.revokeOnIpChange() ? Verdict.IP_CHANGED : Verdict.NONE;
        }
        if (now >= candidate.expiresAt()) {
            return Verdict.EXPIRED;
        }
        if (now - candidate.lastSeenAt() >= settings.timeout().toMillis()) {
            return Verdict.EXPIRED;
        }
        return Verdict.RESTORE;
    }
}

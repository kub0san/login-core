package com.hizeric.logincore.session;

import com.hizeric.logincore.session.SessionPolicy.Candidate;
import com.hizeric.logincore.session.SessionPolicy.Verdict;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionPolicyTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long TIMEOUT = Duration.ofMinutes(10).toMillis();

    private static SessionSettings settings(SessionSettings.Mode mode, SessionSettings.IpMatch ipMatch,
                                            boolean revokeOnIpChange) {
        return new SessionSettings(true, mode, Duration.ofMinutes(10), Duration.ofDays(7),
            ipMatch, revokeOnIpChange, 3, mode == SessionSettings.Mode.IP);
    }

    private static Candidate live(String ipKey) {
        return new Candidate(ipKey, SessionSettings.IpMatch.EXACT, NOW - 1_000, NOW + 86_400_000L, false);
    }

    @Test
    void disabledSettingsNeverRestore() {
        assertEquals(Verdict.NONE, SessionPolicy.decide(SessionSettings.disabled(), live("1.2.3.4"),
            true, "1.2.3.4", NOW));
    }

    @Test
    void missingOrRevokedCandidateNeverRestores() {
        SessionSettings s = settings(SessionSettings.Mode.IP_AND_COOKIE, SessionSettings.IpMatch.EXACT, true);
        assertEquals(Verdict.NONE, SessionPolicy.decide(s, null, true, "1.2.3.4", NOW));
        Candidate revoked = new Candidate("1.2.3.4", SessionSettings.IpMatch.EXACT, NOW - 1_000,
            NOW + 86_400_000L, true);
        assertEquals(Verdict.NONE, SessionPolicy.decide(s, revoked, true, "1.2.3.4", NOW));
    }

    @Test
    void cookieRequiredButAbsentNeverRestores() {
        SessionSettings s = settings(SessionSettings.Mode.IP_AND_COOKIE, SessionSettings.IpMatch.EXACT, true);
        assertEquals(Verdict.NONE, SessionPolicy.decide(s, live("1.2.3.4"), false, "1.2.3.4", NOW));
        SessionSettings cookieOnly = settings(SessionSettings.Mode.COOKIE_ONLY, SessionSettings.IpMatch.EXACT, true);
        assertEquals(Verdict.NONE, SessionPolicy.decide(cookieOnly, live(null), false, null, NOW));
    }

    @Test
    void checksIpWithUnknownPresentedIpFailsClosedWithoutRevoke() {
        SessionSettings s = settings(SessionSettings.Mode.IP_AND_COOKIE, SessionSettings.IpMatch.EXACT, true);
        assertEquals(Verdict.NONE, SessionPolicy.decide(s, live("1.2.3.4"), true, null, NOW));
    }

    @Test
    void ipMismatchIsIpChangedOnlyWhenConfigured() {
        SessionSettings revoke = settings(SessionSettings.Mode.IP_AND_COOKIE, SessionSettings.IpMatch.EXACT, true);
        assertEquals(Verdict.IP_CHANGED, SessionPolicy.decide(revoke, live("1.2.3.4"), true, "5.6.7.8", NOW));
        SessionSettings keep = settings(SessionSettings.Mode.IP_AND_COOKIE, SessionSettings.IpMatch.EXACT, false);
        assertEquals(Verdict.NONE, SessionPolicy.decide(keep, live("1.2.3.4"), true, "5.6.7.8", NOW));
    }

    @Test
    void storedMatchModeChangeNeverRestores() {
        SessionSettings s = settings(SessionSettings.Mode.IP_AND_COOKIE, SessionSettings.IpMatch.SUBNET, true);
        assertEquals(Verdict.NONE, SessionPolicy.decide(s, live("1.2.3.4"), true, "1.2.3.0/24", NOW));
    }

    @Test
    void nullStoredIpKeyNeverMatchesWhenIpIsChecked() {
        SessionSettings s = settings(SessionSettings.Mode.IP_AND_COOKIE, SessionSettings.IpMatch.EXACT, true);
        assertEquals(Verdict.IP_CHANGED, SessionPolicy.decide(s, live(null), true, "1.2.3.4", NOW));
    }

    @Test
    void absoluteExpiryBoundaryIsExpired() {
        SessionSettings s = settings(SessionSettings.Mode.IP_AND_COOKIE, SessionSettings.IpMatch.EXACT, true);
        Candidate atExpiry = new Candidate("1.2.3.4", SessionSettings.IpMatch.EXACT, NOW - 1_000, NOW, false);
        assertEquals(Verdict.EXPIRED, SessionPolicy.decide(s, atExpiry, true, "1.2.3.4", NOW));
        Candidate justLive = new Candidate("1.2.3.4", SessionSettings.IpMatch.EXACT, NOW - 1_000, NOW + 1, false);
        assertEquals(Verdict.RESTORE, SessionPolicy.decide(s, justLive, true, "1.2.3.4", NOW));
    }

    @Test
    void idleExpiryBoundaryIsExpired() {
        SessionSettings s = settings(SessionSettings.Mode.IP_AND_COOKIE, SessionSettings.IpMatch.EXACT, true);
        Candidate idleExactly = new Candidate("1.2.3.4", SessionSettings.IpMatch.EXACT,
            NOW - TIMEOUT, NOW + 86_400_000L, false);
        assertEquals(Verdict.EXPIRED, SessionPolicy.decide(s, idleExactly, true, "1.2.3.4", NOW));
        Candidate idleJustUnder = new Candidate("1.2.3.4", SessionSettings.IpMatch.EXACT,
            NOW - TIMEOUT + 1, NOW + 86_400_000L, false);
        assertEquals(Verdict.RESTORE, SessionPolicy.decide(s, idleJustUnder, true, "1.2.3.4", NOW));
    }

    @Test
    void ipModeRestoresWithoutCookieWhenIpMatches() {
        SessionSettings s = settings(SessionSettings.Mode.IP, SessionSettings.IpMatch.EXACT, true);
        assertTrue(s.checksIp());
        assertFalse(s.requiresCookie());
        assertEquals(Verdict.RESTORE, SessionPolicy.decide(s, live("1.2.3.4"), false, "1.2.3.4", NOW));
    }

    @Test
    void cookieOnlyIgnoresIpEntirely() {
        SessionSettings s = settings(SessionSettings.Mode.COOKIE_ONLY, SessionSettings.IpMatch.EXACT, true);
        assertFalse(s.checksIp());
        assertEquals(Verdict.RESTORE, SessionPolicy.decide(s, live("1.2.3.4"), true, null, NOW));
        assertEquals(Verdict.RESTORE, SessionPolicy.decide(s, live("1.2.3.4"), true, "9.9.9.9", NOW));
    }

    @Test
    void happyPathRestores() {
        SessionSettings s = settings(SessionSettings.Mode.IP_AND_COOKIE, SessionSettings.IpMatch.EXACT, true);
        assertEquals(Verdict.RESTORE, SessionPolicy.decide(s, live("1.2.3.4"), true, "1.2.3.4", NOW));
    }

    @Test
    void premiumAndBedrockAreNeverEligible() {
        // Caller-side guard (brief FAIL #5): enforced before any lookup grants.
        assertFalse(SessionStore.eligibleForSession("PREMIUM", false));
        assertFalse(SessionStore.eligibleForSession("premium", false));
        assertFalse(SessionStore.eligibleForSession("OFFLINE", true));
        assertFalse(SessionStore.eligibleForSession(null, true));
        assertTrue(SessionStore.eligibleForSession("OFFLINE", false));
        assertFalse(SessionStore.eligibleForSession(null, false),
            "unknown (null) classification is never session-eligible");
        assertFalse(SessionStore.eligibleForSession("UNKNOWN", false));
    }
}

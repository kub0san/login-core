package com.hizeric.logincore.auth;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class BCryptHardeningTest {

    // Upstream AuthMeReloaded 56e9a66b BCryptTest / BCrypt2yTest vectors for "password".
    private static final String BCRYPT_A = "$2a$10$6iATmYgwJVc3YONhVcZFve3Cfb5GnwvKhJ20r.hMjmcNkIT9.Uh9K";
    private static final String BCRYPT_2Y = "$2y$10$da641e404b982edf1c7c0uTU9BcKzfA2vWKV05q6r.dCvm/93wqVK";

    @Test
    void validUpstreamHashesStillVerify() {
        assertTrue(PasswordHasher.isSupported(BCRYPT_A));
        assertTrue(PasswordHasher.verify("password", BCRYPT_A));
        assertFalse(PasswordHasher.verify("wrong-password", BCRYPT_A));
        assertTrue(PasswordHasher.isSupported(BCRYPT_2Y));
        assertTrue(PasswordHasher.verify("password", BCRYPT_2Y));
    }

    @Test
    void tamperedHashFailsVerificationWithoutThrowing() {
        char[] chars = BCRYPT_A.toCharArray();
        chars[30] = chars[30] == 'A' ? 'B' : 'A'; // still structurally valid base64
        String tampered = new String(chars);

        assertTrue(PasswordHasher.isSupported(tampered));
        assertFalse(PasswordHasher.verify("password", tampered));
        assertDoesNotThrow(() -> PasswordHasher.verify("password", tampered));
    }

    @Test
    void highRoundsHashIsRejectedBeforeAnyHashingWork() {
        String highRounds = "$2a$30$" + "A".repeat(53);
        assertEquals(60, highRounds.length());
        assertFalse(PasswordHasher.isSupported(highRounds));
        assertTimeoutPreemptively(Duration.ofSeconds(2),
            () -> assertFalse(PasswordHasher.verify("password", highRounds)));
    }

    @Test
    void belowMinimumRoundsHashIsUnsupported() {
        String lowRounds = "$2a$03$" + "A".repeat(53);
        assertFalse(PasswordHasher.isSupported(lowRounds));
        assertFalse(PasswordHasher.verify("password", lowRounds));
    }

    @Test
    void malformedHashesAreUnsupportedAndFailClosed() {
        String[] malformed = {
            null,
            "",
            "$2a$10$short",
            BCRYPT_A + "extra",
            "$2x$10$" + "A".repeat(53),      // bad version char
            "$2a$10" + "A".repeat(54),       // missing '$' at index 6
            "$2a$1x$" + "A".repeat(53),      // non-digit rounds
            "$2a$10$" + "!".repeat(53),      // non-base64 payload
        };
        for (String hash : malformed) {
            assertFalse(PasswordHasher.isSupported(hash), hash);
            assertFalse(PasswordHasher.verify("password", hash), hash);
        }
    }

    @Test
    void bcryptCheckpwReturnsFalseForMalformedHash() {
        assertFalse(BCrypt.checkpw("password", "$2a$10$!!!"));
        assertFalse(BCrypt.checkpw("password", ""));
    }

    @Test
    void char64RejectsOutOfRangeCharacters() {
        assertEquals(-1, BCrypt.char64((char) 128));
        assertDoesNotThrow(() -> BCrypt.char64((char) 127));
    }
}

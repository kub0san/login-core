package com.hizeric.logincore.bedrock;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BedrockSettingsTest {

    private static final Logger LOGGER = Logger.getLogger("bedrock-settings-test");

    @Test
    void trustedWithoutLinkedOnlyDowngradesToPassword() {
        BedrockSettings settings = BedrockSettings.from(true, "TRUSTED", false,
            List.of("127.0.0.1"), true, 5, LOGGER);
        assertEquals(BedrockSettings.AuthMode.PASSWORD, settings.authMode());
        assertFalse(settings.trustedMode());
    }

    @Test
    void trustedWithLinkedOnlyStaysTrustedWhenEnabled() {
        BedrockSettings settings = BedrockSettings.from(true, "trusted", true,
            List.of("127.0.0.1"), true, 5, LOGGER);
        assertEquals(BedrockSettings.AuthMode.TRUSTED, settings.authMode());
        assertTrue(settings.trustedMode());
    }

    @Test
    void unknownAuthModeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> BedrockSettings.from(true, "OPEN", true,
            List.of(), true, 5, LOGGER));
    }

    @Test
    void unparseableTrustedAddressesAreDroppedValidOnesKept() {
        BedrockSettings settings = BedrockSettings.from(true, "PASSWORD", true,
            List.of("127.0.0.1", "::1", "not-an-ip-xyz.invalid"), true, 5, LOGGER);
        assertTrue(settings.isTrustedAddress("127.0.0.1"));
        assertTrue(settings.isTrustedAddress("::1"));
        assertFalse(settings.isTrustedAddress("203.0.113.9"));
        assertFalse(settings.isTrustedAddress(null));
    }

    @Test
    void passwordIsTheDefaultAndDisabledSnapshotNeverTrusts() {
        BedrockSettings settings = BedrockSettings.from(false, null, true, List.of(), true, -1, LOGGER);
        assertEquals(BedrockSettings.AuthMode.PASSWORD, settings.authMode());
        assertEquals(0, settings.reshowLimit(), "negative reshow limits clamp to zero");
        assertFalse(BedrockSettings.disabled().enabled());
        assertFalse(BedrockSettings.disabled().trustedMode());
    }
}

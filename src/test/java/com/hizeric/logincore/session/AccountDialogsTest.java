package com.hizeric.logincore.session;

import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class AccountDialogsTest {

    @Test
    void supportCheckNeverThrows() {
        assertDoesNotThrow(AccountDialogs::isSupported);
    }

    @Test
    void commandTemplatesCarryOnlyTheExpectedArguments() {
        assertEquals("register $(password) $(confirm)", AccountDialogs.REGISTER_TEMPLATE);
        assertEquals("login $(password)", AccountDialogs.LOGIN_TEMPLATE);
    }

    /**
     * The suite compiles and runs against paper-api 26.3 (see build.gradle.kts), which
     * carries the dialog API, so support detection must report true — executed, not assumed.
     */
    @Test
    void dialogApiIsPresentOnTheTestClasspath() {
        assertTrue(AccountDialogs.isSupported());
    }

    /**
     * What was wrong with the old skip: {@code DialogInstancesProvider} is a ServiceLoader
     * service only a real Paper server bootstrap registers; MockBukkit installs no provider,
     * so {@code canBuild()} was false on every unit run and the build assertions below never
     * executed. The production-relevant contract that CAN be executed here is the gate
     * {@code PreAuthRestrictionListener.showPrompt} relies on: without a provider the gates
     * answer false without throwing, so the prompt path degrades to plain text.
     */
    @Test
    void gatesDegradeSafelyWithoutProviderService() {
        ServerMock server = MockBukkit.mock();
        try {
            assertFalse(AccountDialogs.canBuild(),
                "MockBukkit registers no DialogInstancesProvider service");
            assertDoesNotThrow(AccountDialogs::canShow);
            PlayerMock player = server.addPlayer();
            assertFalse(AccountDialogs.show(player, null));
        } finally {
            MockBukkit.unmock();
        }
    }

    /**
     * Retained for real Paper runtimes that register the dialog provider service (MockBukkit
     * does not): builds both dialogs when {@link AccountDialogs#canBuild()} is true.
     */
    @Test
    void buildsBothDialogsWhenProviderPresent() {
        assumeTrue(AccountDialogs.canBuild(), "Dialog provider is installed only on a running Paper server");
        assertNotNull(AccountDialogs.buildRegisterDialog());
        assertNotNull(AccountDialogs.buildLoginDialog());
    }
}

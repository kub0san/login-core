package com.hizeric.logincore.bedrock;

import com.hizeric.logincore.TestPlugin;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

class BedrockSupportTest {

    @Test
    void disabledIsAllFalseAndNullSafe() {
        BedrockSupport support = BedrockSupport.DISABLED;
        assertFalse(support.available());
        assertFalse(support.isBedrock(null));
        assertFalse(support.isBedrock(UUID.randomUUID()));
        assertFalse(support.isLinked(null));
        assertFalse(support.isLinked(UUID.randomUUID()));
        assertFalse(support.matchesLogin(null, null));
        assertFalse(support.matchesLogin(UUID.randomUUID(), ".Steve"));
        assertFalse(support.sendAuthForm(null, true, submission -> {
        }, () -> {
        }));
    }

    @Test
    void loadReturnsDisabledWhenFloodgateAbsent() {
        // TestPlugin's recording server has no "floodgate" plugin registered.
        assertSame(BedrockSupport.DISABLED, BedrockSupport.load(TestPlugin.create()));
    }
}

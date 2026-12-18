package com.hizeric.logincore.handshake;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PremiumHandshakeSupportTest {

    @Test
    void resolveServerProtocolPrefersPaperAndFallsBack() {
        assertEquals(779, PremiumHandshakeSupport.resolveServerProtocol(() -> 779, () -> 778));
        assertEquals(778, PremiumHandshakeSupport.resolveServerProtocol(
            () -> {
                throw new IllegalStateException();
            }, () -> 778));
        assertEquals(-1, PremiumHandshakeSupport.resolveServerProtocol(() -> 0, () -> {
            throw new IllegalStateException();
        }));
    }
}

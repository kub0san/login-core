package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HandshakeProtocolTest {

    @Test
    void routesLegacyWhenBothSidesAreBelow26_4() {
        assertEquals(HandshakeProtocol.Route.LEGACY, HandshakeProtocol.route(774, 774));
        assertEquals(HandshakeProtocol.Route.LEGACY, HandshakeProtocol.route(774, 777));
        assertEquals(HandshakeProtocol.Route.LEGACY, HandshakeProtocol.route(777, 774));
    }

    @Test
    void routesModernOnlyForTheExactAllowlistedProtocol() {
        assertEquals(HandshakeProtocol.Route.MODERN, HandshakeProtocol.route(778, 778));
    }

    @Test
    void rejectsMixedOrUnknownVersions() {
        assertEquals(HandshakeProtocol.Route.UNSUPPORTED, HandshakeProtocol.route(778, 774));
        assertEquals(HandshakeProtocol.Route.UNSUPPORTED, HandshakeProtocol.route(774, 778));
        assertEquals(HandshakeProtocol.Route.MODERN, HandshakeProtocol.route(779, 779));
        assertEquals(HandshakeProtocol.Route.UNSUPPORTED, HandshakeProtocol.route(778, 779),
            "mixed versions must not be routed as a match");
        assertEquals(HandshakeProtocol.Route.UNSUPPORTED, HandshakeProtocol.route(779, 778));
        assertEquals(HandshakeProtocol.Route.UNSUPPORTED, HandshakeProtocol.route(-1, 778));
        assertEquals(HandshakeProtocol.Route.UNSUPPORTED, HandshakeProtocol.route(778, -1));
        assertEquals(HandshakeProtocol.Route.UNSUPPORTED, HandshakeProtocol.route(0, 0));
    }

    @Test
    void modernAllowlistMatchesPacketEvents26_4() {
        assertEquals(HandshakeProtocol.FIRST_MODERN_PROTOCOL, ClientVersion.V_26_4.getProtocolVersion(),
            "PacketEvents 26.4 protocol drifted from the handshake allowlist");
        assertEquals(HandshakeProtocol.Route.MODERN, HandshakeProtocol.route(
            ClientVersion.V_26_4.getProtocolVersion(), ClientVersion.V_26_4.getProtocolVersion()));
    }
}

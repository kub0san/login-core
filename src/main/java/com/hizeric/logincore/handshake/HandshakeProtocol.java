package com.hizeric.logincore.handshake;

import java.util.Set;

/** Pure routing of a login connection to the RSA or X25519 handshake. No PacketEvents types. */
public final class HandshakeProtocol {

    public enum Route { LEGACY, MODERN, UNSUPPORTED }

    /** First protocol that uses the X25519 exchange (26.4). Drift is guarded by a test against PacketEvents. */
    public static final int FIRST_MODERN_PROTOCOL = 778;
    /** Exact allowlist: 26.4 (778) and 26.4.1 (779); later revisions are a non-goal and must be added deliberately. */
    static final Set<Integer> MODERN_PROTOCOLS = Set.of(778, 779);

    private HandshakeProtocol() {
    }

    public static Route route(int clientProtocol, int serverProtocol) {
        if (clientProtocol <= 0 || serverProtocol <= 0) {
            return Route.UNSUPPORTED;
        }
        if (clientProtocol < FIRST_MODERN_PROTOCOL && serverProtocol < FIRST_MODERN_PROTOCOL) {
            return Route.LEGACY;
        }
        if (clientProtocol == serverProtocol && MODERN_PROTOCOLS.contains(serverProtocol)) {
            return Route.MODERN;
        }
        return Route.UNSUPPORTED;
    }
}

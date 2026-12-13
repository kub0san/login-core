package com.hizeric.logincore.session;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** In-memory authenticated connections, keyed by player UUID. Persistent login state stays in Storage. */
public final class AuthState {

    private final Set<UUID> authenticated = ConcurrentHashMap.newKeySet();

    public void authenticate(UUID uuid) {
        if (uuid != null) {
            authenticated.add(uuid);
        }
    }

    public boolean isAuthenticated(UUID uuid) {
        return uuid != null && authenticated.contains(uuid);
    }

    public void logout(UUID uuid) {
        if (uuid != null) {
            authenticated.remove(uuid);
        }
    }

}

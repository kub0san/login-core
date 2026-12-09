package com.hizeric.logincore.session;

import org.bukkit.entity.Player;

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

    public void authenticate(Player player) {
        if (player != null) {
            authenticate(player.getUniqueId());
        }
    }

    public boolean isAuthenticated(UUID uuid) {
        return uuid != null && authenticated.contains(uuid);
    }

    public boolean isAuthenticated(Player player) {
        return player != null && isAuthenticated(player.getUniqueId());
    }

    public void logout(UUID uuid) {
        if (uuid != null) {
            authenticated.remove(uuid);
        }
    }

    public void logout(Player player) {
        if (player != null) {
            logout(player.getUniqueId());
        }
    }
}

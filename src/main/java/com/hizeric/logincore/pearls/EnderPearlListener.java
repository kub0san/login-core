package com.hizeric.logincore.pearls;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** HIGHEST on quit so pearls are captured before other cleanup; MONITOR on join for ON_JOIN mode. */
public final class EnderPearlListener implements Listener {

    private final EnderPearlPersistence pearls;
    private final boolean restoreOnJoin;

    public EnderPearlListener(EnderPearlPersistence pearls, String restoreTiming) {
        this.pearls = pearls;
        this.restoreOnJoin = "ON_JOIN".equalsIgnoreCase(restoreTiming);
    }

    public boolean restoreOnJoin() {
        return restoreOnJoin;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onQuit(PlayerQuitEvent event) {
        pearls.captureOnQuit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (restoreOnJoin) {
            pearls.restoreFor(event.getPlayer());
        }
    }
}

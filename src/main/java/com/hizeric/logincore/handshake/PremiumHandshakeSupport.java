package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.hizeric.logincore.bedrock.BedrockSettings;
import com.hizeric.logincore.bedrock.BedrockSupport;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.storage.Storage;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.security.GeneralSecurityException;
import java.util.concurrent.ExecutorService;
import java.util.function.IntSupplier;

/** The PacketEvents-backed implementation, loaded only when the plugin is present. */
public final class PremiumHandshakeSupport implements PremiumSupport {

    private final JavaPlugin plugin;
    private final PremiumLoginListener loginListener;
    private final VerifiedLoginRelease release;
    private PacketListenerCommon packetListener;

    private PremiumHandshakeSupport(JavaPlugin plugin, PremiumLoginListener loginListener) {
        this.plugin = plugin;
        this.loginListener = loginListener;
        this.release = new VerifiedLoginRelease() {
            @Override
            public void releaseAfterAuth(String connectionId) {
                loginListener.releaseAfterAuth(connectionId);
            }

            @Override
            public void shutdown() {
                loginListener.shutdown();
            }
        };
    }

    public static PremiumSupport create(JavaPlugin plugin, Storage storage,
                                        VerifiedSessions verifiedSessions, MojangClient mojang,
                                        ExecutorService workers, LoginMetrics loginMetrics) {
        return create(plugin, storage, verifiedSessions, mojang, workers, loginMetrics,
            BedrockSupport.DISABLED, BedrockSettings.disabled());
    }

    public static PremiumSupport create(JavaPlugin plugin, Storage storage,
                                        VerifiedSessions verifiedSessions, MojangClient mojang,
                                        ExecutorService workers, LoginMetrics loginMetrics,
                                        BedrockSupport bedrock, BedrockSettings bedrockSettings) {
        if (plugin == null || PacketEvents.getAPI() == null || !PacketEvents.getAPI().isInitialized()) {
            return new NoOpPremiumSupport();
        }
        try {
            EncryptionKeys encryptionKeys = new EncryptionKeys();
            IntSupplier serverProtocol = serverProtocol();
            int detectedProtocol = serverProtocol.getAsInt();
            if (detectedProtocol > 0) {
                plugin.getLogger().info("Detected server protocol version " + detectedProtocol);
            } else {
                plugin.getLogger().warning(
                    "Could not detect the server protocol version; premium handshakes will be refused.");
            }
            PremiumLoginListener listener = new PremiumLoginListener(
                plugin, storage, verifiedSessions, mojang, workers, encryptionKeys, loginMetrics,
                bedrock, bedrockSettings, serverProtocol);
            return new PremiumHandshakeSupport(plugin, listener);
        } catch (GeneralSecurityException | RuntimeException ex) {
            plugin.getLogger().warning("Could not initialize premium login support: " + ex.getMessage());
            return new NoOpPremiumSupport();
        }
    }

    /**
     * First positive value wins, Paper first: PacketEvents collapses 26.4.1 (779) onto 26.4 (778),
     * while Paper's {@code UnsafeValues#getProtocolVersion()} reports the true server protocol.
     */
    static int resolveServerProtocol(IntSupplier paperProtocol, IntSupplier packetEventsProtocol) {
        try {
            int value = paperProtocol.getAsInt();
            if (value > 0) {
                return value;
            }
        } catch (RuntimeException ignored) {
            // non-Paper or an API change: fall through to PacketEvents
        }
        try {
            return packetEventsProtocol.getAsInt();
        } catch (RuntimeException ex) {
            return -1;
        }
    }

    /** Lazy server protocol; caches only a successful (positive) resolution. */
    private static IntSupplier serverProtocol() {
        return new IntSupplier() {
            private volatile int cached = -1;

            @Override
            public int getAsInt() {
                int value = cached;
                if (value > 0) {
                    return value;
                }
                try {
                    value = resolveServerProtocol(
                        () -> Bukkit.getUnsafe().getProtocolVersion(),
                        () -> PacketEvents.getAPI().getServerManager().getVersion().getProtocolVersion());
                } catch (RuntimeException ex) {
                    value = -1;
                }
                if (value > 0) {
                    cached = value;
                }
                return value;
            }
        };
    }

    @Override
    public boolean available() {
        return true;
    }

    @Override
    public void registerBukkitEvents() {
        packetListener = PacketEvents.getAPI().getEventManager().registerListener(loginListener);
        plugin.getServer().getPluginManager().registerEvents(loginListener, plugin);
    }

    @Override
    public VerifiedLoginRelease release() {
        return release;
    }

    @Override
    public void shutdown() {
        if (packetListener != null) {
            PacketEvents.getAPI().getEventManager().unregisterListener(packetListener);
            packetListener = null;
        }
        release.shutdown();
    }
}

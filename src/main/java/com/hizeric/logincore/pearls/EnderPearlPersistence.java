package com.hizeric.logincore.pearls;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * Captures in-flight ender pearls when their thrower disconnects and re-spawns
 * them after authentication, so no pearl is lost across logout/login or restart.
 */
public final class EnderPearlPersistence {

    public record PearlState(String world, double x, double y, double z,
                             double vx, double vy, double vz, long savedAt) {
    }

    private final JavaPlugin plugin;
    private final File file;
    private final boolean enabled;
    private final boolean persist;
    private final long maxAgeMillis;
    private final Map<UUID, List<PearlState>> pending = new ConcurrentHashMap<>();
    // Snapshot + disk writes run here, never on the caller (main) thread. Pending lists are
    // replaced rather than mutated on capture (see merge below), so an async copy is race-free.
    private final ExecutorService saver = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "login-core-pearls");
        thread.setDaemon(true);
        return thread;
    });

    public EnderPearlPersistence(JavaPlugin plugin) {
        this.plugin = plugin;
        var cfg = plugin.getConfig();
        this.enabled = cfg.getBoolean("persistence.ender-pearls.enabled", true);
        this.persist = cfg.getBoolean("persistence.ender-pearls.persist-across-restarts", true);
        int hours = cfg.getInt("persistence.ender-pearls.max-age-hours", 168);
        this.maxAgeMillis = hours <= 0 ? Long.MAX_VALUE : hours * 3_600_000L;
        this.file = new File(plugin.getDataFolder(), "pearls.yml");
        if (enabled && persist) {
            loadFromDisk();
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Capture this player's in-flight pearls. Call from PlayerQuitEvent. */
    public void captureOnQuit(Player player) {
        if (!enabled || player == null) {
            return;
        }
        List<PearlState> states = new ArrayList<>();
        // A pearl can be in flight in any world while the player quits from another:
        // scan every loaded world, not just the player's current one.
        for (World world : Bukkit.getWorlds()) {
            for (EnderPearl pearl : world.getEntitiesByClass(EnderPearl.class)) {
                if (!(pearl.getShooter() instanceof Player shooter)
                        || !shooter.getUniqueId().equals(player.getUniqueId())) {
                    continue;
                }
                Location loc = pearl.getLocation();
                Vector vel = pearl.getVelocity();
                states.add(new PearlState(loc.getWorld().getName(),
                    loc.getX(), loc.getY(), loc.getZ(), vel.getX(), vel.getY(), vel.getZ(),
                    System.currentTimeMillis()));
                pearl.remove();
            }
        }
        if (!states.isEmpty()) {
            pending.merge(player.getUniqueId(), states, (a, b) -> {
                List<PearlState> merged = new ArrayList<>(a.size() + b.size());
                merged.addAll(a);
                merged.addAll(b);
                return merged;
            });
            saveAsync();
        }
    }

    /** Re-spawn saved pearls. Call on the main thread after authentication (or on join). */
    public void restoreFor(Player player) {
        if (!enabled || player == null) {
            return;
        }
        List<PearlState> states = pending.remove(player.getUniqueId());
        if (states == null || states.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (PearlState s : states) {
            if (now - s.savedAt() > maxAgeMillis) {
                continue;
            }
            World w = Bukkit.getWorld(s.world());
            if (w == null) {
                continue;
            }
            try {
                EnderPearl pearl = w.spawn(new Location(w, s.x(), s.y(), s.z()), EnderPearl.class);
                pearl.setShooter(player);
                pearl.setVelocity(new Vector(s.vx(), s.vy(), s.vz()));
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING,
                    "Failed to restore ender pearl for " + player.getName(), t);
            }
        }
        saveAsync();
    }

    public void forget(UUID uuid) {
        if (pending.remove(uuid) != null) {
            saveAsync();
        }
    }

    public void shutdown() {
        saver.shutdown();
        try {
            if (!saver.awaitTermination(5, TimeUnit.SECONDS)) {
                saver.shutdownNow();
            }
        } catch (InterruptedException ex) {
            saver.shutdownNow();
            Thread.currentThread().interrupt();
        }
        // Final synchronous write on the disable thread: queued snapshots may have been
        // dropped by shutdownNow, and durability at shutdown beats the async rule.
        saveToDisk();
    }

    private void loadFromDisk() {
        if (!file.exists()) {
            return;
        }
        ConfigurationSection root = YamlConfiguration.loadConfiguration(file).getConfigurationSection("pearls");
        if (root == null) {
            return;
        }
        long now = System.currentTimeMillis();
        for (String uuidKey : root.getKeys(false)) {
            try {
                UUID id = UUID.fromString(uuidKey);
                List<PearlState> list = new ArrayList<>();
                for (Map<?, ?> m : root.getMapList(uuidKey)) {
                    PearlState s = new PearlState(String.valueOf(m.get("world")),
                        ((Number) m.get("x")).doubleValue(), ((Number) m.get("y")).doubleValue(),
                        ((Number) m.get("z")).doubleValue(), ((Number) m.get("vx")).doubleValue(),
                        ((Number) m.get("vy")).doubleValue(), ((Number) m.get("vz")).doubleValue(),
                        ((Number) m.get("savedAt")).longValue());
                    if (now - s.savedAt() <= maxAgeMillis) {
                        list.add(s);
                    }
                }
                if (!list.isEmpty()) {
                    pending.put(id, list);
                }
            } catch (Exception ex) {
                plugin.getLogger().log(Level.WARNING, "Skipping corrupt pearl entry " + uuidKey, ex);
            }
        }
    }

    /**
     * Queues a snapshot + disk write; never blocks the caller on map copy or file IO. The single
     * saver thread is FIFO and every mutation queues its own save, so a task snapshotting later
     * state can never resurrect an entry a queued-later task already removed.
     */
    private void saveAsync() {
        if (!persist) {
            return;
        }
        try {
            saver.execute(() -> writeSnapshot(snapshotPending()));
        } catch (RejectedExecutionException ex) {
            // Saver stopped (disable race): fall back to a direct write rather than losing state.
            writeSnapshot(snapshotPending());
        }
    }

    private void saveToDisk() {
        if (persist) {
            writeSnapshot(snapshotPending());
        }
    }

    /**
     * Copies the live map for serialization, evicting expired entries from the live map as it
     * goes (same max-age rule as load/restore; a MAX_VALUE sentinel evicts nothing). Replace/
     * remove are value-conditional: if a concurrent capture merged a new list, the next queued
     * save evicts instead, and that save's snapshot supersedes this one.
     */
    private Map<UUID, List<PearlState>> snapshotPending() {
        long now = System.currentTimeMillis();
        Map<UUID, List<PearlState>> snapshot = new LinkedHashMap<>();
        pending.forEach((id, list) -> {
            List<PearlState> survivors = new ArrayList<>(list.size());
            for (PearlState s : list) {
                if (now - s.savedAt() <= maxAgeMillis) {
                    survivors.add(s);
                }
            }
            if (survivors.size() != list.size()) {
                if (survivors.isEmpty()) {
                    pending.remove(id, list);
                } else {
                    pending.replace(id, list, survivors);
                }
            }
            if (!survivors.isEmpty()) {
                snapshot.put(id, new ArrayList<>(survivors));
            }
        });
        return snapshot;
    }

    private void writeSnapshot(Map<UUID, List<PearlState>> state) {
        YamlConfiguration cfg = new YamlConfiguration();
        ConfigurationSection root = cfg.createSection("pearls");
        state.forEach((id, list) -> {
            List<Map<String, Object>> rows = new ArrayList<>(list.size());
            for (PearlState s : list) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("world", s.world());
                m.put("x", s.x()); m.put("y", s.y()); m.put("z", s.z());
                m.put("vx", s.vx()); m.put("vy", s.vy()); m.put("vz", s.vz());
                m.put("savedAt", s.savedAt());
                rows.add(m);
            }
            root.set(id.toString(), rows);
        });
        try {
            // Same-directory temp + atomic move (ConfigUpdater.safeWrite pattern): a crash
            // mid-write leaves the previous pearls.yml intact instead of truncating it.
            Path target = file.toPath();
            Path parent = target.toAbsolutePath().getParent();
            Files.createDirectories(parent);
            Path temp = Files.createTempFile(parent, ".pearls-", ".tmp");
            try {
                Files.writeString(temp, cfg.saveToString(), StandardCharsets.UTF_8);
                try {
                    Files.move(temp, target,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            plugin.getLogger().log(Level.SEVERE, "Failed to save pearls.yml", e);
        }
    }
}

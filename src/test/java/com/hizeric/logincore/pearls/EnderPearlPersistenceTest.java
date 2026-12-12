package com.hizeric.logincore.pearls;

import com.hizeric.logincore.TestPlugin;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EnderPearlPersistenceTest {

    @TempDir Path tempDir;

    @BeforeEach void setUp() { MockBukkit.mock(); }
    @AfterEach void tearDown() { MockBukkit.unmock(); }

    @Test
    void captureRemovesPearlAndRestoreRespawnsWithVelocity() {
        TestPlugin plugin = TestPlugin.create();
        plugin.getConfig().set("persistence.ender-pearls.enabled", true);
        plugin.getConfig().set("persistence.ender-pearls.persist-across-restarts", false);
        EnderPearlPersistence pearls = new EnderPearlPersistence(plugin);

        // The pearl is in flight in the second world while the player quits from the first.
        World firstWorld = MockBukkit.getMock().addSimpleWorld("world");
        World secondWorld = MockBukkit.getMock().addSimpleWorld("world_nether");
        UUID id = UUID.randomUUID();
        Vector velocity = new Vector(1.5, 2.5, -0.5);

        Player player = playerProxy(id, firstWorld);
        EnderPearl pearl = secondWorld.spawn(new Location(secondWorld, 3, 65, 3), EnderPearl.class);
        pearl.setShooter(player);
        pearl.setVelocity(velocity.clone());

        pearls.captureOnQuit(player);
        assertEquals(0, secondWorld.getEntitiesByClass(EnderPearl.class).size(),
            "captured pearl must be removed from its own world");

        pearls.restoreFor(player);
        assertEquals(1, secondWorld.getEntitiesByClass(EnderPearl.class).size(),
            "restore must respawn the pearl in the world it was thrown in");

        // One-shot: a second restore (e.g. double Login/Register event) spawns nothing more.
        pearls.restoreFor(player);
        assertEquals(1, secondWorld.getEntitiesByClass(EnderPearl.class).size());
    }

    @Test
    void persistAcrossRestartsRoundTrip() throws Exception {
        World world = MockBukkit.getMock().addSimpleWorld("world");
        UUID id = UUID.randomUUID();
        Player player = playerProxy(id, world);
        EnderPearl pearl = spawnPearl(world, player, new Location(world, 3, 65, 3), new Vector(1.5, 2.5, -0.5));

        EnderPearlPersistence first = new EnderPearlPersistence(plugin(tempDir, true, 168));
        first.captureOnQuit(player);
        first.shutdown(); // flushes queued writes, then final synchronous save

        File file = tempDir.resolve("pearls.yml").toFile();
        assertTrue(file.isFile(), "snapshot must be written to pearls.yml");
        var root = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(file)
            .getConfigurationSection("pearls");
        assertNotNull(root);
        List<Map<?, ?>> rows = root.getMapList(id.toString());
        assertEquals(1, rows.size());
        Map<?, ?> row = rows.get(0);
        assertEquals("world", row.get("world"));
        assertEquals(3.0, ((Number) row.get("x")).doubleValue(), 1e-9);
        assertEquals(65.0, ((Number) row.get("y")).doubleValue(), 1e-9);
        assertEquals(-0.5, ((Number) row.get("vz")).doubleValue(), 1e-9);
        assertTrue(((Number) row.get("savedAt")).longValue() > 0);

        EnderPearlPersistence second = new EnderPearlPersistence(plugin(tempDir, true, 168));
        assertEquals(1, pending(second).get(id).size(), "fresh instance must reload the pending pearl");
        second.restoreFor(player);
        List<EnderPearl> restored = List.copyOf(world.getEntitiesByClass(EnderPearl.class));
        assertEquals(1, restored.size());
        assertEquals(1.5, restored.get(0).getVelocity().getX(), 1e-9);
        second.shutdown();
    }

    @Test
    void partialTempFileFromCrashedSaveLeavesPreviousSnapshotIntact() throws Exception {
        World world = MockBukkit.getMock().addSimpleWorld("world");
        UUID id = UUID.randomUUID();
        Player player = playerProxy(id, world);
        spawnPearl(world, player, new Location(world, 3, 65, 3), new Vector(1, 0, 0));

        EnderPearlPersistence first = new EnderPearlPersistence(plugin(tempDir, true, 168));
        first.captureOnQuit(player);
        first.shutdown();
        assertNoTempLeftovers();

        // Simulate a crash mid-save of v2: a truncated temp file beside the intact target.
        Files.writeString(tempDir.resolve(".pearls-12345.tmp"), "pearls:\n  broken: [");

        EnderPearlPersistence second = new EnderPearlPersistence(plugin(tempDir, true, 168));
        assertEquals(1, pending(second).getOrDefault(id, List.of()).size(),
            "load must return the previous snapshot, ignoring temp garbage");
        second.restoreFor(player);
        assertEquals(1, world.getEntitiesByClass(EnderPearl.class).size());
        second.shutdown();
    }

    @Test
    void snapshotEvictsExpiredEntriesFromFileAndLiveMap() throws Exception {
        World world = MockBukkit.getMock().addSimpleWorld("world");
        long now = System.currentTimeMillis();
        UUID expiredId = UUID.randomUUID();
        UUID liveId = UUID.randomUUID();
        UUID mixedId = UUID.randomUUID();
        UUID capturerId = UUID.randomUUID();

        EnderPearlPersistence pearls = new EnderPearlPersistence(plugin(tempDir, true, 1));
        Map<UUID, List<EnderPearlPersistence.PearlState>> pending = pending(pearls);
        pending.put(expiredId, new ArrayList<>(List.of(
            state("world", now - 2 * 3_600_000L))));
        pending.put(liveId, new ArrayList<>(List.of(state("world", now - 1_000))));
        pending.put(mixedId, new ArrayList<>(List.of(
            state("world", now - 2 * 3_600_000L), state("world", now - 1_000))));

        Player player = playerProxy(capturerId, world);
        spawnPearl(world, player, new Location(world, 1, 64, 1), new Vector(0, 1, 0));
        pearls.captureOnQuit(player); // triggers a snapshot/save cycle
        pearls.shutdown();

        var root = org.bukkit.configuration.file.YamlConfiguration
            .loadConfiguration(tempDir.resolve("pearls.yml").toFile())
            .getConfigurationSection("pearls");
        assertNotNull(root);
        assertFalse(root.contains(expiredId.toString()), "fully-expired entry must not reach the file");
        assertEquals(1, root.getMapList(liveId.toString()).size());
        assertEquals(1, root.getMapList(mixedId.toString()).size(),
            "only the live entry of a mixed list must survive in the file");
        assertFalse(pending.containsKey(expiredId), "live map must drop the expired entry on snapshot");
        assertEquals(1, pending.get(mixedId).size(), "live map must drop expired entries from mixed lists");
    }

    private void assertNoTempLeftovers() throws Exception {
        try (var stream = Files.list(tempDir)) {
            assertTrue(stream.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                "completed saves must not leave temp files behind");
        }
    }

    private static EnderPearlPersistence.PearlState state(String world, long savedAt) {
        return new EnderPearlPersistence.PearlState(world, 0, 64, 0, 0, 1, 0, savedAt);
    }

    private static EnderPearl spawnPearl(World world, Player shooter, Location loc, Vector vel) {
        EnderPearl pearl = world.spawn(loc, EnderPearl.class);
        pearl.setShooter(shooter);
        pearl.setVelocity(vel.clone());
        return pearl;
    }

    private static TestPlugin plugin(Path dataFolder, boolean persist, int maxAgeHours) throws Exception {
        TestPlugin plugin = TestPlugin.create();
        plugin.getConfig().set("persistence.ender-pearls.enabled", true);
        plugin.getConfig().set("persistence.ender-pearls.persist-across-restarts", persist);
        plugin.getConfig().set("persistence.ender-pearls.max-age-hours", maxAgeHours);
        Field field = JavaPlugin.class.getDeclaredField("dataFolder");
        field.setAccessible(true);
        field.set(plugin, dataFolder.toFile());
        return plugin;
    }

    @SuppressWarnings("unchecked")
    private static Map<UUID, List<EnderPearlPersistence.PearlState>> pending(
            EnderPearlPersistence pearls) throws Exception {
        Field field = EnderPearlPersistence.class.getDeclaredField("pending");
        field.setAccessible(true);
        return (Map<UUID, List<EnderPearlPersistence.PearlState>>) field.get(pearls);
    }

    private static Player playerProxy(UUID id, World world) {
        return (Player) Proxy.newProxyInstance(EnderPearlPersistenceTest.class.getClassLoader(),
            new Class<?>[]{Player.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getUniqueId" -> id;
                case "getWorld" -> world;
                case "getName" -> "Thrower";
                case "getLocation" -> new Location(world, 1, 64, 1);
                default -> null;
            });
    }
}

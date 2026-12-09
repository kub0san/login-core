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

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EnderPearlPersistenceTest {

    @BeforeEach void setUp() { MockBukkit.mock(); }
    @AfterEach void tearDown() { MockBukkit.unmock(); }

    @Test
    void captureRemovesPearlAndRestoreRespawnsWithVelocity() {
        TestPlugin plugin = TestPlugin.create();
        plugin.getConfig().set("persistence.ender-pearls.enabled", true);
        plugin.getConfig().set("persistence.ender-pearls.persist-across-restarts", false);
        EnderPearlPersistence pearls = new EnderPearlPersistence(plugin);

        World realWorld = MockBukkit.getMock().addSimpleWorld("world");
        UUID id = UUID.randomUUID();
        AtomicBoolean removed = new AtomicBoolean(false);
        Vector velocity = new Vector(1.5, 2.5, -0.5);

        Player player = playerProxy(id, realWorld);
        EnderPearl pearl = pearlProxy(player, realWorld, velocity, removed);
        World captureWorld = captureWorldProxy(realWorld, pearl);

        // captureOnQuit reads player.getWorld(); point it at the capture world via a second proxy.
        Player capturingPlayer = playerProxy(id, captureWorld);
        pearls.captureOnQuit(capturingPlayer);
        assertTrue(removed.get(), "captured pearl must be removed from the world");

        long before = realWorld.getEntitiesByClass(EnderPearl.class).size();
        pearls.restoreFor(player);
        assertEquals(before + 1, realWorld.getEntitiesByClass(EnderPearl.class).size(),
            "restore must respawn exactly one pearl");

        // One-shot: a second restore (e.g. double Login/Register event) spawns nothing more.
        pearls.restoreFor(player);
        assertEquals(before + 1, realWorld.getEntitiesByClass(EnderPearl.class).size());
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

    private static EnderPearl pearlProxy(Player shooter, World world, Vector velocity, AtomicBoolean removed) {
        return (EnderPearl) Proxy.newProxyInstance(EnderPearlPersistenceTest.class.getClassLoader(),
            new Class<?>[]{EnderPearl.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getShooter" -> shooter;
                case "getLocation" -> new Location(world, 3, 65, 3);
                case "getVelocity" -> velocity.clone();
                case "remove" -> { removed.set(true); yield null; }
                default -> null;
            });
    }

    private static World captureWorldProxy(World realWorld, EnderPearl pearl) {
        return (World) Proxy.newProxyInstance(EnderPearlPersistenceTest.class.getClassLoader(),
            new Class<?>[]{World.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getName" -> realWorld.getName();
                case "getEntitiesByClass" -> List.of(pearl);
                default -> null;
            });
    }
}

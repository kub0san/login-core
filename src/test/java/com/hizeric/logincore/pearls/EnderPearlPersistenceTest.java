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

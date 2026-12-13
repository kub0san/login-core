package com.hizeric.logincore.pearls;

import com.hizeric.logincore.TestPlugin;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.util.Vector;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;

import java.lang.reflect.Field;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EnderPearlListenerTest {

    @TempDir Path tempDir;

    @BeforeEach void setUp() { MockBukkit.mock(); }
    @AfterEach void tearDown() { MockBukkit.unmock(); }

    @Test
    void quitCapturesAndOnJoinRestores() {
        World world = MockBukkit.getMock().addSimpleWorld("world");
        Player player = MockBukkit.getMock().addPlayer("Thrower");
        EnderPearlPersistence pearls = new EnderPearlPersistence(persistOffPlugin());
        EnderPearlListener listener = new EnderPearlListener(pearls, "ON_JOIN");
        spawnPearl(world, player);

        listener.onQuit(quitEvent(player));
        assertEquals(0, world.getEntitiesByClass(EnderPearl.class).size(),
            "quit must capture (and remove) the in-flight pearl");

        listener.onJoin(new PlayerJoinEvent(player, Component.text("hi")));
        assertEquals(1, world.getEntitiesByClass(EnderPearl.class).size(),
            "ON_JOIN mode must restore the pearl on join");
        pearls.shutdown();
    }

    @Test
    void onPostAuthListenerDoesNotRestoreOnJoin() {
        World world = MockBukkit.getMock().addSimpleWorld("world");
        Player player = MockBukkit.getMock().addPlayer("Thrower");
        EnderPearlPersistence pearls = new EnderPearlPersistence(persistOffPlugin());
        EnderPearlListener listener = new EnderPearlListener(pearls, "ON_POST_AUTH");
        spawnPearl(world, player);

        listener.onQuit(quitEvent(player));
        listener.onJoin(new PlayerJoinEvent(player, Component.text("hi")));
        assertEquals(0, world.getEntitiesByClass(EnderPearl.class).size(),
            "ON_POST_AUTH mode leaves restoration to the post-auth handlers");
        pearls.shutdown();
    }

    @Test
    void quitWithPersistenceOnSurvivesRestartAndRestoresOnJoin() throws Exception {
        // Issue #33: the listener path with persist-across-restarts actually ON (the other
        // listener tests run persist=false). A fresh persistence + listener after shutdown
        // stands in for a server restart; ON_JOIN must respawn the pearl.
        World world = MockBukkit.getMock().addSimpleWorld("world");
        Player player = MockBukkit.getMock().addPlayer("Thrower");
        EnderPearlPersistence first = new EnderPearlPersistence(persistOnPlugin());
        EnderPearlListener firstListener = new EnderPearlListener(first, "ON_JOIN");
        spawnPearl(world, player);

        firstListener.onQuit(quitEvent(player));
        assertEquals(0, world.getEntitiesByClass(EnderPearl.class).size(),
            "quit must capture the in-flight pearl");
        first.shutdown(); // flushes queued writes, then final synchronous save
        assertTrue(tempDir.resolve("pearls.yml").toFile().isFile(),
            "persist=on shutdown must write the pearls.yml snapshot");

        EnderPearlPersistence second = new EnderPearlPersistence(persistOnPlugin());
        EnderPearlListener secondListener = new EnderPearlListener(second, "ON_JOIN");
        secondListener.onJoin(new PlayerJoinEvent(player, Component.text("back")));
        assertEquals(1, world.getEntitiesByClass(EnderPearl.class).size(),
            "the pearl captured before the restart must be restored on join after it");
        second.shutdown();
    }

    private static PlayerQuitEvent quitEvent(Player player) {
        return new PlayerQuitEvent(player, Component.text("bye"), PlayerQuitEvent.QuitReason.DISCONNECTED);
    }

    private static void spawnPearl(World world, Player shooter) {
        EnderPearl pearl = world.spawn(new Location(world, 3, 65, 3), EnderPearl.class);
        pearl.setShooter(shooter);
        pearl.setVelocity(new Vector(1, 0, 0));
    }

    private static TestPlugin persistOffPlugin() {
        TestPlugin plugin = TestPlugin.create();
        plugin.getConfig().set("persistence.ender-pearls.enabled", true);
        plugin.getConfig().set("persistence.ender-pearls.persist-across-restarts", false);
        return plugin;
    }

    private TestPlugin persistOnPlugin() throws Exception {
        TestPlugin plugin = TestPlugin.create();
        plugin.getConfig().set("persistence.ender-pearls.enabled", true);
        plugin.getConfig().set("persistence.ender-pearls.persist-across-restarts", true);
        plugin.getConfig().set("persistence.ender-pearls.max-age-hours", 168);
        Field field = JavaPlugin.class.getDeclaredField("dataFolder");
        field.setAccessible(true);
        field.set(plugin, tempDir.toFile());
        return plugin;
    }
}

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EnderPearlListenerTest {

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
}

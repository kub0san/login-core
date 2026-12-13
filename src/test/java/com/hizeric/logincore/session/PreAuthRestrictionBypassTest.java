package com.hizeric.logincore.session;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.storage.Storage;
import io.papermc.paper.block.bed.BedEnterAction;
import io.papermc.paper.block.bed.BedRuleResult;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Cancellable;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerAttemptPickupItemEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerEditBookEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPickupItemEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end restriction bypass suite: every handler is driven with a real event for both a
 * restricted and an authenticated player. All events are constructible with proxy entities, so
 * no MockBukkit server singleton is needed.
 */
class PreAuthRestrictionBypassTest {

    @TempDir
    Path temporaryDirectory;

    private Storage storage;
    private AuthState state;
    private PreAuthRestrictionListener listener;

    @BeforeEach
    void setUp() throws Exception {
        storage = new Storage(temporaryDirectory.resolve("bypass.db"));
        state = new AuthState();
        listener = new PreAuthRestrictionListener(TestPlugin.create(), state, storage, Runnable::run);
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    @Test
    void restrictedPlayerCannotUseAnyRestrictedAction() {
        assertAllHandlersCancelled(player("RestrictedGuy"), true);
    }

    @Test
    void authenticatedPlayerCanUseEveryAction() {
        state.authenticate(TestUuids.of("AuthGuy"));
        assertAllHandlersCancelled(player("AuthGuy"), false);
    }

    @Test
    void practiceBotCanUseEveryActionWithoutAuthenticating() {
        assertAllHandlersCancelled(player("PracticeBot", true), false);
    }

    @Test
    void onlyAllowlistedCommandsPassPreAuth() {
        Player restricted = player("RestrictedGuy");
        for (String message : List.of("/login secret", "/register secret secret",
            "/logincore:login secret", "  /LOGIN secret")) {
            PlayerCommandPreprocessEvent event = new PlayerCommandPreprocessEvent(restricted, message);
            listener.onCommand(event);
            assertFalse(event.isCancelled(), message);
        }
        for (String message : List.of("/home", "/spawn", "/logincoreX status",
            "/changepassword old new", "/logincore status")) {
            PlayerCommandPreprocessEvent event = new PlayerCommandPreprocessEvent(restricted, message);
            listener.onCommand(event);
            assertTrue(event.isCancelled(), message);
        }
    }

    private void assertAllHandlersCancelled(Player subject, boolean expected) {
        PlayerMoveEvent move = new PlayerMoveEvent(subject, null, null);
        PlayerTeleportEvent teleport = new PlayerTeleportEvent(subject, null, null);
        PlayerBucketEmptyEvent bucketEmpty = new PlayerBucketEmptyEvent(
            subject, null, null, BlockFace.NORTH, Material.WATER_BUCKET, null);
        PlayerBucketFillEvent bucketFill = new PlayerBucketFillEvent(
            subject, null, null, BlockFace.NORTH, Material.WATER_BUCKET, null);
        PlayerBedEnterEvent bedEnter = new PlayerBedEnterEvent(
            subject, null, PlayerBedEnterEvent.BedEnterResult.OK, sleepingBed());
        PlayerFishEvent fish = new PlayerFishEvent(subject, null, null, PlayerFishEvent.State.FISHING);
        HangingBreakByEntityEvent hanging = new HangingBreakByEntityEvent(null, subject, null);
        PlayerInteractEvent interact = new PlayerInteractEvent(subject, Action.RIGHT_CLICK_AIR, null, block(), null);
        PlayerInteractEntityEvent interactEntity = new PlayerInteractEntityEvent(subject, null);
        PlayerDropItemEvent dropItem = new PlayerDropItemEvent(subject, null);
        PlayerPickupItemEvent pickupItem = new PlayerPickupItemEvent(subject, null, 1);
        PlayerAttemptPickupItemEvent attemptPickup = new PlayerAttemptPickupItemEvent(subject, null);
        PlayerSwapHandItemsEvent swapHands = new PlayerSwapHandItemsEvent(subject, null, null);
        VehicleEnterEvent vehicleEnter = new VehicleEnterEvent(null, subject);
        EntityDamageByEntityEvent damage = new EntityDamageByEntityEvent(
            subject, subject, DamageCause.ENTITY_ATTACK, null, 1.0D);
        EntityDamageByEntityEvent damageByEntity = new EntityDamageByEntityEvent(
            subject, subject, DamageCause.ENTITY_ATTACK, null, 1.0D);
        EntityDamageByEntityEvent projectileDamage = new EntityDamageByEntityEvent(
            projectile(subject), subject, DamageCause.PROJECTILE, null, 1.0D);
        AsyncChatEvent chat = new AsyncChatEvent(true, subject, Set.of(), null,
            Component.text("hi"), Component.text("hi"), null);
        PlayerCommandPreprocessEvent command = new PlayerCommandPreprocessEvent(subject, "/home");
        PlayerEditBookEvent editBook = new PlayerEditBookEvent(subject, 0, bookMeta(), bookMeta(), false);
        PlayerItemConsumeEvent itemConsume = new PlayerItemConsumeEvent(subject, null, EquipmentSlot.HAND);
        FoodLevelChangeEvent foodLevel = new FoodLevelChangeEvent(subject, 20);
        PlayerPortalEvent portal = new PlayerPortalEvent(subject, null, null);
        PlayerGameModeChangeEvent gameMode = new PlayerGameModeChangeEvent(subject, GameMode.CREATIVE);
        SignChangeEvent signChange = new SignChangeEvent(block(), subject, new String[]{"a", "b", "c", "d"});
        PlayerArmorStandManipulateEvent armorStand = new PlayerArmorStandManipulateEvent(
            subject, armorStand(), null, null, EquipmentSlot.HAND);
        EntityMountEvent entityMount = new EntityMountEvent(subject, entity());

        List<Case> cases = List.of(
            new Case("move", move, active -> active.onMove(move)),
            new Case("teleport", teleport, active -> active.onTeleport(teleport)),
            new Case("bucket empty", bucketEmpty, active -> active.onBucketEmpty(bucketEmpty)),
            new Case("bucket fill", bucketFill, active -> active.onBucketFill(bucketFill)),
            new Case("bed enter", bedEnter, active -> active.onBedEnter(bedEnter)),
            new Case("fish", fish, active -> active.onFish(fish)),
            new Case("hanging break", hanging, active -> active.onHangingBreakByEntity(hanging)),
            new Case("interact", interact, active -> active.onInteract(interact)),
            new Case("interact entity", interactEntity, active -> active.onInteractEntity(interactEntity)),
            new Case("drop item", dropItem, active -> active.onDropItem(dropItem)),
            new Case("pickup item", pickupItem, active -> active.onPickupItem(pickupItem)),
            new Case("attempt pickup", attemptPickup, active -> active.onAttemptPickupItem(attemptPickup)),
            new Case("swap hand items", swapHands, active -> active.onSwapHandItems(swapHands)),
            new Case("vehicle enter", vehicleEnter, active -> active.onVehicleEnter(vehicleEnter)),
            new Case("entity damage", damage, active -> active.onEntityDamage(damage)),
            new Case("entity damage by entity", damageByEntity, active -> active.onEntityDamageByEntity(damageByEntity)),
            new Case("projectile damage", projectileDamage, active -> active.onEntityDamageByEntity(projectileDamage)),
            new Case("chat", chat, active -> active.onChat(chat)),
            new Case("command", command, active -> active.onCommand(command)),
            new Case("edit book", editBook, active -> active.onEditBook(editBook)),
            new Case("item consume", itemConsume, active -> active.onItemConsume(itemConsume)),
            new Case("food level", foodLevel, active -> active.onFoodLevelChange(foodLevel)),
            new Case("portal", portal, active -> active.onPortal(portal)),
            new Case("game mode change", gameMode, active -> active.onGameModeChange(gameMode)),
            new Case("sign change", signChange, active -> active.onSignChange(signChange)),
            new Case("armor stand manipulate", armorStand, active -> active.onArmorStandManipulate(armorStand)),
            new Case("entity mount", entityMount, active -> active.onEntityMount(entityMount)));

        for (Case testCase : cases) {
            testCase.handler().accept(listener);
            assertEquals(expected, testCase.event().isCancelled(), subject.getName() + ": " + testCase.name());
        }
    }

    private static BedEnterAction sleepingBed() {
        return (BedEnterAction) Proxy.newProxyInstance(BedEnterAction.class.getClassLoader(),
            new Class<?>[]{BedEnterAction.class}, (self, method, args) ->
                "canSleep".equals(method.getName())
                    ? BedRuleResult.ALLOWED : defaultValue(method.getReturnType()));
    }

    private static BookMeta bookMeta() {
        return (BookMeta) Proxy.newProxyInstance(BookMeta.class.getClassLoader(), new Class<?>[]{BookMeta.class},
            (self, method, args) -> switch (method.getName()) {
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                default -> defaultValue(method.getReturnType());
            });
    }

    private static ArmorStand armorStand() {
        return (ArmorStand) Proxy.newProxyInstance(ArmorStand.class.getClassLoader(), new Class<?>[]{ArmorStand.class},
            (self, method, args) -> switch (method.getName()) {
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                default -> defaultValue(method.getReturnType());
            });
    }

    private static Entity entity() {
        return (Entity) Proxy.newProxyInstance(Entity.class.getClassLoader(), new Class<?>[]{Entity.class},
            (self, method, args) -> switch (method.getName()) {
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                default -> defaultValue(method.getReturnType());
            });
    }

    private static Projectile projectile(Player shooter) {
        return (Projectile) Proxy.newProxyInstance(Projectile.class.getClassLoader(), new Class<?>[]{Projectile.class},
            (self, method, args) -> switch (method.getName()) {
                case "getShooter" -> shooter;
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                default -> defaultValue(method.getReturnType());
            });
    }

    private static Player player(String name) {
        return player(name, false);
    }

    private static Player player(String name, boolean practiceBot) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (self, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getUniqueId" -> TestUuids.of(name);
                case "hasMetadata" -> practiceBot && "pvpcore_practice_bot".equals(args[0]);
                case "isOnline" -> Boolean.TRUE;
                case "getServer" -> server();
                case "sendMessage", "kick", "kickPlayer" -> null;
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "Player[" + name + "]";
                default -> defaultValue(method.getReturnType());
            });
    }

    /** Non-null clicked block: a null block makes PlayerInteractEvent start cancelled. */
    private static Block block() {
        return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[]{Block.class},
            (self, method, args) -> switch (method.getName()) {
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                default -> defaultValue(method.getReturnType());
            });
    }

    /** Minimal Server stub: PlayerCommandPreprocessEvent's 2-arg constructor reads getOnlinePlayers(). */
    private static Server server() {
        return (Server) Proxy.newProxyInstance(Server.class.getClassLoader(), new Class<?>[]{Server.class},
            (self, method, args) -> "getOnlinePlayers".equals(method.getName())
                ? Set.of() : defaultValue(method.getReturnType()));
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return '\0';
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        return 0d;
    }

    private record Case(String name, Cancellable event, Consumer<PreAuthRestrictionListener> handler) {
    }
}

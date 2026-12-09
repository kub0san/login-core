package com.hizeric.logincore.session;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.command.AdminCommand;
import com.hizeric.logincore.storage.Storage;
import io.papermc.paper.block.bed.BedEnterAction;
import io.papermc.paper.block.bed.BedRuleResult;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreAuthRestrictionListenerTest {

    @TempDir
    Path temporaryDirectory;

    private Storage storage;
    private AuthState state;
    private PreAuthRestrictionListener listener;

    @BeforeEach
    void setUp() throws Exception {
        storage = new Storage(temporaryDirectory.resolve("restrictions.db"));
        state = new AuthState();
        listener = new PreAuthRestrictionListener(TestPlugin.create(), state, storage, Runnable::run, () -> true);
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    @Test
    void onlyExactAllowlistedCommandLabelsAreAllowed() {
        assertTrue(PreAuthRestrictionListener.isCommandAllowed("/login secret"));
        assertTrue(PreAuthRestrictionListener.isCommandAllowed("/LOGIN secret"));
        assertTrue(PreAuthRestrictionListener.isCommandAllowed("  /register pass pass"));
        assertTrue(PreAuthRestrictionListener.isCommandAllowed("/changepassword old new"));
        assertTrue(PreAuthRestrictionListener.isCommandAllowed("/logincore status"));

        assertFalse(PreAuthRestrictionListener.isCommandAllowed("/logout"));
        assertFalse(PreAuthRestrictionListener.isCommandAllowed("/loginanything pass"));
        assertFalse(PreAuthRestrictionListener.isCommandAllowed("/logincoreX status"));
        assertFalse(PreAuthRestrictionListener.isCommandAllowed("login"));
        assertFalse(PreAuthRestrictionListener.isCommandAllowed(null));
    }

    @Test
    void unclassifiedAndOfflineNamesFailClosed() throws Exception {
        listener.onJoin(player("UnknownGuy"));
        assertTrue(listener.shouldRestrict(player("UnknownGuy")));

        storage.setClassification("OfflineGuy", "OFFLINE").get();
        listener.onJoin(player("OfflineGuy"));
        assertTrue(listener.shouldRestrict(player("OfflineGuy")));

        state.authenticate(TestUuids.of("offlineguy"));
        assertFalse(listener.shouldRestrict(player("OfflineGuy")));
    }

    @Test
    void premiumClassificationBypassesRestrictions() throws Exception {
        storage.setClassification("PremiumGuy", "PREMIUM").get();

        listener.onJoin(player("PremiumGuy"));
        await(() -> state.isAuthenticated(TestUuids.of("premiumguy")));

        assertTrue(state.isAuthenticated(TestUuids.of("premiumguy")));
        assertFalse(listener.shouldRestrict(player("PREMIUMGUY")));
    }

    @Test
    void storedPremiumIsKickedWhenPremiumSupportUnavailable() throws Exception {
        listener = new PreAuthRestrictionListener(TestPlugin.create(), state, storage, Runnable::run, () -> false);
        storage.setClassification("PremiumGuy", "PREMIUM").get();
        List<String> kicks = new CopyOnWriteArrayList<>();

        listener.onJoin(player("PremiumGuy", kicks));
        await(() -> !kicks.isEmpty());

        assertFalse(kicks.isEmpty(), "stored PREMIUM must be kicked when premium support is unavailable");
        assertTrue(kicks.get(0).toLowerCase().contains("unavailable"), kicks.toString());
        assertFalse(state.isAuthenticated(TestUuids.of("premiumguy")));
        assertTrue(listener.shouldRestrict(player("PremiumGuy")));
    }

    @Test
    void storedPremiumBypassesWhenPremiumSupportAvailable() throws Exception {
        storage.setClassification("PremiumGuy", "PREMIUM").get();
        List<String> kicks = new CopyOnWriteArrayList<>();

        listener.onJoin(player("PremiumGuy", kicks));
        await(() -> state.isAuthenticated(TestUuids.of("premiumguy")));

        assertTrue(state.isAuthenticated(TestUuids.of("premiumguy")));
        assertFalse(listener.shouldRestrict(player("PREMIUMGUY")));
        assertTrue(kicks.isEmpty(), kicks.toString());
    }

    @Test
    void failedClassificationLookupLeavesPlayerRestricted() {
        storage.close();

        listener.onJoin(player("UnknownGuy"));

        assertFalse(state.isAuthenticated(TestUuids.of("unknownguy")));
        assertTrue(listener.shouldRestrict(player("UnknownGuy")));
    }

    @Test
    void timeoutStartsAtExactlySixtySeconds() {
        long joined = 1_000L;
        assertFalse(PreAuthRestrictionListener.isTimedOut(joined, joined + 59_999L, 60_000L));
        assertTrue(PreAuthRestrictionListener.isTimedOut(joined, joined + 60_000L, 60_000L));
    }

    @Test
    void quitClearsPendingLoginPremiumCacheAndAuthState() throws Exception {
        storage.setClassification("PremiumGuy", "PREMIUM").get();
        listener.onJoin(player("PremiumGuy"));
        assertTrue(listener.hasPendingLogin("PremiumGuy"));
        await(() -> state.isAuthenticated(TestUuids.of("premiumguy")));
        assertTrue(state.isAuthenticated(TestUuids.of("premiumguy")));

        listener.onQuit(player("PremiumGuy"));

        assertFalse(listener.hasPendingLogin("premiumguy"));
        assertFalse(state.isAuthenticated(TestUuids.of("PremiumGuy")));
        assertTrue(listener.shouldRestrict(player("PremiumGuy")));
    }

    @Test
    void cancelIfRestrictedCancelsOnlyRestrictedPlayers() {
        Player restricted = player("RestrictedGuy");
        state.authenticate(TestUuids.of("AuthGuy"));
        Player authenticated = player("AuthGuy");
        RecordingCancellable restrictedEvent = new RecordingCancellable();
        RecordingCancellable authenticatedEvent = new RecordingCancellable();
        RecordingCancellable noPlayerEvent = new RecordingCancellable();

        assertTrue(listener.cancelIfRestricted(restricted, restrictedEvent));
        assertTrue(restrictedEvent.isCancelled());

        assertFalse(listener.cancelIfRestricted(authenticated, authenticatedEvent));
        assertFalse(authenticatedEvent.isCancelled());

        assertFalse(listener.cancelIfRestricted(null, noPlayerEvent));
        assertFalse(noPlayerEvent.isCancelled());
    }

    @Test
    void allPreAuthHandlersAreRegistered() {
        Set<String> required = Set.of("onBlockBreak", "onBlockPlace", "onSwapHandItems",
            "onVehicleEnter", "onAttemptPickupItem", "onProjectileDamage", "onTeleport",
            "onBucketEmpty", "onBucketFill", "onBedEnter", "onFish", "onHangingBreakByEntity");
        Set<String> found = new HashSet<>();
        for (Method method : PreAuthRestrictionListener.class.getDeclaredMethods()) {
            EventHandler annotation = method.getAnnotation(EventHandler.class);
            if (annotation == null || !required.contains(method.getName())) {
                continue;
            }
            found.add(method.getName());
            assertEquals(EventPriority.LOWEST, annotation.priority(), method.getName());
            assertTrue(annotation.ignoreCancelled(), method.getName());
        }
        assertEquals(required, found);
    }

    @Test
    void projectileShotByRestrictedPlayerIsCancelled() {
        Player shooter = player("RestrictedShooter");
        Player victim = player("Victim");
        state.authenticate(TestUuids.of("victim"));
        Projectile projectile = projectile(shooter);
        // The 4-arg overload builds a DamageSource via Bukkit.getUnsafe(), which is unset in unit tests.
        EntityDamageByEntityEvent event =
            new EntityDamageByEntityEvent(projectile, victim, DamageCause.PROJECTILE, null, 1.0D);

        listener.onProjectileDamage(event);

        assertTrue(event.isCancelled());
    }

    @Test
    void logincoreSubcommandPassesListenerButAdminCommandDeniesIt() {
        List<String> messages = new CopyOnWriteArrayList<>();
        Player restricted = commandPlayer("RestrictedGuy", false, messages);
        PlayerCommandPreprocessEvent event = new PlayerCommandPreprocessEvent(restricted, "/logincore status");

        listener.onCommand(event);

        assertFalse(event.isCancelled(), "the allowlist controls command allowance, not admin permissions");
        assertTrue(messages.isEmpty(), messages.toString());

        AdminCommand admin = new AdminCommand(null, null, null, null, null);
        assertTrue(admin.onCommand(restricted, null, "logincore", new String[]{"status"}));
        assertTrue(messages.stream().anyMatch(text -> text.contains("do not have permission")),
            messages.toString());
    }

    @Test
    void newHandlersCancelOnlyRestrictedPlayers() {
        Player restricted = player("RestrictedGuy");
        state.authenticate(TestUuids.of("AuthGuy"));
        Player authenticated = player("AuthGuy");

        assertHandlerCancellation(restricted, true);
        assertHandlerCancellation(authenticated, false);
    }

    private void assertHandlerCancellation(Player subject, boolean expected) {
        PlayerTeleportEvent teleport = new PlayerTeleportEvent(subject, null, null);
        PlayerBucketEmptyEvent bucketEmpty = new PlayerBucketEmptyEvent(
            subject, null, null, BlockFace.NORTH, Material.WATER_BUCKET, null);
        PlayerBucketFillEvent bucketFill = new PlayerBucketFillEvent(
            subject, null, null, BlockFace.NORTH, Material.WATER_BUCKET, null);
        PlayerBedEnterEvent bedEnter = new PlayerBedEnterEvent(
            subject, null, PlayerBedEnterEvent.BedEnterResult.OK, sleepingBed());
        PlayerFishEvent fish = new PlayerFishEvent(subject, null, null, PlayerFishEvent.State.FISHING);
        HangingBreakByEntityEvent hanging = new HangingBreakByEntityEvent(null, subject);

        for (Case testCase : List.of(
            new Case("teleport", teleport, active -> active.onTeleport(teleport)),
            new Case("bucket empty", bucketEmpty, active -> active.onBucketEmpty(bucketEmpty)),
            new Case("bucket fill", bucketFill, active -> active.onBucketFill(bucketFill)),
            new Case("bed enter", bedEnter, active -> active.onBedEnter(bedEnter)),
            new Case("fish", fish, active -> active.onFish(fish)),
            new Case("hanging break", hanging, active -> active.onHangingBreakByEntity(hanging)))) {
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

    private static Player commandPlayer(String name, boolean hasPermission, List<String> messages) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (self, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getUniqueId" -> TestUuids.of(name);
                case "hasPermission" -> hasPermission;
                case "isOnline" -> Boolean.TRUE;
                case "getServer" -> server();
                case "sendMessage" -> {
                    messages.add(kickText(args[args.length - 1]));
                    yield null;
                }
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "Player[" + name + "]";
                default -> defaultValue(method.getReturnType());
            });
    }

    private record Case(String name, Cancellable event, Consumer<PreAuthRestrictionListener> handler) {
    }

    private static final class RecordingCancellable implements Cancellable {
        private boolean cancelled;

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void setCancelled(boolean cancel) {
            cancelled = cancel;
        }
    }

    private static Projectile projectile(Player shooter) {
        return (Projectile) Proxy.newProxyInstance(Projectile.class.getClassLoader(), new Class<?>[]{Projectile.class},
            (self, method, args) -> switch (method.getName()) {
                case "getShooter" -> shooter;
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "Projectile[" + shooter + "]";
                default -> defaultValue(method.getReturnType());
            });
    }

    private static String kickText(Object value) {
        if (value instanceof Component component) {
            return PlainTextComponentSerializer.plainText().serialize(component);
        }
        return String.valueOf(value);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2_000L;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
    }

    private static Player player(String name) {
        return player(name, null);
    }

    private static Player player(String name, List<String> kicks) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (self, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getUniqueId" -> TestUuids.of(name);
                case "isOnline" -> Boolean.TRUE;
                case "getServer" -> server();
                case "kick", "kickPlayer" -> {
                    if (kicks != null) {
                        kicks.add(kickText(args[0]));
                    }
                    yield null;
                }
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "Player[" + name + "]";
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
}

package com.hizeric.logincore.session;

import com.hizeric.logincore.auth.AuthService;
import com.hizeric.logincore.bedrock.BedrockSettings;
import com.hizeric.logincore.config.Settings;
import com.hizeric.logincore.bedrock.BedrockSupport;
import com.hizeric.logincore.command.InputSanitizer;
import com.hizeric.logincore.events.LoginEvent;
import com.hizeric.logincore.storage.Storage;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerAttemptPickupItemEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerEditBookEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPickupItemEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;

/** Restricts players until they are authenticated. */
public final class PreAuthRestrictionListener implements Listener {

    // "claim" verifies the old account's password itself and never grants a session, so it is
    // safe to allow pre-auth (the player is by definition not logged in under the new name).
    private static final Set<String> ALLOWED_COMMANDS =
        Set.of("login", "register", "claim");
    private static final long CHECK_PERIOD_TICKS = 100L; // 5 seconds at 20 TPS
    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();
    private static final Component COMMAND_DENIED =
        MINI_MESSAGE.deserialize("<red>Log in first: /login or /register.");
    private static final Component MOVE_DENIED =
        MINI_MESSAGE.deserialize("<yellow>Log in to move.");
    private static final Component TIMEOUT_KICK =
        MINI_MESSAGE.deserialize("<red>Login timed out. Reconnect and log in.");

    private final JavaPlugin plugin;
    private final AuthState authState;
    private final Storage storage;
    private final AccountCookie accountCookie;
    private final Executor workers;
    private final Consumer<Runnable> onMain;
    private final ConcurrentMap<String, Long> joinedAt = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, UUID> joinedUuids = new ConcurrentHashMap<>();
    private final Set<String> moveWarned = ConcurrentHashMap.newKeySet();
    /** Bedrock form close/reshow count per player UUID for this join. */
    private final ConcurrentMap<UUID, Integer> formReshows = new ConcurrentHashMap<>();
    private final BedrockSupport bedrock;
    private final BedrockSettings bedrockSettings;
    private final AuthService authService;
    private final SessionStore sessions;
    private final SessionSettings sessionSettings;
    private volatile BukkitTask timeoutTask;
    private volatile Supplier<Settings> settingsSupplier = Settings::defaults;

    /** Live settings source (production wiring points this at the plugin's volatile snapshot). */
    public void setSettingsSupplier(Supplier<Settings> supplier) {
        if (supplier != null) {
            this.settingsSupplier = supplier;
        }
    }

    private Settings settings() {
        Settings current = settingsSupplier.get();
        return current != null ? current : Settings.defaults();
    }

    private Settings.RestrictionsSettings restrictions() {
        return settings().restrictions();
    }

    /** Test seam: runs main-thread callbacks inline; production wiring passes a scheduling seam. */
    public PreAuthRestrictionListener(JavaPlugin plugin, AuthState authState, Storage storage, Executor workers) {
        this(plugin, authState, storage, workers, Runnable::run);
    }

    public PreAuthRestrictionListener(JavaPlugin plugin, AuthState authState, Storage storage, Executor workers,
                                      Consumer<Runnable> onMain) {
        this(plugin, authState, storage, workers, onMain, BedrockSupport.DISABLED, null,
            BedrockSettings.disabled());
    }

    public PreAuthRestrictionListener(JavaPlugin plugin, AuthState authState, Storage storage, Executor workers,
                                      Consumer<Runnable> onMain, BedrockSupport bedrock,
                                      AuthService authService, BedrockSettings bedrockSettings) {
        this(plugin, authState, storage, workers, onMain, bedrock, authService, bedrockSettings,
            null, SessionSettings.disabled());
    }

    /** Production wiring with persistent-session cookie restore (Phase C); null sessions = disabled. */
    public PreAuthRestrictionListener(JavaPlugin plugin, AuthState authState, Storage storage, Executor workers,
                                      Consumer<Runnable> onMain, BedrockSupport bedrock,
                                      AuthService authService, BedrockSettings bedrockSettings,
                                      SessionStore sessions, SessionSettings sessionSettings) {
        this.plugin = plugin;
        this.authState = authState;
        this.storage = storage;
        this.accountCookie = new AccountCookie(plugin);
        this.workers = workers;
        this.onMain = onMain;
        this.bedrock = bedrock != null ? bedrock : BedrockSupport.DISABLED;
        this.authService = authService;
        this.bedrockSettings = bedrockSettings != null ? bedrockSettings : BedrockSettings.disabled();
        this.sessions = sessions;
        this.sessionSettings = sessionSettings != null ? sessionSettings : SessionSettings.disabled();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        onJoin(event.getPlayer());
        if (restrictions().hideJoinQuit() && isRestricted(event.getPlayer())) {
            try {
                event.joinMessage(null);
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.FINE, "Could not hide join message", ex);
            }
        }
    }

    void onJoin(Player player) {
        if (player == null || isPracticeBot(player)) {
            // Practice bots are never tracked, so no restore prompt and no timeout kick.
            return;
        }
        String name = normalize(player.getName());
        joinedAt.put(name, System.currentTimeMillis());
        joinedUuids.put(name, player.getUniqueId());
        moveWarned.remove(name);
        scheduleTimeoutCheck();
        scheduleRestorePrompt(player, name);
    }

    /** Post-join best-effort account restore and login/register prompt; no storage work on the join thread. */
    private void scheduleRestorePrompt(Player player, String name) {
        try {
            Runnable task = () -> restoreAndPrompt(player, name);
            if (plugin.isEnabled()) {
                Bukkit.getScheduler().runTaskLater(plugin, task, 1L);
            } else {
                task.run();
            }
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "Could not schedule account restore for " + logName(name), ex);
        }
    }

    /** Chained restore: no blocking join on a worker, every stage re-checks the player's state. */
    private void restoreAndPrompt(Player player, String name) {
        if (!restoreAllowed(player, name)) {
            return;
        }
        try {
            accountCookie.read(player)
                .thenComposeAsync(token -> {
                    if (!restoreAllowed(player, name) || token == null || token.isBlank()) {
                        return CompletableFuture.completedFuture(Optional.<String>empty());
                    }
                    // Keep the raw token: storage verifies the hash and consumes it by raw value.
                    return storage.findEvicted(token, name, player.getAddress())
                        .thenApply(found -> found.isPresent()
                            ? Optional.of(token) : Optional.<String>empty());
                }, workers)
                .thenComposeAsync(token -> {
                    if (!restoreAllowed(player, name) || token.isEmpty()) {
                        return CompletableFuture.completedFuture(Storage.RestoreResult.NOT_FOUND);
                    }
                    return storage.restoreEvicted(token.orElseThrow(), name, name, player.getAddress());
                }, workers)
                .thenComposeAsync(result -> {
                    if (!restoreAllowed(player, name)) {
                        return CompletableFuture.completedFuture(false);
                    }
                    if (result == Storage.RestoreResult.RESTORED) {
                        plugin.getLogger().info("restored evicted account for " + logName(name));
                    } else if (result == Storage.RestoreResult.COLLISION) {
                        // Another account owns the name: keep the evicted row untouched.
                        plugin.getLogger().warning("Account restore for " + logName(name)
                            + " collided; the archived account was kept.");
                    }
                    return storage.isRegistered(name);
                }, workers)
                .thenComposeAsync(registered -> restoreSessionThenPrompt(player, name,
                    Boolean.TRUE.equals(registered)), workers)
                .exceptionally(ex -> {
                    Throwable cause = ex instanceof CompletionException && ex.getCause() != null
                        ? ex.getCause() : ex;
                    plugin.getLogger().log(Level.WARNING, "Could not restore account for " + logName(name), cause);
                    return null;
                });
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "Could not read account cookie for " + logName(name), ex);
        }
    }

    /**
     * Persistent-session cookie restore (Phase C3), inserted after the evicted-account restore
     * and before the password prompt. PREMIUM-classified and Bedrock players are refused before
     * any session lookup ({@link SessionStore#eligibleForSession}). A RESTORE verdict grants only
     * through the atomic consume+rotate (the race gate); IP_CHANGED/EXPIRED revoke the presented
     * session and fall through to the normal prompt. All storage work runs async via the Db
     * thread/workers; authentication and the new cookie happen on main.
     */
    private CompletableFuture<Void> restoreSessionThenPrompt(Player player, String name, boolean registered) {
        boolean bedrockPlayer = bedrock.isBedrock(player.getUniqueId());
        if (sessions == null || !sessionSettings.enabled() || !sessionSettings.requiresCookie()
                || bedrockPlayer || !restoreAllowed(player, name)) {
            if (restoreAllowed(player, name)) {
                showPrompt(player, name, registered);
            }
            return CompletableFuture.completedFuture(null);
        }
        return storage.classification(name)
            .thenComposeAsync(classification -> {
                if (!restoreAllowed(player, name)) {
                    return CompletableFuture.completedFuture(null);
                }
                if (!SessionStore.eligibleForSession(classification.orElse(null), bedrockPlayer)) {
                    showPrompt(player, name, registered);
                    return CompletableFuture.completedFuture(null);
                }
                return accountCookie.readSession(player)
                    .thenComposeAsync(raw -> sessionByCookie(player, name, registered, raw), workers);
            }, workers)
            .exceptionally(ex -> {
                Throwable cause = ex instanceof CompletionException && ex.getCause() != null
                    ? ex.getCause() : ex;
                plugin.getLogger().log(Level.WARNING, "Session restore failed for " + logName(name), cause);
                if (restoreAllowed(player, name)) {
                    showPrompt(player, name, registered);
                }
                return null;
            });
    }

    private CompletableFuture<Void> sessionByCookie(Player player, String name, boolean registered, String raw) {
        if (!restoreAllowed(player, name) || raw == null || raw.isBlank()) {
            if (restoreAllowed(player, name)) {
                showPrompt(player, name, registered);
            }
            return CompletableFuture.completedFuture(null);
        }
        long now = System.currentTimeMillis();
        String ipKey = sessionSettings.checksIp()
            ? IpNormalizer.key(player.getAddress(), sessionSettings.ipMatch()) : null;
        return sessions.findByCookie(raw, name)
            .thenComposeAsync(found -> {
                if (!restoreAllowed(player, name) || found.isEmpty()) {
                    if (restoreAllowed(player, name)) {
                        showPrompt(player, name, registered);
                    }
                    return CompletableFuture.completedFuture(null);
                }
                SessionStore.Stored stored = found.orElseThrow();
                SessionPolicy.Verdict verdict = SessionPolicy.decide(sessionSettings, stored.candidate(),
                    true, ipKey, now);
                return switch (verdict) {
                    case RESTORE -> sessions.consumeAndRotate(raw, name, now,
                            stored.candidate().expiresAt(),
                            sessionSettings.maxSessionsPerAccount())
                        .thenComposeAsync(rotated -> {
                            if (!restoreAllowed(player, name) || rotated.isEmpty()) {
                                if (restoreAllowed(player, name)) {
                                    showPrompt(player, name, registered);
                                }
                                return CompletableFuture.completedFuture(null);
                            }
                            return storage.setLoggedIn(name).thenAccept(ignored -> onMain.accept(() -> {
                                if (!restoreAllowed(player, name)) {
                                    return;
                                }
                                authState.authenticate(player.getUniqueId());
                                try {
                                    accountCookie.storeSession(player, rotated.orElseThrow().rawToken());
                                } catch (RuntimeException ex) {
                                    plugin.getLogger().log(Level.WARNING, "Could not store rotated session cookie for "
                                        + logName(name), ex);
                                }
                                plugin.getServer().getPluginManager().callEvent(new LoginEvent(player));
                                plugin.getLogger().info("restored session for " + logName(name));
                            }));
                        }, workers);
                    case IP_CHANGED -> sessions.revoke(stored.id(), "IP_CHANGED", now)
                        .thenRun(() -> {
                            if (restoreAllowed(player, name)) {
                                onMain.accept(() -> {
                                    if (player.isOnline()) {
                                        player.sendMessage(MINI_MESSAGE.deserialize(
                                            "<yellow>Your session expired. Log in again."));
                                    }
                                });
                                showPrompt(player, name, registered);
                            }
                        });
                    case EXPIRED -> sessions.revoke(stored.id(), "EXPIRED", now)
                        .thenRun(() -> promptIfAllowed(player, name, registered));
                    case NONE -> {
                        promptIfAllowed(player, name, registered);
                        yield CompletableFuture.completedFuture(null);
                    }
                };
            }, workers);
    }

    private void promptIfAllowed(Player player, String name, boolean registered) {
        if (restoreAllowed(player, name)) {
            showPrompt(player, name, registered);
        }
    }

    private boolean restoreAllowed(Player player, String name) {
        return player.isOnline() && joinedAt.containsKey(name) && isRestricted(player);
    }

    private void showPrompt(Player player, String name, boolean registered) {
        if (bedrockSettings.enabled() && bedrock.isBedrock(player.getUniqueId())) {
            showBedrockPrompt(player, name, registered);
            return;
        }
        if (!AccountDialogs.isSupported() || !AccountDialogs.canBuild() || !AccountDialogs.canShow()) {
            // No dialog API on this runtime: never leave the player without a prompt.
            sendTextPrompt(player, registered);
            return;
        }
        onMain.accept(() -> {
            try {
                if (!player.isOnline() || !joinedAt.containsKey(name) || !isRestricted(player)) {
                    return;
                }
                io.papermc.paper.dialog.Dialog dialog = buildJavaDialog(player, registered);
                if (!AccountDialogs.show(player, dialog)) {
                    sendTextPrompt(player, registered);
                }
            } catch (RuntimeException | LinkageError ex) {
                plugin.getLogger().log(Level.WARNING, "Could not show account dialog for " + logName(name), ex);
                sendTextPrompt(player, registered);
            }
        });
    }

    /**
     * Java dialog with a direct {@link AuthService} callback (no dispatched command, so the
     * password never reaches the server log). Falls back to the command-template dialog if the
     * callback API cannot be linked or built on this runtime.
     */
    private io.papermc.paper.dialog.Dialog buildJavaDialog(Player player, boolean registered) {
        if (authService == null) {
            return registered ? AccountDialogs.buildLoginDialog() : AccountDialogs.buildRegisterDialog();
        }
        try {
            UUID playerId = player.getUniqueId();
            var callback = new io.papermc.paper.registry.data.dialog.action.DialogActionCallback() {
                @Override
                public void accept(io.papermc.paper.dialog.DialogResponseView view, Audience audience) {
                    if (!(audience instanceof Player responder)
                            || !playerId.equals(responder.getUniqueId())) {
                        return;
                    }
                    String password = view.getText("password");
                    if (password == null) {
                        return;
                    }
                    // Cheap bookkeeping here; AuthService hops to the worker pool for all I/O.
                    if (registered) {
                        authService.submitLogin(player, password);
                    } else {
                        authService.submitRegister(player, password, view.getText("confirm"));
                    }
                }
            };
            return registered
                ? AccountDialogs.buildLoginDialog(callback)
                : AccountDialogs.buildRegisterDialog(callback);
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().log(Level.WARNING, "Dialog callback unavailable; falling back to command dialog", ex);
            return registered ? AccountDialogs.buildLoginDialog() : AccountDialogs.buildRegisterDialog();
        }
    }

    private void showBedrockPrompt(Player player, String name, boolean registered) {
        UUID playerId = player.getUniqueId();
        // TRUSTED mode: a Floodgate-linked, already-registered account (linked-only was
        // validated at startup) needs no password. An unregistered name falls through to the
        // form/text prompts below: a linked Bedrock identity must never become an account (or
        // an authenticated session) without registering one. Runtime semantics of Floodgate
        // linking are UNVERIFIED without a Geyser lane. No stored Floodgate UUID is bound to
        // Bedrock accounts (registration stores a name-derived UUID and Bedrock pre-login
        // creates no stable identity), so there is no stored UUID to compare here.
        if (bedrockSettings.trustedMode() && bedrock.isLinked(playerId) && registered) {
            try {
                storage.setLoggedIn(name).whenComplete((ignored, error) -> {
                    if (error != null) {
                        plugin.getLogger().log(Level.WARNING, "Could not mark trusted Bedrock login for "
                            + logName(name), error);
                        return;
                    }
                    onMain.accept(() -> {
                        if (player.isOnline() && joinedAt.containsKey(name) && isRestricted(player)) {
                            formReshows.remove(playerId);
                            authState.authenticate(playerId);
                            plugin.getServer().getPluginManager().callEvent(new LoginEvent(player));
                        }
                    });
                });
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Could not mark trusted Bedrock login for " + logName(name), ex);
            }
            return;
        }
        if (!bedrockSettings.forms() || authService == null) {
            sendTextPrompt(player, registered);
            return;
        }
        onMain.accept(() -> {
            try {
                if (!player.isOnline() || !joinedAt.containsKey(name) || !isRestricted(player)) {
                    return;
                }
                boolean sent = bedrock.sendAuthForm(player, registered,
                    submission -> submitBedrockForm(player, registered, submission),
                    () -> onBedrockFormClosed(player, name, registered));
                if (!sent) {
                    sendTextPrompt(player, registered);
                }
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Could not send Bedrock auth form for " + logName(name), ex);
                sendTextPrompt(player, registered);
            }
        });
    }

    private void submitBedrockForm(Player player, boolean registered, BedrockSupport.Submission submission) {
        formReshows.remove(player.getUniqueId());
        if (authService == null || submission == null) {
            sendTextPrompt(player, registered);
            return;
        }
        if (registered) {
            authService.submitLogin(player, submission.password());
        } else {
            authService.submitRegister(player, submission.password(), submission.confirm());
        }
    }

    /** Form callbacks may arrive off the main thread: only count here, reshow via the scheduler. */
    private void onBedrockFormClosed(Player player, String name, boolean registered) {
        UUID playerId = player.getUniqueId();
        int closed = formReshows.merge(playerId, 1, Integer::sum);
        if (closed > bedrockSettings.reshowLimit()) {
            formReshows.remove(playerId);
            sendTextPrompt(player, registered);
            return;
        }
        try {
            if (plugin.isEnabled()) {
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (player.isOnline() && joinedAt.containsKey(name) && isRestricted(player)) {
                        showBedrockPrompt(player, name, registered);
                    }
                }, 20L);
            } else {
                onMain.accept(() -> {
                    if (player.isOnline() && isRestricted(player)) {
                        showBedrockPrompt(player, name, registered);
                    }
                });
            }
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "Could not reshow Bedrock auth form for " + logName(name), ex);
            sendTextPrompt(player, registered);
        }
    }

    private void sendTextPrompt(Player player, boolean registered) {
        onMain.accept(() -> {
            if (player.isOnline() && isRestricted(player)) {
                player.sendMessage(MINI_MESSAGE.deserialize(registered
                    ? "<yellow>Log in with /login <password>"
                    : "<yellow>Register with /register <password> <password>"));
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (restrictions().hideJoinQuit() && isRestricted(event.getPlayer())) {
            try {
                event.quitMessage(null);
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.FINE, "Could not hide quit message", ex);
            }
        }
        onQuit(event.getPlayer());
    }

    void onQuit(Player player) {
        if (player != null) {
            cleanup(normalize(player.getName()), player.getUniqueId());
        }
    }

    /**
     * {@code /logout} seam: drops this connection's auth state but keeps it tracked, so the
     * unauthenticated timeout and the login prompt still apply. Deliberately not
     * {@link #cleanup} (that is for quit/kick, where the connection is gone).
     */
    public void deauthenticate(Player player) {
        if (player == null) {
            return;
        }
        String name = normalize(player.getName());
        authState.logout(player.getUniqueId());
        joinedAt.put(name, System.currentTimeMillis());
        joinedUuids.put(name, player.getUniqueId());
        moveWarned.remove(name);
        scheduleTimeoutCheck();
        scheduleRestorePrompt(player, name);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerKick(PlayerKickEvent event) {
        onKick(event.getPlayer());
    }

    void onKick(Player player) {
        if (player != null) {
            cleanup(normalize(player.getName()), player.getUniqueId());
        }
    }

    /** Shared quit/kick/timeout cleanup: a kicked pre-auth player must not stay authenticated. */
    private void cleanup(String name, UUID uuid) {
        joinedAt.remove(name);
        joinedUuids.remove(name);
        moveWarned.remove(name);
        if (uuid != null) {
            formReshows.remove(uuid);
        }
        authState.logout(uuid);
        if (joinedAt.isEmpty() && timeoutTask != null) {
            timeoutTask.cancel();
            timeoutTask = null;
        }
    }

    // PvPCore practice bots are fake ServerPlayers spawned server-side and never authenticate;
    // PvPCore marks them with this metadata key (PracticeModule.BOT_METADATA) precisely so auth
    // plugins skip them. Every handler here funnels through isRestricted, so this one guard
    // exempts bots from all pre-auth restrictions without touching real players.
    static boolean isPracticeBot(Player player) {
        return player != null && player.hasMetadata("pvpcore_practice_bot");
    }

    boolean isRestricted(Player player) {
        return player == null
            || (!isPracticeBot(player) && !authState.isAuthenticated(player.getUniqueId()));
    }

    boolean cancelIfRestricted(Player player, Cancellable event) {
        if (player == null || !isRestricted(player)) {
            return false;
        }
        event.setCancelled(true);
        return true;
    }

    /** Test-only hook for PreAuthRestrictionListener tests; not used by production code. */
    boolean hasPendingLogin(String name) {
        return name != null && joinedAt.containsKey(normalize(name));
    }

    static boolean isCommandAllowed(String message) {
        return isCommandAllowed(message, ALLOWED_COMMANDS);
    }

    static boolean isCommandAllowed(String message, Set<String> allowed) {
        if (message == null || allowed == null) {
            return false;
        }
        String trimmed = message.stripLeading();
        if (!trimmed.startsWith("/")) {
            return false;
        }
        String label = trimmed.substring(1).split("\\s", 2)[0];
        int colon = label.indexOf(':');
        if (colon >= 0) {
            label = label.substring(colon + 1);
        }
        return allowed.contains(label.toLowerCase(Locale.ROOT));
    }

    private boolean commandAllowedNow(String message) {
        return isCommandAllowed(message, restrictions().allowCommands());
    }

    static boolean isTimedOut(long joinedAtMillis, long nowMillis, long timeoutMillis) {
        return nowMillis - joinedAtMillis >= timeoutMillis;
    }

    private void scheduleTimeoutCheck() {
        if (!plugin.isEnabled() || timeoutTask != null) {
            return;
        }
        timeoutTask = Bukkit.getScheduler().runTaskTimer(
            plugin, this::checkTimeouts, CHECK_PERIOD_TICKS, CHECK_PERIOD_TICKS);
    }

    private void checkTimeouts() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> entry : joinedAt.entrySet()) {
            String name = entry.getKey();
            if (!isTimedOut(entry.getValue(), now, settings().login().timeout().toMillis())) {
                continue;
            }
            UUID uuid = joinedUuids.get(name);
            Player player = uuid != null ? Bukkit.getPlayer(uuid) : Bukkit.getPlayerExact(name);
            if (player != null && !isRestricted(player)) {
                // Authenticated: stop scanning this player every 5s. Prune join tracking
                // only — cleanup() would also log them out.
                joinedAt.remove(name);
                joinedUuids.remove(name);
                moveWarned.remove(name);
                continue;
            }
            cleanup(name, player != null ? player.getUniqueId() : joinedUuids.get(name));
            if (player != null && player.isOnline()) {
                player.kick(TIMEOUT_KICK);
            }
        }
        if (joinedAt.isEmpty() && timeoutTask != null) {
            timeoutTask.cancel();
            timeoutTask = null;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onChat(AsyncChatEvent event) {
        // allow-chat false (default/today): cancel, which also hides the message from everyone.
        if (restrictions().allowChat()) {
            return;
        }
        if (cancelIfRestricted(event.getPlayer(), event)) {
            event.getPlayer().sendMessage(COMMAND_DENIED);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (commandAllowedNow(event.getMessage())) {
            return;
        }
        if (cancelIfRestricted(event.getPlayer(), event)) {
            event.getPlayer().sendMessage(COMMAND_DENIED);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onMove(PlayerMoveEvent event) {
        if (restrictions().allowMove()) {
            return;
        }
        Player player = event.getPlayer();
        if (!cancelIfRestricted(player, event)) {
            return;
        }
        // Movement fires every tick; warn once per join rather than flooding chat.
        if (moveWarned.add(normalize(player.getName()))) {
            player.sendMessage(MOVE_DENIED);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            cancelIfRestricted(player, event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player) {
            cancelIfRestricted(player, event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player player) {
            cancelIfRestricted(player, event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInteract(PlayerInteractEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onEntityDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player player) {
            cancelIfRestricted(player, event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player player) {
            cancelIfRestricted(player, event);
        } else if (event.getDamager() instanceof Projectile proj
            && proj.getShooter() instanceof Player shooter && isRestricted(shooter)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onDropItem(PlayerDropItemEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onPickupItem(PlayerPickupItemEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onBlockBreak(BlockBreakEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onBlockPlace(BlockPlaceEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onSwapHandItems(PlayerSwapHandItemsEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onVehicleEnter(VehicleEnterEvent event) {
        if (event.getEntered() instanceof Player player) {
            cancelIfRestricted(player, event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onAttemptPickupItem(PlayerAttemptPickupItemEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onTeleport(PlayerTeleportEvent event) {
        Settings.RestrictionsSettings restrictions = restrictions();
        if (restrictions.allowTeleportWhenUnauth()) {
            return;
        }
        if (!restrictions.cancelTeleportEvents()) {
            return;
        }
        if (event.getCause() == PlayerTeleportEvent.TeleportCause.ENDER_PEARL
                && restrictions.allowEnderPearlTeleport()) {
            return;
        }
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onEntityTarget(EntityTargetEvent event) {
        if (event.getTarget() instanceof Player player) {
            cancelIfRestricted(player, event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onToggleFlight(PlayerToggleFlightEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }
    // No ProjectileLaunch handler: unauthenticated pearl throws must launch (teleport is
    // cancelled above unless allowed); damage-by-entity already gates restricted shooters.

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onBucketFill(PlayerBucketFillEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onBedEnter(PlayerBedEnterEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onFish(PlayerFishEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onHangingBreakByEntity(HangingBreakByEntityEvent event) {
        if (event.getRemover() instanceof Player player) {
            cancelIfRestricted(player, event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onCommandSend(PlayerCommandSendEvent event) {
        if (!isRestricted(event.getPlayer())) {
            return;
        }
        event.getCommands().removeIf(command -> {
            String label = command;
            int colon = label.indexOf(':');
            if (colon >= 0) {
                label = label.substring(colon + 1);
            }
            return !restrictions().allowCommands().contains(label.toLowerCase(Locale.ROOT));
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onEditBook(PlayerEditBookEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onItemConsume(PlayerItemConsumeEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onFoodLevelChange(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player) {
            cancelIfRestricted(player, event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onPortal(PlayerPortalEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onSignChange(SignChangeEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onArmorStandManipulate(PlayerArmorStandManipulateEvent event) {
        cancelIfRestricted(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onEntityMount(EntityMountEvent event) {
        if (event.getEntity() instanceof Player player) {
            cancelIfRestricted(player, event);
        }
    }

    /** Sanitizes a player name before it reaches a log line. */
    private static String logName(String name) {
        return InputSanitizer.sanitizeForLog(name);
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}

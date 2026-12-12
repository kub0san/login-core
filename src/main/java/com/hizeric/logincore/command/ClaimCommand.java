package com.hizeric.logincore.command;

import com.hizeric.logincore.auth.AuthService;
import com.hizeric.logincore.mojang.LookupResult;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Authenticated offline rename: /claim <old-username> <password>. Verifies the old account
 * password, transfers the account and stable offline UUID to the current name, then kicks so
 * Paper reconstructs the player with the original UUID on reconnect. Never authenticates the
 * temporary (new-name) session in place. After password proof, the current name is gated
 * exactly like /register (#15): ENFORCE requires confirmed NOT_PREMIUM, SHADOW refuses only
 * a confirmed PREMIUM.
 */
public final class ClaimCommand implements CommandExecutor, TabCompleter {

    static final String CLAIM_FAILED = "Claim failed. Check the old name and password.";

    private final RateBudget rateBudget;
    private final JavaPlugin plugin;
    private final Executor workers;
    private final Storage storage;
    private final AuthState authState;
    private final Consumer<Runnable> onMain;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final FailureTracker failures;
    private final String mode;
    private final BiFunction<String, String, LookupResult> nameLookup;
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    public ClaimCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                        RateBudget rateBudget, Consumer<Runnable> onMain) {
        this(plugin, workers, storage, authState, rateBudget, onMain, new FailureTracker(),
            "ENFORCE", (name, ip) -> LookupResult.notPremium());
    }

    public ClaimCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                        RateBudget rateBudget, Consumer<Runnable> onMain, FailureTracker failures) {
        this(plugin, workers, storage, authState, rateBudget, onMain, failures,
            "ENFORCE", (name, ip) -> LookupResult.notPremium());
    }

    public ClaimCommand(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                        RateBudget rateBudget, Consumer<Runnable> onMain, FailureTracker failures,
                        String mode, BiFunction<String, String, LookupResult> nameLookup) {
        this.plugin = plugin;
        this.workers = workers;
        this.storage = storage;
        this.authState = authState;
        this.rateBudget = rateBudget;
        this.onMain = onMain;
        this.failures = failures;
        this.mode = mode;
        this.nameLookup = nameLookup;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            message(sender, "<red>Players only.");
            return true;
        }
        if (authState.isAuthenticated(player.getUniqueId())) {
            message(sender, "<red>You are already logged in. Run /logout first, then /claim under your new name.");
            return true;
        }
        UUID playerId = player.getUniqueId();
        if (playerId != null && !inFlight.add(playerId)) {
            message(sender, "<yellow>Claim already in progress.");
            return true;
        }
        if (args.length != 2) {
            if (playerId != null) inFlight.remove(playerId);
            message(sender, "<yellow>Usage: /claim <old-username> <password>");
            return true;
        }
        // #37: validName gate on the claim target, placed after the usage check and
        // before the control-char/rate-budget steps so an invalid target (control
        // chars, overlong, empty) gets the generic CLAIM_FAILED reply and burns
        // neither rate budget, BCrypt verify, nor Mojang lookup.
        if (!InputSanitizer.validName(args[0])) {
            if (playerId != null) inFlight.remove(playerId);
            message(sender, "<red>" + CLAIM_FAILED);
            return true;
        }
        if (InputSanitizer.hasControlChars(args[0]) || InputSanitizer.hasControlChars(args[1])) {
            if (playerId != null) inFlight.remove(playerId);
            message(sender, "<red>Invalid input.");
            return true;
        }
        String ip = AuthService.remoteIp(player);
        if (!rateBudget.tryAcquireBoth(ip)) {
            if (playerId != null) inFlight.remove(playerId);
            message(sender, "<red>Too many attempts. Please wait a moment.");
            return true;
        }
        // Capture the name here (command thread); the worker must not read Bukkit player state.
        String currentName = player.getName();
        try {
            workers.execute(() -> claim(sender, player, playerId, currentName, args[0].trim(), args[1], ip));
        } catch (RejectedExecutionException ex) {
            if (playerId != null) inFlight.remove(playerId);
            message(sender, "<red>Server is busy. Please try again.");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        return List.of();
    }

    private void claim(CommandSender sender, Player player, UUID playerId, String currentName,
                       String oldName, String password, String ip) {
        try {
            if (oldName.toLowerCase(Locale.ROOT).equals(currentName.toLowerCase(Locale.ROOT))) {
                onMain.accept(() -> message(sender, "<red>Your current name is already that account's name."));
                return;
            }
            String oldKey = oldName.toLowerCase(Locale.ROOT);
            // Locked-out old names stay refused (generic reply) even from a fresh IP and
            // even with the correct password, until the failure window lapses.
            if (failures.isLocked(oldKey)) {
                onMain.accept(() -> message(sender, "<red>" + CLAIM_FAILED));
                return;
            }
            if ("PREMIUM".equalsIgnoreCase(await(storage.classification(oldName)).orElse(null))) {
                // #32: pre-proof refusal — dummy verify for timing parity, generic claim copy.
                // Record the failure after the dummy verify (#32 round 1), so successive
                // premium probes lock the old name out exactly like wrong-password probes;
                // the reply stays the generic claim message either way.
                await(storage.dummyVerify(password));
                failures.recordFailure(oldKey);
                onMain.accept(() -> message(sender, "<red>" + CLAIM_FAILED));
                return;
            }
            // One Storage call fetches the hash and verifies on its BCrypt pool (#19 round 1),
            // returning the hash only on proof — the value bound into the transfer below.
            String expectedPasswordHash = await(storage.verifiedPasswordHash(oldName, password)).orElse(null);
            if (expectedPasswordHash == null) {
                failures.recordFailure(oldKey);
                // One generic reply for wrong password and no such account: no enumeration.
                onMain.accept(() -> message(sender, "<red>" + CLAIM_FAILED));
                return;
            }
            // Same current-name gate /register applies (#15): ENFORCE requires a confirmed
            // NOT_PREMIUM, SHADOW refuses only a confirmed PREMIUM. Runs after the lockout
            // check and password proof above, so locked-out/unauthenticated attempts never
            // spend Mojang lookup budget; refusals reuse CLAIM_FAILED (no premium leak).
            LookupResult lookup = nameLookup == null ? null : nameLookup.apply(currentName, ip);
            boolean refused = "SHADOW".equalsIgnoreCase(mode)
                ? lookup != null && lookup.isPremium()
                : lookup == null || !lookup.isNotPremium();
            if (refused) {
                onMain.accept(() -> message(sender, "<red>" + CLAIM_FAILED));
                return;
            }
            Storage.OfflineTransferResult result =
                await(storage.transferOfflineIdentity(oldName, currentName, expectedPasswordHash));
            switch (result) {
                case COMMITTED -> {
                    failures.reset(oldKey);
                    onMain.accept(() -> {
                        if (!player.isOnline()) {
                            return;
                        }
                        message(sender, "<green>Account moved to " + InputSanitizer.escapeMiniMessage(currentName)
                            + ". Reconnect to load your data.");
                        player.kick(miniMessage.deserialize(
                            "<green>Identity claimed. Please reconnect under "
                                + InputSanitizer.escapeMiniMessage(currentName) + "."));
                    });
                }
                case NOT_FOUND -> onMain.accept(() -> message(sender, "<red>" + CLAIM_FAILED));
                case CONFLICT -> onMain.accept(() -> message(sender,
                    "<red>That name or identity is already taken. Please contact an administrator."));
            }
        } catch (TimeoutException ex) {
            plugin.getLogger().log(Level.WARNING, "Claim timed out for " + currentName, ex);
            onMain.accept(() -> message(sender, "<red>Server is busy. Please try again."));
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Claim failed for " + currentName, ex);
            onMain.accept(() -> message(sender, "<red>Claim failed. Please try again."));
        } finally {
            if (playerId != null) {
                onMain.accept(() -> inFlight.remove(playerId));
            }
        }
    }

    /**
     * Bounded wait on a storage future. On timeout/interrupt the future is cancelled so a
     * still-queued write is skipped by Storage instead of landing after the user was already
     * told this attempt failed (#12).
     */
    private <T> T await(CompletableFuture<T> future)
            throws ExecutionException, InterruptedException, TimeoutException {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException | InterruptedException ex) {
            future.cancel(true);
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw ex;
        }
    }

    private void message(CommandSender sender, String text) {
        sender.sendMessage(miniMessage.deserialize(text));
    }
}

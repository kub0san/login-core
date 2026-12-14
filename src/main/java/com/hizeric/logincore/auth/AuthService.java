package com.hizeric.logincore.auth;

import com.hizeric.logincore.command.FailureTracker;
import com.hizeric.logincore.command.InputSanitizer;
import com.hizeric.logincore.command.PasswordPolicy;
import com.hizeric.logincore.config.Settings;
import com.hizeric.logincore.events.RegisterEvent;
import com.hizeric.logincore.mojang.LookupResult;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AccountCookie;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.IpNormalizer;
import com.hizeric.logincore.session.SessionSettings;
import com.hizeric.logincore.session.SessionStore;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.InetAddress;
import java.net.InetSocketAddress;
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
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * Shared password login/registration logic for the {@code /login} and {@code /register} commands,
 * the Java account dialogs, and Bedrock auth forms. Submission methods are safe to call from any
 * thread (commands, dialog callbacks, form callbacks): they do only cheap bookkeeping on the
 * calling thread and run all storage/BCrypt work on the worker pool. User-facing outcomes are
 * delivered on the main thread via {@code onMain}.
 */
public final class AuthService {

    public static final String THROTTLED = "<red>Too many attempts. Please wait a moment.";
    public static final String SERVER_BUSY = "<red>Server is busy. Please try again.";
    public static final String LOGIN_FAILED = "<red>Login failed. Please try again.";
    /** Generic pre-proof registration refusal (#32): reveals neither existence nor classification. */
    private static final String REGISTRATION_FAILED = "<red>Registration failed. Please try again.";
    private static final String TOO_MANY_ATTEMPTS_KICK =
        "<red>Too many failed login attempts. Reconnect and try again.";

    /** Per-future storage wait bound (seconds); package-private seam so tests can shorten it. */
    long storageTimeoutSeconds = 5;

    private volatile Supplier<Settings> settingsSupplier = Settings::defaults;
    /** Successful registrations per IP this runtime (registration.max-per-ip; resets on restart). */
    private final ConcurrentMap<String, AtomicInteger> registrationsPerIp = new ConcurrentHashMap<>();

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

    private final JavaPlugin plugin;
    private final Executor workers;
    private final Storage storage;
    private final AuthState authState;
    private final Predicate<Player> onPasswordLogin;
    private final RateBudget rateBudget;
    private final Consumer<Runnable> onMain;
    private final FailureTracker failures;
    private final String mode;
    private final BiFunction<String, String, LookupResult> nameLookup;
    private final boolean cookieEnabled;
    private final AccountCookie accountCookie;
    private final Predicate<UUID> bedrockPlayer;
    private final SessionStore sessions;
    private final SessionSettings sessionSettings;
    /** One password login per player at a time; cleared on main after the outcome is applied. */
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();
    private final MiniMessage miniMessage = MiniMessage.miniMessage();

    /**
     * @param onPasswordLogin login-only hook (may be null for register-only seams)
     * @param mode            register-only ENFORCE/SHADOW mode (may be null for login-only seams)
     * @param nameLookup      register-only Mojang lookup (may be null for login-only seams)
     * @param failures        shared per-name failure tracker (may be null for register-only seams)
     * @param bedrockPlayer   true for Floodgate-verified Bedrock players; their register path skips
     *                        the Mojang name lookup and classifies OFFLINE directly
     */
    public AuthService(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                       Predicate<Player> onPasswordLogin, RateBudget rateBudget,
                       Consumer<Runnable> onMain, FailureTracker failures,
                       String mode, BiFunction<String, String, LookupResult> nameLookup,
                       boolean cookieEnabled, Predicate<UUID> bedrockPlayer) {
        this(plugin, workers, storage, authState, onPasswordLogin, rateBudget, onMain, failures,
            mode, nameLookup, cookieEnabled, bedrockPlayer, null, SessionSettings.disabled());
    }

    /** Production wiring with the persistent-session issuer (Phase C); null sessions = disabled. */
    public AuthService(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                       Predicate<Player> onPasswordLogin, RateBudget rateBudget,
                       Consumer<Runnable> onMain, FailureTracker failures,
                       String mode, BiFunction<String, String, LookupResult> nameLookup,
                       boolean cookieEnabled, Predicate<UUID> bedrockPlayer,
                       SessionStore sessions, SessionSettings sessionSettings) {
        this.plugin = plugin;
        this.workers = workers;
        this.storage = storage;
        this.authState = authState;
        this.onPasswordLogin = onPasswordLogin;
        this.rateBudget = rateBudget;
        this.onMain = onMain;
        this.failures = failures;
        this.mode = mode;
        this.nameLookup = nameLookup;
        this.cookieEnabled = cookieEnabled;
        this.accountCookie = new AccountCookie(plugin);
        this.bedrockPlayer = bedrockPlayer != null ? bedrockPlayer : uuid -> false;
        this.sessions = sessions;
        this.sessionSettings = sessionSettings != null ? sessionSettings : SessionSettings.disabled();
    }

    /** Login-only seam used by {@code LoginCommand} test constructors. */
    public AuthService(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                       Predicate<Player> onPasswordLogin, RateBudget rateBudget,
                       Consumer<Runnable> onMain, FailureTracker failures) {
        this(plugin, workers, storage, authState, onPasswordLogin, rateBudget, onMain, failures,
            null, null, true, null);
    }

    /** Register-only seam used by {@code RegisterCommand} test constructors. */
    public AuthService(JavaPlugin plugin, Executor workers, Storage storage, AuthState authState,
                       String mode, BiFunction<String, String, LookupResult> nameLookup,
                       RateBudget rateBudget, Consumer<Runnable> onMain, boolean cookieEnabled) {
        this(plugin, workers, storage, authState, null, rateBudget, onMain, null,
            mode, nameLookup, cookieEnabled, null);
    }

    /** Submits a password login. Safe from any thread; never blocks the caller on storage. */
    public void submitLogin(Player player, String password) {
        if (player == null) {
            return;
        }
        if (authState.isAuthenticated(player.getUniqueId())) {
            reply(player, "<green>You are already logged in.");
            return;
        }
        UUID playerId = player.getUniqueId();
        boolean tracked = playerId != null;
        if (tracked && !inFlight.add(playerId)) {
            reply(player, "<yellow>Login already in progress.");
            return;
        }
        if (InputSanitizer.hasControlChars(password)) {
            if (tracked) inFlight.remove(playerId);
            reply(player, "<red>Invalid password.");
            return;
        }
        // Consume before scheduling work so a rotated username cannot bypass the IP budget.
        // Atomic: a rejection on either budget spends neither token.
        if (!rateBudget.tryAcquireBoth(remoteIp(player))) {
            if (tracked) inFlight.remove(playerId);
            reply(player, THROTTLED);
            return;
        }
        // Snapshot everything the worker needs on the calling thread (#37); the worker
        // must not read live Player state. The Player itself is only used in main callbacks.
        String name = normalize(player.getName());
        InetSocketAddress address = player.getAddress();
        boolean bedrock = bedrockPlayer.test(playerId);
        try {
            workers.execute(() -> login(player, playerId, name, password, address, bedrock));
        } catch (RejectedExecutionException ex) {
            if (tracked) inFlight.remove(playerId);
            reply(player, SERVER_BUSY);
        }
    }

    /** Submits a registration. Safe from any thread; never blocks the caller on storage. */
    public void submitRegister(Player player, String password, String confirm) {
        if (player == null) {
            return;
        }
        if (authState.isAuthenticated(player.getUniqueId())) {
            reply(player, "<green>You are already logged in.");
            return;
        }
        // Snapshot everything the worker needs on the calling thread (#37); the worker
        // must not read live Player state. The Player itself is only used in main callbacks.
        UUID playerId = player.getUniqueId();
        String name = player.getName();
        InetSocketAddress address = player.getAddress();
        String ip = remoteIp(player);
        boolean bedrock = bedrockPlayer.test(playerId);
        boolean tracked = playerId != null;
        if (tracked && !inFlight.add(playerId)) {
            reply(player, "<yellow>Register already in progress.");
            return;
        }
        String candidate = password == null ? "" : password;
        String confirmation = confirm == null ? "" : confirm;
        if (InputSanitizer.hasControlChars(candidate) || InputSanitizer.hasControlChars(confirmation)) {
            if (tracked) inFlight.remove(playerId);
            reply(player, "<red>Invalid password.");
            return;
        }
        Settings current = settings();
        if (!current.registration().enabled()) {
            if (tracked) inFlight.remove(playerId);
            reply(player, "<red>Registration is disabled.");
            return;
        }
        if (!candidate.equals(confirmation)) {
            if (tracked) inFlight.remove(playerId);
            reply(player, "<red>Passwords do not match.");
            return;
        }
        if (!PasswordPolicy.valid(candidate, current.passwords())) {
            if (tracked) inFlight.remove(playerId);
            int bytes = candidate.getBytes(StandardCharsets.UTF_8).length;
            reply(player, bytes < current.passwords().minLength()
                || bytes > current.passwords().maxLength()
                ? PasswordPolicy.lengthMessage(current.passwords())
                : "<red>That password is not allowed.");
            return;
        }
        int maxPerIp = current.registration().maxPerIp();
        boolean slotReserved = reserveRegistrationSlot(ip, maxPerIp);
        if (maxPerIp > 0 && !slotReserved) {
            if (tracked) inFlight.remove(playerId);
            reply(player, "<red>Registration limit reached for this IP.");
            return;
        }
        // One token per attempt caps both registrations and name lookups from the same IP.
        if (!rateBudget.tryAcquireBoth(ip)) {
            releaseRegistrationSlot(ip, slotReserved);
            if (tracked) inFlight.remove(playerId);
            reply(player, THROTTLED);
            return;
        }
        try {
            workers.execute(() -> register(player, playerId, name, address, bedrock, candidate, ip, slotReserved));
        } catch (RejectedExecutionException ex) {
            releaseRegistrationSlot(ip, slotReserved);
            if (tracked) inFlight.remove(playerId);
            reply(player, SERVER_BUSY);
        }
    }

    private void login(Player player, UUID playerId, String name, String password,
                       InetSocketAddress address, boolean bedrock) {
        try {
            String classification = await(storage.classification(name)).orElse(null);
            // A name that exhausted its failure budget stays refused — even with the correct
            // password, from a fresh IP/reconnect — until the window lapses; checking before
            // verifyPassword keeps every reconnect from restarting BCrypt guessing (#13).
            // This runs before the PREMIUM branch too, so a locked premium-stored name takes
            // the same fast lockout refusal as a locked cracked name. Keyed by the same
            // normalized name recordFailure/reset use below.
            if (failures.isLocked(name)) {
                onMain.accept(() -> player.kick(miniMessage.deserialize(TOO_MANY_ATTEMPTS_KICK)));
                return;
            }
            if ("PREMIUM".equalsIgnoreCase(classification)) {
                // #32: this refusal is pre-proof, so pay a dummy BCrypt verify, then record
                // and answer exactly like a wrong password (#32 round 1) — otherwise the
                // frozen remaining count would itself classify the name as premium.
                await(storage.dummyVerify(password));
                int failureCount = failures.recordFailure(name);
                int maxFailures = settings().login().maxFailures();
                if (failureCount >= maxFailures) {
                    onMain.accept(() -> player.kick(miniMessage.deserialize(TOO_MANY_ATTEMPTS_KICK)));
                } else {
                    int remaining = Math.max(0, maxFailures - failureCount);
                    onMain.accept(() -> message(player,
                        "<red>Incorrect password. " + remaining + " attempts remaining."));
                }
                return;
            }
            if (await(storage.verifyPassword(name, password))) {
                // The hook may commit an identity and hash a password; run it off main, then use
                // its result in the main callback. Persist the logged-in flag only after it grants,
                // so a rejected or throwing hook never leaves the row flagged.
                boolean granted;
                try {
                    granted = onPasswordLogin.test(player);
                } catch (Throwable ex) {
                    if (ex instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    plugin.getLogger().log(Level.WARNING, "Password login hook failed for " + name, ex);
                    onMain.accept(() -> message(player, LOGIN_FAILED));
                    return;
                }
                if (!granted || !player.isOnline()) {
                    return;
                }
                await(storage.setLoggedIn(name));
                issueSession(player, name, classification, bedrock, address);
                onMain.accept(() -> {
                    if (!player.isOnline()) {
                        return;
                    }
                    failures.reset(name);
                    authState.authenticate(player.getUniqueId());
                    message(player, "<green>You are now logged in.");
                });
                return;
            }
            int failureCount = failures.recordFailure(name);
            int maxFailures = settings().login().maxFailures();
            if (failureCount >= maxFailures) {
                onMain.accept(() -> player.kick(miniMessage.deserialize(TOO_MANY_ATTEMPTS_KICK)));
            } else {
                int remaining = Math.max(0, maxFailures - failureCount);
                onMain.accept(() -> message(player, "<red>Incorrect password. " + remaining + " attempts remaining."));
            }
        } catch (TimeoutException ex) {
            plugin.getLogger().log(Level.WARNING, "Login timed out for " + name, ex);
            onMain.accept(() -> message(player, SERVER_BUSY));
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Login failed for " + name, ex);
            onMain.accept(() -> message(player, LOGIN_FAILED));
        } finally {
            // Queued after any outcome callback above, so the guard lifts only once
            // the main thread has applied (or dropped) that outcome.
            if (playerId != null) {
                onMain.accept(() -> inFlight.remove(playerId));
            }
        }
    }

    private void register(Player player, UUID playerId, String name, InetSocketAddress address,
                          boolean bedrock, String password, String ip, boolean slotReserved) {
        boolean accountCreated = false;
        try {
            String classification = await(storage.classification(name)).orElse(null);
            if ("PREMIUM".equalsIgnoreCase(classification)) {
                // #32: pre-proof classification refusal — dummy verify for timing parity with
                // the hashing registration path, generic copy so nothing is leaked.
                await(storage.dummyVerify(password));
                onMain.accept(() -> message(player, REGISTRATION_FAILED));
                return;
            }
            // Bedrock names carry the Floodgate prefix, so a Mojang lookup can never classify them;
            // Floodgate verification at login is the identity proof. Classify OFFLINE directly.
            boolean alreadyOffline = "OFFLINE".equalsIgnoreCase(classification);
            boolean enforceLookup = "ENFORCE".equalsIgnoreCase(mode) && !alreadyOffline;
            // #15: SHADOW also looks the name up, but refuses only a confirmed PREMIUM —
            // UNKNOWN/NOT_PREMIUM register as trial accounts (no classification committed).
            boolean shadowLookup = "SHADOW".equalsIgnoreCase(mode) && !alreadyOffline;
            boolean needsOfflineClassification = bedrock || enforceLookup;
            if (!bedrock && (enforceLookup || shadowLookup)) {
                LookupResult result = nameLookup == null ? null : nameLookup.apply(name, ip);
                if (enforceLookup && (result == null || !result.isNotPremium())) {
                    // #32: confirmed-premium and unverifiable names share one generic refusal.
                    onMain.accept(() -> message(player, REGISTRATION_FAILED));
                    return;
                }
                if (shadowLookup && result != null && result.isPremium()) {
                    onMain.accept(() -> message(player, REGISTRATION_FAILED));
                    return;
                }
            }
            boolean registered = await(needsOfflineClassification
                ? storage.registerOffline(name, password)
                : storage.registerPlayer(name, password));
            if (!registered) {
                // #32: existence is pre-proof in the register flow, so refuse generically.
                onMain.accept(() -> message(player, REGISTRATION_FAILED));
                return;
            }
            accountCreated = true;
            await(storage.setLoggedIn(name));
            // Register auto-auth (just-set password) goes through this same AuthService success
            // seam, so it issues a session exactly like a password login; Bedrock is excluded.
            // Session eligibility now fails closed on unknown classification, so re-fetch the
            // classification committed by the registration itself (the pre-registration value
            // above may legitimately be null) and issue only if it is OFFLINE.
            String committedClassification = await(storage.classification(name)).orElse(null);
            issueSession(player, normalize(name), committedClassification, bedrock, address);
            storeAccountCookie(player, name, address);
            onMain.accept(() -> {
                if (!player.isOnline()) {
                    return;
                }
                authState.authenticate(player.getUniqueId());
                plugin.getServer().getPluginManager().callEvent(new RegisterEvent(player));
                message(player, "<green>Account registered. You are now logged in.");
            });
        } catch (TimeoutException ex) {
            plugin.getLogger().log(Level.WARNING, "Registration timed out for " + name, ex);
            onMain.accept(() -> message(player, SERVER_BUSY));
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Registration failed for " + name, ex);
            onMain.accept(() -> message(player, REGISTRATION_FAILED));
        } finally {
            if (!accountCreated) {
                // The registration never landed: give the reserved per-IP slot back so a
                // failed attempt cannot lock the IP out of the cap.
                releaseRegistrationSlot(ip, slotReserved);
            }
            // Queued after any outcome callback above, so the guard lifts only once
            // the main thread has applied (or dropped) that outcome (mirrors login).
            if (playerId != null) {
                onMain.accept(() -> inFlight.remove(playerId));
            }
        }
    }

    /**
     * Reserves one per-IP registration slot atomically: the read and the increment run inside
     * {@link ConcurrentHashMap#compute}, so concurrent registrations cannot overrun the cap.
     * Returns true without reserving when the cap is disabled (0).
     */
    private boolean reserveRegistrationSlot(String ip, int maxPerIp) {
        if (maxPerIp <= 0) {
            return false; // no cap: nothing is reserved, callers proceed on maxPerIp <= 0
        }
        boolean[] reserved = {false};
        registrationsPerIp.compute(ip, (key, count) -> {
            int current = count == null ? 0 : count.get();
            if (current >= maxPerIp) {
                return count;
            }
            reserved[0] = true;
            return new AtomicInteger(current + 1);
        });
        return reserved[0];
    }

    /** Releases a slot reserved by {@link #reserveRegistrationSlot}; drops empty entries. */
    private void releaseRegistrationSlot(String ip, boolean reserved) {
        if (!reserved) {
            return;
        }
        registrationsPerIp.computeIfPresent(ip, (key, count) ->
            count.decrementAndGet() <= 0 ? null : count);
    }

    /**
     * Issues a persistent session after a successful password login / register auto-auth
     * (Phase C4). Runs on a worker; the row write itself runs on the Db thread. Fail closed on
     * PREMIUM/Bedrock (see {@link SessionStore#eligibleForSession}) and on a null IP key when
     * the mode checks IP. In IP mode the row is created but no cookie is stored. Best-effort:
     * a failure never fails the login, and raw tokens are never logged.
     */
    private void issueSession(Player player, String nameLower, String classification, boolean bedrock,
                              InetSocketAddress address) {
        if (sessions == null || !sessionSettings.enabled()
                || !SessionStore.eligibleForSession(classification, bedrock)) {
            return;
        }
        try {
            String ipKey = IpNormalizer.key(address, sessionSettings.ipMatch());
            if (sessionSettings.checksIp() && ipKey == null) {
                return;
            }
            long now = System.currentTimeMillis();
            String raw = await(sessions.create(nameLower, ipKey, sessionSettings.ipMatch(), now,
                now + sessionSettings.maxLifetime().toMillis(),
                sessionSettings.maxSessionsPerAccount()));
            if (!sessionSettings.requiresCookie() || raw == null || raw.isBlank()) {
                return;
            }
            onMain.accept(() -> {
                if (!player.isOnline()) {
                    return;
                }
                try {
                    accountCookie.storeSession(player, raw);
                } catch (RuntimeException ex) {
                    plugin.getLogger().warning("Could not store session cookie for " + nameLower
                        + ": " + ex.getMessage());
                }
            });
        } catch (Exception ex) {
            plugin.getLogger().warning("Could not issue session for " + nameLower + ": " + ex.getMessage());
        }
    }

    /** Best-effort: a missing token or cookie failure must never fail registration. */
    private void storeAccountCookie(Player player, String name, InetSocketAddress address) {
        storeAccountCookie(plugin, storage, accountCookie, cookieEnabled, onMain, player, name, address);
    }

    /**
     * Shared restore-token cookie storer (#37): the single implementation behind both this
     * class and {@code LoginListener}, which run in the same package with the same deps.
     * Name/address are snapshots taken by the caller on its own thread; the Player is only
     * touched inside the main-thread store callback. Best-effort throughout.
     */
    static void storeAccountCookie(org.bukkit.plugin.Plugin plugin, Storage storage, AccountCookie cookie,
                                   boolean cookieEnabled, Consumer<Runnable> onMain,
                                   Player player, String name, InetSocketAddress address) {
        if (!cookieEnabled) {
            return;
        }
        try {
            storage.issueRestoreToken(name, address).whenComplete((found, error) -> {
                if (error != null) {
                    plugin.getLogger().warning("Could not look up account token: " + error.getMessage());
                    return;
                }
                if (found == null || found.isEmpty()) {
                    return;
                }
                String token = found.get();
                if (token == null || token.isBlank()) {
                    return;
                }
                onMain.accept(() -> {
                    try {
                        cookie.store(player, token);
                    } catch (RuntimeException ex) {
                        plugin.getLogger().warning("Could not store account cookie: " + ex.getMessage());
                    }
                });
            });
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("Could not look up account token: " + ex.getMessage());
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
            return future.get(storageTimeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException | InterruptedException ex) {
            future.cancel(true);
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw ex;
        }
    }

    /** Immediate reply for cheap rejections: direct on the main thread, via onMain otherwise. */
    private void reply(Player player, String text) {
        boolean primary;
        try {
            primary = Bukkit.isPrimaryThread();
        } catch (RuntimeException | LinkageError ex) {
            primary = false;
        }
        if (primary) {
            message(player, text);
        } else {
            onMain.accept(() -> {
                if (player.isOnline()) {
                    message(player, text);
                }
            });
        }
    }

    private void message(Player player, String text) {
        player.sendMessage(miniMessage.deserialize(text));
    }

    /** Shared remote-IP snapshot for the password commands (#37); call on the calling thread. */
    public static String remoteIp(Player player) {
        InetSocketAddress address = player.getAddress();
        if (address == null) {
            return RateBudget.GLOBAL_IP_BUCKET;
        }
        InetAddress inet = address.getAddress();
        return RateBudget.normalizeIp(inet == null ? address.getHostString() : inet.getHostAddress());
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}

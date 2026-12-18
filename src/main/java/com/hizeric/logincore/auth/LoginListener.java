package com.hizeric.logincore.auth;

import com.hizeric.logincore.bedrock.BedrockSupport;
import com.hizeric.logincore.command.InputSanitizer;
import com.hizeric.logincore.events.LoginEvent;
import com.hizeric.logincore.events.RegisterEvent;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.session.AccountCookie;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.IpNormalizer;
import com.hizeric.logincore.session.SessionPolicy;
import com.hizeric.logincore.session.SessionSettings;
import com.hizeric.logincore.session.SessionStore;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.session.VerifiedSessions.VerifiedSession;
import com.hizeric.logincore.storage.Storage;
import io.papermc.paper.connection.PlayerConfigurationConnection;
import io.papermc.paper.connection.PlayerConnection;
import io.papermc.paper.connection.PlayerLoginConnection;
import io.papermc.paper.event.connection.PlayerConnectionValidateLoginEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

public final class LoginListener implements Listener {

    private final Plugin plugin;
    private final AuthState authState;
    private final AccountCookie accountCookie;
    private final Storage storage;
    private final VerifiedSessions verifiedSessions;
    private final Consumer<String> onVerifiedLogin;
    private final Consumer<String> grant;
    private final Predicate<String> isRegistered;
    private final BiPredicate<String, String> register;
    private final BiPredicate<String, InetAddress> isBanned;
    private final Consumer<Runnable> onMain;
    private static final long PENDING_REGISTRATION_TTL_MILLIS = 60_000L;

    // Registration is committed at pre-login; only an event marker survives to join/validate.
    // Key (name@ip@finalProfileUuid) -> account_token minted at row creation ("" when the seam
    // created no row), so a rejected join can delete exactly the row this attempt created and
    // a simultaneous same-name@IP connection with a different final UUID cannot claim it (#40).
    private final Map<String, String> pendingRegistrations = new ConcurrentHashMap<>();
    private final Map<String, Long> pendingRegistrationCreatedAt = new ConcurrentHashMap<>();
    // Pre-login events whose profile UUID the LOWEST handler actually changed; consumed by the
    // HIGHEST handler (entry removed there; weak keys so an event that never reaches it cannot leak).
    private final Map<AsyncPlayerPreLoginEvent, Boolean> switchedProfiles =
        Collections.synchronizedMap(new WeakHashMap<>());
    /** Seam for tests: resolves an online squatter; production uses Bukkit#getPlayerExact. */
    Function<String, Player> onlinePlayerLookup;
    /** Seam for tests: exact-profile creation needs a live server; production uses Paper's API. */
    java.util.function.BiFunction<UUID, String, com.destroystokyo.paper.profile.PlayerProfile> profileFactory =
        Bukkit::createProfileExact;
    private final SecureRandom secureRandom = new SecureRandom();
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private boolean migrationEnabled = true;
    private boolean cookieEnabled = true;
    // Snapshotted at construction: pre-login handlers run on async threads and must not read
    // FileConfiguration there. There is no config-reload command, so a restart picks up changes.
    private final boolean usePremiumUuid;
    private final boolean stableOfflineUuid;
    private final String identityConflictMessage;
    private final String accountConflictMessage;
    private final BedrockSupport bedrock;
    private final boolean bedrockEnabled;
    private SessionStore sessions;
    private SessionSettings sessionSettings = SessionSettings.disabled();

    /** Phase C: enables pre-login IP-only session restore (mode IP + allow-ip-only only). */
    public void configureSessions(SessionStore sessions, SessionSettings sessionSettings) {
        this.sessions = sessions;
        this.sessionSettings = sessionSettings != null ? sessionSettings : SessionSettings.disabled();
    }

    /** Production wiring: LoginCore supplies the effective (Q7-reconciled) config toggles. */
    public LoginListener(Plugin plugin, AuthState authState, Storage storage,
                               VerifiedSessions verifiedSessions, Consumer<String> onVerifiedLogin,
                               boolean migrationEnabled, boolean cookieEnabled) {
        this(plugin, authState, storage, verifiedSessions, onVerifiedLogin);
        this.migrationEnabled = migrationEnabled;
        this.cookieEnabled = cookieEnabled;
    }

    /** Production wiring with the Bedrock seam (B4 profile early-return). */
    public LoginListener(Plugin plugin, AuthState authState, Storage storage,
                               VerifiedSessions verifiedSessions, Consumer<String> onVerifiedLogin,
                               boolean migrationEnabled, boolean cookieEnabled,
                               BedrockSupport bedrock, boolean bedrockEnabled) {
        this(plugin, authState, storage, verifiedSessions, onVerifiedLogin,
            name -> await(storage.setLoggedIn(name)),
            name -> await(storage.isRegistered(name)),
            (name, password) -> {
                if (!await(storage.registerPlayer(name, password))) {
                    return false;
                }
                await(storage.setLoggedIn(name));
                return true;
            }, bukkitBanCheck(plugin), mainThreadExecutor(plugin), bedrock, bedrockEnabled);
        this.migrationEnabled = migrationEnabled;
        this.cookieEnabled = cookieEnabled;
    }

    public LoginListener(Plugin plugin, AuthState authState, Storage storage,
                               VerifiedSessions verifiedSessions, Consumer<String> onVerifiedLogin) {
        this(plugin, authState, storage, verifiedSessions, onVerifiedLogin,
            name -> await(storage.setLoggedIn(name)),
            name -> await(storage.isRegistered(name)),
            (name, password) -> {
                if (!await(storage.registerPlayer(name, password))) {
                    return false;
                }
                await(storage.setLoggedIn(name));
                return true;
            }, bukkitBanCheck(plugin), mainThreadExecutor(plugin));
    }

    LoginListener(Plugin plugin, AuthState authState, Storage storage, VerifiedSessions verifiedSessions,
                        Consumer<String> onVerifiedLogin, Consumer<String> grant) {
        this(plugin, authState, storage, verifiedSessions, onVerifiedLogin, grant, name -> true,
            (name, password) -> true, bukkitBanCheck(plugin), mainThreadExecutor(plugin));
    }

    LoginListener(Plugin plugin, AuthState authState, Storage storage, VerifiedSessions verifiedSessions,
                        Consumer<String> onVerifiedLogin, Consumer<String> grant,
                        Predicate<String> isRegistered, BiPredicate<String, String> register) {
        this(plugin, authState, storage, verifiedSessions, onVerifiedLogin, grant, isRegistered, register,
            bukkitBanCheck(plugin), mainThreadExecutor(plugin));
    }

    LoginListener(Plugin plugin, AuthState authState, Storage storage, VerifiedSessions verifiedSessions,
                        Consumer<String> onVerifiedLogin, Consumer<String> grant,
                        Predicate<String> isRegistered, BiPredicate<String, String> register,
                        BiPredicate<String, InetAddress> isBanned, Consumer<Runnable> onMain) {
        this(plugin, authState, storage, verifiedSessions, onVerifiedLogin, grant, isRegistered, register,
            isBanned, onMain, BedrockSupport.DISABLED, false);
    }

    LoginListener(Plugin plugin, AuthState authState, Storage storage, VerifiedSessions verifiedSessions,
                        Consumer<String> onVerifiedLogin, Consumer<String> grant,
                        Predicate<String> isRegistered, BiPredicate<String, String> register,
                        BiPredicate<String, InetAddress> isBanned, Consumer<Runnable> onMain,
                        BedrockSupport bedrock, boolean bedrockEnabled) {
        this.plugin = plugin;
        this.usePremiumUuid = plugin.getConfig().getBoolean("use-premium-uuid", true);
        this.stableOfflineUuid = plugin.getConfig().getBoolean("stable-offline-uuid", true);
        this.identityConflictMessage = plugin.getConfig().getString("messages.identity-conflict");
        this.accountConflictMessage = plugin.getConfig().getString("messages.account-conflict");
        this.authState = authState;
        this.accountCookie = new AccountCookie(plugin);
        this.storage = storage;
        this.verifiedSessions = verifiedSessions;
        this.onVerifiedLogin = onVerifiedLogin;
        this.grant = grant;
        this.isRegistered = isRegistered;
        this.register = register;
        this.isBanned = isBanned;
        this.onMain = onMain;
        this.bedrock = bedrock != null ? bedrock : BedrockSupport.DISABLED;
        this.bedrockEnabled = bedrockEnabled;
        this.onlinePlayerLookup = bukkitOnlinePlayerLookup(plugin);
    }

    /** Sanitizes an attacker-controlled pre-login name before it reaches a log line. */
    private static String logName(String name) {
        return InputSanitizer.sanitizeForLog(name);
    }

    private static Function<String, Player> bukkitOnlinePlayerLookup(Plugin plugin) {
        return name -> {
            try {
                return Bukkit.getPlayerExact(name);
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.FINE, "Could not look up an online squatter for " + logName(name), ex);
                return null;
            }
        };
    }

    private static BiPredicate<String, InetAddress> bukkitBanCheck(Plugin plugin) {
        return (name, address) -> {
            BanList names = plugin.getServer().getBanList(BanList.Type.NAME);
            BanList ips = plugin.getServer().getBanList(BanList.Type.IP);
            return (names != null && names.isBanned(name))
                || (ips != null && address != null && ips.isBanned(address.getHostAddress()));
        };
    }

    /** UUID bans live in Bukkit's NAME ban list and cannot be passed through the name/IP seam. */
    boolean isUuidBanned(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        BanList names = plugin.getServer().getBanList(BanList.Type.NAME);
        return names != null && names.isBanned(uuid.toString());
    }

    private static Consumer<Runnable> mainThreadExecutor(Plugin plugin) {
        return task -> {
            if (!plugin.isEnabled()) {
                // During disable Bukkit's scheduler/API may already be stopped; drop instead of
                // touching it from a worker thread.
                plugin.getLogger().fine("Dropping main-thread action: login-core is disabled");
                return;
            }
            plugin.getServer().getScheduler().runTask(plugin, task);
        };
    }

    /**
     * Applies the verified Mojang profile as early as possible.
     * <p>
     * LuckPerms loads (and caches) permission data from {@link AsyncPlayerPreLoginEvent} at
     * {@link EventPriority#LOW}, keyed by {@link AsyncPlayerPreLoginEvent#getUniqueId()}, and then
     * looks the user up again by {@link org.bukkit.entity.Player#getUniqueId()} when the player
     * actually joins. Paper's join returns the UUID of the mutable player profile, so the profile
     * must be replaced before LuckPerms runs, otherwise
     * permissions are pre-loaded under the offline UUID while the player joins with the Mojang
     * UUID and LuckPerms denies the login ("data was not loaded during the pre-login stage").
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onAsyncPreLoginProfile(AsyncPlayerPreLoginEvent event) {
        // Fail closed on ANY failure here: an exception escaping an event handler is logged by
        // Bukkit and login continues with Paper's original profile — the wrong UUID, silently.
        try {
            UUID beforeSwitch = event.getUniqueId();
            resolveLoginProfile(event);
            UUID afterSwitch = event.getUniqueId();
            if (afterSwitch != null && !afterSwitch.equals(beforeSwitch)) {
                switchedProfiles.put(event, Boolean.TRUE);
            }
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.SEVERE, "Could not resolve the login profile for "
                + logName(event.getName()) + "; refusing login", ex);
            try {
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, message("identity-conflict"));
            } catch (RuntimeException ignored) {
                // Already failing the login; nothing more can be done on this path.
            }
        }
    }

    private void resolveLoginProfile(AsyncPlayerPreLoginEvent event) {
        // Bedrock (B4): keep Floodgate's profile and UUID as the account key. Floodgate linking
        // depends on its own UUID, so never substitute an offline or premium UUID here.
        if (bedrockEnabled && bedrock.isBedrock(event.getUniqueId())) {
            return;
        }
        Optional<VerifiedSession> pending = verifiedSessions.find(event.getName(), event.getAddress());
        Optional<UUID> premiumUuid = pending.flatMap(session -> session.playerUuid(usePremiumUuid));
        if (premiumUuid.isPresent()) {
            VerifiedSession session = pending.get();
            event.setPlayerProfile(Bukkit.createProfile(
                premiumUuid.get(), session.mojangSession().canonicalName()));
            return;
        }
        if (!stableOfflineUuid) {
            return;
        }
        // Verified-premium rename with use-premium-uuid:false: resolve the stable identity
        // recorded under the linked old name, so THIS login already loads the player's
        // existing offline data. migratePremiumRename (HIGHEST) moves the row to the new
        // name in the same transaction as the account/link migration; if it conflicts there,
        // the login is denied anyway.
        if (pending.isPresent() && migrationEnabled) {
            VerifiedSession session = pending.get();
            if (session.link().isEmpty()
                    && session.mojangSession().status() == MojangClient.SessionStatus.VERIFIED
                    && session.mojangSession().uuid() != null) {
                Optional<UUID> renamedUuid = await(storage.premiumRenameStableUuid(
                    session.mojangSession().uuid().toString(), event.getName()));
                if (renamedUuid.isPresent()) {
                    event.setPlayerProfile(profileFactory.apply(renamedUuid.get(), event.getName()));
                    return;
                }
            }
        }
        // Offline path (cracked, or verified premium with use-premium-uuid:false): resolve the
        // persistent identity. A conflict/failure fails closed; never fall back to a name-derived
        // UUID for a name that already has a mapping.
        UUID original = event.getPlayerProfile() == null ? null : event.getPlayerProfile().getId();
        if (original == null) {
            original = event.getUniqueId();
        }
        Storage.OfflineIdentityResult resolved;
        try {
            if (original == null) {
                throw new IllegalStateException("no offline UUID supplied by Paper");
            }
            resolved = await(storage.resolveOfflineIdentity(event.getName(), original));
        } catch (CompletionException | RejectedExecutionException | IllegalStateException ex) {
            plugin.getLogger().log(Level.SEVERE, "Offline identity resolution failed for "
                + logName(event.getName()), ex);
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, message("identity-conflict"));
            return;
        }
        if (resolved.status() == Storage.OfflineResolveStatus.CONFLICT || resolved.stableUuid().isEmpty()) {
            plugin.getLogger().warning("Offline identity conflict for " + logName(event.getName()) + "; refusing login");
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, message("identity-conflict"));
            return;
        }
        event.setPlayerProfile(profileFactory.apply(resolved.stableUuid().orElseThrow(), event.getName()));
    }

    /**
     * Verified-session lookup for the HIGHEST handler (#40). When the LOWEST handler switched
     * this connection's profile to the premium UUID (use-premium-uuid on), the final profile
     * UUID identifies the session exactly, so a same-name@IP connection that presents a
     * different final UUID cannot find/consume it. Every other case (offline/stable-UUID
     * modes, where the final UUID is not the Mojang UUID) keeps the name@IP lookup, which
     * itself now fails closed when several live sessions share name@IP.
     */
    private Optional<VerifiedSession> findPendingSession(AsyncPlayerPreLoginEvent event, boolean profileSwitched) {
        if (profileSwitched && usePremiumUuid && event.getUniqueId() != null) {
            return verifiedSessions.find(event.getName(), event.getAddress(), event.getUniqueId());
        }
        return verifiedSessions.find(event.getName(), event.getAddress());
    }

    private void consumePendingSession(AsyncPlayerPreLoginEvent event, boolean profileSwitched) {
        if (profileSwitched && usePremiumUuid && event.getUniqueId() != null) {
            verifiedSessions.consume(event.getName(), event.getAddress(), event.getUniqueId());
            return;
        }
        verifiedSessions.consume(event.getName(), event.getAddress());
    }

    /**
     * Auto-login paths prove identity with the handshake, so classification + link are committed
     * here before the grant. REQUIRE_PASSWORD_ONCE does not commit: the account password must be
     * verified first, and {@link #onPasswordLogin(Player)} commits only after that succeeds.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onAsyncPreLogin(AsyncPlayerPreLoginEvent event) {
        boolean profileSwitched = switchedProfiles.remove(event) != null;
        Optional<VerifiedSession> pending = findPendingSession(event, profileSwitched);
        if (pending.isEmpty()) {
            // Defense-in-depth (#24): Paper may evaluate its ban list against the pre-switch
            // (name-derived) UUID before the LOWEST handler replaced the profile; whether Paper
            // re-checks the final UUID on 1.21.11 is unverified live (no local 1.21.11 server),
            // and the verified path below already relies on this same premise. When the profile
            // UUID was switched, re-check the final UUID here; no switch, no change (Paper's own
            // check against the unchanged UUID stands).
            if (profileSwitched
                    && event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED
                    && isUuidBanned(event.getUniqueId())) {
                authState.logout(event.getUniqueId());
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, "You are banned from this server.");
                return;
            }
            // Duplicate-name refusal (always on): a different connection already holds this
            // name online. Checked before any session grant so a live holder is never doubled.
            if (isDuplicateOnline(event)) {
                authState.logout(event.getUniqueId());
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    "Another player with this name is already online. Please reconnect.");
                return;
            }
            // Phase C IP-only mode: a live IP-bound session may authenticate this connection
            // pre-login (no cookie exists in this mode). PREMIUM/Bedrock are refused inside.
            if (tryIpSessionRestore(event)) {
                return;
            }
            // No proof for this connection: a grant left by an aborted verified join must not
            // survive into it (e.g. cracked reconnect under use-premium-uuid:false).
            authState.logout(event.getUniqueId());
            return;
        }
        VerifiedSession session = pending.get();
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            consumePendingSession(event, profileSwitched);
            authState.logout(event.getUniqueId());
            return;
        }
        if (isBanned.test(event.getName(), event.getAddress()) || isUuidBanned(event.getUniqueId())) {
            consumePendingSession(event, profileSwitched);
            authState.logout(event.getUniqueId());
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, "You are banned from this server.");
            return;
        }
        // Duplicate-name refusal, verified path: same rule as the pending-empty branch, but
        // a premium-rename migration keeps its priority — commitIdentity evicts the online
        // squatter instead of refusing the premium newcomer, so the migration check (which
        // short-circuits the online lookup) runs first.
        if (!migrationApplies(session) && isDuplicateOnline(event)) {
            consumePendingSession(event, profileSwitched);
            authState.logout(event.getUniqueId());
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                "Another player with this name is already online. Please reconnect.");
            return;
        }
        if (session.requiresPasswordOnce()) {
            // Not authenticated yet: drop any stale grant; onPasswordLogin re-grants after the password.
            authState.logout(event.getUniqueId());
            // The existing account must still exist, but no identity write is allowed before the
            // password; the session survives to the password login for the commit.
            if (!isRegistered.test(event.getName())) {
                consumePendingSession(event, profileSwitched);
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    "Your account changed during login. Please reconnect.");
            }
            return;
        }
        if (!session.autoLogin()) {
            // Fail closed: no other policy may be granted before a password is proven.
            consumePendingSession(event, profileSwitched);
            authState.logout(event.getUniqueId());
            return;
        }
        // One-shot consume on auto-login paths, before any commit or grant.
        consumePendingSession(event, profileSwitched);

        try {
            // Reject an already-registered name BEFORE committing identity, unless a premium
            // rename migration applies (that path replaces the squatter's row instead).
            if (session.shouldRegister() && isRegistered.test(event.getName()) && !migrationApplies(session)) {
                authState.logout(event.getUniqueId());
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    "An account with this name already exists. Please reconnect or contact an administrator.");
                return;
            }
            // Single transactional commit, on the async pre-login thread: never on the main thread.
            CommitResult result = commitIdentity(session, event.getUniqueId());
            if (result == CommitResult.CONFLICT) {
                plugin.getLogger().severe("Premium identity for " + logName(session.name())
                    + " could not be persisted; refusing to grant access.");
                authState.logout(event.getUniqueId());
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, message("account-conflict"));
                return;
            }
            // A migrated rename already committed its accounts row; registering here would kick
            // the premium as "name already exists". All other auto-login paths keep the guard.
            boolean needsRegistration = session.shouldRegister() && result != CommitResult.MIGRATED;
            if (needsRegistration) {
                // No isRegistered re-check after commitIdentity (#40): the pre-commit check above
                // is the gate, and registerPlayer's unique-constrained insert is the atomic
                // backstop. A re-check here raced the persisted identity commit — kicking on a
                // name registered in between left the premium link committed against an account
                // this attempt did not create.
                if (!register.test(event.getName(), randomPassword())) {
                    plugin.getLogger().severe("Could not prepare the account for " + logName(event.getName()));
                    authState.logout(event.getUniqueId());
                    event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, message("account-conflict"));
                    return;
                }
            }
            authState.authenticate(event.getUniqueId());
            grant.accept(event.getName());
            onVerifiedLogin.accept(session.connectionId());
            // Mark for events only after every step succeeded, so a failure caught below cannot
            // leave a marker that later disallows a retry as an existing account.
            if (needsRegistration) {
                String key = registrationKey(event.getName(), event.getAddress(), event.getUniqueId());
                String token = "";
                try {
                    token = await(storage.authmeToken(event.getName())).orElse("");
                } catch (CompletionException | RejectedExecutionException ex) {
                    plugin.getLogger().log(Level.WARNING, "Could not read the created account token for "
                        + logName(event.getName()), ex);
                }
                pendingRegistrations.put(key, token);
                pendingRegistrationCreatedAt.put(key, System.currentTimeMillis());
            }
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.SEVERE, "Login verification rejected the verified login for "
                + logName(event.getName()), ex);
            // A pre-login kick gets no PlayerQuitEvent, so clear any authentication set before the failure.
            authState.logout(event.getUniqueId());
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                "Authentication could not be completed. Please try again later.");
        }
    }

    /**
     * IP-only persistent-session restore at pre-login (Phase C3b). Runs on the async pre-login
     * thread like the surrounding handler (storage waits use {@link #await}, bounded like
     * AuthService's). The IP key comes from {@code event.getAddress()} — the same source
     * {@link VerifiedSessions} uses — inheriting defect K-1; do not rely on this behind a proxy
     * (see DEVIATIONS). Fail closed on every doubt; no cookie is presented in this mode.
     */
    private boolean tryIpSessionRestore(AsyncPlayerPreLoginEvent event) {
        if (sessions == null || !sessionSettings.enabled()
                || sessionSettings.mode() != SessionSettings.Mode.IP || !sessionSettings.allowIpOnly()) {
            return false;
        }
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED
                || isBanned.test(event.getName(), event.getAddress())
                || isUuidBanned(event.getUniqueId())) {
            return false;
        }
        try {
            String nameLower = event.getName().toLowerCase(Locale.ROOT);
            String classification = await(storage.classification(event.getName())).orElse(null);
            boolean bedrockPlayer = bedrock.isBedrock(event.getUniqueId());
            if (!SessionStore.eligibleForSession(classification, bedrockPlayer)
                    || !isRegistered.test(event.getName())) {
                return false;
            }
            String ipKey = IpNormalizer.key(event.getAddress(), sessionSettings.ipMatch());
            if (ipKey == null) {
                return false;
            }
            Optional<SessionStore.Stored> found =
                await(sessions.findByNameAndIp(nameLower, ipKey, sessionSettings.ipMatch()));
            if (found.isEmpty()) {
                return false;
            }
            SessionStore.Stored stored = found.orElseThrow();
            long now = System.currentTimeMillis();
            SessionPolicy.Verdict verdict = SessionPolicy.decide(sessionSettings, stored.candidate(),
                false, ipKey, now);
            switch (verdict) {
                case RESTORE -> {
                    if (!await(sessions.touch(stored.id(), now))) {
                        // The row was revoked or expired between the read and the touch:
                        // never grant on a session that no longer exists.
                        plugin.getLogger().fine("IP session restore refused: session "
                            + stored.id() + " was revoked or expired concurrently");
                        return false;
                    }
                    authState.authenticate(event.getUniqueId());
                    return true;
                }
                case IP_CHANGED -> await(sessions.revoke(stored.id(), "IP_CHANGED", now));
                case EXPIRED -> await(sessions.revoke(stored.id(), "EXPIRED", now));
                case NONE -> {
                    // No grant; leave the row for the normal password flow.
                }
            }
            return false;
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "IP session restore failed for "
                + logName(event.getName()) + "; refusing session grant", ex);
            authState.logout(event.getUniqueId());
            return false;
        }
    }

    /**
     * True when a player with this login name (case-insensitive) is already online. Bedrock
     * logins are exempt (Floodgate owns that identity path). The lookup itself is main-thread
     * state (Phase A H-4, as in {@link #evictOnlineSquatter}): off-main callers hop via
     * {@code onMain} and wait bounded — timeout/interrupt/failure fails CLOSED (returns true,
     * refusing the login), so a slow or stuck main thread blocks logins rather than allowing a
     * duplicate name. Already on the main thread, lookup runs inline and a lookup error fails
     * open to avoid blocking logins on a transient Bukkit API hiccup.
     */
    private boolean isDuplicateOnline(AsyncPlayerPreLoginEvent event) {
        if (bedrockEnabled && bedrock.isBedrock(event.getUniqueId())) {
            return false;
        }
        if (isPrimaryThread()) {
            try {
                return lookupDuplicate(event.getName());
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.FINE, "Could not check for an online duplicate of "
                    + logName(event.getName()), ex);
                return false;
            }
        }
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        try {
            onMain.accept(() -> {
                try {
                    result.complete(lookupDuplicate(event.getName()));
                } catch (RuntimeException ex) {
                    result.completeExceptionally(ex);
                }
            });
            return result.get(1, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            plugin.getLogger().log(Level.FINE, "Duplicate check interrupted for "
                + logName(event.getName()) + "; failing closed", ex);
            return true;
        } catch (ExecutionException | TimeoutException | RuntimeException ex) {
            plugin.getLogger().log(Level.FINE, "Could not check for an online duplicate of "
                + logName(event.getName()) + "; failing closed", ex);
            return true;
        }
    }

    /** Main-thread only: resolves the online player and compares names case-insensitively. */
    private boolean lookupDuplicate(String name) {
        Player online = onlinePlayerLookup.apply(name);
        return online != null && online.getName() != null
            && online.getName().equalsIgnoreCase(name);
    }

    private static boolean isPrimaryThread() {
        try {
            return Bukkit.isPrimaryThread();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Mirrors commitIdentity's migration precondition, for the pre-commit registration guard. */
    private boolean migrationApplies(VerifiedSession session) {
        if (session.link().isPresent() || !migrationEnabled
                || session.mojangSession().status() != MojangClient.SessionStatus.VERIFIED
                || session.mojangSession().uuid() == null) {
            return false;
        }
        try {
            return await(storage.linkByUuid(session.mojangSession().uuid().toString()))
                .map(byUuid -> !byUuid.name().equalsIgnoreCase(session.name()))
                .orElse(false);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** Write-once PREMIUM classification + link in one transaction; never grants by itself. */
    private CommitResult commitIdentity(VerifiedSession session, UUID callerUuid) {
        MojangClient.SessionResult verification = session.mojangSession();
        if (verification.status() != MojangClient.SessionStatus.VERIFIED
            || verification.uuid() == null
            || verification.canonicalName() == null || verification.canonicalName().isBlank()) {
            plugin.getLogger().warning("Refusing identity commit for " + logName(session.name())
                + ": Mojang session is not verified");
            return CommitResult.CONFLICT;
        }
        try {
            String mojangUuid = session.mojangSession().uuid().toString();
            if (session.link().isEmpty()) {
                Optional<Storage.Link> byUuid = await(storage.linkByUuid(mojangUuid));
                if (byUuid.isPresent() && !byUuid.get().name().equalsIgnoreCase(session.name())) {
                    String oldName = byUuid.get().name();
                    if (!migrationEnabled) {
                        // Fail closed when eviction (and therefore reclaim) is off: no rename commit.
                        plugin.getLogger().warning("Premium rename migration is disabled; refusing "
                            + logName(oldName) + " -> " + logName(session.name()));
                        return CommitResult.CONFLICT;
                    }
                    String newToken = UUID.randomUUID().toString();
                    Storage.RenameMigrationResult migrated = await(storage.migratePremiumRename(
                        oldName, session.name(), mojangUuid, newToken));
                    if (migrated != Storage.RenameMigrationResult.COMMITTED) {
                        plugin.getLogger().severe("Premium rename " + logName(oldName)
                            + " -> " + logName(session.name())
                            + " could not be persisted; refusing to grant access.");
                        return CommitResult.CONFLICT;
                    }
                    // Free the squatted name only now that the migration committed.
                    evictOnlineSquatter(session.name(), callerUuid);
                    plugin.getLogger().info("Migrated premium identity " + logName(oldName) + " -> " + logName(session.name()));
                    return CommitResult.MIGRATED;
                }
            }
            return await(storage.commitPremiumIdentity(session.name(), mojangUuid,
                session.mojangSession().canonicalName(), session.linkSource()))
                ? CommitResult.COMMITTED : CommitResult.CONFLICT;
        } catch (CompletionException | RejectedExecutionException ex) {
            return CommitResult.CONFLICT;
        }
    }

    /**
     * Best-effort: kick a cracked player still holding the premium's new name and cancel their
     * in-flight auth. A failure to look up or kick them must not block the rename migration.
     */
    private void evictOnlineSquatter(String name, UUID callerUuid) {
        // Bukkit player lookup is main-thread state: the async caller only schedules the
        // eviction; the lookup, pending-marker removal and kick all run inside onMain.
        onMain.accept(() -> {
            Player squatter;
            try {
                squatter = onlinePlayerLookup.apply(name);
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Could not look up an online squatter for "
                    + logName(name), ex);
                return;
            }
            if (squatter == null) {
                return;
            }
            // On the password-once path the caller is already online under this name, so the
            // lookup resolves to the premium owner themselves: never evict the caller. The
            // comparison is against the caller's connection UUID (event/player), not the
            // stored Mojang UUID, which differs when use-premium-uuid is false.
            if (callerUuid != null && callerUuid.equals(squatter.getUniqueId())) {
                return;
            }
            try {
                InetSocketAddress address = squatter.getAddress();
                String key = registrationKey(name, address == null ? null : address.getAddress(),
                    squatter.getUniqueId());
                pendingRegistrations.remove(key);
                pendingRegistrationCreatedAt.remove(key);
                verifiedSessions.consume(name, address);
                authState.logout(squatter.getUniqueId());
                squatter.kick(message("account-conflict"));
                plugin.getLogger().info("Evicted online squatter holding the name " + logName(name));
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Could not cancel in-flight auth for online squatter "
                    + logName(name), ex);
            }
        });
    }

    /**
     * Sweeps pending-registration markers older than 60s (a connection that dropped before
     * join never consumes its marker) and deletes the token-matched orphan rows.
     * Runs on the async rate-cleanup task; never blocks the caller on storage.
     */
    public void sweepStalePendingRegistrations() {
        long cutoff = System.currentTimeMillis() - PENDING_REGISTRATION_TTL_MILLIS;
        for (Map.Entry<String, Long> entry : pendingRegistrationCreatedAt.entrySet()) {
            if (entry.getValue() > cutoff) {
                continue;
            }
            String key = entry.getKey();
            if (!pendingRegistrationCreatedAt.remove(key, entry.getValue())) {
                continue;
            }
            String token = pendingRegistrations.remove(key);
            if (token == null || token.isBlank()) {
                continue;
            }
            String name = key.substring(0, key.indexOf('@'));
            storage.deleteAccountIfToken(name, token).whenComplete((deleted, error) -> {
                if (error != null) {
                    plugin.getLogger().log(Level.WARNING, "Could not sweep orphaned pending registration for "
                        + logName(name), error);
                }
            });
        }
    }

    /**
     * Registration and its database waits already ran on the async pre-login worker; this handler
     * only consumes the event marker on the main thread. Runs at join — not at the legacy login
     * event, where Paper's preliminary player has no live connection yet, so
     * {@code Player.storeCookie} dereferences a null connection and fails (and a token minted
     * before that failure churns a fresh one every join). At join the connection exists, so the
     * cookie store works. HIGHEST preserves the old handler's late position: after
     * {@code PreAuthRestrictionListener}'s LOWEST join handler has recorded the join and scheduled
     * its (next-tick, unauthenticated-only) restore prompt, and before MONITOR join handlers.
     * The marker branch is gated on authentication: a marker whose creating attempt never joined
     * is stale by the time a different unauthenticated connection arrives, and must be discarded
     * (and its orphan row deleted), never honoured as a registration.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (player == null) {
            return;
        }
        String name = player.getName();
        InetSocketAddress address = player.getAddress();
        String key = registrationKey(name, address == null ? null : address.getAddress(),
            player.getUniqueId());
        String createdToken = pendingRegistrations.remove(key);
        pendingRegistrationCreatedAt.remove(key);
        if (createdToken != null) {
            if (!authState.isAuthenticated(player.getUniqueId())) {
                // Stale marker: the attempt that created it disconnected before join (e.g.
                // during configuration) and THIS join is a different, unauthenticated
                // connection. It must not inherit the registration: no cookie (which would
                // mint a token and replace the victim's live one) and no Register/Login
                // events (downstream treats LoginEvent as the authenticated signal). The
                // marker is already removed, so the sweep will never see it — delete the
                // token-matched orphan row explicitly.
                deleteTokenMatchedOrphan(name, createdToken);
                return;
            }
            storeAccountCookie(player);
            plugin.getServer().getPluginManager().callEvent(new RegisterEvent(player));
            plugin.getServer().getPluginManager().callEvent(new LoginEvent(player));
            return;
        }
        // Pre-authenticated premium auto-login: no registration, and the password hook is not used.
        if (authState.isAuthenticated(player.getUniqueId())) {
            // Phase 3 pattern: read the committed token (the migration's new token on a rename)
            // and store the cookie on main, best-effort.
            storeAccountCookie(player);
            plugin.getServer().getPluginManager().callEvent(new LoginEvent(player));
        }
    }

    /**
     * Rejected-branch counterpart of {@link #onPlayerJoin}: when Paper's login validation rejects
     * a connection (ban/whitelist/full/...), delete exactly the account row this attempt created
     * at pre-login. MONITOR and read-only: this handler never modifies the event. The event fires
     * in both the login and configuration phases, and its connection is phase-specific
     * ({@link PlayerLoginConnection} or {@link PlayerConfigurationConnection} since 1.21.7), which
     * is where the profile name comes from — the marker key is built from the pre-login name and
     * address, and the connection supplies the equivalents. If neither phase type (or no name) is
     * available the marker cannot be derived and is left to
     * {@link #sweepStalePendingRegistrations()}. When address resolution yields no usable IP
     * (a non-INET address with a null client address), the computed registration key cannot match
     * the marker and orphan cleanup likewise falls back to that sweep. A second fire is a no-op:
     * the marker is gone.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onConnectionValidateLogin(PlayerConnectionValidateLoginEvent event) {
        if (event.isAllowed()) {
            return;
        }
        PlayerConnection connection = event.getConnection();
        if (connection == null) {
            return;
        }
        String name = null;
        UUID uuid = null;
        if (connection instanceof PlayerLoginConnection loginConnection) {
            com.destroystokyo.paper.profile.PlayerProfile authenticated = loginConnection.getAuthenticatedProfile();
            com.destroystokyo.paper.profile.PlayerProfile unsafe = loginConnection.getUnsafeProfile();
            com.destroystokyo.paper.profile.PlayerProfile profile = authenticated != null ? authenticated : unsafe;
            if (profile != null) {
                name = profile.getName();
                // Marker key UUID (#40): the final profile this connection was switched to.
                uuid = profile.getId();
            }
            // Log out BOTH profile UUIDs this connection presented: under
            // use-premium-uuid:false the pre-login grant is keyed by the stable UUID of the
            // replaced profile, which may match either one rather than the authenticated
            // (Mojang) UUID alone. Both belong to this attempt's connection, so both are safe.
            if (authenticated != null && authenticated.getId() != null) {
                authState.logout(authenticated.getId());
            }
            if (unsafe != null && unsafe.getId() != null) {
                authState.logout(unsafe.getId());
            }
        } else if (connection instanceof PlayerConfigurationConnection configurationConnection) {
            com.destroystokyo.paper.profile.PlayerProfile profile = configurationConnection.getProfile();
            if (profile != null) {
                name = profile.getName();
                uuid = profile.getId();
            }
        }
        if (uuid != null) {
            authState.logout(uuid);
        }
        if (name == null || name.isBlank()) {
            return;
        }
        SocketAddress socketAddress = connection.getAddress();
        InetAddress ip = socketAddress instanceof InetSocketAddress inetSocketAddress
            ? inetSocketAddress.getAddress() : null;
        if (ip == null && connection.getClientAddress() != null) {
            ip = connection.getClientAddress().getAddress();
        }
        String key = registrationKey(name, ip, uuid);
        String createdToken = pendingRegistrations.remove(key);
        pendingRegistrationCreatedAt.remove(key);
        if (createdToken == null || createdToken.isBlank()) {
            return;
        }
        // This attempt created the row at pre-login; the join was rejected, so delete exactly
        // that row (token-matched) instead of orphaning the account.
        deleteTokenMatchedOrphan(name, createdToken);
    }

    /** Deletes exactly the account row minted with {@code token}; a blank token deletes nothing. */
    private void deleteTokenMatchedOrphan(String name, String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        storage.deleteAccountIfToken(name, token).whenComplete((deleted, error) -> {
            if (error != null) {
                plugin.getLogger().log(Level.WARNING, "Could not delete orphaned account for "
                    + logName(name), error);
            }
        });
    }

    /**
     * Called by the password command after the account password has been verified. REQUIRE_PASSWORD_ONCE
     * sessions survive pre-login; commit their identity first, and only then release. A failed commit
     * kicks instead. Auto-login sessions were consumed at pre-login, so this is one-shot.
     *
     * @return false when the player was kicked; true when the caller may complete the grant. On the
     *         no-pending path the password has already been checked by the caller and its grant is
     *         completed there; only the password-once path is fully granted here.
     */
    public boolean onPasswordLogin(Player player) {
        if (player == null) {
            return false;
        }
        Optional<VerifiedSession> pending = verifiedSessions.consume(player.getName(), player.getAddress());
        if (pending.isEmpty()) {
            storeAccountCookie(player);
            onMain.accept(() -> plugin.getServer().getPluginManager().callEvent(new LoginEvent(player)));
            return true;
        }
        VerifiedSession session = pending.get();
        CommitResult result;
        try {
            result = commitIdentity(session, player.getUniqueId());
        } catch (RuntimeException ex) {
            result = CommitResult.CONFLICT;
        }
        if (result != CommitResult.COMMITTED && result != CommitResult.MIGRATED) {
            plugin.getLogger().severe("Premium identity for " + logName(session.name())
                + " could not be persisted after password login; refusing to release.");
            onMain.accept(() -> player.kick(message("account-conflict")));
            onMain.accept(() -> authState.logout(player.getUniqueId()));
            return false;
        }
        storeAccountCookie(player);
        onMain.accept(() -> authState.authenticate(player.getUniqueId()));
        onMain.accept(() -> onVerifiedLogin.accept(session.connectionId()));
        onMain.accept(() -> plugin.getServer().getPluginManager().callEvent(new LoginEvent(player)));
        return true;
    }

    /** Best-effort: a missing token or cookie failure must never fail authentication. */
    private void storeAccountCookie(Player player) {
        // Single shared implementation with AuthService (#37); name/address are read
        // here, on this caller's thread, never inside the async token callback.
        AuthService.storeAccountCookie(plugin, storage, accountCookie, cookieEnabled, onMain,
            player, player.getName(), player.getAddress());
    }

    /** Same bound AuthService uses for storage futures; a stuck SQL queue must not hang logins (#12). */
    private static final long STORAGE_TIMEOUT_SECONDS = 5;

    /**
     * Timed replacement for bare {@code join()} on storage futures. On timeout/interrupt the
     * future is cancelled so a still-queued write is skipped by Storage instead of landing
     * after this login attempt has already failed closed. Failures surface as
     * {@link CompletionException}, matching what {@code join()} callers already catch.
     */
    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.get(STORAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new CompletionException(ex);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new CompletionException(ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof CompletionException completion) {
                throw completion;
            }
            throw new CompletionException(cause);
        }
    }

    private enum CommitResult { COMMITTED, MIGRATED, CONFLICT }

    private static String registrationKey(String name, InetAddress address, UUID profileUuid) {
        return name.toLowerCase(Locale.ROOT) + "@" + (address == null ? "" : address.getHostAddress())
            + "@" + (profileUuid == null ? "" : profileUuid);
    }

    private Component message(String key) {
        if (plugin instanceof com.hizeric.logincore.LoginCore core) {
            String configured = core.getSettings().message(key);
            if (configured != null && !configured.isBlank()) {
                return miniMessage.deserialize(configured);
            }
        }
        // Async pre-login paths use the construction-time snapshots; other keys fall back to config.
        String text = switch (key) {
            case "identity-conflict" -> identityConflictMessage;
            case "account-conflict" -> accountConflictMessage;
            default -> plugin.getConfig().getString("messages." + key);
        };
        if (text == null || text.isBlank()) {
            text = "<red>Login verification failed.";
        }
        return miniMessage.deserialize(text);
    }

    // shortcut: premium auto-registration mints a 32-byte random password no user knows; if
    // premium verification later fails the account is unrecoverable via password and must be
    // reset by an administrator or re-verified through the premium handshake. Upgrade to a
    // documented recovery flow (admin reset / premium re-verify) when product scope allows.
    private String randomPassword() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}

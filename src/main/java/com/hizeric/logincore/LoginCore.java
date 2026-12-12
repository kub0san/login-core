package com.hizeric.logincore;

import com.hizeric.logincore.auth.AuthService;
import com.hizeric.logincore.auth.LoginListener;
import com.hizeric.logincore.bedrock.BedrockSettings;
import com.hizeric.logincore.bedrock.BedrockSupport;
import com.hizeric.logincore.command.AdminCommand;
import com.hizeric.logincore.command.ChangepasswordCommand;
import com.hizeric.logincore.command.ClaimCommand;
import com.hizeric.logincore.command.FailureTracker;
import com.hizeric.logincore.command.LoginCommand;
import com.hizeric.logincore.command.LogoutCommand;
import com.hizeric.logincore.command.RegisterCommand;
import com.hizeric.logincore.logging.PasswordCommandLogFilter;
import com.hizeric.logincore.config.ConfigUpdater;
import com.hizeric.logincore.config.LegacyAccountImport;
import com.hizeric.logincore.config.Settings;
import com.hizeric.logincore.events.LoginEvent;
import com.hizeric.logincore.events.RegisterEvent;
import com.hizeric.logincore.handshake.LoginMetrics;
import com.hizeric.logincore.pearls.EnderPearlListener;
import com.hizeric.logincore.pearls.EnderPearlPersistence;
import com.hizeric.logincore.handshake.PremiumSupport;
import com.hizeric.logincore.handshake.PremiumSupportFactory;
import com.hizeric.logincore.mojang.LookupCache;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.AuthState;
import com.hizeric.logincore.session.PreAuthRestrictionListener;
import com.hizeric.logincore.session.SessionSettings;
import com.hizeric.logincore.session.SessionStore;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.storage.Storage;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class LoginCore extends JavaPlugin {

    private PremiumSupport premiumSupport;
    private ExecutorService workers;
    private ExecutorService bcryptWorkers;
    private Object passwordLogFilter;
    private int bcryptThreads = 2;
    private Storage storage;
    private EnderPearlPersistence pearlPersistence;
    private BukkitTask rateCleanupTask;
    private boolean migrationEnabled = true;
    private boolean cookieEnabled = true;
    private BedrockSupport bedrock = BedrockSupport.DISABLED;
    private BedrockSettings bedrockSettings = BedrockSettings.disabled();
    private SessionSettings sessionSettings = SessionSettings.disabled();
    private SessionStore sessionStore;
    private volatile Settings settings;
    private AuthState authStateRef;

    /** Current validated settings snapshot (volatile; swapped whole by {@code /logincore reload}). */
    public Settings getSettings() {
        Settings current = settings;
        return current != null ? current : Settings.defaults();
    }

    public int unauthenticatedCount() {
        if (authStateRef == null) {
            return 0;
        }
        int count = 0;
        for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) {
            if (!authStateRef.isAuthenticated(player.getUniqueId())) {
                count++;
            }
        }
        return count;
    }

    public record ReloadOutcome(boolean swapped, List<String> restartOnlyChanged, String error) {
    }

    /**
     * Re-reads config.yml on the main thread, validates a candidate snapshot, and swaps it in
     * only when no restart-only key changed. Invalid or restart-only changes keep the old snapshot.
     */
    public ReloadOutcome reloadSettings() {
        Settings current = getSettings();
        reloadConfig();
        Settings candidate;
        try {
            candidate = Settings.from(getConfig(), getDataFolder().toPath(), getLogger());
        } catch (IllegalArgumentException ex) {
            getLogger().warning("Reload refused, invalid configuration: " + ex.getMessage());
            return new ReloadOutcome(false, List.of(), ex.getMessage());
        }
        List<String> restartOnly = Settings.restartOnlyChanges(current, candidate);
        if (!restartOnly.isEmpty()) {
            getLogger().warning("Reload refused, restart required for: " + String.join(", ", restartOnly));
            return new ReloadOutcome(false, restartOnly, null);
        }
        settings = candidate;
        getLogger().info("login-core configuration reloaded.");
        return new ReloadOutcome(true, List.of(), null);
    }

    /** Appends one admin-audit line off the main thread; failures warn and never break the command. */
    public void auditAdmin(String actor, String action, String target, String outcome) {
        String line = java.time.Instant.now() + " actor=" + actor + " action=" + action
            + " target=" + (target == null ? "-" : target) + " outcome=" + outcome;
        ExecutorService pool = workers;
        if (pool == null) {
            getLogger().warning("Admin audit dropped (no worker pool): " + line);
            return;
        }
        try {
            pool.execute(() -> {
                try {
                    Files.writeString(getDataFolder().toPath().resolve("admin-audit.log"),
                        line + "\n", java.nio.charset.StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                } catch (IOException ex) {
                    getLogger().warning("Could not write admin audit log: " + ex.getMessage());
                }
            });
        } catch (RuntimeException ex) {
            getLogger().warning("Could not queue admin audit write: " + ex.getMessage());
        }
    }

    /** 1-based, monotonic worker names so dumps and stack traces distinguish pooled threads. */
    static ThreadFactory workerThreadFactory(Logger logger) {
        AtomicInteger sequence = new AtomicInteger(1);
        return runnable -> {
            Thread thread = new Thread(runnable, "login-core-worker-" + sequence.getAndIncrement());
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY);
            thread.setUncaughtExceptionHandler((failed, ex) ->
                logger.log(Level.SEVERE, "Uncaught exception in " + failed.getName(), ex));
            return thread;
        };
    }

    /**
     * Executor for Storage BCrypt work. Must stay separate from the command worker pool: command
     * handlers run there and block on Storage futures, so sharing the bounded pool lets two
     * concurrent logins occupy both core threads waiting on BCrypt tasks queued behind them.
     */
    static Executor storageWorkers() {
        return Storage.newBcryptExecutor(2);
    }

    static ThreadPoolExecutor newWorkerPool(Logger logger) {
        // AbortPolicy: a saturated bounded queue rejects on the submitting thread so command
        // handlers can reply SERVER_BUSY instead of running BCrypt/blocking work on main.
        return new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256), workerThreadFactory(logger),
            new ThreadPoolExecutor.AbortPolicy());
    }

    /** ENFORCE+unavailable is SEVERE; SHADOW (and any non-ENFORCE) is WARNING, never INFO. */
    static Level premiumAvailabilityLevel(String mode, boolean available) {
        if (available) {
            return Level.INFO;
        }
        return "ENFORCE".equalsIgnoreCase(mode) ? Level.SEVERE : Level.WARNING;
    }

    /** Logs premium-verification state truthfully at enable time; the only place this is decided. */
    static void logPremiumAvailability(Logger logger, String mode, boolean available) {
        logger.log(premiumAvailabilityLevel(mode, available), available
            ? "login-core login verification is active in " + mode + " mode."
            : "login-core premium verification is NOT active in " + mode + " mode: "
                + "PacketEvents support is unavailable, premium handshakes will not run.");
    }

    /** Shared main-thread seam: schedule while enabled, log and drop once disabled. */
    static Consumer<Runnable> mainThread(JavaPlugin plugin) {
        return action -> {
            if (!plugin.isEnabled()) {
                plugin.getLogger().fine("Dropping main-thread action: login-core is disabled");
                return;
            }
            Bukkit.getScheduler().runTask(plugin, action);
        };
    }

    /**
     * One-time, fail-safe move of the legacy {@code plugins/AuthMe} data folder into the current
     * data folder, then rename of {@code authme.db} to {@code logincore.db}. Files whose target
     * already exists are left in place (never overwritten or deleted), so a retry resumes safely.
     */
    static void migrateLegacyDataFolder(Path dataFolder, Logger logger) throws IOException {
        Path current = dataFolder.toAbsolutePath().normalize();
        Path parent = current.getParent();
        if (parent == null) {
            return;
        }
        Path legacy = parent.resolve("AuthMe");
        if (Files.isDirectory(legacy) && !legacy.toAbsolutePath().normalize().equals(current)) {
            Files.createDirectories(current);
            List<Path> files;
            try (var stream = Files.walk(legacy)) {
                files = stream.filter(Files::isRegularFile).sorted().toList();
            }
            for (Path file : files) {
                Path target = current.resolve(legacy.relativize(file));
                if (Files.exists(target)) {
                    continue;
                }
                Files.createDirectories(target.getParent());
                Files.move(file, target);
                if (logger != null) {
                    logger.info("Migrated legacy AuthMe data file " + legacy.relativize(file)
                        + " into the LoginCore data folder.");
                }
            }
        }
        renameLegacyDatabase(current, logger);
    }

    private static void renameLegacyDatabase(Path dataFolder, Logger logger) throws IOException {
        Path legacyDb = dataFolder.resolve("authme.db");
        Path currentDb = dataFolder.resolve("logincore.db");
        if (!Files.exists(legacyDb) || Files.exists(currentDb)) {
            return;
        }
        // Siblings first: the main file is the commit marker, so a failure stays retryable.
        for (String suffix : List.of("-wal", "-shm")) {
            Path source = dataFolder.resolve("authme.db" + suffix);
            Path target = dataFolder.resolve("logincore.db" + suffix);
            if (Files.exists(source) && !Files.exists(target)) {
                Files.move(source, target);
            }
        }
        Files.move(legacyDb, currentDb);
        if (logger != null) {
            logger.info("Renamed legacy database authme.db to logincore.db.");
        }
    }

    @Override
    public void onEnable() {
        try {
            migrateLegacyDataFolder(getDataFolder().toPath(), getLogger());
        } catch (IOException | RuntimeException ex) {
            getLogger().severe("login-core could not migrate legacy AuthMe data: " + ex.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        saveDefaultConfig();
        try {
            prepareConfiguration();
        } catch (IOException | RuntimeException ex) {
            getLogger().severe("login-core could not prepare configuration: " + ex.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        if (getServer().getOnlineMode()) {
            getLogger().severe("login-core requires an offline-mode server. Set online-mode=false in server.properties.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        if (getConfig().getBoolean("use-premium-uuid", true)) {
            getLogger().warning("Premium UUID mode is enabled. Verified premium players will use Mojang UUIDs; "
                + "their existing offline-UUID inventories and plugin data will not be migrated.");
            if (getServer().getPluginManager().getPlugin("LuckPerms") != null) {
                getLogger().warning("LuckPerms stores permissions per UUID: grant premium players their groups "
                    + "under their Mojang UUID, or set use-premium-uuid: false to keep offline UUIDs.");
            }
        }
        if (!validConfiguration()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        try {
            installPasswordLogFilter();
            bcryptWorkers = Storage.newBcryptExecutor(bcryptThreads);
            storage = new Storage(getDataFolder().toPath().resolve("logincore.db"),
                getSettings().cookieTtl(), bcryptWorkers, getSettings().backupsKeep());
            sessionStore = new SessionStore(storage);
            workers = newWorkerPool(getLogger());

            AuthState authState = new AuthState();
            authStateRef = authState;
            VerifiedSessions verifiedSessions = new VerifiedSessions();
            RateBudget mojangBudget = new RateBudget(
                getConfig().getInt("mojang.global-lookups-per-10min", 400),
                Duration.ofMinutes(10),
                getConfig().getInt("throttle.per-ip-new-names-per-minute", 5),
                Duration.ofMinutes(1));
            // Separate session-check bucket (same limits): fake-handshake floods cannot
            // starve legitimate lookups, and vice versa.
            RateBudget sessionBudget = new RateBudget(
                getConfig().getInt("mojang.global-lookups-per-10min", 400),
                Duration.ofMinutes(10),
                getConfig().getInt("throttle.per-ip-new-names-per-minute", 5),
                Duration.ofMinutes(1));
            MojangClient mojang = new MojangClient(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
                getConfig().getString("mojang.lookup-url"),
                getConfig().getString("mojang.lookup-fallback-url"),
                getConfig().getString("mojang.session-url"),
                new LookupCache(),
                mojangBudget,
                sessionBudget
            );
            LoginMetrics loginMetrics = new LoginMetrics();
            bedrock = BedrockSupport.load(this);
            if (bedrockSettings.enabled() && !bedrock.available()) {
                getLogger().warning("bedrock.enabled is true but Floodgate was not detected; "
                    + "the Bedrock login bypass stays inactive (fail closed).");
            }
            premiumSupport = PremiumSupportFactory.create(this, storage, verifiedSessions, mojang, workers,
                loginMetrics, bedrock, bedrockSettings);
            premiumSupport.registerBukkitEvents();
            LoginListener authListener =
                new LoginListener(this, authState, storage, verifiedSessions,
                    premiumSupport.release()::releaseAfterAuth, migrationEnabled, cookieEnabled,
                    bedrock, bedrockSettings.enabled());
            authListener.configureSessions(sessionStore, sessionSettings);
            getServer().getPluginManager().registerEvents(authListener, this);

            AdminCommand adminCommand =
                new AdminCommand(this, storage, mojang, workers, loginMetrics, sessionStore, premiumSupport, authState);
            getCommand("logincore").setExecutor(adminCommand);
            getCommand("logincore").setTabCompleter(adminCommand);

            // Shared across the three password commands: rotating subcommands or usernames
            // cannot multiply the server-wide or per-IP attempt budget.
            RateBudget authBudget = new RateBudget(
                1_000, Duration.ofMinutes(10),
                Math.max(1, getConfig().getInt("rate-limit.ip-attempts-per-minute", 20)),
                Duration.ofMinutes(1));
            long cleanupSeconds = Math.max(30, getConfig().getLong("rate-limit.cleanup-interval-seconds", 300));
            rateCleanupTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
                mojangBudget.evictIdle();
                sessionBudget.evictIdle();
                authBudget.evictIdle();
                verifiedSessions.evictExpired();
                authListener.sweepStalePendingRegistrations();
                if (sessionStore != null) {
                    sessionStore.purge(System.currentTimeMillis()).whenComplete((purged, error) -> {
                        if (error != null) {
                            getLogger().warning("Session purge failed: " + error.getMessage());
                        }
                    });
                }
                storage.purgeRestoreTokens(System.currentTimeMillis()).whenComplete((purged, error) -> {
                    if (error != null) {
                        getLogger().warning("Restore token purge failed: " + error.getMessage());
                    }
                });
            }, cleanupSeconds * 20L, cleanupSeconds * 20L);
            Consumer<Runnable> onMain = mainThread(this);
            // One per-name failure budget shared by the password commands.
            FailureTracker failureTracker = new FailureTracker();
            failureTracker.setThresholdsSupplier(() -> getSettings().login());
            AuthService authService = new AuthService(this, workers, storage, authState,
                authListener::onPasswordLogin, authBudget, onMain, failureTracker,
                getConfig().getString("mode", "ENFORCE"), (name, ip) -> mojang.lookupName(name, ip),
                cookieEnabled, uuid -> bedrockSettings.enabled() && bedrock.isBedrock(uuid),
                sessionStore, sessionSettings);
            authService.setSettingsSupplier(this::getSettings);
            LoginCommand loginCommand = new LoginCommand(this, authState, authService);
            RegisterCommand registerCommand = new RegisterCommand(this, authState, authService);
            ChangepasswordCommand changepasswordCommand =
                new ChangepasswordCommand(this, workers, storage, authState, authBudget, onMain, failureTracker);
            changepasswordCommand.setSettingsSupplier(this::getSettings);
            getCommand("login").setExecutor(loginCommand);
            getCommand("login").setTabCompleter(loginCommand);
            getCommand("register").setExecutor(registerCommand);
            getCommand("register").setTabCompleter(registerCommand);
            getCommand("changepassword").setExecutor(changepasswordCommand);
            getCommand("changepassword").setTabCompleter(changepasswordCommand);
            ClaimCommand claimCommand = new ClaimCommand(this, workers, storage, authState, authBudget, onMain,
                failureTracker, getConfig().getString("mode", "ENFORCE"), (name, ip) -> mojang.lookupName(name, ip));
            getCommand("claim").setExecutor(claimCommand);
            getCommand("claim").setTabCompleter(claimCommand);
            PreAuthRestrictionListener preAuth = new PreAuthRestrictionListener(this, authState, storage, workers, onMain,
                    bedrock, authService, bedrockSettings, sessionStore, sessionSettings);
            preAuth.setSettingsSupplier(this::getSettings);
            getServer().getPluginManager().registerEvents(preAuth, this);
            LogoutCommand logoutCommand = new LogoutCommand(authState, storage, sessionStore, onMain,
                preAuth::deauthenticate);
            getCommand("logout").setExecutor(logoutCommand);
            getCommand("logout").setTabCompleter(logoutCommand);

            pearlPersistence = new EnderPearlPersistence(this);
            String restoreTiming = getConfig().getString("persistence.ender-pearls.restore-timing", "ON_POST_AUTH");
            getServer().getPluginManager().registerEvents(
                new EnderPearlListener(pearlPersistence, restoreTiming), this);
            if (!"ON_JOIN".equalsIgnoreCase(restoreTiming)) {
                // LoginEvent/RegisterEvent are the main-thread post-auth signals on every path
                // (password, register, premium auto-login); restoreFor removes entries, so a
                // double fire (premium registration fires both) is a harmless no-op.
                EnderPearlPersistence pearls = pearlPersistence;
                getServer().getPluginManager().registerEvents(new Listener() {
                    @EventHandler public void onLogin(LoginEvent event) { pearls.restoreFor(event.getPlayer()); }
                    @EventHandler public void onRegister(RegisterEvent event) { pearls.restoreFor(event.getPlayer()); }
                }, this);
            }
            // NoOp covers both PE-absent and PE-not-initialized, so this one check is enough.
            logPremiumAvailability(getLogger(), getSettings().mode(),
                premiumSupport != null && premiumSupport.available());
        } catch (SQLException | IOException ex) {
            getLogger().severe("login-core could not initialize required storage or encryption: " + ex.getMessage());
            getServer().getPluginManager().disablePlugin(this);
        } catch (RuntimeException ex) {
            getLogger().severe("login-core initialization failed: " + ex.getMessage());
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private void prepareConfiguration() throws IOException {
        byte[] defaults;
        try (InputStream bundled = getResource("config.yml")) {
            if (bundled == null) {
                throw new IOException("Bundled config.yml resource is missing");
            }
            defaults = bundled.readAllBytes();
        }

        var dataFolder = getDataFolder().toPath();
        LegacyAccountImport.ImportResult legacy = LegacyAccountImport.importIfNeeded(
            dataFolder, new ByteArrayInputStream(defaults), getLogger());
        if (legacy.imported()) {
            getLogger().info("Imported legacy AuthMe config: " + legacy.droppedLegacyKeys()
                + " legacy key(s) dropped, databaseCopied=" + legacy.databaseCopied()
                + ", backup=" + legacy.backup().getFileName());
        }
        ConfigUpdater.UpdateResult update = ConfigUpdater.reconcile(
            dataFolder.resolve("config.yml"), new ByteArrayInputStream(defaults), getLogger());
        if (update.changed()) {
            getLogger().info("Config updated: " + update.added() + " key(s) added, "
                + update.removed() + " key(s) removed.");
        }
        reloadConfig();
    }

    @Override
    public void onDisable() {
        // Ordered drain; each step is isolated so one failure cannot skip the rest.
        // storage.close() is last because it waits for its single SQL worker to finish first.
        uninstallPasswordLogFilter();
        if (rateCleanupTask != null) {
            try { rateCleanupTask.cancel(); }
            catch (Throwable t) { getLogger().log(Level.WARNING, "Cancel rate-limit cleanup task failed", t); }
        }
        if (premiumSupport != null) {
            try { premiumSupport.shutdown(); }
            catch (Throwable t) { getLogger().log(Level.SEVERE, "Premium support shutdown failed", t); }
        }
        if (workers != null) {
            try {
                workers.shutdown();
                if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
                    workers.shutdownNow();
                    workers.awaitTermination(2, TimeUnit.SECONDS);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                workers.shutdownNow();
            } catch (Throwable t) {
                getLogger().log(Level.SEVERE, "Worker pool shutdown failed", t);
            }
        }
        if (bcryptWorkers != null) {
            try {
                bcryptWorkers.shutdown();
                if (!bcryptWorkers.awaitTermination(5, TimeUnit.SECONDS)) {
                    bcryptWorkers.shutdownNow();
                    bcryptWorkers.awaitTermination(2, TimeUnit.SECONDS);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                bcryptWorkers.shutdownNow();
            } catch (Throwable t) {
                getLogger().log(Level.SEVERE, "BCrypt worker pool shutdown failed", t);
            }
        }
        try {
            if (pearlPersistence != null) pearlPersistence.shutdown();
        } catch (Throwable t) {
            getLogger().log(Level.SEVERE, "Pearl persistence shutdown failed", t);
        }
        try {
            if (storage != null) storage.close();
        } catch (Throwable t) {
            getLogger().log(Level.SEVERE, "Storage shutdown failed", t);
        }
        getLogger().info("login-core shut down.");
    }

    /** Parses {@code 7d}/{@code 168h}/{@code 30m}/{@code 45s} (or plain days); falls back to 7d. */
    static Duration parseCookieTtl(String value) {
        if (value == null || value.isBlank()) {
            return Duration.ofDays(7);
        }
        String v = value.trim().toLowerCase(java.util.Locale.ROOT);
        try {
            if (v.endsWith("d")) return Duration.ofDays(Long.parseLong(v.substring(0, v.length() - 1)));
            if (v.endsWith("h")) return Duration.ofHours(Long.parseLong(v.substring(0, v.length() - 1)));
            if (v.endsWith("m")) return Duration.ofMinutes(Long.parseLong(v.substring(0, v.length() - 1)));
            if (v.endsWith("s")) return Duration.ofSeconds(Long.parseLong(v.substring(0, v.length() - 1)));
            return Duration.ofDays(Long.parseLong(v));
        } catch (NumberFormatException ex) {
            return Duration.ofDays(7);
        }
    }

    private void installPasswordLogFilter() {
        try {
            passwordLogFilter = PasswordCommandLogFilter.install(getLogger());
        } catch (LinkageError | RuntimeException ex) {
            getLogger().warning("Could not install the password log filter (log4j-core unavailable?): "
                + ex.getMessage());
        }
    }

    private void uninstallPasswordLogFilter() {
        if (passwordLogFilter != null) {
            try {
                PasswordCommandLogFilter.uninstall(passwordLogFilter);
            } catch (LinkageError | RuntimeException ex) {
                getLogger().log(Level.WARNING, "Could not remove the password log filter", ex);
            }
            passwordLogFilter = null;
        }
    }

    private boolean validConfiguration() {
        Settings candidate;
        try {
            candidate = Settings.from(getConfig(), getDataFolder().toPath(), getLogger());
        } catch (IllegalArgumentException ex) {
            getLogger().severe(ex.getMessage());
            return false;
        }
        settings = candidate;
        bcryptThreads = candidate.bcryptThreads();
        cookieEnabled = candidate.cookieEnabled();
        migrationEnabled = candidate.migrationEnabled();
        bedrockSettings = candidate.bedrock();
        sessionSettings = candidate.session();
        // Generic over the descriptor so a plugin.yml command can never drift past this check.
        var declaredCommands = getDescription() == null ? null : getDescription().getCommands();
        List<String> missing = missingDeclaredCommands(
            declaredCommands == null ? List.of() : declaredCommands.keySet(),
            name -> getCommand(name) != null);
        for (String name : missing) {
            getLogger().severe("The /" + name + " command is missing from plugin.yml.");
        }
        if (!missing.isEmpty()) {
            return false;
        }
        return true;
    }

    /** Declared plugin.yml commands with no registered {@code PluginCommand}, in declared order. */
    static List<String> missingDeclaredCommands(Collection<String> declared, Predicate<String> registered) {
        List<String> missing = new ArrayList<>();
        for (String name : declared) {
            if (!registered.test(name)) {
                missing.add(name);
            }
        }
        return List.copyOf(missing);
    }

    /** A lookup template is usable only with exactly one {@code %s} and no stray {@code %} characters. */
    public static boolean validLookupTemplate(String url) {
        if (url == null) {
            return false;
        }
        int placeholders = 0;
        int percents = 0;
        for (int i = 0; i < url.length(); i++) {
            if (url.charAt(i) == '%') {
                percents++;
                if (i + 1 < url.length() && url.charAt(i + 1) == 's') {
                    placeholders++;
                    i++;
                }
            }
        }
        return placeholders == 1 && percents == 1;
    }

    public static boolean validSessionUrl(String url) {
        return url != null && url.startsWith("https://");
    }

    public static boolean validLookupFailurePolicy(String value) {
        return "ALLOW".equalsIgnoreCase(value) || "DENY".equalsIgnoreCase(value);
    }

    public static boolean validExistingAccountPolicy(String policy) {
        return "REQUIRE_PASSWORD_ONCE".equalsIgnoreCase(policy) || "DENY".equalsIgnoreCase(policy);
    }

}

package com.hizeric.logincore.handshake;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.util.crypto.SignatureData;
import com.github.retrooper.packetevents.wrapper.handshaking.client.WrapperHandshakingClientHandshake;
import com.github.retrooper.packetevents.wrapper.login.client.WrapperLoginClientEncryptionResponse;
import com.github.retrooper.packetevents.wrapper.login.client.WrapperLoginClientLoginStart;
import com.github.retrooper.packetevents.wrapper.login.server.WrapperLoginServerApplyOptions;
import com.github.retrooper.packetevents.wrapper.login.server.WrapperLoginServerDisconnect;
import com.github.retrooper.packetevents.wrapper.login.server.WrapperLoginServerEncryptionRequest;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import net.kyori.adventure.text.minimessage.MiniMessage;
import com.hizeric.logincore.bedrock.BedrockSettings;
import com.hizeric.logincore.command.InputSanitizer;
import com.hizeric.logincore.bedrock.BedrockSupport;
import com.hizeric.logincore.decision.LoginDecisionEngine;
import com.hizeric.logincore.mojang.LookupResult;
import com.hizeric.logincore.mojang.MojangClient;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.session.VerifiedSessions;
import com.hizeric.logincore.session.VerifiedSessions.VerifiedSession;
import com.hizeric.logincore.storage.Storage;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.logging.Level;
import java.util.regex.Pattern;

public final class PremiumLoginListener extends PacketListenerAbstract implements Listener {

    private static final Pattern VALID_NAME = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    static final AttributeKey<Integer> HANDSHAKE_PROTOCOL = AttributeKey.valueOf("logincore.handshake-protocol");
    private final JavaPlugin plugin;
    private final Storage storage;
    private final VerifiedSessions verifiedSessions;
    private final MojangClient mojang;
    private final ExecutorService workers;
    private final EncryptionKeys encryptionKeys;
    private final LoginMetrics metrics;
    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();
    private final Set<String> activeNames = ConcurrentHashMap.newKeySet();
    private final PendingHandshakeThrottle pendingByIp = new PendingHandshakeThrottle();
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    // Config snapshot taken in the ctor (main thread): packet/worker threads must not
    // read FileConfiguration, which is not safe against concurrent reloadConfig().
    private final int handshakeTimeoutSeconds;
    private final int maxPendingPerIp;
    private final boolean debug;
    private final boolean shadowMode;
    private final String existingAccountPolicy;
    private final Map<String, String> messages;
    private final BedrockSupport bedrock;
    private final BedrockSettings bedrockSettings;
    private final IntSupplier serverProtocol;
    private final SecureRandom secureRandom = new SecureRandom();
    /** Test seam: remote-IP source for the Bedrock bypass; production reads the channel address. */
    java.util.function.Function<PacketReceiveEvent, String> remoteIpResolver;

    public PremiumLoginListener(JavaPlugin plugin, Storage storage,
                                VerifiedSessions verifiedSessions, MojangClient mojang,
                                ExecutorService workers, EncryptionKeys encryptionKeys, LoginMetrics metrics) {
        this(plugin, storage, verifiedSessions, mojang, workers, encryptionKeys, metrics,
            BedrockSupport.DISABLED, BedrockSettings.disabled());
    }

    public PremiumLoginListener(JavaPlugin plugin, Storage storage,
                                VerifiedSessions verifiedSessions, MojangClient mojang,
                                ExecutorService workers, EncryptionKeys encryptionKeys, LoginMetrics metrics,
                                BedrockSupport bedrock, BedrockSettings bedrockSettings) {
        this(plugin, storage, verifiedSessions, mojang, workers, encryptionKeys, metrics,
            bedrock, bedrockSettings, () -> HandshakeProtocol.FIRST_MODERN_PROTOCOL - 1);
    }

    /**
     * Full constructor. {@code serverProtocol} is the running server's protocol version; callers
     * without a live PacketEvents instance default to the pre-26.4 path (fail-safe: a 26.4 client
     * is then rejected with a clear message instead of a malformed key packet).
     */
    public PremiumLoginListener(JavaPlugin plugin, Storage storage,
                                VerifiedSessions verifiedSessions, MojangClient mojang,
                                ExecutorService workers, EncryptionKeys encryptionKeys, LoginMetrics metrics,
                                BedrockSupport bedrock, BedrockSettings bedrockSettings,
                                IntSupplier serverProtocol) {
        this.plugin = plugin;
        this.storage = storage;
        this.verifiedSessions = verifiedSessions;
        this.mojang = mojang;
        this.workers = workers;
        this.encryptionKeys = encryptionKeys;
        this.metrics = metrics;
        this.serverProtocol = serverProtocol != null
            ? serverProtocol : () -> HandshakeProtocol.FIRST_MODERN_PROTOCOL - 1;
        var config = plugin.getConfig();
        this.handshakeTimeoutSeconds = Math.max(1, config.getInt("handshake-timeout-seconds", 10));
        this.maxPendingPerIp = config.getInt("throttle.max-pending-handshakes-per-ip", 2);
        this.debug = config.getBoolean("debug", false);
        this.shadowMode = "SHADOW".equalsIgnoreCase(config.getString("mode", "ENFORCE"));
        this.existingAccountPolicy = config.getString("existing-account-policy", "REQUIRE_PASSWORD_ONCE");
        Map<String, String> snapshot = new java.util.HashMap<>();
        if (plugin instanceof com.hizeric.logincore.LoginCore core) {
            // Inline config.yml messages and language overrides come from the Settings
            // snapshot, so reload consistently refuses changes to them (restart-only keys).
            for (String key : com.hizeric.logincore.config.Settings.MESSAGE_KEYS) {
                String inline = core.getSettings().inlineMessages().get(key);
                if (inline != null) {
                    snapshot.put(key, inline);
                }
                String override = core.getSettings().messageOverrides().get(key);
                if (override != null) {
                    snapshot.put(key, override);
                }
            }
        } else {
            // Non-LoginCore plugins (e.g. tests) have no Settings snapshot; read inline
            // messages straight from the config section instead.
            var section = config.getConfigurationSection("messages");
            if (section != null) {
                for (String key : section.getKeys(false)) {
                    String value = section.getString(key);
                    if (value != null) {
                        snapshot.put(key, value);
                    }
                }
            }
        }
        this.messages = Map.copyOf(snapshot);
        this.bedrock = bedrock != null ? bedrock : BedrockSupport.DISABLED;
        this.bedrockSettings = bedrockSettings != null ? bedrockSettings : BedrockSettings.disabled();
    }

    /** Sanitizes a login name before it reaches a log line (defense in depth behind VALID_NAME). */
    private static String logName(String name) {
        return InputSanitizer.sanitizeForLog(name);
    }

    /** The raw handshake protocol wins: PacketEvents maps unknown newer protocols (779) onto the latest known ClientVersion (778). */
    static int effectiveProtocol(Channel channel, ClientVersion version) {
        Integer raw = channel == null ? null : channel.attr(HANDSHAKE_PROTOCOL).get();
        return raw != null ? raw : version.getProtocolVersion();
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Handshaking.Client.HANDSHAKE) {
            Channel channel = channel(event.getChannel());
            if (channel != null) {
                channel.attr(HANDSHAKE_PROTOCOL).set(new WrapperHandshakingClientHandshake(event).getProtocolVersion());
            }
            return;
        }
        if (event.getConnectionState() != ConnectionState.LOGIN) {
            return;
        }
        if (event.getPacketType() == PacketType.Login.Client.LOGIN_START) {
            handleLoginStart(event);
        } else if (event.getPacketType() == PacketType.Login.Client.ENCRYPTION_RESPONSE) {
            handleEncryptionResponse(event);
        } else if (event.getPacketType() == PacketType.Login.Client.OPTIONS_APPLIED) {
            handleOptionsApplied(event);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        verifiedSessions.find(player.getName(), player.getAddress())
            .ifPresent(session -> releasePendingCapacity(session.connectionId()));
    }

    private void handleLoginStart(PacketReceiveEvent event) {
        WrapperLoginClientLoginStart packet = new WrapperLoginClientLoginStart(event);
        String name = packet.getUsername();
        // Bedrock bypass (B3): a Floodgate-verified login from a trusted Geyser address skips the
        // Java name/premium checks entirely (Floodgate completes its own login downstream). The
        // packet is NOT cancelled and no attempt is created. All three conditions are required;
        // anything else falls through to the normal path below.
        if (bedrockLoginAccepted(bedrock, bedrockSettings, packet.getPlayerUUID().orElse(null), name,
                remoteIp(event))) {
            if (debug) {
                plugin.getLogger().info("Accepted Bedrock login for " + logName(name) + " via Floodgate bypass");
            }
            return;
        }
        if (name == null || !VALID_NAME.matcher(name).matches()) {
            // Never forward an invalid name: cancel it here and disconnect without reserving capacity.
            event.setCancelled(true);
            disconnectInvalidName(event);
            return;
        }
        Channel channel = channel(event.getChannel());
        if (channel == null || !channel.isActive()) {
            // Cancel before returning, like the invalid-name/encryption paths: an
            // uncancelled LOGIN_START would be forwarded as a cracked login (#40).
            event.setCancelled(true);
            return;
        }
        User user = event.getUser();
        InetSocketAddress address = user.getAddress();
        String remoteIp = address == null ? RateBudget.GLOBAL_IP_BUCKET
            : RateBudget.normalizeIp(address.getAddress() == null
                ? address.getHostString() : address.getAddress().getHostAddress());
        String connectionId = channel.id().asLongText() + ":" + System.nanoTime();
        Attempt attempt = new Attempt(connectionId, channel.id().asLongText(), name, remoteIp,
            packet.getPlayerUUID().orElse(null), packet.getSignatureData().orElse(null),
            user.getClientVersion(), user, channel);
        // Take ownership of the packet before capacity checks so a rejected login is never forwarded.
        event.setCancelled(true);
        // C2: a reused channel id must not leave the overwritten attempt's capacity or session behind.
        cleanupReusedChannel(attempt);
        // C1: gate entry to the async chain on name/IP capacity, not on a later handshake step.
        if (!reserveCapacity(attempt)) {
            return;
        }
        attempts.put(attempt.channelId, attempt);
        channel.closeFuture().addListener(ignored -> release(connectionId, true));

        int timeoutSeconds = Math.max(5, handshakeTimeoutSeconds);
        attempt.timeout = channel.eventLoop().schedule(
            () -> disconnect(attempt, "lookup-unavailable"), timeoutSeconds, TimeUnit.SECONDS);
        try {
            // One queued snapshot read (#40): link/registered/classification cannot be torn
            // by a concurrent rename landing between separate storage futures.
            attempt.storageFuture = storage.snapshot(name)
                .thenApplyAsync(snapshot -> {
                    // This isCurrent() gate is the real stale-attempt guard: it skips the blocking
                    // Mojang lookup, and handleLookupCompletion suppresses any disconnect afterwards.
                    // storageFuture is the derived tail stage, so cancel(true) in removeAttempt is
                    // cooperative/best-effort here, not a reliable cancellation of the root futures.
                    if (!isCurrent(attempt)) {
                        throw new CancellationException("stale login attempt");
                    }
                    AccountContext context = new AccountContext(snapshot);
                    context.lookupResult = mojang.lookupName(name, remoteIp);
                    return context;
                }, workers)
                .whenComplete((context, error) -> handleLookupCompletion(attempt, context, error));
        } catch (RejectedExecutionException ex) {
            plugin.getLogger().log(Level.WARNING, "Login worker queue is full; rejecting connection for " + logName(name), ex);
            disconnect(attempt, "throttled");
        }
    }

    /**
     * The B3 forgery matrix in one pure predicate: feature enabled, connection from a trusted
     * Geyser address, and Floodgate confirms this exact UUID+name pair. No inspecting the UUID
     * shape or the name prefix — both are client-controlled at LOGIN_START.
     */
    static boolean bedrockLoginAccepted(BedrockSupport bedrock, BedrockSettings settings,
                                        UUID uuidHint, String loginName, String remoteIp) {
        if (bedrock == null || settings == null || !settings.enabled()
                || uuidHint == null || loginName == null || remoteIp == null) {
            return false;
        }
        if (!settings.isTrustedAddress(remoteIp)) {
            return false;
        }
        return bedrock.matchesLogin(uuidHint, loginName);
    }

    private String remoteIp(PacketReceiveEvent event) {
        if (remoteIpResolver != null) {
            return remoteIpResolver.apply(event);
        }
        try {
            InetSocketAddress address = event.getUser().getAddress();
            if (address == null) {
                return null;
            }
            return RateBudget.normalizeIp(address.getAddress() == null
                ? address.getHostString() : address.getAddress().getHostAddress());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** Terminal callback of the storage/lookup chain: never disconnect a stale or cancelled attempt. */
    private void handleLookupCompletion(Attempt attempt, AccountContext context, Throwable error) {
        if (isCancellation(error) || !isCurrent(attempt)) {
            release(attempt.connectionId, true);
            return;
        }
        runOnChannel(attempt, () -> {
            if (error != null) {
                handleLookupFailure(attempt, error);
                return;
            }
            decide(attempt, context);
        });
    }

    /** Drop a different attempt already stored under this channel id before it is overwritten. */
    private void cleanupReusedChannel(Attempt attempt) {
        Attempt previous = attempts.get(attempt.channelId);
        if (previous != null && previous != attempt) {
            plugin.getLogger().warning("Overwriting pending login on channel " + attempt.channelId
                + " (previous connection " + previous.connectionId + ")");
            removeAttempt(previous, true);
        }
    }

    /** Reserve name + per-IP capacity up front; the flags drive cleanup on every later exit path. */
    private boolean reserveCapacity(Attempt attempt) {
        if (!activeNames.add(attempt.normalizedName)) {
            disconnect(attempt, "throttled");
            return false;
        }
        attempt.nameReserved = true;
        if (!pendingByIp.reserve(attempt.remoteIp, attempt.normalizedName, maxPendingPerIp)) {
            // The attempt is not in attempts yet, so disconnect -> removeAttempt cannot free the
            // name reservation; roll it back here before the rejected connection is closed.
            activeNames.remove(attempt.normalizedName);
            attempt.nameReserved = false;
            disconnect(attempt, "throttled");
            return false;
        }
        attempt.ipCounted = true;
        return true;
    }

    private void decide(Attempt attempt, AccountContext context) {
        if (!isCurrent(attempt)) {
            return;
        }
        Optional<Storage.Link> link = context.snapshot().link();
        UUID linkedUuid = link.map(value -> parseUuid(value.mojangUuid(), attempt)).orElse(null);
        if (link.isPresent() && linkedUuid == null) {
            disconnect(attempt, "account-conflict");
            return;
        }
        LoginDecisionEngine.DecisionInput input = new LoginDecisionEngine.DecisionInput(
            attempt.name,
            true,
            context.lookupResult,
            link.isPresent(),
            linkedUuid,
            attempt.uuidHint,
            false,
            isShadowMode(),
            context.storedClassification
        );
        LoginDecisionEngine.Decision decision = LoginDecisionEngine.decide(input);

        if (isShadowMode()) {
            plugin.getLogger().info("SHADOW login decision for " + logName(attempt.name) + ": "
                + decision + " (" + context.lookupResult.type() + ")");
            reinjectOriginal(attempt);
            return;
        }
        switch (decision) {
            case PASS_THROUGH -> persistOfflineClassification(attempt,
                LoginDecisionEngine.shouldClassifyOffline(decision, context.lookupResult, link.isPresent()));
            case DISCONNECT_NAME_RESERVED -> disconnect(attempt, "name-reserved");
            case KICK_VERIFY_FAILED -> disconnect(attempt, "lookup-unavailable");
            case HANDSHAKE_REQUIRED -> beginHandshake(attempt, context, link);
        }
    }

    /** Persist an authoritative OFFLINE classification before letting the cracked login through. */
    private void persistOfflineClassification(Attempt attempt, boolean shouldClassify) {
        if (!shouldClassify) {
            reinjectOriginal(attempt);
            return;
        }
        OfflineClassification.write(storage, attempt.name,
            () -> runOnChannel(attempt, () -> reinjectOriginal(attempt)),
            key -> runOnChannel(attempt, () -> disconnect(attempt, key)),
            message -> plugin.getLogger().warning(message));
    }

    private void beginHandshake(Attempt attempt, AccountContext context, Optional<Storage.Link> link) {
        attempt.lookupResult = context.lookupResult;
        attempt.link = link;
        attempt.linkedUuid = link.map(value -> parseUuid(value.mojangUuid(), attempt)).orElse(null);
        attempt.registeredBeforeLogin = context.registered();
        attempt.storedClassification = context.storedClassification;
        attempt.expectedUuid = context.lookupResult.isPremium()
            ? context.lookupResult.mojangUuid()
            : attempt.linkedUuid;
        if (link.isPresent() && attempt.linkedUuid == null) {
            disconnect(attempt, "account-conflict");
            return;
        }
        if (attempt.expectedUuid == null) {
            disconnect(attempt, "lookup-unavailable");
            return;
        }
        int clientProtocol = effectiveProtocol(attempt.channel, attempt.clientVersion);
        int serverProtocolVersion = serverProtocol.getAsInt();
        HandshakeProtocol.Route route = HandshakeProtocol.route(clientProtocol, serverProtocolVersion);
        attempt.route = route;
        plugin.getLogger().fine("Handshake route " + route + " for " + logName(attempt.name)
            + " (client protocol " + clientProtocol + ", server protocol " + serverProtocolVersion + ")");
        if (route == HandshakeProtocol.Route.UNSUPPORTED) {
            plugin.getLogger().warning("Premium handshake unsupported for " + logName(attempt.name)
                + " (client protocol " + clientProtocol + ", server protocol " + serverProtocolVersion + ")");
            disconnect(attempt, "version-unsupported");
            return;
        }
        if (route == HandshakeProtocol.Route.MODERN) {
            beginModernHandshake(attempt);
            return;
        }
        if (attempt.timeout != null) {
            attempt.timeout.cancel(false);
        }
        attempt.token = encryptionKeys.generateToken();
        attempt.phase = LoginFlowState.HANDSHAKE_PENDING;
        int timeoutSeconds = Math.max(1, handshakeTimeoutSeconds);
        attempt.timeout = attempt.channel.eventLoop().schedule(
            () -> disconnect(attempt, "verify-failed"), timeoutSeconds, TimeUnit.SECONDS);
        try {
            attempt.user.sendPacket(new WrapperLoginServerEncryptionRequest(
                "", encryptionKeys.keyPair().getPublic(), attempt.token, true));
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "Could not send encryption request for " + logName(attempt.name), ex);
            disconnect(attempt, "verify-failed");
        }
    }

    /** 26.4: X25519 key packet; the client answers with its own key and an integrity signature. */
    private void beginModernHandshake(Attempt attempt) {
        try {
            ModernExchange exchange = new ModernExchange(SessionKeyExchange.newKeyPair(), secureRandom.nextLong());
            attempt.modern = exchange;
            if (attempt.timeout != null) {
                attempt.timeout.cancel(false);
            }
            attempt.phase = LoginFlowState.HANDSHAKE_PENDING;
            int timeoutSeconds = Math.max(1, handshakeTimeoutSeconds);
            attempt.timeout = attempt.channel.eventLoop().schedule(
                () -> disconnect(attempt, "verify-failed"), timeoutSeconds, TimeUnit.SECONDS);
            attempt.user.sendPacket(new WrapperLoginServerEncryptionRequest(
                exchange.salt, SessionKeyExchange.SERVER_ID, exchange.keyPair.getPublic(), true));
        } catch (GeneralSecurityException | RuntimeException ex) {
            plugin.getLogger().warning("Could not start the modern handshake for "
                + logName(attempt.name) + ": " + ex.getClass().getSimpleName());
            disconnect(attempt, "verify-failed");
        }
    }

    /** Disconnect a rejected LOGIN_START before any attempt or capacity exists for it. */
    private void disconnectInvalidName(PacketReceiveEvent event) {
        Channel channel = channel(event.getChannel());
        User user = event.getUser();
        boolean sent = false;
        if (user != null) {
            try {
                user.sendPacket(new WrapperLoginServerDisconnect(message("invalid-name")));
                sent = true;
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Could not send login disconnect for an invalid name", ex);
            }
        }
        if (channel != null) {
            try {
                if (sent) {
                    channel.eventLoop().schedule(() -> channel.close(), 250, TimeUnit.MILLISECONDS);
                } else {
                    channel.close();
                }
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Could not close the connection for an invalid name", ex);
            }
        }
    }

    private void handleEncryptionResponse(PacketReceiveEvent event) {
        // An encryption response is never forwarded: cancel every path before anything else.
        event.setCancelled(true);
        Channel channel = channel(event.getChannel());
        if (channel == null) {
            return;
        }
        Attempt attempt = attempts.get(channel.id().asLongText());
        if (attempt == null) {
            return;
        }
        if (attempt.phase != LoginFlowState.HANDSHAKE_PENDING) {
            disconnect(attempt, "verify-failed");
            return;
        }
        if (attempt.route == HandshakeProtocol.Route.MODERN) {
            byte[] clientKeyBytes;
            byte[] signature;
            try {
                // Read the encrypted bytes now, while the event (and its ByteBuf) is still valid.
                WrapperLoginClientEncryptionResponse response = new WrapperLoginClientEncryptionResponse(event);
                clientKeyBytes = response.getClientKeyBytes();
                signature = response.getSignature();
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Login key response could not be read for "
                    + logName(attempt.name), ex);
                disconnect(attempt, "verify-failed");
                return;
            }
            Runnable modernHandler = () -> verifyModernKeyResponse(attempt, clientKeyBytes, signature);
            if (channel.eventLoop().inEventLoop()) {
                modernHandler.run();
            } else {
                channel.eventLoop().execute(modernHandler);
            }
            return;
        }
        // Read the encrypted bytes now, while the event (and its ByteBuf) is still valid;
        // only the extracted arrays may cross onto the event loop.
        byte[] encryptedSharedSecret;
        byte[] encryptedVerifyToken;
        try {
            WrapperLoginClientEncryptionResponse response = new WrapperLoginClientEncryptionResponse(event);
            encryptedSharedSecret = response.getEncryptedSharedSecret();
            encryptedVerifyToken = response.getEncryptedVerifyToken().orElse(null);
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "Login encryption response could not be read for "
                + logName(attempt.name), ex);
            disconnect(attempt, "verify-failed");
            return;
        }
        Runnable responseHandler = () -> verifyEncryptionResponse(attempt, encryptedSharedSecret, encryptedVerifyToken);
        if (channel.eventLoop().inEventLoop()) {
            responseHandler.run();
        } else {
            channel.eventLoop().execute(responseHandler);
        }
    }

    private void verifyEncryptionResponse(Attempt attempt, byte[] encryptedSharedSecret, byte[] encryptedToken) {
        if (!isCurrent(attempt)) {
            return;
        }
        if (encryptedToken == null) {
            disconnect(attempt, "verify-failed");
            return;
        }
        try {
            byte[] sharedSecret = encryptionKeys.decrypt(encryptedSharedSecret);
            byte[] verifyToken = encryptionKeys.decrypt(encryptedToken);
            if (sharedSecret.length != 16 || !MessageDigest.isEqual(attempt.token, verifyToken)) {
                disconnect(attempt, "verify-failed");
                return;
            }
            SecretKeySpec key = encryptionKeys.secretKeySpec(sharedSecret);
            CipherInstaller.install(attempt.channel, key);
            attempt.phase = LoginFlowState.SESSION_CHECK_PENDING;
            String serverHash = ServerHash.compute("", sharedSecret, encryptionKeys.keyPair().getPublic().getEncoded());
            attempt.storageFuture = mojang.hasJoinedAsync(attempt.name, serverHash, attempt.remoteIp, workers)
                .toCompletableFuture()
                .whenComplete((result, error) -> handleSessionCompletion(attempt, result, error));
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Login encryption verification failed for " + logName(attempt.name), ex);
            disconnect(attempt, "verify-failed");
        }
    }

    /** 26.4: verify the client's X25519 key and integrity signature, then check the session. */
    private void verifyModernKeyResponse(Attempt attempt, byte[] clientKeyBytes, byte[] signature) {
        if (!isCurrent(attempt)) {
            return;
        }
        ModernExchange exchange = attempt.modern;
        if (exchange == null || clientKeyBytes == null || signature == null || signature.length != 32) {
            disconnect(attempt, "verify-failed");
            return;
        }
        byte[] shared = null;
        try {
            PublicKey peer = SessionKeyExchange.parseKey(clientKeyBytes);
            shared = SessionKeyExchange.agree(exchange.keyPair.getPrivate(), peer);
            SessionKeyExchange.SessionKeys keys = SessionKeyExchange.derive(shared,
                exchange.keyPair.getPublic().getEncoded(), peer.getEncoded(),
                SessionKeyExchange.SERVER_ID, attempt.name,
                effectiveProtocol(attempt.channel, attempt.clientVersion), exchange.salt, true);
            if (!MessageDigest.isEqual(keys.integritySignature(), signature)) {
                disconnect(attempt, "verify-failed");
                return;
            }
            exchange.keys = keys;
            attempt.phase = LoginFlowState.SESSION_CHECK_PENDING;
            attempt.storageFuture = mojang.hasJoinedAsync(attempt.name, keys.authDigest(), attempt.remoteIp, workers)
                .toCompletableFuture()
                .whenComplete((result, error) -> handleSessionCompletion(attempt, result, error));
        } catch (GeneralSecurityException | RuntimeException ex) {
            plugin.getLogger().warning("Modern key exchange failed for " + logName(attempt.name)
                + ": " + ex.getClass().getSimpleName());
            disconnect(attempt, "verify-failed");
        } finally {
            if (shared != null) {
                Arrays.fill(shared, (byte) 0);
            }
        }
    }

    /**
     * 26.4 options acknowledgement. It is ours only while this attempt is in the handshake;
     * anything else (cracked pass-through, post-reinjection traffic) is forwarded untouched.
     */
    private void handleOptionsApplied(PacketReceiveEvent event) {
        Channel channel = channel(event.getChannel());
        Attempt attempt = channel == null ? null : attempts.get(channel.id().asLongText());
        if (attempt == null || attempt.phase == LoginFlowState.REINJECTED
                || attempt.phase == LoginFlowState.PASSTHROUGH || attempt.phase == LoginFlowState.CLOSED) {
            return;
        }
        event.setCancelled(true);
        if (attempt.phase != LoginFlowState.APPLYING_OPTIONS) {
            disconnect(attempt, "verify-failed");
            return;
        }
        runOnChannel(attempt, () -> installAndGrant(attempt));
    }

    private void installAndGrant(Attempt attempt) {
        if (!isCurrent(attempt) || attempt.phase != LoginFlowState.APPLYING_OPTIONS) {
            return;
        }
        ModernExchange exchange = attempt.modern;
        if (exchange == null || exchange.keys == null) {
            disconnect(attempt, "verify-failed");
            return;
        }
        try {
            CipherInstaller.install(attempt.channel,
                exchange.keys.serverDecryptCipher(), exchange.keys.serverEncryptCipher());
        } catch (Exception ex) {
            plugin.getLogger().warning("Could not install modern ciphers for " + logName(attempt.name)
                + ": " + ex.getClass().getSimpleName());
            // The client already switched to encryption: a plaintext disconnect would be garbage.
            attempt.channel.close();
            return;
        }
        PendingGrant grant = exchange.pendingGrant;
        attempt.modern = null;
        if (attempt.timeout != null) {
            attempt.timeout.cancel(false);
        }
        grantVerifiedSession(attempt, grant);
    }

    /** Terminal callback of the session check: never verify a stale or cancelled attempt. */
    private void handleSessionCompletion(Attempt attempt, MojangClient.SessionResult result, Throwable error) {
        if (isCancellation(error) || !isCurrent(attempt)) {
            release(attempt.connectionId, true);
            return;
        }
        runOnChannel(attempt, () -> {
            if (error != null) {
                handleLookupFailure(attempt, error);
                return;
            }
            completeSessionVerification(attempt, result);
        });
    }

    private void completeSessionVerification(Attempt attempt, MojangClient.SessionResult result) {
        if (!isCurrent(attempt) || attempt.phase != LoginFlowState.SESSION_CHECK_PENDING) {
            return;
        }
        PendingGrant grant = validateSession(attempt, result);
        if (grant == null) {
            return;
        }
        if (attempt.route == HandshakeProtocol.Route.MODERN) {
            attempt.modern.pendingGrant = grant;
            attempt.phase = LoginFlowState.APPLYING_OPTIONS;
            if (attempt.timeout != null) {
                attempt.timeout.cancel(false);
            }
            // The client enables encryption right after acknowledging, so keep this window short.
            attempt.timeout = attempt.channel.eventLoop().schedule(
                () -> disconnect(attempt, "verify-failed"), 5, TimeUnit.SECONDS);
            attempt.user.sendPacket(
                new WrapperLoginServerApplyOptions(WrapperLoginServerApplyOptions.FLAG_ENCRYPTION));
        } else {
            grantVerifiedSession(attempt, grant);
        }
    }

    /** Result checks and the post-verify decision; null means the attempt was already handled. */
    private PendingGrant validateSession(Attempt attempt, MojangClient.SessionResult result) {
        if (result.status() != MojangClient.SessionStatus.VERIFIED
            || result.canonicalName() == null
            || !attempt.name.equalsIgnoreCase(result.canonicalName())
            || !attempt.expectedUuid.equals(result.uuid())) {
            disconnect(attempt, "verify-failed");
            return null;
        }
        LoginDecisionEngine.PostVerifyAction action = LoginDecisionEngine.decidePostVerify(
            true,
            result.uuid(),
            attempt.registeredBeforeLogin,
            attempt.linkedUuid,
            existingAccountPolicy(),
            attempt.storedClassification
        );
        // Premium rename migration is owned by LoginListener.commitIdentity; a genuine
        // cross-UUID conflict stays fail-closed here.
        if (action == LoginDecisionEngine.PostVerifyAction.ACCOUNT_CONFLICT) {
            disconnect(attempt, "account-conflict");
            return null;
        }
        if (action == LoginDecisionEngine.PostVerifyAction.DENY) {
            disconnect(attempt, "account-conflict");
            return null;
        }
        if (action == LoginDecisionEngine.PostVerifyAction.VERIFY_FAILED) {
            disconnect(attempt, "verify-failed");
            return null;
        }
        boolean shouldRegister = action == LoginDecisionEngine.PostVerifyAction.REGISTER_AND_AUTO_LOGIN;
        boolean requirePasswordOnce = action == LoginDecisionEngine.PostVerifyAction.REQUIRE_PASSWORD_ONCE;
        boolean autoLogin = !requirePasswordOnce;
        String source = shouldRegister ? "AUTO" : "PASSWORD_ONCE";
        return new PendingGrant(result, shouldRegister, requirePasswordOnce, autoLogin, source);
    }

    private void grantVerifiedSession(Attempt attempt, PendingGrant grant) {
        if (!isCurrent(attempt) || grant == null) {
            return;
        }
        MojangClient.SessionResult result = grant.result();
        if (!verifiedSessions.put(new VerifiedSession(attempt.connectionId, attempt.name, attempt.remoteIp, result,
            attempt.link, attempt.registeredBeforeLogin, grant.shouldRegister(),
            grant.requirePasswordOnce(), grant.autoLogin(), grant.source()))) {
            plugin.getLogger().warning("Refused a second verified session for " + logName(attempt.name)
                + "; a live session already exists.");
            plugin.getLogger().fine("Refused a second verified session for " + logName(attempt.name)
                + " from " + attempt.remoteIp + ".");
            disconnect(attempt, "throttled");
            return;
        }
        attempt.phase = LoginFlowState.REINJECTED;
        metrics.verified();
        if (attempt.timeout != null) {
            attempt.timeout.cancel(false);
        }
        attempt.expiry = attempt.channel.eventLoop().schedule(
            () -> release(attempt.connectionId, true),
            VerifiedSessions.ttlFor(grant.requirePasswordOnce()).toSeconds(), TimeUnit.SECONDS);
        attempt.user.receivePacketSilently(new WrapperLoginClientLoginStart(
            attempt.clientVersion,
            result.canonicalName(),
            attempt.signatureData,
            attempt.uuidHint
        ));
        if (debug) {
            plugin.getLogger().info("Verified premium session for " + logName(attempt.name) + " (UUID " + result.uuid() + ")");
        }
    }

    /** An unrecognised existing-account-policy warns and falls back to REQUIRE_PASSWORD_ONCE. */
    private LoginDecisionEngine.ExistingAccountPolicy existingAccountPolicy() {
        String configured = existingAccountPolicy;
        try {
            return LoginDecisionEngine.ExistingAccountPolicy.valueOf(configured.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            plugin.getLogger().warning("Invalid existing-account-policy '" + configured
                + "'; falling back to REQUIRE_PASSWORD_ONCE.");
            return LoginDecisionEngine.ExistingAccountPolicy.REQUIRE_PASSWORD_ONCE;
        }
    }

    private void reinjectOriginal(Attempt attempt) {
        if (!isCurrent(attempt)) {
            return;
        }
        attempt.phase = LoginFlowState.PASSTHROUGH;
        attempt.user.receivePacketSilently(new WrapperLoginClientLoginStart(
            attempt.clientVersion,
            attempt.name,
            attempt.signatureData,
            attempt.uuidHint
        ));
        removeAttempt(attempt, false);
    }

    private void handleLookupFailure(Attempt attempt, Throwable error) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null
            ? error.getCause() : error;
        plugin.getLogger().log(Level.WARNING, "Login processing failed for " + logName(attempt.name), cause);
        // SHADOW passes Mojang-origin uncertainty through, but a storage failure is not a
        // Mojang verdict: admitting the login would let cracked logins claim premium
        // names during a DB outage, so storage-origin errors fail closed even in SHADOW (#40).
        if (isShadowMode() && !isStorageFailure(error)) {
            reinjectOriginal(attempt);
            return;
        }
        disconnect(attempt, "verify-failed");
    }

    /**
     * Storage's SQL thread wraps failures as
     * {@code CompletionException(IllegalStateException("login-core storage operation failed", SQLException))}
     * and its queue surfaces closed/saturated as {@link RejectedExecutionException}; Mojang
     * lookup/session failures return UNKNOWN results instead of throwing. No new exception
     * hierarchy needed — walk the actual cause chain.
     */
    private static boolean isStorageFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException
                    || cause instanceof RejectedExecutionException
                    || (cause instanceof IllegalStateException
                        && "login-core storage operation failed".equals(cause.getMessage()))) {
                return true;
            }
        }
        return false;
    }

    private void disconnect(Attempt attempt, String messageKey) {
        if (!attempt.channel.eventLoop().inEventLoop()) {
            attempt.channel.eventLoop().execute(() -> disconnect(attempt, messageKey));
            return;
        }
        if (attempt.phase == LoginFlowState.CLOSED || attempt.phase == LoginFlowState.DISCONNECTED) {
            return;
        }
        attempt.phase = LoginFlowState.DISCONNECTED;
        if ("throttled".equals(messageKey)) {
            metrics.throttled();
        } else {
            metrics.failed();
        }
        if (attempt.timeout != null) {
            attempt.timeout.cancel(false);
        }
        try {
            attempt.user.sendPacket(new WrapperLoginServerDisconnect(message(messageKey)));
            attempt.channel.eventLoop().schedule(() -> attempt.channel.close(), 250, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "Could not send login disconnect for " + logName(attempt.name), ex);
            attempt.channel.close();
        }
        verifiedSessions.remove(attempt.connectionId);
        removeAttempt(attempt, false);
    }

    private void runOnChannel(Attempt attempt, Runnable runnable) {
        if (!attempt.channel.isActive()) {
            release(attempt.connectionId, true);
            return;
        }
        if (attempt.channel.eventLoop().inEventLoop()) {
            runnable.run();
        } else {
            attempt.channel.eventLoop().execute(runnable);
        }
    }

    private boolean isCurrent(Attempt attempt) {
        return attempt.channel.isActive() && attempts.get(attempt.channelId) == attempt;
    }

    /** CompletableFuture reports cancellation either directly or wrapped in a CompletionException. */
    private static boolean isCancellation(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof CancellationException) {
                return true;
            }
        }
        return false;
    }

    private void release(String connectionId, boolean removeVerified) {
        Attempt attempt = findAttempt(connectionId);
        if (attempt == null) {
            if (removeVerified) {
                verifiedSessions.remove(connectionId);
            }
            return;
        }
        attempt.phase = LoginFlowState.CLOSED;
        if (attempt.timeout != null) {
            attempt.timeout.cancel(false);
        }
        if (removeVerified) {
            verifiedSessions.remove(connectionId);
        }
        removeAttempt(attempt, removeVerified);
    }

    private void releasePendingCapacity(String connectionId) {
        Attempt attempt = findAttempt(connectionId);
        if (attempt == null || !attempt.ipCounted) {
            return;
        }
        pendingByIp.release(attempt.remoteIp, attempt.normalizedName);
        attempt.ipCounted = false;
        if (attempt.timeout != null) {
            attempt.timeout.cancel(false);
            attempt.timeout = null;
        }
    }

    private Attempt findAttempt(String connectionId) {
        for (Attempt attempt : attempts.values()) {
            if (attempt.connectionId.equals(connectionId)) {
                return attempt;
            }
        }
        return null;
    }

    private void removeAttempt(Attempt attempt, boolean removeVerified) {
        // Only the caller that actually removes the attempt may free its reserved capacity.
        // closeFuture, disconnect and a stale completion can race on the same attempt; without
        // this guard they would each release the (reference-counted) per-IP reservation.
        if (!attempts.remove(attempt.channelId, attempt)) {
            return;
        }
        attempt.modern = null;
        if (attempt.timeout != null) {
            attempt.timeout.cancel(false);
        }
        if (attempt.expiry != null) {
            attempt.expiry.cancel(false);
        }
        if (attempt.nameReserved) {
            activeNames.remove(attempt.normalizedName);
            attempt.nameReserved = false;
        }
        if (attempt.ipCounted) {
            pendingByIp.release(attempt.remoteIp, attempt.normalizedName);
            attempt.ipCounted = false;
        }
        if (removeVerified) {
            verifiedSessions.remove(attempt.connectionId);
        }
        // Cancel last: a callback fired synchronously by cancel() must see a stale attempt and
        // cannot disconnect. Cancellation is cooperative (storage has its own executor), but this
        // covers every removal path -- disconnect/reinject remove the attempt before closeFuture.
        CompletableFuture<?> storageFuture = attempt.storageFuture;
        if (storageFuture != null) {
            storageFuture.cancel(true);
        }
    }

    public void releaseAfterAuth(String connectionId) {
        Attempt attempt = findAttempt(connectionId);
        if (attempt != null) {
            attempt.phase = LoginFlowState.CLOSED;
            removeAttempt(attempt, false);
        }
    }

    public void shutdown() {
        // Snapshot: the closeFuture listener removes attempts while this loop is running.
        for (Attempt attempt : new ArrayList<>(attempts.values())) {
            try {
                Runnable cleanup = () -> {
                    release(attempt.connectionId, true);
                    attempt.channel.close();
                };
                if (attempt.channel.eventLoop().inEventLoop()) {
                    cleanup.run();
                } else {
                    attempt.channel.eventLoop().execute(cleanup);
                }
            } catch (RejectedExecutionException ex) {
                // The event loop is shutting down. Do not mutate state on the caller thread:
                // close() fires closeFuture, whose listener calls release(connectionId, true)
                // on the event loop. verifiedSessions is therefore only touched off-thread by
                // that listener's own thread-safe map, never by this fallback path.
                plugin.getLogger().log(Level.WARNING, "Could not schedule connection cleanup for "
                    + logName(attempt.name) + "; closing channel instead", ex);
                try {
                    attempt.channel.close();
                } catch (RuntimeException closeError) {
                    plugin.getLogger().log(Level.WARNING, "Could not close channel for "
                        + logName(attempt.name), closeError);
                }
            } catch (RuntimeException ex) {
                // One bad attempt must never abort shutdown of the remaining connections.
                plugin.getLogger().log(Level.WARNING, "Connection cleanup failed for "
                    + logName(attempt.name), ex);
            }
        }
    }

    private UUID parseUuid(String value, Attempt attempt) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            plugin.getLogger().log(Level.WARNING, "Ignoring invalid stored premium UUID for " + logName(attempt.name), ex);
            return null;
        }
    }

    private net.kyori.adventure.text.Component message(String key) {
        String text = messages.get(key);
        if (text == null || text.isBlank()) {
            text = "<red>Login verification failed.";
        }
        return miniMessage.deserialize(text);
    }

    private boolean isShadowMode() {
        return shadowMode;
    }

    private Channel channel(Object channel) {
        return channel instanceof Channel nettyChannel ? nettyChannel : null;
    }

    private static final class AccountContext {
        private final Storage.NameSnapshot snapshot;
        private LookupResult lookupResult;
        private String storedClassification;

        private AccountContext(Storage.NameSnapshot snapshot) {
            this.snapshot = snapshot;
            this.storedClassification = snapshot.classification().orElse(null);
        }

        private Storage.NameSnapshot snapshot() {
            return snapshot;
        }

        private boolean registered() {
            return snapshot.registered();
        }
    }

    private static final class ModernExchange {
        private final KeyPair keyPair;
        private final long salt;
        private volatile SessionKeyExchange.SessionKeys keys;
        private volatile PendingGrant pendingGrant;

        private ModernExchange(KeyPair keyPair, long salt) {
            this.keyPair = keyPair;
            this.salt = salt;
        }
    }

    private record PendingGrant(MojangClient.SessionResult result, boolean shouldRegister,
                                boolean requirePasswordOnce, boolean autoLogin, String source) {
    }

    private static final class Attempt {
        private final String connectionId;
        private final String channelId;
        private final String name;
        private final String normalizedName;
        private final String remoteIp;
        private final UUID uuidHint;
        private final SignatureData signatureData;
        private final ClientVersion clientVersion;
        private final User user;
        private final Channel channel;
        private volatile LoginFlowState phase = LoginFlowState.LOOKUP_PENDING;
        private volatile boolean nameReserved;
        private volatile boolean ipCounted;
        private volatile byte[] token;
        private volatile UUID expectedUuid;
        private volatile LookupResult lookupResult;
        private volatile Optional<Storage.Link> link = Optional.empty();
        private volatile UUID linkedUuid;
        private volatile boolean registeredBeforeLogin;
        private volatile String storedClassification;
        private volatile ScheduledFuture<?> timeout;
        private volatile ScheduledFuture<?> expiry;
        private volatile CompletableFuture<?> storageFuture;
        private volatile HandshakeProtocol.Route route;
        private volatile ModernExchange modern;

        private Attempt(String connectionId, String channelId, String name, String remoteIp, UUID uuidHint,
                        SignatureData signatureData, ClientVersion clientVersion, User user, Channel channel) {
            this.connectionId = connectionId;
            this.channelId = channelId;
            this.name = name;
            this.normalizedName = name.toLowerCase(Locale.ROOT);
            this.remoteIp = remoteIp;
            this.uuidHint = uuidHint;
            this.signatureData = signatureData;
            this.clientVersion = clientVersion;
            this.user = user;
            this.channel = channel;
        }
    }
}

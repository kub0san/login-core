package com.hizeric.logincore.session;

import com.hizeric.logincore.TestPlugin;
import com.hizeric.logincore.auth.AuthService;
import com.hizeric.logincore.bedrock.BedrockSettings;
import com.hizeric.logincore.bedrock.BedrockSupport;
import com.hizeric.logincore.command.FailureTracker;
import com.hizeric.logincore.mojang.RateBudget;
import com.hizeric.logincore.storage.Storage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Bedrock prompt branching: form first, reshow on close up to the limit, then the text prompt. */
class PreAuthBedrockPromptTest {

    private static final UUID PLAYER_UUID = UUID.fromString("00000000-0000-0000-0009-0123456789ab");

    @TempDir
    Path temporaryDirectory;

    private Storage storage;
    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final AtomicInteger formsSent = new AtomicInteger();
    private final List<Runnable> closeHandlers = new CopyOnWriteArrayList<>();
    private Player player;

    private final BedrockSupport fakeBedrock = new BedrockSupport() {
        @Override
        public boolean isBedrock(UUID uuid) {
            return PLAYER_UUID.equals(uuid);
        }

        @Override
        public boolean matchesLogin(UUID uuid, String loginName) {
            return false;
        }

        @Override
        public boolean sendAuthForm(Player p, boolean registered,
                                    Consumer<Submission> onSubmit, Runnable onClosed) {
            formsSent.incrementAndGet();
            closeHandlers.add(onClosed);
            return true;
        }

        @Override
        public boolean available() {
            return true;
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        storage = new Storage(temporaryDirectory.resolve("bedrock-prompt.db"));
        AuthState state = new AuthState();
        var plugin = TestPlugin.create();
        AuthService authService = new AuthService(plugin, Runnable::run, storage, state,
            candidate -> true, permissiveBudget(), Runnable::run, new FailureTracker(),
            "ENFORCE", (name, ip) -> null, true, uuid -> true);
        BedrockSettings settings = BedrockSettings.from(true, "PASSWORD", true,
            List.of("127.0.0.1"), true, 2, null);
        PreAuthRestrictionListener listener = new PreAuthRestrictionListener(plugin, state, storage,
            Runnable::run, Runnable::run, fakeBedrock, authService, settings);
        player = fakePlayer();
        // Seed join tracking directly; joining via onJoin would also drive the cookie-restore chain.
        Field joinedAt = PreAuthRestrictionListener.class.getDeclaredField("joinedAt");
        joinedAt.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.concurrent.ConcurrentMap<String, Long> map =
            (java.util.concurrent.ConcurrentMap<String, Long>) joinedAt.get(listener);
        map.put("steve", System.currentTimeMillis());
        Method showPrompt = PreAuthRestrictionListener.class.getDeclaredMethod(
            "showPrompt", Player.class, String.class, boolean.class);
        showPrompt.setAccessible(true);
        showPrompt.invoke(listener, player, "steve", true);
        this.listener = listener;
    }

    private PreAuthRestrictionListener listener;

    @AfterEach
    void tearDown() {
        storage.close();
    }

    @Test
    void closedFormReshowsUpToLimitThenFallsBackToText() {
        assertEquals(1, formsSent.get(), "first prompt sends one form");
        closeHandlers.get(0).run();
        assertEquals(2, formsSent.get(), "first close reshows the form");
        closeHandlers.get(1).run();
        assertEquals(3, formsSent.get(), "second close reshows the form (limit 2 not yet exceeded)");
        closeHandlers.get(2).run();
        assertEquals(3, formsSent.get(), "third close exceeds the limit: no more forms");
        assertTrue(messages.stream().anyMatch(text -> text.contains("/login")),
            "text prompt sent after the limit: " + messages);
    }

    @Test
    void javaPlayerUnaffectedByBedrockBranch() throws Exception {
        // A non-Bedrock UUID never enters the form branch; the Java path falls back to the
        // text prompt (dialogs cannot be shown on this test stack).
        Method showPrompt = PreAuthRestrictionListener.class.getDeclaredMethod(
            "showPrompt", Player.class, String.class, boolean.class);
        showPrompt.setAccessible(true);
        showPrompt.invoke(listener, fakePlayerWith(UUID.randomUUID()), "steve", true);
        assertEquals(1, formsSent.get(), "no extra form for a Java player");
    }

    @Test
    void javaPlayerGetsTextPromptWhenDialogsCannotBeShown() throws Exception {
        invokeShowPrompt(listener, fakePlayerWith(UUID.randomUUID()), "steve", true);

        assertTrue(messages.stream().anyMatch(text -> text.contains("/login")),
            "a Java player must be told to /login when the dialog cannot be shown: " + messages);
    }

    @Test
    void trustedLinkedUnregisteredIsNotAuthenticated() throws Exception {
        AuthState state = new AuthState();
        AtomicInteger forms = new AtomicInteger();
        PreAuthRestrictionListener trusted = trustedListener(state, linkedBedrock(forms));
        invokeShowPrompt(trusted, fakePlayer(), "steve", false);
        assertFalse(state.isAuthenticated(PLAYER_UUID),
            "TRUSTED must not authenticate an unregistered name");
        assertEquals(1, forms.get(), "unregistered trusted login falls through to the form prompt");
    }

    @Test
    void trustedLinkedRegisteredAuthenticatesAndSetsLoggedIn() throws Exception {
        assertTrue(storage.registerPlayer("Steve", "secret12").get());
        AuthState state = new AuthState();
        AtomicInteger forms = new AtomicInteger();
        PreAuthRestrictionListener trusted = trustedListener(state, linkedBedrock(forms));
        invokeShowPrompt(trusted, fakePlayer(), "steve", true);
        for (int attempt = 0; attempt < 100 && !state.isAuthenticated(PLAYER_UUID); attempt++) {
            Thread.sleep(20);
        }
        assertTrue(state.isAuthenticated(PLAYER_UUID),
            "TRUSTED authenticates a linked, registered account");
        assertEquals(0, forms.get(), "no password form for a trusted grant");
        try (var connection = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:" + temporaryDirectory.resolve("bedrock-prompt.db"));
             var statement = connection.createStatement();
             var result = statement.executeQuery(
                 "SELECT isLogged FROM accounts WHERE username = 'steve'")) {
            assertTrue(result.next());
            assertEquals(1, result.getInt(1), "setLoggedIn must be persisted before the grant");
        }
    }

    private BedrockSupport linkedBedrock(AtomicInteger forms) {
        return new BedrockSupport() {
            @Override
            public boolean isBedrock(UUID uuid) {
                return PLAYER_UUID.equals(uuid);
            }

            @Override
            public boolean isLinked(UUID uuid) {
                return PLAYER_UUID.equals(uuid);
            }

            @Override
            public boolean matchesLogin(UUID uuid, String loginName) {
                return false;
            }

            @Override
            public boolean sendAuthForm(Player p, boolean registered,
                                        Consumer<Submission> onSubmit, Runnable onClosed) {
                forms.incrementAndGet();
                return true;
            }

            @Override
            public boolean available() {
                return true;
            }
        };
    }

    private PreAuthRestrictionListener trustedListener(AuthState state, BedrockSupport bedrock)
            throws Exception {
        var plugin = TestPlugin.create();
        AuthService authService = new AuthService(plugin, Runnable::run, storage, state,
            candidate -> true, permissiveBudget(), Runnable::run, new FailureTracker(),
            "ENFORCE", (name, ip) -> null, true, uuid -> true);
        BedrockSettings settings = BedrockSettings.from(true, "TRUSTED", true,
            List.of("127.0.0.1"), true, 2, null);
        PreAuthRestrictionListener trusted = new PreAuthRestrictionListener(plugin, state, storage,
            Runnable::run, Runnable::run, bedrock, authService, settings);
        Field joinedAt = PreAuthRestrictionListener.class.getDeclaredField("joinedAt");
        joinedAt.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.concurrent.ConcurrentMap<String, Long> map =
            (java.util.concurrent.ConcurrentMap<String, Long>) joinedAt.get(trusted);
        map.put("steve", System.currentTimeMillis());
        return trusted;
    }

    private static void invokeShowPrompt(PreAuthRestrictionListener listener, Player player,
                                         String name, boolean registered) throws Exception {
        Method showPrompt = PreAuthRestrictionListener.class.getDeclaredMethod(
            "showPrompt", Player.class, String.class, boolean.class);
        showPrompt.setAccessible(true);
        showPrompt.invoke(listener, player, name, registered);
    }

    private Player fakePlayer() {
        return fakePlayerWith(PLAYER_UUID);
    }

    private Player fakePlayerWith(UUID uuid) {
        return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Player.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getUniqueId" -> uuid;
                case "getName" -> "Steve";
                case "isOnline" -> true;
                case "sendMessage" -> {
                    if (args != null && args.length > 0 && args[0] instanceof Component component) {
                        messages.add(PlainTextComponentSerializer.plainText().serialize(component));
                    }
                    yield null;
                }
                default -> defaultValue(method.getReturnType());
            });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0d;
        if (type == float.class) return 0f;
        return null;
    }

    private static RateBudget permissiveBudget() {
        return new RateBudget(1_000_000, Duration.ofMinutes(10), 1_000_000, Duration.ofMinutes(1));
    }
}

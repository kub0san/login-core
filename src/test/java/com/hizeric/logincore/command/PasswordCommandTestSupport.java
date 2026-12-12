package com.hizeric.logincore.command;

import com.hizeric.logincore.TestUuids;
import com.hizeric.logincore.mojang.RateBudget;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/** Proxy-based command seam, matching AdminCommandTest: no MockBukkit bootstrap. */
final class PasswordCommandTestSupport {

    private PasswordCommandTestSupport() {
    }

    /** No throttling for tests that exercise password logic rather than rate limits. */
    static RateBudget permissiveBudget() {
        return new RateBudget(1_000_000, Duration.ofMinutes(10), 1_000_000, Duration.ofMinutes(10));
    }

    static Recorder player(String name) {
        return player(name, null);
    }

    /** Unresolved address keeps IP-rotation tests free of DNS while still exercising remoteIp(). */
    static Recorder player(String name, String ip) {
        InetSocketAddress address = ip == null ? null : InetSocketAddress.createUnresolved(ip, 25565);
        List<String> messages = new CopyOnWriteArrayList<>();
        List<String> kicks = new CopyOnWriteArrayList<>();
        Player proxy = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (self, method, args) -> switch (method.getName()) {
                case "getName" -> name;
                case "getUniqueId" -> TestUuids.of(name);
                case "getAddress" -> address;
                case "hasPermission" -> Boolean.TRUE;
                case "isOnline" -> Boolean.TRUE;
                case "sendMessage" -> {
                    messages.add(text(args[args.length - 1]));
                    yield null;
                }
                case "kick", "kickPlayer" -> {
                    kicks.add(text(args[0]));
                    yield null;
                }
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "Player[" + name + "]";
                default -> defaultValue(method.getReturnType());
            });
        return new Recorder(proxy, messages, kicks);
    }

    /**
     * Player whose {@code getName()} reads a mutable reference (UUID stays fixed to the
     * original name), so tests can prove worker paths use the submit-time snapshot (#37).
     */
    static MutablePlayer mutablePlayer(String name, String ip) {
        InetSocketAddress address = ip == null ? null : InetSocketAddress.createUnresolved(ip, 25565);
        AtomicReference<String> currentName = new AtomicReference<>(name);
        List<String> messages = new CopyOnWriteArrayList<>();
        List<String> kicks = new CopyOnWriteArrayList<>();
        Player proxy = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (self, method, args) -> switch (method.getName()) {
                case "getName" -> currentName.get();
                case "getUniqueId" -> TestUuids.of(name);
                case "getAddress" -> address;
                case "hasPermission" -> Boolean.TRUE;
                case "isOnline" -> Boolean.TRUE;
                case "sendMessage" -> {
                    messages.add(text(args[args.length - 1]));
                    yield null;
                }
                case "kick", "kickPlayer" -> {
                    kicks.add(text(args[0]));
                    yield null;
                }
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> "Player[" + currentName.get() + "]";
                default -> defaultValue(method.getReturnType());
            });
        return new MutablePlayer(new Recorder(proxy, messages, kicks), currentName);
    }

    /** Writes a raw classification, bypassing the schema CHECK, for case-variant regression tests. */
    static void storeRawClassification(Path database, String name, String rawClassification) throws Exception {
        Class.forName("org.sqlite.JDBC");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
             Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA ignore_check_constraints = ON");
            statement.executeUpdate("INSERT OR REPLACE INTO account_classification "
                + "(name_lower, classification, set_at) VALUES ('"
                + name.toLowerCase(Locale.ROOT) + "', '" + rawClassification + "', 0)");
        }
    }

    private static String text(Object value) {
        if (value instanceof Component component) {
            return PlainTextComponentSerializer.plainText().serialize(component);
        }
        if (value instanceof String[] parts) {
            return String.join(" ", parts);
        }
        return String.valueOf(value);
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

    record MutablePlayer(Recorder recorder, AtomicReference<String> name) {
    }

    record Recorder(Player player, List<String> messages, List<String> kicks) {
        boolean said(String fragment) {
            return messages.stream().anyMatch(message -> message.contains(fragment));
        }

        String transcript() {
            return String.join(" | ", messages);
        }
    }
}

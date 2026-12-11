package com.hizeric.logincore.session;

import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;

/** Client-side account token cookie: a best-effort identity hint for post-join restore. */
public final class AccountCookie {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Plugin plugin;

    public AccountCookie(Plugin plugin) {
        this.plugin = plugin;
    }

    public static NamespacedKey key(Plugin plugin) {
        return new NamespacedKey(plugin, "acct");
    }

    /** Persistent-session cookie key; distinct from the restore-token {@code acct} key. */
    public static NamespacedKey sessionKey(Plugin plugin) {
        return new NamespacedKey(plugin, "session");
    }

    public void store(Player player, String token) {
        player.storeCookie(key(plugin), encode(token));
    }

    public CompletableFuture<String> read(Player player) {
        return player.retrieveCookie(key(plugin)).thenApply(AccountCookie::decode);
    }

    /** Stores a persistent-session token under the {@code session} key (post-join, main thread). */
    public void storeSession(Player player, String token) {
        player.storeCookie(sessionKey(plugin), encode(token));
    }

    /** Reads the persistent-session cookie presented after join. */
    public CompletableFuture<String> readSession(Player player) {
        return player.retrieveCookie(sessionKey(plugin)).thenApply(AccountCookie::decode);
    }

    /** Fresh high-entropy token (32 random bytes, base64url); only its hash is stored server-side. */
    public static String generate() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Constant-time check of a presented raw token against the stored hex hash.
     * Used as a defence-in-depth gate after the DB row is fetched; the DB record
     * (unconsumed/unexpired/unreplaced, name+IP bound) remains the authority.
     */
    public static boolean verify(String presentedRawToken, String storedHashHex) {
        if (presentedRawToken == null || presentedRawToken.isBlank()
                || storedHashHex == null || storedHashHex.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
            hash(presentedRawToken).getBytes(StandardCharsets.UTF_8),
            storedHashHex.getBytes(StandardCharsets.UTF_8));
    }

    /** Hex SHA-256 digest of a token, as stored in restore_tokens. */
    public static String hash(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    public static byte[] encode(String token) {
        return token == null ? null : token.getBytes(StandardCharsets.UTF_8);
    }

    public static String decode(byte[] bytes) {
        return bytes == null || bytes.length == 0 ? null : new String(bytes, StandardCharsets.UTF_8);
    }
}

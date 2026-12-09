package com.hizeric.logincore;

import com.hizeric.logincore.session.AccountCookie;
import com.hizeric.logincore.storage.Storage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestoreTokenTest {

    private static final InetSocketAddress ADDRESS =
        new InetSocketAddress(InetAddress.getLoopbackAddress(), 25566);
    // Distinct IP, not just a distinct port: the binding stores only the IP.
    private static final InetSocketAddress OTHER_ADDRESS = new InetSocketAddress("127.0.0.2", 25566);

    @TempDir
    Path temporaryDirectory;

    private Storage storage;
    private Connection connection;

    @BeforeEach
    void setUp() throws Exception {
        Path database = temporaryDirectory.resolve("restore-tokens.db");
        storage = new Storage(database, Duration.ofDays(7));
        Class.forName("org.sqlite.JDBC");
        connection = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
        assertTrue(storage.registerPlayer("Owner", "hunter2").get());
    }

    @AfterEach
    void tearDown() throws Exception {
        connection.close();
        storage.close();
    }

    @Test
    void hardenedTokenIsBoundToNameAndIpAndConsumedOnce() throws Exception {
        String raw = issueAndArchive("owner", ADDRESS);

        assertTrue(storage.findEvicted(raw, "owner", ADDRESS).get().isPresent());
        assertTrue(storage.findEvicted(raw, "other", ADDRESS).get().isEmpty(), "a stolen token must not restore");
        assertTrue(storage.findEvicted(raw, "owner", OTHER_ADDRESS).get().isEmpty(), "IP mismatch fails closed");
        assertTrue(storage.findEvicted(raw, "owner", null).get().isEmpty(), "null remote IP fails closed");
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted(raw, "owner", "owner", null).get(), "null remote IP fails closed");

        assertEquals(Storage.RestoreResult.RESTORED,
            storage.restoreEvicted(raw, "owner", "owner", ADDRESS).get());
        assertTrue(storage.findEvicted(raw, "owner", ADDRESS).get().isEmpty(), "the token is one-shot");
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted(raw, "owner", "owner", ADDRESS).get(), "replay returns NOT_FOUND");
        assertEquals(AccountCookie.hash(raw), scalar("SELECT account_token FROM accounts WHERE username = 'owner'"));
        assertEquals(0, count("SELECT COUNT(*) FROM accounts WHERE account_token = '" + raw + "'"),
            "only the hash, never the raw token, is stored server-side");
    }

    @Test
    void hardenedTokenRestoresUnderDifferentNameAfterPremiumTakeover() throws Exception {
        String raw = issueAndArchive("owner", ADDRESS);
        // A premium account now holds the original name, so the cracked owner joins under a new name.
        storage.setClassification("owner", "PREMIUM").get();

        assertTrue(storage.findEvicted(raw, "returning", ADDRESS).get().isPresent());
        assertTrue(storage.findEvicted(raw, "returning", OTHER_ADDRESS).get().isEmpty(), "IP binding survives");
        assertEquals(Storage.RestoreResult.RESTORED,
            storage.restoreEvicted(raw, "returning", "returning", ADDRESS).get());
        assertTrue(storage.authmePassword("returning").get().isPresent());
        assertTrue(storage.findEvicted(raw, "returning", ADDRESS).get().isEmpty(), "the token is one-shot");
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted(raw, "returning", "returning", ADDRESS).get(), "replay returns NOT_FOUND");
    }

    @Test
    void expiredTokenIsNotRestorable() throws Exception {
        String raw = issueAndArchive("owner", ADDRESS);
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE restore_tokens SET expires_at = 0");
        }

        assertTrue(storage.findEvicted(raw, "owner", ADDRESS).get().isEmpty());
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted(raw, "owner", "owner", ADDRESS).get());
    }

    @Test
    void tokenIsReplacedOnNextSuccessfulAuth() throws Exception {
        String first = storage.issueRestoreToken("owner", ADDRESS).get().orElseThrow();
        String second = storage.issueRestoreToken("owner", ADDRESS).get().orElseThrow();
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO evicted_accounts (token, old_username, password, regdate, realname, evicted_at, reason)
            VALUES (?, 'owner', 'hash', 1, 'Owner', 0, 'test')
            """)) {
            statement.setString(1, AccountCookie.hash(first));
            statement.executeUpdate();
        }

        assertTrue(storage.findEvicted(first, "owner", ADDRESS).get().isEmpty(),
            "a replaced token must fail closed even when its archive row survives");
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted(first, "owner", "owner", ADDRESS).get());
        assertFalse(second.isBlank());
        assertEquals(AccountCookie.hash(second),
            scalar("SELECT account_token FROM accounts WHERE username = 'owner'"));
    }

    @Test
    void tokenIssuedWithoutAddressIsUnrestorable() throws Exception {
        String raw = issueAndArchive("owner", null);

        assertTrue(storage.findEvicted(raw, "owner", ADDRESS).get().isEmpty(), "null bound IP fails closed");
        assertTrue(storage.findEvicted(raw, "owner", null).get().isEmpty(), "null bound IP fails closed");
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted(raw, "owner", "owner", ADDRESS).get());
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted(raw, "owner", "owner", null).get());
    }

    @Test
    void changePasswordConsumesLiveTokenSoItNoLongerRestores() throws Exception {
        String raw = storage.issueRestoreToken("owner", ADDRESS).get().orElseThrow();
        String hash = AccountCookie.hash(raw);
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO evicted_accounts (token, old_username, password, regdate, realname, evicted_at, reason)
            SELECT ?, username, password, regdate, realname, ?, 'test'
            FROM accounts WHERE username = 'owner' COLLATE NOCASE
            """)) {
            statement.setString(1, hash);
            statement.setLong(2, System.currentTimeMillis());
            statement.executeUpdate();
        }

        assertTrue(storage.changePassword("owner", "hunter2", "newsecret").get());

        assertTrue(storage.verifyPassword("owner", "newsecret").get());
        assertFalse(storage.verifyPassword("owner", "hunter2").get());
        assertTrue(storage.authmeToken("owner").get().isEmpty(), "account_token is cleared");
        assertEquals(1, count("SELECT COUNT(*) FROM restore_tokens WHERE token_hash = '" + hash
            + "' AND consumed_at IS NOT NULL"), "the live token is consumed");
        assertTrue(storage.findEvicted(raw, "owner", ADDRESS).get().isEmpty(),
            "a consumed token no longer restores");
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted(raw, "owner", "owner", ADDRESS).get());
        assertTrue(storage.verifyPassword("owner", "newsecret").get(),
            "the rejected restore must not overwrite the new password");
    }

    @Test
    void legacyRawTokenIsRejected() throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                INSERT INTO accounts (username, password, regdate, realname, account_token)
                VALUES ('legacy', 'hash', 1, 'Legacy', 'legacy-token')
                """);
            statement.executeUpdate("""
                INSERT INTO evicted_accounts (token, old_username, password, regdate, realname, evicted_at, reason)
                SELECT 'legacy-token', username, password, regdate, realname, 0, 'test'
                FROM accounts WHERE username = 'legacy'
                """);
            statement.executeUpdate("DELETE FROM accounts WHERE username = 'legacy'");
        }

        assertTrue(storage.findEvicted("legacy-token", "legacy", ADDRESS).get().isEmpty(),
            "a raw token with no restore_tokens record is rejected");
        assertEquals(Storage.RestoreResult.NOT_FOUND,
            storage.restoreEvicted("legacy-token", "legacy", "legacy", ADDRESS).get());
        assertFalse(storage.isRegistered("legacy").get(), "a legacy token must not restore an account");
        assertEquals(1, count("SELECT COUNT(*) FROM evicted_accounts WHERE token = 'legacy-token'"),
            "the archive row is untouched");
        assertEquals(0, count("SELECT COUNT(*) FROM restore_tokens WHERE name_lower = 'legacy'"),
            "no consumed-marker row is written for a rejected legacy token");
    }

    private String issueAndArchive(String name, InetSocketAddress address) throws Exception {
        String raw = storage.issueRestoreToken(name, address).get().orElseThrow();
        String hash = AccountCookie.hash(raw);
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO evicted_accounts (token, old_username, password, regdate, realname, evicted_at, reason)
            SELECT ?, username, password, regdate, realname, ?, 'test'
            FROM accounts WHERE username = ? COLLATE NOCASE
            """)) {
            statement.setString(1, hash);
            statement.setLong(2, System.currentTimeMillis());
            statement.setString(3, name.toLowerCase(Locale.ROOT));
            statement.executeUpdate();
        }
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM accounts WHERE username = '"
                + name.toLowerCase(Locale.ROOT) + "'");
        }
        return raw;
    }

    private String scalar(String sql) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getString(1) : null;
        }
    }

    private int count(String sql) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getInt(1) : 0;
        }
    }
}

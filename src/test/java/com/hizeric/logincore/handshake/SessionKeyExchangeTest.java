package com.hizeric.logincore.handshake;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionKeyExchangeTest {

    private static final HexFormat HEX = HexFormat.of();

    // RFC 5869 test case 1.
    @Test
    void hkdfMatchesRfc5869Case1() throws Exception {
        byte[] ikm = repeat((byte) 0x0b, 22);
        byte[] salt = HEX.parseHex("000102030405060708090a0b0c");
        byte[] info = HEX.parseHex("f0f1f2f3f4f5f6f7f8f9");
        byte[] prk = SessionKeyExchange.hkdfExtract(salt, ikm);
        assertArrayEquals(HEX.parseHex("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5"), prk);
        assertArrayEquals(HEX.parseHex(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"),
            SessionKeyExchange.hkdfExpand(prk, info, 42));
    }

    // RFC 5869 test case 3: empty salt and info.
    @Test
    void hkdfMatchesRfc5869Case3() throws Exception {
        byte[] ikm = repeat((byte) 0x0b, 22);
        byte[] prk = SessionKeyExchange.hkdfExtract(new byte[0], ikm);
        assertArrayEquals(HEX.parseHex("19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04"), prk);
        assertArrayEquals(HEX.parseHex("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8"),
            SessionKeyExchange.hkdfExpand(prk, new byte[0], 42));
    }

    // RFC 4648 section 10, base32hex, no padding.
    @Test
    void base32HexMatchesRfc4648() {
        assertEquals("", SessionKeyExchange.base32Hex(new byte[0]));
        assertEquals("CO", SessionKeyExchange.base32Hex("f".getBytes(StandardCharsets.UTF_8)));
        assertEquals("CPNG", SessionKeyExchange.base32Hex("fo".getBytes(StandardCharsets.UTF_8)));
        assertEquals("CPNMU", SessionKeyExchange.base32Hex("foo".getBytes(StandardCharsets.UTF_8)));
        assertEquals("CPNMUOG", SessionKeyExchange.base32Hex("foob".getBytes(StandardCharsets.UTF_8)));
        assertEquals("CPNMUOJ1", SessionKeyExchange.base32Hex("fooba".getBytes(StandardCharsets.UTF_8)));
        assertEquals("CPNMUOJ1E8", SessionKeyExchange.base32Hex("foobar".getBytes(StandardCharsets.UTF_8)));
        assertEquals(40, SessionKeyExchange.base32Hex(new byte[25]).length(), "25 bytes encode to 40 chars");
    }

    @Test
    void deriveMatchesVanillaGoldenVectors() throws Exception {
        Properties golden = loadGolden();
        byte[] pubA = HEX.parseHex(golden.getProperty("pubA"));
        byte[] pubB = HEX.parseHex(golden.getProperty("pubB"));
        KeyFactory keyFactory = KeyFactory.getInstance("XDH");
        PublicKey keyA = keyFactory.generatePublic(new X509EncodedKeySpec(pubA));
        PrivateKey keyB = keyFactory.generatePrivate(new PKCS8EncodedKeySpec(HEX.parseHex(golden.getProperty("privB"))));

        byte[] sharedSecret = SessionKeyExchange.agree(keyB, keyA);
        assertArrayEquals(HEX.parseHex(golden.getProperty("sharedSecret")), sharedSecret, "shared secret");

        SessionKeyExchange.SessionKeys keys = SessionKeyExchange.derive(sharedSecret, pubA, pubB,
            golden.getProperty("nameA"), golden.getProperty("nameB"),
            Integer.parseInt(golden.getProperty("protocol")),
            Long.parseLong(golden.getProperty("salt")), true);

        assertArrayEquals(HEX.parseHex(golden.getProperty("aToB")), keys.aToB().getEncoded(), "A->B key");
        assertArrayEquals(HEX.parseHex(golden.getProperty("bToA")), keys.bToA().getEncoded(), "B->A key");
        assertEquals(golden.getProperty("authDigest"), keys.authDigest(), "session auth digest");
        assertArrayEquals(HEX.parseHex(golden.getProperty("integritySignature")), keys.integritySignature(),
            "integrity signature");
        assertArrayEquals(HEX.parseHex(golden.getProperty("ivServerToClient")), keys.ivServerToClient(),
            "server->client IV");
        assertArrayEquals(HEX.parseHex(golden.getProperty("ivClientToServer")), keys.ivClientToServer(),
            "client->server IV");
    }

    @Test
    void ciphersRoundTripAcrossRoles() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("XDH");
        generator.initialize(NamedParameterSpec.X25519);
        KeyPair a = generator.generateKeyPair();
        KeyPair b = generator.generateKeyPair();
        byte[] sharedA = SessionKeyExchange.agree(a.getPrivate(), b.getPublic());
        byte[] sharedB = SessionKeyExchange.agree(b.getPrivate(), a.getPublic());
        SessionKeyExchange.SessionKeys keys = SessionKeyExchange.derive(sharedA,
            a.getPublic().getEncoded(), b.getPublic().getEncoded(), "server", "TestName", 778, 42L, true);
        SessionKeyExchange.SessionKeys mirror = SessionKeyExchange.derive(sharedB,
            a.getPublic().getEncoded(), b.getPublic().getEncoded(), "server", "TestName", 778, 42L, true);

        byte[] plaintext = "login-core 26.4 round trip".getBytes(StandardCharsets.UTF_8);
        byte[] clientToServer = mirror.clientEncryptCipher().doFinal(plaintext);
        assertArrayEquals(plaintext, keys.serverDecryptCipher().doFinal(clientToServer));
        byte[] serverToClient = keys.serverEncryptCipher().doFinal(plaintext);
        assertArrayEquals(plaintext, mirror.clientDecryptCipher().doFinal(serverToClient));
    }

    @Test
    void parseKeyRejectsBadEncodings() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("XDH");
        generator.initialize(NamedParameterSpec.X25519);
        PublicKey valid = generator.generateKeyPair().getPublic();

        assertThrows(GeneralSecurityException.class, () -> SessionKeyExchange.parseKey(new byte[43]),
            "wrong length");
        assertThrows(GeneralSecurityException.class, () -> SessionKeyExchange.parseKey(new byte[0]),
            "empty");

        generator.initialize(NamedParameterSpec.X448);
        byte[] x448 = generator.generateKeyPair().getPublic().getEncoded();
        assertThrows(GeneralSecurityException.class, () -> SessionKeyExchange.parseKey(x448), "X448 key");

        byte[] nonCanonical = valid.getEncoded();
        nonCanonical[nonCanonical.length - 1] |= (byte) 0x80; // bit 255 must be zero for X25519
        assertThrows(GeneralSecurityException.class, () -> SessionKeyExchange.parseKey(nonCanonical),
            "non-canonical encoding");

        assertEquals(HEX.formatHex(valid.getEncoded()),
            HEX.formatHex(SessionKeyExchange.parseKey(valid.getEncoded()).getEncoded()),
            "a valid key round-trips");
    }

    @Test
    void agreeRejectsLowOrderPeerPoint() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("XDH");
        generator.initialize(NamedParameterSpec.X25519);
        PrivateKey own = generator.generateKeyPair().getPrivate();
        byte[] zeroPoint = new byte[44];
        System.arraycopy(HEX.parseHex("302a300506032b656e032100"), 0, zeroPoint, 0, 12);

        assertThrows(GeneralSecurityException.class, () -> {
            PublicKey peer = SessionKeyExchange.parseKey(zeroPoint);
            SessionKeyExchange.agree(own, peer);
        });
    }

    @Test
    void deriveDependsOnEveryContextInput() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("XDH");
        generator.initialize(NamedParameterSpec.X25519);
        KeyPair a = generator.generateKeyPair();
        KeyPair b = generator.generateKeyPair();
        byte[] shared = SessionKeyExchange.agree(a.getPrivate(), b.getPublic());
        byte[] pubA = a.getPublic().getEncoded();
        byte[] pubB = b.getPublic().getEncoded();

        SessionKeyExchange.SessionKeys base =
            SessionKeyExchange.derive(shared, pubA, pubB, "server", "TestName", 778, 1L, true);
        assertNotEquals(base.authDigest(),
            SessionKeyExchange.derive(shared, pubA, pubB, "server", "Other", 778, 1L, true).authDigest(),
            "peer name is part of the KDF");
        assertNotEquals(HEX.formatHex(base.aToB().getEncoded()),
            HEX.formatHex(SessionKeyExchange.derive(shared, pubA, pubB, "server", "TestName", 777, 1L, true)
                .aToB().getEncoded()),
            "protocol version is part of the key derivation");
        assertNotEquals(HEX.formatHex(base.integritySignature()),
            HEX.formatHex(SessionKeyExchange.derive(shared, pubA, pubB, "server", "TestName", 778, 2L, true)
                .integritySignature()),
            "salt is part of the integrity digest");
    }

    private static Properties loadGolden() throws Exception {
        Properties properties = new Properties();
        try (InputStream in = SessionKeyExchangeTest.class.getResourceAsStream("/golden/session-key-26-4.properties")) {
            assertTrue(in != null, "golden fixture must be on the test classpath");
            properties.load(in);
        }
        return properties;
    }

    private static byte[] repeat(byte value, int count) {
        byte[] bytes = new byte[count];
        Arrays.fill(bytes, value);
        return bytes;
    }
}

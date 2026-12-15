package com.hizeric.logincore.handshake;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.XECPublicKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Objects;
import java.util.Random;

/**
 * Minecraft 26.4 login key exchange: X25519 + HKDF-SHA256. Pure JDK crypto, no PacketEvents types.
 * Role-agnostic: side A is the server, side B the client; callers pass X.509-encoded keys.
 */
public final class SessionKeyExchange {

    public static final String SERVER_ID = "server";
    private static final int X25519_SPKI_LENGTH = 44;
    private static final byte SEP = 0x2B;
    private static final long[] SALT_CONST = {
        3195254534265565831L, 8302438179253405948L, 6794457759077931664L};
    private static final char[] BASE32_HEX = "0123456789ABCDEFGHIJKLMNOPQRSTUV".toCharArray();

    private SessionKeyExchange() {
    }

    public record SessionKeys(SecretKey aToB, SecretKey bToA, String authDigest,
                              byte[] integritySignature, byte[] ivServerToClient,
                              byte[] ivClientToServer) {

        /** Server outbound: encrypt with A->B and the server->client IV. */
        public Cipher serverEncryptCipher() throws GeneralSecurityException {
            return cipher(Cipher.ENCRYPT_MODE, aToB, ivServerToClient);
        }

        /** Server inbound: decrypt with B->A and the client->server IV. */
        public Cipher serverDecryptCipher() throws GeneralSecurityException {
            return cipher(Cipher.DECRYPT_MODE, bToA, ivClientToServer);
        }

        /** Client-side mirror, used by tests only. */
        public Cipher clientEncryptCipher() throws GeneralSecurityException {
            return cipher(Cipher.ENCRYPT_MODE, bToA, ivClientToServer);
        }

        /** Client-side mirror, used by tests only. */
        public Cipher clientDecryptCipher() throws GeneralSecurityException {
            return cipher(Cipher.DECRYPT_MODE, aToB, ivServerToClient);
        }
    }

    public static KeyPair newKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("XDH");
        generator.initialize(NamedParameterSpec.X25519);
        return generator.generateKeyPair();
    }

    /** Strict parse: exactly an X25519 SPKI whose canonical re-encoding equals the input. */
    public static PublicKey parseKey(byte[] encoded) throws GeneralSecurityException {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length != X25519_SPKI_LENGTH) {
            throw new InvalidKeyException("Unexpected X25519 key length: " + encoded.length);
        }
        PublicKey key = KeyFactory.getInstance("XDH").generatePublic(new X509EncodedKeySpec(encoded));
        if (!(key instanceof XECPublicKey xec)
                || !(xec.getParams() instanceof NamedParameterSpec spec)
                || !"X25519".equalsIgnoreCase(spec.getName())) {
            throw new InvalidKeyException("Not an X25519 public key");
        }
        if (!Arrays.equals(key.getEncoded(), encoded)) {
            throw new InvalidKeyException("Non-canonical X25519 key encoding");
        }
        // The X25519 u-coordinate is 255 bits: bit 255 must be clear (RFC 7748 masks it).
        if ((encoded[encoded.length - 1] & 0x80) != 0) {
            throw new InvalidKeyException("Non-canonical X25519 key encoding");
        }
        return key;
    }

    public static byte[] agree(PrivateKey own, PublicKey peer) throws GeneralSecurityException {
        KeyAgreement agreement = KeyAgreement.getInstance("XDH");
        agreement.init(own);
        agreement.doPhase(peer, true);
        byte[] secret = agreement.generateSecret();
        boolean allZero = true;
        for (byte b : secret) {
            allZero &= b == 0;
        }
        if (allZero) {
            throw new InvalidKeyException("Low-order peer key");
        }
        return secret;
    }

    public static SessionKeys derive(byte[] sharedSecret, byte[] pubA, byte[] pubB,
                                     String nameA, String nameB, int protocolVersion,
                                     long salt, boolean authenticationRequested)
        throws GeneralSecurityException {
        ByteBuffer saltBytes = ByteBuffer.allocate(8 + SALT_CONST.length * 8);
        saltBytes.putLong(salt);
        for (long constant : SALT_CONST) {
            saltBytes.putLong(constant);
        }
        byte[] prk = hkdfExtract(saltBytes.array(), sharedSecret);
        String context = ";a=" + nameA + ";b=" + nameB;
        String keyContext = context + ";protocol=" + protocolVersion;
        SecretKey aToB = new SecretKeySpec(hkdfExpand(prk, utf8("a_to_b" + keyContext), 16), "AES");
        SecretKey bToA = new SecretKeySpec(hkdfExpand(prk, utf8("b_to_a" + keyContext), 16), "AES");
        byte[] authKey = hkdfExpand(prk, utf8("authenticate" + context), 32);
        byte[] verifyKey = hkdfExpand(prk, utf8("verify" + context), 32);
        Arrays.fill(prk, (byte) 0);

        byte[] authMac = hmac(authKey, pubA, new byte[]{SEP}, pubB);
        String authDigest = base32Hex(Arrays.copyOf(authMac, 25));

        byte[] integrity = hmac(verifyKey,
            ByteBuffer.allocate(4).putInt(protocolVersion).array(), new byte[]{SEP},
            ByteBuffer.allocate(8).putLong(salt).array(), new byte[]{SEP},
            new byte[]{(byte) (authenticationRequested ? 1 : 2)}, new byte[]{SEP},
            utf8(nameA), new byte[]{SEP}, pubA, new byte[]{SEP},
            utf8(nameB), new byte[]{SEP}, pubB);
        Arrays.fill(authKey, (byte) 0);
        Arrays.fill(verifyKey, (byte) 0);

        // java.util.Random(long) is specified exactly, so this is deterministic across JVMs.
        Random random = new Random(Arrays.hashCode(integrity));
        byte[] ivServerToClient = new byte[16];
        byte[] ivClientToServer = new byte[16];
        random.nextBytes(ivServerToClient);
        random.nextBytes(ivClientToServer);
        return new SessionKeys(aToB, bToA, authDigest, integrity, ivServerToClient, ivClientToServer);
    }

    // ---- RFC 5869 (package-private for RFC-vector tests) ----

    static byte[] hkdfExtract(byte[] salt, byte[] ikm) throws GeneralSecurityException {
        byte[] effectiveSalt = salt.length == 0 ? new byte[32] : salt;
        return hmac(effectiveSalt, ikm);
    }

    static byte[] hkdfExpand(byte[] prk, byte[] info, int length) throws GeneralSecurityException {
        if (length < 0 || length > 255 * 32) {
            throw new IllegalArgumentException("Bad HKDF length");
        }
        byte[] out = new byte[length];
        byte[] previous = new byte[0];
        int position = 0;
        int counter = 1;
        while (position < length) {
            previous = hmac(prk, previous, info, new byte[]{(byte) counter});
            counter++;
            int count = Math.min(previous.length, length - position);
            System.arraycopy(previous, 0, out, position, count);
            position += count;
        }
        return out;
    }

    static byte[] hmac(byte[] key, byte[]... parts) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] part : parts) {
            mac.update(part);
        }
        return mac.doFinal();
    }

    /** RFC 4648 base32hex, upper case, no padding. */
    static String base32Hex(byte[] data) {
        StringBuilder out = new StringBuilder((data.length * 8 + 4) / 5);
        int buffer = 0;
        int bits = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xFF);
            bits += 8;
            while (bits >= 5) {
                out.append(BASE32_HEX[(buffer >> (bits - 5)) & 0x1F]);
                bits -= 5;
            }
            buffer &= (1 << bits) - 1;
        }
        if (bits > 0) {
            out.append(BASE32_HEX[(buffer << (5 - bits)) & 0x1F]);
        }
        return out.toString();
    }

    private static Cipher cipher(int mode, SecretKey key, byte[] iv) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/CFB8/NoPadding");
        cipher.init(mode, key, new IvParameterSpec(iv));
        return cipher;
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}

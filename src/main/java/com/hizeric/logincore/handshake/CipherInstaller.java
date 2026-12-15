package com.hizeric.logincore.handshake;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.MessageToMessageDecoder;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.util.Arrays;
import java.util.List;

public final class CipherInstaller {

    private CipherInstaller() {
    }

    public static void install(Channel channel, SecretKeySpec secretKeySpec) throws Exception {
        if (channel == null || secretKeySpec == null) {
            throw new IllegalArgumentException("channel and secretKeySpec are required");
        }
        byte[] secret = secretKeySpec.getEncoded();
        try {
            if (secret == null || secret.length != 16) {
                throw new IllegalArgumentException("AES shared secret must be exactly 16 bytes");
            }
            IvParameterSpec iv = new IvParameterSpec(secret);
            Cipher decryptCipher = Cipher.getInstance("AES/CFB8/NoPadding");
            decryptCipher.init(Cipher.DECRYPT_MODE, secretKeySpec, iv);
            Cipher encryptCipher = Cipher.getInstance("AES/CFB8/NoPadding");
            encryptCipher.init(Cipher.ENCRYPT_MODE, secretKeySpec, iv);
            install(channel, decryptCipher, encryptCipher);
        } finally {
            if (secret != null) {
                Arrays.fill(secret, (byte) 0);
            }
        }
    }

    /** Direction-specific ciphers (26.4: separate key and IV per direction). */
    public static void install(Channel channel, Cipher inboundDecrypt, Cipher outboundEncrypt) throws Exception {
        if (channel == null || inboundDecrypt == null || outboundEncrypt == null) {
            throw new IllegalArgumentException("channel and both ciphers are required");
        }
        ChannelPipeline pipeline = channel.pipeline();
        if (pipeline.get("logincore-decrypt") != null || pipeline.get("logincore-encrypt") != null) {
            throw new IllegalStateException("Encryption handlers are already installed");
        }
        if (pipeline.get("splitter") == null || pipeline.get("prepender") == null) {
            throw new IllegalStateException("Expected Minecraft framing handlers 'splitter' and 'prepender' were not found");
        }
        pipeline.addBefore("splitter", "logincore-decrypt", new DecryptHandler(inboundDecrypt));
        try {
            pipeline.addBefore("prepender", "logincore-encrypt", new EncryptHandler(outboundEncrypt));
        } catch (RuntimeException | Error ex) {
            // Roll back the decrypt handler so a half-installed pipeline never survives.
            try {
                pipeline.remove("logincore-decrypt");
            } catch (RuntimeException removeEx) {
                ex.addSuppressed(removeEx);
            }
            throw ex;
        }
    }

    private static final class DecryptHandler extends MessageToMessageDecoder<ByteBuf> {

        private final Cipher cipher;

        private DecryptHandler(Cipher cipher) {
            this.cipher = cipher;
        }

        @Override
        protected void decode(ChannelHandlerContext context, ByteBuf message, List<Object> output) throws Exception {
            if (message.readableBytes() == 0) {
                return;
            }
            byte[] encrypted = new byte[message.readableBytes()];
            message.readBytes(encrypted);
            byte[] decrypted = cipher.update(encrypted);
            if (decrypted == null) {
                throw new IllegalStateException("Cipher update returned no output");
            }
            if (decrypted.length != encrypted.length) {
                throw new IllegalStateException("Unexpected cipher output length: " + decrypted.length
                    + " for input " + encrypted.length);
            }
            if (decrypted.length > 0) {
                output.add(context.alloc().buffer(decrypted.length).writeBytes(decrypted));
            }
        }
    }

    // Not a MessageToMessageEncoder: it rejects producing zero messages, so an empty outbound
    // buffer could not be dropped without an EncoderException. This adapter drops it instead.
    private static final class EncryptHandler extends ChannelOutboundHandlerAdapter {

        private final Cipher cipher;

        private EncryptHandler(Cipher cipher) {
            this.cipher = cipher;
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) throws Exception {
            if (!(message instanceof ByteBuf buffer)) {
                context.write(message, promise);
                return;
            }
            if (buffer.readableBytes() == 0) {
                buffer.release();
                promise.trySuccess();
                return;
            }
            byte[] plaintext = new byte[buffer.readableBytes()];
            buffer.readBytes(plaintext);
            buffer.release();
            byte[] encrypted = cipher.update(plaintext);
            if (encrypted == null) {
                throw new IllegalStateException("Cipher update returned no output");
            }
            if (encrypted.length != plaintext.length) {
                throw new IllegalStateException("Unexpected cipher output length: " + encrypted.length
                    + " for input " + plaintext.length);
            }
            context.write(context.alloc().buffer(encrypted.length).writeBytes(encrypted), promise);
        }
    }
}

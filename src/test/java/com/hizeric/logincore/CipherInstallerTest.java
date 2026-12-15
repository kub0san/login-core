package com.hizeric.logincore;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.embedded.EmbeddedChannel;
import com.hizeric.logincore.handshake.CipherInstaller;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CipherInstallerTest {

    @Test
    void encryptsOutboundAndDecryptsInboundWithContinuousCfb8State() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
        channel.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());
        CipherInstaller.install(channel, new SecretKeySpec(new byte[16], "AES"));
        byte[] plaintext = "login-core handshake test".getBytes(StandardCharsets.UTF_8);

        try {
            assertTrue(channel.writeOutbound(Unpooled.wrappedBuffer(plaintext)));
            ByteBuf ciphertext = channel.readOutbound();
            assertNotNull(ciphertext);
            byte[] encrypted = new byte[ciphertext.readableBytes()];
            ciphertext.readBytes(encrypted);
            ciphertext.release();
            assertFalse(Arrays.equals(plaintext, encrypted));

            assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(encrypted)));
            ByteBuf decrypted = channel.readInbound();
            assertNotNull(decrypted);
            byte[] actual = new byte[decrypted.readableBytes()];
            decrypted.readBytes(actual);
            decrypted.release();
            assertArrayEquals(plaintext, actual);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void emptyBuffersProduceNoOutput() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
        channel.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());
        CipherInstaller.install(channel, new SecretKeySpec(new byte[16], "AES"));
        try {
            channel.writeOutbound(Unpooled.buffer());
            assertNull(channel.readOutbound(), "an empty outbound buffer must not reach the cipher");

            channel.writeInbound(Unpooled.buffer());
            assertNull(channel.readInbound(), "an empty inbound buffer must not reach the cipher");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void failedEncryptInstallRemovesDecryptHandler() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
        channel.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());
        ChannelPipeline realPipeline = channel.pipeline();

        // Fail only the logincore-encrypt add: installation must roll back logincore-decrypt.
        InvocationHandler failingPipeline = (proxy, method, args) -> {
            if ("addBefore".equals(method.getName()) && args.length == 3
                    && "logincore-encrypt".equals(args[1])) {
                throw new IllegalStateException("boom");
            }
            try {
                return method.invoke(realPipeline, args);
            } catch (InvocationTargetException ex) {
                throw ex.getCause();
            }
        };
        ChannelPipeline pipelineProxy = (ChannelPipeline) Proxy.newProxyInstance(
            ChannelPipeline.class.getClassLoader(), new Class<?>[]{ChannelPipeline.class}, failingPipeline);
        InvocationHandler channelHandler = (proxy, method, args) -> {
            if ("pipeline".equals(method.getName())) {
                return pipelineProxy;
            }
            try {
                return method.invoke(channel, args);
            } catch (InvocationTargetException ex) {
                throw ex.getCause();
            }
        };
        Channel channelProxy = (Channel) Proxy.newProxyInstance(
            Channel.class.getClassLoader(), new Class<?>[]{Channel.class}, channelHandler);

        try {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> CipherInstaller.install(channelProxy, new SecretKeySpec(new byte[16], "AES")));
            assertTrue(failure.getMessage().contains("boom"), "the install failure is not swallowed");
            assertNull(realPipeline.get("logincore-decrypt"),
                "a failed encrypt install must remove the decrypt handler");
            assertNull(realPipeline.get("logincore-encrypt"));
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void directionSpecificCiphersUseTheirOwnKeyAndIv() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
        channel.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());

        SecretKeySpec inboundKey = new SecretKeySpec("0123456789abcdef".getBytes(StandardCharsets.UTF_8), "AES");
        SecretKeySpec outboundKey = new SecretKeySpec("fedcba9876543210".getBytes(StandardCharsets.UTF_8), "AES");
        IvParameterSpec inboundIv = new IvParameterSpec("inbound-iv-16byt".getBytes(StandardCharsets.UTF_8));
        IvParameterSpec outboundIv = new IvParameterSpec("outbound-iv-16by".getBytes(StandardCharsets.UTF_8));
        Cipher decrypt = Cipher.getInstance("AES/CFB8/NoPadding");
        decrypt.init(Cipher.DECRYPT_MODE, inboundKey, inboundIv);
        Cipher encrypt = Cipher.getInstance("AES/CFB8/NoPadding");
        encrypt.init(Cipher.ENCRYPT_MODE, outboundKey, outboundIv);
        CipherInstaller.install(channel, decrypt, encrypt);

        byte[] plaintext = "asymmetric 26.4 ciphers".getBytes(StandardCharsets.UTF_8);
        try {
            assertTrue(channel.writeOutbound(Unpooled.wrappedBuffer(plaintext)));
            ByteBuf outbound = channel.readOutbound();
            byte[] encrypted = new byte[outbound.readableBytes()];
            outbound.readBytes(encrypted);
            outbound.release();
            Cipher outboundCheck = Cipher.getInstance("AES/CFB8/NoPadding");
            outboundCheck.init(Cipher.DECRYPT_MODE, outboundKey, outboundIv);
            assertArrayEquals(plaintext, outboundCheck.doFinal(encrypted),
                "outbound must use the outbound key and IV");

            Cipher inboundCheck = Cipher.getInstance("AES/CFB8/NoPadding");
            inboundCheck.init(Cipher.ENCRYPT_MODE, inboundKey, inboundIv);
            assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(inboundCheck.doFinal(plaintext))));
            ByteBuf inbound = channel.readInbound();
            byte[] decrypted = new byte[inbound.readableBytes()];
            inbound.readBytes(decrypted);
            inbound.release();
            assertArrayEquals(plaintext, decrypted, "inbound must use the inbound key and IV");
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}

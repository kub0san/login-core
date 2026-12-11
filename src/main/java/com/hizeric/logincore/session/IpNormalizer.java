package com.hizeric.logincore.session;

import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * Canonical, DNS-free IP keys for session matching. Unresolved addresses yield {@code null} so
 * callers fail closed instead of matching on a hostname string.
 */
public final class IpNormalizer {

    private IpNormalizer() {
    }

    public static String exact(InetSocketAddress address) {
        return address == null || address.getAddress() == null ? null : format(address.getAddress().getAddress(), false);
    }

    public static String subnet(InetSocketAddress address) {
        return address == null || address.getAddress() == null ? null : format(address.getAddress().getAddress(), true);
    }

    public static String exact(InetAddress address) {
        return address == null ? null : format(address.getAddress(), false);
    }

    public static String subnet(InetAddress address) {
        return address == null ? null : format(address.getAddress(), true);
    }

    /** Key for {@code address} under {@code match}; null when the address is unresolved. */
    public static String key(InetSocketAddress address, SessionSettings.IpMatch match) {
        return match == SessionSettings.IpMatch.SUBNET ? subnet(address) : exact(address);
    }

    /** Key for {@code address} under {@code match}; null when the address is unresolved. */
    public static String key(InetAddress address, SessionSettings.IpMatch match) {
        return match == SessionSettings.IpMatch.SUBNET ? subnet(address) : exact(address);
    }

    /** IPv4 becomes a /24 key and IPv6 a /64 key when {@code subnet} is set. */
    private static String format(byte[] bytes, boolean subnet) {
        if (bytes.length == 4) {
            int last = subnet ? 0 : bytes[3] & 0xff;
            return (bytes[0] & 0xff) + "." + (bytes[1] & 0xff) + "." + (bytes[2] & 0xff) + "." + last
                + (subnet ? "/24" : "");
        }
        StringBuilder out = new StringBuilder();
        for (int group = 0; group < 8; group++) {
            int value = subnet && group >= 4 ? 0 : ((bytes[group * 2] & 0xff) << 8) | (bytes[group * 2 + 1] & 0xff);
            if (group > 0) {
                out.append(':');
            }
            out.append(Integer.toHexString(value));
        }
        return out.append(subnet ? "/64" : "").toString();
    }
}

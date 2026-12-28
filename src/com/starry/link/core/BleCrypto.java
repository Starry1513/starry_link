package com.starry.link.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 群星闪耀 BLE v2 加密广播协议（纯 Java，无安卓依赖，无 Lambda，适配 dx --release 8）。
 * 与电脑端 lib/ble-crypto.js、shine/starry_shine.py、app/mac/main.swift 字节级互通。
 *
 * 24 字节负载（Company ID = 0xFFFF）：
 *   [0..1]   "S2" (0x53, 0x32)
 *   [2..9]   8B 随机 Nonce（定期轮换防追踪）
 *   [10..17] 8B 密文 = 明文(IPv4 4B + Port 2B + ShortId 2B) XOR HMAC-SHA256(encKey, nonce)[0..8]
 *   [18..23] 6B 截断 MAC = HMAC-SHA256(macKey, header || nonce || ct)[0..6]
 */
public final class BleCrypto {
    public static final int COMPANY_ID = 0xFFFF;
    public static final byte[] MAGIC_V2 = new byte[]{'S', '2'};
    public static final int PACKET_LEN = 24;
    private static final SecureRandom RNG = new SecureRandom();

    public static final class PacketV2 {
        public final String ip;
        public final int port;
        public final String id;

        public PacketV2(String ip, int port, String id) {
            this.ip = ip;
            this.port = port;
            this.id = id;
        }
    }

    private static final class Keys {
        final byte[] encKey;
        final byte[] macKey;

        Keys(byte[] encKey, byte[] macKey) {
            this.encKey = encKey;
            this.macKey = macKey;
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static Keys deriveKeys(String secret) throws Exception {
        if (secret == null || secret.isEmpty()) return null;
        byte[] psk = MessageDigest.getInstance("SHA-256")
                .digest(("starry-ble-v2:" + secret).getBytes(StandardCharsets.UTF_8));
        byte[] encKey = hmacSha256(psk, "enc".getBytes(StandardCharsets.UTF_8));
        byte[] macKey = hmacSha256(psk, "mac".getBytes(StandardCharsets.UTF_8));
        return new Keys(encKey, macKey);
    }

    public static byte[] parseIpv4(String ip) {
        if (ip == null) return null;
        String[] parts = ip.trim().split("\\.");
        if (parts.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            try {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) return null;
                out[i] = (byte) v;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (out[0] == 0 && out[1] == 0 && out[2] == 0 && out[3] == 0) return null;
        return out;
    }

    public static byte[] encodeV2(String secret, String ip, int port, byte[] id2) throws Exception {
        byte[] nonce = new byte[8];
        RNG.nextBytes(nonce);
        return encodeV2WithNonce(secret, ip, port, id2, nonce);
    }

    public static byte[] encodeV2WithNonce(String secret, String ip, int port, byte[] id2, byte[] nonce) throws Exception {
        Keys keys = deriveKeys(secret);
        if (keys == null) throw new IllegalArgumentException("missing secret");
        byte[] ipBytes = parseIpv4(ip);
        if (ipBytes == null) throw new IllegalArgumentException("invalid ip: " + ip);
        if (port <= 0 || port > 65535) throw new IllegalArgumentException("invalid port: " + port);
        if (id2 == null || id2.length < 2) throw new IllegalArgumentException("id2 must be >= 2 bytes");
        if (nonce == null || nonce.length != 8) throw new IllegalArgumentException("nonce must be 8 bytes");

        byte[] plain = new byte[8];
        System.arraycopy(ipBytes, 0, plain, 0, 4);
        plain[4] = (byte) ((port >>> 8) & 0xFF);
        plain[5] = (byte) (port & 0xFF);
        plain[6] = id2[0];
        plain[7] = id2[1];

        byte[] ks = hmacSha256(keys.encKey, nonce);
        byte[] ct = new byte[8];
        for (int i = 0; i < 8; i++) ct[i] = (byte) (plain[i] ^ ks[i]);

        byte[] body = new byte[18];
        body[0] = MAGIC_V2[0];
        body[1] = MAGIC_V2[1];
        System.arraycopy(nonce, 0, body, 2, 8);
        System.arraycopy(ct, 0, body, 10, 8);

        byte[] fullTag = hmacSha256(keys.macKey, body);
        byte[] out = new byte[PACKET_LEN];
        System.arraycopy(body, 0, out, 0, 18);
        System.arraycopy(fullTag, 0, out, 18, 6);
        return out;
    }

    public static PacketV2 decodeV2(String secret, byte[] data) {
        if (secret == null || secret.isEmpty() || data == null || data.length != PACKET_LEN) return null;
        if (data[0] != MAGIC_V2[0] || data[1] != MAGIC_V2[1]) return null;
        try {
            Keys keys = deriveKeys(secret);
            if (keys == null) return null;
            byte[] body = Arrays.copyOfRange(data, 0, 18);
            byte[] tag = Arrays.copyOfRange(data, 18, 24);
            byte[] expected = Arrays.copyOfRange(hmacSha256(keys.macKey, body), 0, 6);
            if (!MessageDigest.isEqual(tag, expected)) return null;

            byte[] nonce = Arrays.copyOfRange(data, 2, 10);
            byte[] ks = hmacSha256(keys.encKey, nonce);
            byte[] plain = new byte[8];
            for (int i = 0; i < 8; i++) plain[i] = (byte) (data[10 + i] ^ ks[i]);

            int a = plain[0] & 0xFF, b = plain[1] & 0xFF, c = plain[2] & 0xFF, d = plain[3] & 0xFF;
            int port = ((plain[4] & 0xFF) << 8) | (plain[5] & 0xFF);
            if (port == 0 || (a == 0 && b == 0 && c == 0 && d == 0)) return null;
            String ip = a + "." + b + "." + c + "." + d;
            String id = hex(new byte[]{plain[6], plain[7]});
            return new PacketV2(ip, port, id);
        } catch (Exception e) {
            return null;
        }
    }

    public static String pickLanIp(List<String> addrs) {
        if (addrs == null || addrs.isEmpty()) return null;
        String fallback = null;
        for (int i = 0; i < addrs.size(); i++) {
            String ip = addrs.get(i);
            byte[] b = parseIpv4(ip);
            if (b == null) continue;
            int o0 = b[0] & 0xFF, o1 = b[1] & 0xFF;
            if (o0 == 192 && o1 == 168) return ip;
            if (o0 == 10) return ip;
            if (o0 == 172 && o1 >= 16 && o1 <= 31) return ip;
            boolean skip = (o0 == 127) || (o0 == 169 && o1 == 254) || (o0 == 100 && o1 >= 64 && o1 <= 127);
            if (!skip && fallback == null) fallback = ip;
        }
        return fallback != null ? fallback : addrs.get(0);
    }

    public static String hex(byte[] b) {
        char[] h = "0123456789abcdef".toCharArray();
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            out[i * 2] = h[(b[i] >>> 4) & 0xF];
            out[i * 2 + 1] = h[b[i] & 0xF];
        }
        return new String(out);
    }
}

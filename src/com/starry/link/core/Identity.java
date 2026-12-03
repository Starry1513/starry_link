package com.starry.link.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.TimeZone;
import java.util.UUID;

/**
 * 这台设备的身份：deviceId + 自签名证书（EC P-256，CN=deviceId，OU=KDE Connect，O=KDE）。
 * 安卓没有公开的"生成证书"API，所以这里自己拼 DER（只需要自签名 X.509 v3 这一种）。
 */
public final class Identity {
    public final String deviceId;
    public String name;
    public String type;          // phone / tablet / desktop / laptop / tv
    public final PrivateKey key;
    public final X509Certificate cert;

    private Identity(String id, String name, String type, PrivateKey key, X509Certificate cert) {
        this.deviceId = id; this.name = name; this.type = type; this.key = key; this.cert = cert;
    }

    /** 从目录读；没有就生成一份新的存进去 */
    public static Identity loadOrCreate(File dir, String defaultName, String type) throws Exception {
        dir.mkdirs();
        File meta = new File(dir, "identity.json"), keyF = new File(dir, "key.der"), certF = new File(dir, "cert.der");
        if (meta.exists() && keyF.exists() && certF.exists()) {
            Map<String, Object> m = Json.parseObject(new String(read(meta), StandardCharsets.UTF_8));
            PrivateKey k = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(read(keyF)));
            X509Certificate c = parseCert(read(certF));
            return new Identity(Json.asString(m.get("deviceId"), ""), Json.asString(m.get("name"), defaultName),
                    type, k, c);
        }
        String id = UUID.randomUUID().toString().replace("-", "");
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        KeyPair kp = g.generateKeyPair();
        byte[] der = selfSigned(id, kp);
        X509Certificate c = parseCert(der);
        write(keyF, kp.getPrivate().getEncoded());
        write(certF, der);
        Identity me = new Identity(id, defaultName, type, kp.getPrivate(), c);
        me.save(dir);
        return me;
    }

    public void save(File dir) throws Exception {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("deviceId", deviceId);
        m.put("name", name);
        write(new File(dir, "identity.json"), Json.stringify(m).getBytes(StandardCharsets.UTF_8));
    }

    public static X509Certificate parseCert(byte[] der) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
    }

    // ---------- 自签名证书（DER） ----------

    static byte[] selfSigned(String cn, KeyPair kp) throws Exception {
        byte[] sigAlg = seq(oid("1.2.840.10045.4.3.2"));          // ecdsa-with-SHA256
        byte[] name = seq(
                set(seq(oid("2.5.4.10"), utf8("KDE"))),
                set(seq(oid("2.5.4.11"), utf8("KDE Connect"))),
                set(seq(oid("2.5.4.3"), utf8(cn))));
        long now = System.currentTimeMillis(), year = 365L * 24 * 3600 * 1000;
        byte[] validity = seq(utcTime(new Date(now - year)), utcTime(new Date(now + 10 * year)));
        byte[] serial = tlv(0x02, new BigInteger(63, new SecureRandom()).add(BigInteger.ONE).toByteArray());
        byte[] version = tlv(0xA0, tlv(0x02, new byte[]{2}));     // v3
        byte[] tbs = seq(version, serial, sigAlg, name, validity, name, kp.getPublic().getEncoded());
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(kp.getPrivate());
        s.update(tbs);
        byte[] sig = s.sign();
        byte[] bits = new byte[sig.length + 1];
        System.arraycopy(sig, 0, bits, 1, sig.length);
        return seq(tbs, sigAlg, tlv(0x03, bits));
    }

    private static byte[] utcTime(Date d) {
        SimpleDateFormat f = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x17, f.format(d).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] utf8(String s) { return tlv(0x0C, s.getBytes(StandardCharsets.UTF_8)); }

    private static byte[] oid(String dotted) {
        String[] p = dotted.split("\\.");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(Integer.parseInt(p[0]) * 40 + Integer.parseInt(p[1]));
        for (int k = 2; k < p.length; k++) {
            long v = Long.parseLong(p[k]);
            byte[] tmp = new byte[10];
            int n = 0;
            do { tmp[n++] = (byte) (v & 0x7F); v >>= 7; } while (v > 0);
            for (int j = n - 1; j >= 0; j--) o.write(tmp[j] | (j > 0 ? 0x80 : 0));
        }
        return tlv(0x06, o.toByteArray());
    }

    private static byte[] seq(byte[]... parts) { return tlv(0x30, cat(parts)); }
    private static byte[] set(byte[]... parts) { return tlv(0x31, cat(parts)); }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    private static byte[] tlv(int tag, byte[] v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int len = v.length;
        if (len < 0x80) o.write(len);
        else if (len < 0x100) { o.write(0x81); o.write(len); }
        else if (len < 0x10000) { o.write(0x82); o.write(len >> 8); o.write(len & 0xFF); }
        else { o.write(0x83); o.write(len >> 16); o.write((len >> 8) & 0xFF); o.write(len & 0xFF); }
        o.write(v, 0, v.length);
        return o.toByteArray();
    }

    // ---------- 文件 ----------

    static byte[] read(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            return o.toByteArray();
        } finally { in.close(); }
    }

    static void write(File f, byte[] data) throws Exception {
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try { out.write(data); out.getFD().sync(); } finally { out.close(); }
        if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) throw new Exception("写文件失败 " + f); }
    }
}

package com.starry.link.core;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 已配对设备：只认配对时存下的那张证书（证书钉扎） */
public final class TrustStore {
    private final File dir;

    public TrustStore(File dir) { this.dir = dir; dir.mkdirs(); }

    public static final class Entry {
        public String deviceId, name, type;
        public byte[] certDer;
        public List<String> addrs = new ArrayList<String>();   // 记住的地址（局域网 / tailnet），离线时单播找它
        public int tcpPort;                                    // 对方是群星设备时，它的 TCP 端口（可以直接连）
        public String role;                                    // 对端角色（host / satellite / standalone）
        public String fixedHost;                               // 主机模式固定地址（公网 IP 或域名）
    }

    private File file(String id) { return new File(dir, id.replaceAll("[^A-Za-z0-9_]", "_") + ".json"); }

    public synchronized boolean isTrusted(String deviceId) { return file(deviceId).exists(); }

    public synchronized Entry get(String deviceId) {
        File f = file(deviceId);
        if (!f.exists()) return null;
        try {
            Map<String, Object> m = Json.parseObject(new String(Identity.read(f), StandardCharsets.UTF_8));
            Entry e = new Entry();
            e.deviceId = deviceId;
            e.name = Json.asString(m.get("name"), deviceId);
            e.type = Json.asString(m.get("type"), "phone");
            e.certDer = Base64.getDecoder().decode(Json.asString(m.get("cert"), ""));
            Object a = m.get("addrs");
            if (a instanceof List) for (Object x : (List<?>) a) e.addrs.add(String.valueOf(x));
            e.tcpPort = (int) Json.asLong(m.get("tcpPort"), 0);
            e.role = Json.asString(m.get("role"), "");
            e.fixedHost = Json.asString(m.get("fixedHost"), "");
            return e;
        } catch (Exception ex) { return null; }
    }

    /** 已配对的设备，证书必须一字不差 */
    public synchronized boolean certMatches(String deviceId, X509Certificate c) {
        Entry e = get(deviceId);
        if (e == null) return false;
        try { return MessageDigest.isEqual(e.certDer, c.getEncoded()); } catch (Exception ex) { return false; }
    }

    public synchronized void trust(String deviceId, String name, String type, X509Certificate c) throws Exception {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("type", type);
        m.put("cert", Base64.getEncoder().encodeToString(c.getEncoded()));
        m.put("pairedAt", System.currentTimeMillis());
        Identity.write(file(deviceId), Json.stringify(m).getBytes(StandardCharsets.UTF_8));
    }

    public synchronized void untrust(String deviceId) { file(deviceId).delete(); }

    /** 记住对方的地址（新的放最前，最多 6 个）；tcpPort>0 时一起记 */
    public synchronized void remember(String deviceId, List<String> addrs, int tcpPort) {
        remember(deviceId, addrs, tcpPort, null, null);
    }

    public synchronized void remember(String deviceId, List<String> addrs, int tcpPort, String role, String fixedHost) {
        File f = file(deviceId);
        if (!f.exists()) return;
        try {
            Map<String, Object> m = Json.parseObject(new String(Identity.read(f), StandardCharsets.UTF_8));
            List<String> cur = new ArrayList<String>();
            for (String x : addrs) if (x != null && !x.isEmpty() && !cur.contains(x)) cur.add(x);
            Object a = m.get("addrs");
            if (a instanceof List) for (Object x : (List<?>) a) { String sx = String.valueOf(x); if (!cur.contains(sx)) cur.add(sx); }
            while (cur.size() > 6) cur.remove(cur.size() - 1);
            m.put("addrs", cur);
            if (tcpPort > 0) m.put("tcpPort", tcpPort);
            if (role != null && !role.isEmpty()) m.put("role", role);
            if (fixedHost != null && !fixedHost.trim().isEmpty()) m.put("fixedHost", fixedHost.trim());
            Identity.write(f, Json.stringify(m).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    public synchronized List<Entry> all() {
        List<Entry> l = new ArrayList<Entry>();
        File[] fs = dir.listFiles();
        if (fs == null) return l;
        for (File f : fs) {
            if (!f.getName().endsWith(".json")) continue;
            Entry e = get(f.getName().substring(0, f.getName().length() - 5));
            if (e != null) l.add(e);
        }
        return l;
    }

    /** v8 验证码：两边公钥 DER 大的在前，SHA-256，再加配对时间戳（十进制字符串），取十六进制前 8 位大写 */
    public static String verificationKey(X509Certificate mine, X509Certificate theirs, long timestamp, int protocolVersion) {
        try {
            byte[] a = mine.getPublicKey().getEncoded(), b = theirs.getPublicKey().getEncoded();
            if (compare(a, b) < 0) { byte[] t = a; a = b; b = t; }
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            d.update(a);
            d.update(b);
            if (protocolVersion >= 8) d.update(Long.toString(timestamp).getBytes(StandardCharsets.US_ASCII));
            byte[] h = d.digest();
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < 4; k++) sb.append(String.format("%02X", h[k] & 0xFF));
            return sb.toString();
        } catch (Exception e) { return "????????"; }
    }

    private static int compare(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int k = 0; k < n; k++) {
            int x = a[k] & 0xFF, y = b[k] & 0xFF;
            if (x != y) return x - y;
        }
        return a.length - b.length;
    }
}

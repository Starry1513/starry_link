package com.starry.link.core;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * KDE Connect 协议 v8 的链路层（兼容 v7）：
 *   发现：UDP 1716 广播/单播 identity
 *   建连：收到对方 UDP 的一方去连 TCP，先发明文 identity；然后升级 TLS ——
 *         **TCP 发起方当 TLS 服务端，接受连接的一方当 TLS 客户端**（和直觉相反）
 *   v8：TLS 建好后双方再各发一次完整 identity，核对 deviceId / 版本不变
 *   配对：kdeconnect.pair {pair, timestamp}；配对 = 存下对方证书，以后只认它
 * 纯 Java，不依赖安卓，可以在电脑 JVM 上测。
 */
public final class LinkManager {
    public static final int PROTOCOL_VERSION = 8;
    /** 我方宣告的版本（测试旧版 KDE 时可改成 7） */
    public static volatile int ourVersion = PROTOCOL_VERSION;
    public static final int UDP_PORT = 1716;
    public static final int MIN_TCP = 1716, MAX_TCP = 1764;

    public interface Host {
        void log(String msg);
        void onDevicesChanged();
        void onPairRequest(Device d, String verificationKey);
        void onPaired(Device d);
        void onPacket(Device d, Packet p);
    }

    public enum PairState { NONE, REQUESTED_BY_US, REQUESTED_BY_PEER, PAIRED }

    public final class Device {
        public final String id;
        public volatile String name, type, address;
        public volatile int protocolVersion;
        public volatile List<String> incoming = new ArrayList<String>(), outgoing = new ArrayList<String>();
        public volatile PairState pair = PairState.NONE;
        public volatile long pairTimestamp;
        volatile Link link;
        volatile X509Certificate cert;

        Device(String id) { this.id = id; }
        public boolean isConnected() { return link != null && !link.closed; }
        public boolean isPaired() { return pair == PairState.PAIRED; }
        public boolean supports(String type) { return incoming.contains(type); }
        public String verificationKey() {
            return cert == null ? "" : TrustStore.verificationKey(me.cert, cert, pairTimestamp, Math.min(protocolVersion, ourVersion));
        }
        public boolean send(Packet p) { Link l = link; return l != null && l.send(p); }
    }

    final class Link {
        final SSLSocket sock;
        final Device dev;
        final OutputStream out;
        volatile boolean closed;

        Link(SSLSocket s, Device d) throws Exception { sock = s; dev = d; out = s.getOutputStream(); }

        synchronized boolean send(Packet p) {
            if (closed) return false;
            try { out.write(p.serialize()); out.flush(); return true; }
            catch (Exception e) { host.log("发送失败 " + dev.name + "：" + e.getMessage()); close(); return false; }
        }

        void close() {
            if (closed) return;
            closed = true;
            try { sock.close(); } catch (Exception ignored) {}
            if (dev.link == this) { dev.link = null; host.onDevicesChanged(); }
        }
    }

    private final Identity me;
    private final TrustStore trust;
    private final Host host;
    private final Set<String> incomingCaps = new LinkedHashSet<String>(), outgoingCaps = new LinkedHashSet<String>();
    private final Map<String, Device> devices = Collections.synchronizedMap(new LinkedHashMap<String, Device>());
    private final Set<String> unicastTargets = Collections.synchronizedSet(new LinkedHashSet<String>());
    private final Set<String> hostTargets = Collections.synchronizedSet(new LinkedHashSet<String>());
    private final Set<String> connecting = Collections.synchronizedSet(new LinkedHashSet<String>());
    private final Set<String> dialingIds = Collections.synchronizedSet(new LinkedHashSet<String>());
    private SSLContext ssl;
    private ServerSocket server;
    private DatagramSocket udpIn;
    private volatile boolean running;
    public volatile int tcpPort;

    public LinkManager(Identity me, TrustStore trust, Host host, Collection<String> incoming, Collection<String> outgoing) {
        this.me = me; this.trust = trust; this.host = host;
        incomingCaps.addAll(incoming);
        outgoingCaps.addAll(outgoing);
        for (TrustStore.Entry e : trust.all()) {
            Device d = new Device(e.deviceId);
            d.name = e.name; d.type = e.type; d.pair = PairState.PAIRED;
            devices.put(e.deviceId, d);
        }
    }

    public Identity identity() { return me; }

    public SSLContext sslContext() { return ssl; }

    public static final String PRESENCE = "starry.presence";
    public static final String PEERS = "starry.peers";

    /** 本机所有 IPv4（局域网 + tailnet 100.x 等），告诉对方"还能从这些地址找到我" */
    public static List<String> localAddrs() {
        List<String> l = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress a : ni.getInterfaceAddresses()) {
                    InetAddress ia = a.getAddress();
                    if (ia instanceof java.net.Inet4Address) l.add(ia.getHostAddress());
                }
            }
        } catch (Exception ignored) {}
        return l;
    }

    public List<Device> devices() {
        synchronized (devices) { return new ArrayList<Device>(devices.values()); }
    }

    public Device device(String id) { return devices.get(id); }

    public void addUnicastTarget(String host) { unicastTargets.add(host); }

    /** 添加常驻固定主机（支持 ip、域名、ip:port 或 域名:port），纯出站主动拨号以穿透 5G / NAT */
    public void addHostTarget(String hostPort) {
        if (hostPort == null) return;
        String s = hostPort.trim();
        if (!s.isEmpty()) hostTargets.add(s);
    }

    /** 收到 BLE v2 加密广播解出的 IP + 端口 → 若未连上该 IP 则主动发起 TCP/TLS 直连 */
    public void dialDirect(final String ip, final int port) {
        if (ip == null || ip.isEmpty() || port <= 0 || port > 65535) return;
        for (Device d : devices()) {
            if (d.isConnected() && ip.equals(d.address)) return;
        }
        unicastTargets.add(ip);
        thread("ble-dial", new Runnable() {
            public void run() {
                connectTo(ip, port, null);
            }
        });
    }

    // ---------- 启动 / 停止 ----------

    public void start() throws Exception {
        running = true;
        ssl = SSLContext.getInstance("TLS");
        ssl.init(new KeyManager[]{new FixedKeyManager()}, new TrustManager[]{new TrustAll()}, null);

        for (int p = MIN_TCP; p <= MAX_TCP; p++) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(p));
                server = s; tcpPort = p; break;
            } catch (Exception ignored) {}
        }
        if (server == null) throw new Exception("1716–1764 的 TCP 端口都被占了");
        host.log("TCP 监听 " + tcpPort);
        thread("accept", new Runnable() { public void run() { acceptLoop(); } });

        try {
            DatagramSocket u = new DatagramSocket(null);
            u.setReuseAddress(true);
            u.setBroadcast(true);
            u.bind(new InetSocketAddress(UDP_PORT));
            udpIn = u;
            thread("udp", new Runnable() { public void run() { udpLoop(); } });
            host.log("UDP 1716 监听中");
        } catch (Exception e) {
            host.log("UDP 1716 被占（可能装着 KDE Connect），只靠主动广播被发现：" + e.getMessage());
        }
        thread("announce", new Runnable() { public void run() { announceLoop(); } });
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        try { if (udpIn != null) udpIn.close(); } catch (Exception ignored) {}
        for (Device d : devices()) { Link l = d.link; if (l != null) l.close(); }
    }

    private void thread(String name, Runnable r) {
        Thread t = new Thread(r, "starry-" + name);
        t.setDaemon(true);
        t.start();
    }

    // ---------- identity ----------

    private Packet identityPacket() {
        Packet p = new Packet(Packet.IDENTITY);
        p.set("deviceId", me.deviceId);
        p.set("deviceName", me.name);
        p.set("deviceType", me.type);
        p.set("protocolVersion", ourVersion);
        p.set("incomingCapabilities", new ArrayList<String>(incomingCaps));
        p.set("outgoingCapabilities", new ArrayList<String>(outgoingCaps));
        p.set("tcpPort", tcpPort);
        return p;
    }

    private static boolean validId(String id) { return id != null && id.matches("[A-Za-z0-9_]{32,38}"); }

    // ---------- 发现 ----------

    /** 立刻喊一声"我在这"（局域网广播 + 单播名单）。KDE 每收到一次都会来连，所以只在启动/换网/手动刷新时广播 */
    public void announce() { announce(true); }

    public void announce(boolean broadcast) {
        byte[] data = identityPacket().serialize();
        DatagramSocket s = null;
        try {
            s = new DatagramSocket();
            s.setBroadcast(true);
            // 每个网段只喊一次：同一台 KDE 收到好几份 UDP 会并发连好几条 TCP，互相顶掉
            Set<InetAddress> targets = new LinkedHashSet<InetAddress>();
            Enumeration<NetworkInterface> ifs = broadcast ? NetworkInterface.getNetworkInterfaces() : null;
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress a : ni.getInterfaceAddresses()) if (a.getBroadcast() != null) targets.add(a.getBroadcast());
            }
            if (broadcast && targets.isEmpty()) targets.add(InetAddress.getByName("255.255.255.255"));
            Set<String> connectedIps = new LinkedHashSet<String>();
            for (Device d : devices()) if (d.isConnected() && d.address != null) connectedIps.add(d.address);
            List<String> uni = new ArrayList<String>();
            synchronized (unicastTargets) { uni.addAll(unicastTargets); }
            for (TrustStore.Entry e : trust.all()) {
                Device d = devices.get(e.deviceId);
                if (d != null && d.isConnected()) continue;
                for (String a : e.addrs) if (!uni.contains(a)) uni.add(a);
                // 对方是常驻主机（role=host 或含 fixedHost）：客户端无条件纯出站主动拨号，打破 deviceId 大小限制以穿透 NAT；
                // 普通对等设备仍由 deviceId 较小方主动拨号，避免同时互连
                boolean isHostPeer = "host".equals(e.role) || (e.fixedHost != null && !e.fixedHost.isEmpty());
                if ((isHostPeer || (e.tcpPort > 0 && me.deviceId.compareTo(e.deviceId) < 0))) {
                    final List<String> addrs = new ArrayList<String>(e.addrs);
                    if (e.fixedHost != null && !e.fixedHost.isEmpty() && !addrs.contains(e.fixedHost)) addrs.add(e.fixedHost);
                    final int port = e.tcpPort > 0 ? e.tcpPort : UDP_PORT;
                    final String did = e.deviceId;
                    if (!addrs.isEmpty() && dialingIds.add(did)) thread("redial", new Runnable() { public void run() {
                        try {
                            for (String a : addrs) {
                                Device dd = devices.get(did);
                                if (dd != null && dd.isConnected()) return;
                                if (connectTo(a, port, null)) return;
                            }
                        } finally { dialingIds.remove(did); }
                    } });
                }
            }
            // 显式配置的常驻主机固定端点（支持首次免广播配对与 5G 断线重连）
            List<String> hosts = new ArrayList<String>();
            synchronized (hostTargets) { hosts.addAll(hostTargets); }
            for (final String rawHp : hosts) {
                String h = rawHp;
                int p = UDP_PORT;
                int idx = rawHp.lastIndexOf(':');
                if (idx > 0 && rawHp.indexOf(':') == idx) {
                    try { p = Integer.parseInt(rawHp.substring(idx + 1)); h = rawHp.substring(0, idx); } catch (Exception ignored) {}
                }
                final String fh = h.trim();
                final int fp = p > 0 ? p : UDP_PORT;
                if (fh.isEmpty() || connectedIps.contains(fh)) continue;
                final String dk = "host:" + fh + ":" + fp;
                if (dialingIds.add(dk)) thread("host-dial", new Runnable() { public void run() {
                    try { connectTo(fh, fp, null); } finally { dialingIds.remove(dk); }
                } });
            }
            {
                for (String h : uni) {
                    try {
                        InetAddress ia = InetAddress.getByName(h);
                        if (!connectedIps.contains(ia.getHostAddress())) targets.add(ia);
                    } catch (Exception ignored) {}
                }
            }
            for (InetAddress t : targets) {
                try { s.send(new DatagramPacket(data, data.length, t, UDP_PORT)); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            host.log("广播失败：" + e.getMessage());
        } finally { if (s != null) s.close(); }
    }

    /** 启动时广播一次；之后每 30 秒只给"单播名单里还没连上的"发（比如 Tailscale 地址） */
    private final Map<String, Long> replied = Collections.synchronizedMap(new LinkedHashMap<String, Long>());

    private void replyUdp(InetAddress to) {
        String k = to.getHostAddress();
        Long last = replied.get(k);
        if (last != null && System.currentTimeMillis() - last < 5000) return;
        replied.put(k, System.currentTimeMillis());
        DatagramSocket s = null;
        try {
            byte[] data = identityPacket().serialize();
            s = new DatagramSocket();
            s.send(new DatagramPacket(data, data.length, to, UDP_PORT));
        } catch (Exception ignored) {
        } finally { if (s != null) s.close(); }
    }

    private void announceLoop() {
        announce(true);
        while (running) {
            try { Thread.sleep(30000); } catch (InterruptedException e) { return; }
            announce(false);
        }
    }

    private void udpLoop() {
        byte[] buf = new byte[64 * 1024];
        while (running) {
            try {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                udpIn.receive(dp);
                Packet p = Packet.parse(new String(dp.getData(), 0, dp.getLength(), StandardCharsets.UTF_8));
                if (!Packet.IDENTITY.equals(p.type)) continue;
                String id = p.getString("deviceId", null);
                if (!validId(id) || id.equals(me.deviceId)) continue;
                if (id.startsWith("starryhub")) continue;   // 群星中台的"点名"探测（只读身份就断开），不用去连
                Device d = devices.get(id);
                if (d != null && d.isConnected()) continue;
                // 对方也是群星：只让 deviceId 小的一方去连（我们的广播也会让它来连我们），免得两边同时互连
                if (strList(p.body.get("incomingCapabilities")).contains(PRESENCE) && me.deviceId.compareTo(id) > 0) {
                    replyUdp(dp.getAddress());   // 我们大：单播回一个 identity，让它来连我们
                    continue;
                }
                int port = (int) p.getLong("tcpPort", MIN_TCP);
                final String ip = dp.getAddress().getHostAddress();
                final int fport = port;
                final Packet fp = p;
                final String fid = id;
                if (!dialingIds.add(fid)) continue;
                thread("dial", new Runnable() { public void run() {
                    try { connectTo(ip, fport, fp); } finally { dialingIds.remove(fid); }
                } });
            } catch (Exception e) {
                if (running) host.log("UDP 收包出错：" + e.getMessage());
            }
        }
    }

    // ---------- 建连 ----------

    /** 我方主动连 → 先发明文 identity → TLS 服务端。udpIdentity = 对方 UDP 里的 identity（没有就当 v8） */
    public boolean connectTo(String ip, int port, Packet udpIdentity) {
        String key = ip + ":" + port;
        if (!connecting.add(key)) return false;
        Socket raw = null;
        try {
            raw = new Socket();
            raw.connect(new InetSocketAddress(ip, port), 5000);
            raw.setTcpNoDelay(true);
            raw.setKeepAlive(true);
            raw.getOutputStream().write(identityPacket().serialize());
            raw.getOutputStream().flush();
            SSLSocket s = (SSLSocket) ssl.getSocketFactory().createSocket(raw, ip, port, true);
            s.setUseClientMode(false);
            s.setWantClientAuth(true);
            s.setSoTimeout(15000);
            s.startHandshake();
            established(s, udpIdentity, ip, true);
            return true;
        } catch (Exception e) {
            host.log("连接 " + key + " 失败：" + e.getMessage());
            try { if (raw != null) raw.close(); } catch (Exception ignored) {}
            return false;
        } finally { connecting.remove(key); }
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = server.accept();
                thread("in", new Runnable() { public void run() { incoming(s); } });
            } catch (Exception e) {
                if (running) host.log("accept 出错：" + e.getMessage());
            }
        }
    }

    /** 对方连过来 → 读明文 identity → 我方当 TLS 客户端 */
    private void incoming(Socket raw) {
        String ip = raw.getInetAddress().getHostAddress();
        try {
            raw.setSoTimeout(10000);
            raw.setTcpNoDelay(true);
            raw.setKeepAlive(true);
            String line = readLineRaw(raw.getInputStream());
            Packet idp = Packet.parse(line);
            if (!Packet.IDENTITY.equals(idp.type)) throw new Exception("第一个包不是 identity");
            String id = idp.getString("deviceId", null);
            if (!validId(id) || id.equals(me.deviceId)) throw new Exception("deviceId 不合法：" + id);
            SSLSocket s = (SSLSocket) ssl.getSocketFactory().createSocket(raw, ip, raw.getPort(), true);
            s.setUseClientMode(true);
            s.setSoTimeout(15000);
            s.startHandshake();
            established(s, idp, ip, false);
        } catch (Exception e) {
            host.log("来自 " + ip + " 的连接失败：" + e.getMessage());
            try { raw.close(); } catch (Exception ignored) {}
        }
    }

    /** TLS 握手完成后：（v8）交换 identity → 校验证书 → 建立链路、开读线程 */
    private void established(SSLSocket s, Packet plain, String ip, boolean weDialed) throws Exception {
        X509Certificate peerCert = (X509Certificate) s.getSession().getPeerCertificates()[0];
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        Packet idp = plain;
        int peerVersion = plain == null ? PROTOCOL_VERSION : (int) plain.getLong("protocolVersion", 7);
        if (Math.min(peerVersion, ourVersion) >= 8) {
            s.getOutputStream().write(identityPacket().serialize());
            s.getOutputStream().flush();
            String line = in.readLine();
            if (line == null) throw new Exception("TLS 后对方没发 identity 就断了");
            Packet secure = Packet.parse(line);
            if (!Packet.IDENTITY.equals(secure.type)) throw new Exception("TLS 后第一个包不是 identity");
            if (plain != null) {
                if (!plain.getString("deviceId", "").equals(secure.getString("deviceId", "-")))
                    throw new Exception("握手中途 deviceId 变了");
                if (plain.getLong("protocolVersion", 0) != secure.getLong("protocolVersion", -1))
                    throw new Exception("握手中途协议版本变了");
            }
            idp = secure;
        } else if (plain == null) {
            throw new Exception("对方是旧协议（v7），我方主动连的时候拿不到它的 identity");
        }
        String id = idp.getString("deviceId", "");
        if (!validId(id)) throw new Exception("deviceId 不合法");
        String cn = cnOf(peerCert);
        if (cn != null && !cn.equals(id)) host.log("提醒：证书 CN（" + cn + "）和 deviceId 不一致");
        if (trust.isTrusted(id) && !trust.certMatches(id, peerCert)) {
            s.close();
            throw new Exception(idp.getString("deviceName", id) + " 的证书和配对时不一样，拒绝连接（要重新配对）");
        }
        s.setSoTimeout(0);

        Device d;
        synchronized (devices) {
            d = devices.get(id);
            if (d == null) { d = new Device(id); devices.put(id, d); }
        }
        d.name = idp.getString("deviceName", id);
        d.type = idp.getString("deviceType", "phone");
        d.protocolVersion = (int) idp.getLong("protocolVersion", 7);
        d.incoming = strList(idp.body.get("incomingCapabilities"));
        d.outgoing = strList(idp.body.get("outgoingCapabilities"));
        d.address = ip;
        d.cert = peerCert;
        d.pair = trust.isTrusted(id) ? PairState.PAIRED : (d.pair == PairState.PAIRED ? PairState.NONE : d.pair);

        // 新链路顶替旧的；旧 socket 不主动关 —— 对方（KDE）换链路时会自己关掉它，
        // 我们这边先关会让 KDE 以为整条链路断了（23.08 实测）
        Link l = new Link(s, d);
        d.link = l;
        host.log("已连上 " + d.name + "（" + ip + "，v" + d.protocolVersion + "，" + (weDialed ? "我方发起" : "对方发起") + "，"
                + (d.isPaired() ? "已配对" : "未配对") + "）");
        host.onDevicesChanged();
        if (d.isPaired()) afterPaired(d);
        final Device fd = d;
        final Link fl = l;
        final BufferedReader fin = in;
        thread("read-" + id.substring(0, 6), new Runnable() { public void run() { readLoop(fd, fl, fin); } });
    }

    private void readLoop(Device d, Link l, BufferedReader in) {
        try {
            String line;
            while (!l.closed && (line = in.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                Packet p;
                try { p = Packet.parse(line); } catch (Exception e) { host.log("坏包：" + e.getMessage()); continue; }
                handle(d, p);
            }
        } catch (Exception e) {
            if (!l.closed) host.log(d.name + " 断开：" + e.getMessage());
        } finally {
            l.close();
            host.log(d.name + " 链路关闭");
        }
    }

    // ---------- 配对 + 分发 ----------

    private void handle(Device d, Packet p) {
        if (Packet.PAIR.equals(p.type)) { handlePair(d, p); return; }
        if (Packet.IDENTITY.equals(p.type)) return;
        if (!d.isPaired()) {
            host.log("未配对的 " + d.name + " 发来 " + p.type + "，忽略");
            return;
        }
        if (PRESENCE.equals(p.type)) {
            trust.remember(d.id, strList(p.body.get("addrs")), (int) p.getLong("tcpPort", 0),
                    p.getString("role", null), p.getString("fixedHost", null));
            return;
        }
        if (PEERS.equals(p.type)) {
            Object rawPeers = p.body.get("peers");
            if (rawPeers instanceof List) {
                for (Object item : (List<?>) rawPeers) {
                    if (!(item instanceof Map)) continue;
                    @SuppressWarnings("unchecked") Map<String, Object> pm = (Map<String, Object>) item;
                    String pid = Json.asString(pm.get("id"), "");
                    if (pid.isEmpty() || pid.equals(me.deviceId) || !trust.isTrusted(pid)) continue;
                    List<String> paddrs = strList(pm.get("addrs"));
                    int pport = (int) Json.asLong(pm.get("tcpPort"), 0);
                    trust.remember(pid, paddrs, pport, Json.asString(pm.get("role"), null), Json.asString(pm.get("fixedHost"), null));
                    for (String a : paddrs) if (a != null && !a.isEmpty()) unicastTargets.add(a);
                }
            }
            return;
        }
        host.onPacket(d, p);
    }

    private void handlePair(Device d, Packet p) {
        boolean want = p.getBool("pair", false);
        if (want) {
            if (d.pair == PairState.REQUESTED_BY_US) {
                finishPair(d);
            } else if (d.pair == PairState.PAIRED) {
                d.send(new Packet(Packet.PAIR).set("pair", true));   // 对方以为没配对：再确认一次
            } else {
                d.pairTimestamp = p.getLong("timestamp", System.currentTimeMillis() / 1000);
                long skew = Math.abs(System.currentTimeMillis() / 1000 - d.pairTimestamp);
                if (d.protocolVersion >= 8 && p.has("timestamp") && skew > 1800) {
                    host.log(d.name + " 的配对请求时间差 " + skew + " 秒，太大，拒绝（两边时钟要对）");
                    d.send(new Packet(Packet.PAIR).set("pair", false));
                    return;
                }
                d.pair = PairState.REQUESTED_BY_PEER;
                host.onDevicesChanged();
                host.onPairRequest(d, d.verificationKey());
            }
        } else {
            if (d.isPaired()) host.log(d.name + " 解除了配对");
            else if (d.pair == PairState.REQUESTED_BY_US) host.log(d.name + " 拒绝了配对");
            trust.untrust(d.id);
            d.pair = PairState.NONE;
            host.onDevicesChanged();
        }
    }

    public void requestPair(final String id) {
        final Device d = devices.get(id);
        if (d == null || !d.isConnected()) { host.log("设备不在线"); return; }
        d.pairTimestamp = System.currentTimeMillis() / 1000;
        d.pair = PairState.REQUESTED_BY_US;
        d.send(new Packet(Packet.PAIR).set("pair", true).set("timestamp", d.pairTimestamp));
        host.log("已向 " + d.name + " 发配对请求，验证码 " + d.verificationKey());
        host.onDevicesChanged();
        thread("pair-timeout", new Runnable() {
            public void run() {
                try { Thread.sleep(30000); } catch (InterruptedException ignored) {}
                if (d.pair == PairState.REQUESTED_BY_US) {
                    d.pair = PairState.NONE;
                    host.log("配对超时（30 秒内对方没确认）");
                    host.onDevicesChanged();
                }
            }
        });
    }

    public void acceptPair(String id) {
        Device d = devices.get(id);
        if (d == null || d.pair != PairState.REQUESTED_BY_PEER) return;
        d.send(new Packet(Packet.PAIR).set("pair", true));
        finishPair(d);
    }

    public void rejectOrUnpair(String id) {
        Device d = devices.get(id);
        if (d == null) return;
        d.send(new Packet(Packet.PAIR).set("pair", false));
        trust.untrust(id);
        d.pair = PairState.NONE;
        host.onDevicesChanged();
    }

    private void finishPair(Device d) {
        try {
            trust.trust(d.id, d.name, d.type, d.cert);
            d.pair = PairState.PAIRED;
            host.log("已和 " + d.name + " 配对");
            host.onDevicesChanged();
            afterPaired(d);
        } catch (Exception e) {
            host.log("保存配对失败：" + e.getMessage());
        }
    }

    private void afterPaired(Device d) {
        List<String> a = new ArrayList<String>();
        if (d.address != null) a.add(d.address);
        trust.remember(d.id, a, 0);
        if (d.supports(PRESENCE)) {
            Packet p = new Packet(PRESENCE);
            p.set("addrs", localAddrs());
            p.set("tcpPort", tcpPort);
            d.send(p);
        }
        host.onPaired(d);
    }

    // ---------- 小工具 ----------

    private static String readLineRaw(InputStream in) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            o.write(c);
            if (o.size() > 64 * 1024) throw new Exception("identity 太长");
        }
        if (c == -1 && o.size() == 0) throw new Exception("对方没发 identity 就断了");
        return new String(o.toByteArray(), StandardCharsets.UTF_8);
    }

    private static List<String> strList(Object o) {
        List<String> l = new ArrayList<String>();
        if (o instanceof List) for (Object x : (List<?>) o) l.add(String.valueOf(x));
        return l;
    }

    private static String cnOf(X509Certificate c) {
        String dn = c.getSubjectX500Principal().getName();
        for (String part : dn.split(",")) {
            String t = part.trim();
            if (t.startsWith("CN=")) return t.substring(3);
        }
        return null;
    }

    private final class FixedKeyManager implements X509KeyManager {
        public String[] getClientAliases(String keyType, Principal[] issuers) { return new String[]{"me"}; }
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) { return "me"; }
        public String[] getServerAliases(String keyType, Principal[] issuers) { return new String[]{"me"}; }
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) { return "me"; }
        public X509Certificate[] getCertificateChain(String alias) { return new X509Certificate[]{me.cert}; }
        public PrivateKey getPrivateKey(String alias) { return me.key; }
    }

    /** 握手时不校验证书（全是自签名），握手后自己按 TrustStore 比对 */
    private static final class TrustAll implements X509TrustManager {
        public void checkClientTrusted(X509Certificate[] chain, String authType) {}
        public void checkServerTrusted(X509Certificate[] chain, String authType) {}
        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    @SuppressWarnings("unused")
    private static List<String> list(String... s) { return Arrays.asList(s); }
}

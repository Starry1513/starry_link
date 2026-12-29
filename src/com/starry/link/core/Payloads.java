package com.starry.link.core;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.net.ssl.SSLSocket;

/**
 * 文件等大块数据（KDE 叫 payload）：包里带 payloadSize + payloadTransferInfo{port}，
 * 发送方在 1739–1764 开一个临时端口当 TLS 服务端，接收方连过去当 TLS 客户端拉字节。两边都核对证书。
 */
public final class Payloads {
    public static final int MIN_PORT = 1739, MAX_PORT = 1764;

    public interface Progress { void update(long done, long total); }

    private Payloads() {}

    /** 发送：开端口、把端口写进包里、发包，然后等对方来拉（最多 60 秒） */
    public static boolean send(final LinkManager lm, final LinkManager.Device d, Packet p, final InputStream src,
                               final long size, final Progress progress) throws Exception {
        ServerSocket ss = null;
        for (int port = MIN_PORT; port <= MAX_PORT; port++) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(port));
                ss = s;
                break;
            } catch (Exception ignored) {}
        }
        if (ss == null) throw new Exception("1739–1764 端口都被占了");
        Map<String, Object> ti = new LinkedHashMap<String, Object>();
        ti.put("port", ss.getLocalPort());
        p.payloadSize = size;
        p.payloadTransferInfo = ti;
        ss.setSoTimeout(60000);
        if (!d.send(p)) { ss.close(); return false; }
        Socket raw = null;
        try {
            try {
                raw = ss.accept();
            } catch (SocketTimeoutException te) {
                throw new Exception("等待对方连接传输端口超时（60秒，请确认同局域网或 Tailscale 已连通）");
            }
            SSLSocket s = (SSLSocket) lm.sslContext().getSocketFactory().createSocket(raw, raw.getInetAddress().getHostAddress(), raw.getPort(), true);
            s.setUseClientMode(false);
            s.setNeedClientAuth(true);
            s.setSoTimeout(30000);
            s.startHandshake();
            checkPeer(d, s);
            OutputStream out = s.getOutputStream();
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int n;
            long last = 0;
            while ((n = src.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (progress != null && System.currentTimeMillis() - last > 300) { progress.update(done, size); last = System.currentTimeMillis(); }
            }
            out.flush();
            if (progress != null) progress.update(done, size);
            s.close();
            return done == size || size < 0;
        } finally {
            try { ss.close(); } catch (Exception ignored) {}
            try { if (raw != null) raw.close(); } catch (Exception ignored) {}
            try { src.close(); } catch (Exception ignored) {}
        }
    }

    /** 接收：连对方给的端口，当 TLS 客户端，读 payloadSize 个字节写进 out */
    public static long receive(LinkManager lm, LinkManager.Device d, Packet p, OutputStream out, Progress progress) throws Exception {
        if (p.payloadTransferInfo == null) throw new Exception("包里没有 payloadTransferInfo");
        int port = (int) Json.asLong(p.payloadTransferInfo.get("port"), -1);
        String host = d.address;
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), 10000);
        SSLSocket s = (SSLSocket) lm.sslContext().getSocketFactory().createSocket(raw, host, port, true);
        try {
            s.setUseClientMode(true);
            s.setSoTimeout(30000);
            s.startHandshake();
            checkPeer(d, s);
            InputStream in = s.getInputStream();
            byte[] buf = new byte[64 * 1024];
            long total = p.payloadSize, done = 0, last = 0;
            int n;
            while ((total < 0 || done < total) && (n = in.read(buf, 0, total < 0 ? buf.length : (int) Math.min(buf.length, total - done))) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (progress != null && System.currentTimeMillis() - last > 300) { progress.update(done, total); last = System.currentTimeMillis(); }
            }
            out.flush();
            if (progress != null) progress.update(done, total);
            if (total >= 0 && done != total) throw new Exception("只收到 " + done + "/" + total + " 字节");
            return done;
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private static void checkPeer(LinkManager.Device d, SSLSocket s) throws Exception {
        X509Certificate c = (X509Certificate) s.getSession().getPeerCertificates()[0];
        if (d.cert == null || !MessageDigest.isEqual(d.cert.getEncoded(), c.getEncoded()))
            throw new Exception("传文件时对方证书不对，中止");
    }
}

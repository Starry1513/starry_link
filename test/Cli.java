import com.starry.link.core.*;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.Arrays;

/** 电脑上测内核用：java Cli <数据目录> <名字> [单播目标...]，然后从标准输入敲命令 */
public class Cli {
    public static void main(String[] a) throws Exception {
        if (System.getenv("KDE_V") != null) LinkManager.ourVersion = Integer.parseInt(System.getenv("KDE_V"));
        File dir = new File(a[0]);
        Identity me = Identity.loadOrCreate(new File(dir, "id"), a[1], "phone");
        final TrustStore ts = new TrustStore(new File(dir, "trusted"));
        final LinkManager[] lm = new LinkManager[1];
        lm[0] = new LinkManager(me, ts, new LinkManager.Host() {
            public void log(String m) { System.out.println(new java.text.SimpleDateFormat("HH:mm:ss.SSS").format(new java.util.Date()) + " [log] " + m); }
            public void onDevicesChanged() {}
            public void onPairRequest(LinkManager.Device d, String key) {
                System.out.println("[pair-request] " + d.name + " key=" + key + " → 自动接受");
                lm[0].acceptPair(d.id);
            }
            public void onPaired(LinkManager.Device d) { System.out.println("[paired] " + d.name + " key=" + d.verificationKey()); }
            public void onPacket(LinkManager.Device d, Packet p) {
                System.out.println("[packet] " + d.name + " " + p);
                if (Packet.PING.equals(p.type) && !p.getString("message", "").startsWith("pong")) d.send(new Packet(Packet.PING).set("message", "pong from starry"));
                if ("kdeconnect.share.request".equals(p.type) && p.payloadSize >= 0) {
                    try {
                        java.io.File f = new java.io.File("/tmp/recv_" + p.getString("filename", "x"));
                        java.io.FileOutputStream o = new java.io.FileOutputStream(f);
                        long n = Payloads.receive(lm[0], d, p, o, null);
                        o.close();
                        System.out.println("[recv] " + f + " " + n + " bytes");
                    } catch (Exception e) { System.out.println("[recv-fail] " + e); }
                }
            }
        }, Arrays.asList(Packet.PING, Packet.CLIPBOARD, Packet.CLIPBOARD_CONNECT, "kdeconnect.share.request", LinkManager.PRESENCE, "starry.chat"),
           Arrays.asList(Packet.PING, Packet.CLIPBOARD, Packet.CLIPBOARD_CONNECT, "kdeconnect.share.request", LinkManager.PRESENCE, "starry.chat"));
        for (int k = 2; k < a.length; k++) lm[0].addUnicastTarget(a[k]);
        System.out.println("me=" + me.deviceId + " cert CN=" + me.cert.getSubjectX500Principal().getName());
        lm[0].start();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = in.readLine()) != null) {
            String[] c = line.trim().split("\\s+", 2);
            if (c[0].equals("list")) for (LinkManager.Device d : lm[0].devices())
                System.out.println(d.id + " " + d.name + " v" + d.protocolVersion + " conn=" + d.isConnected() + " " + d.pair);
            else if (c[0].equals("pair")) lm[0].requestPair(c[1]);
            else if (c[0].equals("ping")) { for (LinkManager.Device d : lm[0].devices()) if (d.isConnected()) System.out.println("ping " + d.name + " " + d.send(new Packet(Packet.PING).set("message", c.length > 1 ? c[1] : "hi"))); }
            else if (c[0].equals("clip")) { for (LinkManager.Device d : lm[0].devices()) if (d.isConnected()) d.send(new Packet(Packet.CLIPBOARD).set("content", c[1])); }
            else if (c[0].equals("announce")) lm[0].announce();
            else if (c[0].equals("file")) {
                final java.io.File f = new java.io.File(c[1]);
                for (final LinkManager.Device d : lm[0].devices()) if (d.isConnected() && d.isPaired()) {
                    Packet p = new Packet("kdeconnect.share.request").set("filename", f.getName()).set("numberOfFiles", 1).set("totalPayloadSize", f.length());
                    System.out.println("[send] " + f + " → " + d.name + " ok=" + Payloads.send(lm[0], d, p, new java.io.FileInputStream(f), f.length(), null));
                }
            }
            else if (c[0].equals("text")) { for (LinkManager.Device d : lm[0].devices()) if (d.isConnected()) d.send(new Packet("kdeconnect.share.request").set("text", c[1])); }
            else if (c[0].equals("sleep")) Thread.sleep(Long.parseLong(c[1]));
        }
        Thread.sleep(3000);
    }
}

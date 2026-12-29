package com.starry.link.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Log;
import android.webkit.MimeTypeMap;

import com.starry.link.core.Identity;
import com.starry.link.core.LinkManager;
import com.starry.link.core.Packet;
import com.starry.link.core.Payloads;
import com.starry.link.core.TrustStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 常驻服务：跑 KDE 兼容内核；配对、Ping、剪贴板、文件/文字/链接、找手机、电量、群星聊天 */
public class LinkService extends Service implements LinkManager.Host {
    // 通知栏小图标：群星星座（res/drawable-*/ic_stat_starry.png）；这套打包不生成 R 类，按名字查，找不到退回系统星星
    static int statIcon(android.content.Context c) {
        int id = c.getResources().getIdentifier("ic_stat_starry", "drawable", c.getPackageName());
        return id != 0 ? id : android.R.drawable.star_on;
    }

    static final String TAG = "StarryLink";
    static final String CH_SVC = "svc", CH_PAIR = "pair", CH_MSG = "msg", CH_CLIP = "clip_banner", CH_FIND = "find", CH_FILE = "file";
    static final String A_ACCEPT = "accept", A_REJECT = "reject", A_PAIR = "pair", A_UNPAIR = "unpair",
            A_PING = "ping", A_ANNOUNCE = "announce", A_RING = "ring", A_SENDCLIP = "sendclip", A_RECOPY = "recopy", A_STOPRING = "stopring",
            A_CONFIG = "config", A_CHAT = "chat", A_SENDFILE = "sendfile", A_BLE = "ble",
            A_WADB_START = "wadb_start", A_WADB_CODE = "wadb_code";
    static final String SHARE = "kdeconnect.share.request", FIND = "kdeconnect.findmyphone.request",
            BATTERY = "kdeconnect.battery", CHAT = "starry.chat", ACK = "starry.ack",
            HUBCFG = "starry.hubcfg", WADB_PAIR = "starry.wadb.pair", WADB_PAIR_RES = "starry.wadb.pair.res",
            REPORT_REQ = "starry.report.request", REPORT = "starry.report",
            RUNCMD = "kdeconnect.runcommand", RUNREQ = "kdeconnect.runcommand.request";

    static volatile LinkService inst;
    static volatile LinkManager lm;
    static volatile ChatStore chat;
    static volatile Shine shine;
    static volatile String status = "未启动";
    static final List<String> LOG = new ArrayList<String>();
    static volatile Runnable uiListener, chatListener;
    static final Map<String, String> BATTERY_OF = Collections.synchronizedMap(new HashMap<String, String>());
    // 电脑命令：设备 id → 电脑发来的命令列表（JSON 字符串 {key:{name,command}}）
    static final Map<String, String> CMDS = Collections.synchronizedMap(new HashMap<String, String>());
    private static final java.util.Set<String> CMD_ASKED = Collections.synchronizedSet(new java.util.HashSet<String>());

    private final Handler main = new Handler(Looper.getMainLooper());
    private WifiManager.MulticastLock mlock;
    private ClipboardManager clip;
    private static volatile String lastRemoteClip, lastSentClip;
    private static volatile long lastRemoteClipAt, lastSentClipAt;
    private ConnectivityManager.NetworkCallback netCb;
    private int batLevel = -1;
    private boolean batCharging;
    private MediaPlayer ring;
    private int savedAlarmVol = -1;

    public static void start(Context c, String action, String id) {
        Intent i = new Intent(c, LinkService.class);
        if (action != null) i.setAction(action);
        if (id != null) i.putExtra("id", id);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("link", MODE_PRIVATE); }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH_SVC, "后台连接", NotificationManager.IMPORTANCE_MIN));
        nm.createNotificationChannel(new NotificationChannel(CH_PAIR, "配对请求", NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel(CH_MSG, "Ping 和消息", NotificationManager.IMPORTANCE_HIGH));
        NotificationChannel clipCh = new NotificationChannel(CH_CLIP, "共享剪贴板悬浮横幅", NotificationManager.IMPORTANCE_HIGH);
        clipCh.setDescription("电脑复制内容同步到本机时弹出顶部悬浮横幅");
        clipCh.enableVibration(true);
        clipCh.setVibrationPattern(new long[]{0, 28});
        clipCh.setSound(null, null);
        nm.createNotificationChannel(clipCh);
        nm.createNotificationChannel(new NotificationChannel(CH_FIND, "找手机", NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel(CH_FILE, "收到的文件", NotificationManager.IMPORTANCE_DEFAULT));
        Notification n = buildStatusNotif();
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(1, n);

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) { mlock = wm.createMulticastLock("starry-link"); mlock.setReferenceCounted(false); mlock.acquire(); }

        clip = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        clip.addPrimaryClipChangedListener(new ClipboardManager.OnPrimaryClipChangedListener() {
            public void onPrimaryClipChanged() { onLocalClip(); }
        });

        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        netCb = new ConnectivityManager.NetworkCallback() {
            public void onAvailable(Network network) {
                main.postDelayed(new Runnable() {
                    public void run() {
                        keepWifiAdb();
                        LinkManager l = lm;
                        if (l != null) l.announce();
                        Shine sh = shine;
                        if (sh != null) sh.refreshAdvertising();
                    }
                }, 1500);
            }
        };
        try { cm.registerDefaultNetworkCallback(netCb); } catch (Exception ignored) {}

        registerReceiver(batteryRx, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        chat = new ChatStore(new File(getFilesDir(), "chat.jsonl"));
        shine = new Shine(this);
        shine.start();
        new Thread(new Runnable() { public void run() { boot(); } }, "starry-boot").start();
    }

    /** 免 Root 无线 ADB 保活：拥有 WRITE_SECURE_SETTINGS 且启用了永不过期配置时，连上 Wi-Fi 自动把无线调试重新打开 */
    private void keepWifiAdb() {
        try {
            if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
            ContentResolver cr = getContentResolver();
            if (Settings.Global.getInt(cr, "adb_allowed_connection_time", -1) != 0) return;
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm == null) return;
            Network nw = cm.getActiveNetwork();
            android.net.NetworkCapabilities nc = nw == null ? null : cm.getNetworkCapabilities(nw);
            if (nc == null || !nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return;
            if (Settings.Global.getInt(cr, "adb_wifi_enabled", 0) != 1) {
                Settings.Global.putInt(cr, "adb_wifi_enabled", 1);
                log("Wi-Fi 已就绪，免 Root 自动恢复无线调试");
            }
        } catch (Exception ignored) {}
    }

    private static volatile boolean healing;
    private void boot() {
        // 星链控制被系统杀了：开机后和之后每 5 分钟自愈一次（顺便免 Root 保活无线调试）
        if (!healing) { healing = true;
        new Thread(new Runnable() { public void run() { while (true) { try { Thread.sleep(15000); Ctl.heal(LinkService.this); keepWifiAdb(); Thread.sleep(285000); } catch (Exception e) { return; } } } }, "starry-ctl-heal").start(); }
        // 通知同步：有些系统（ColorOS 平板）授权了也不主动绑定，开服务时请求系统重新绑一次
        try { if (NotifListener.enabled(this) && NotifListener.inst == null)
            android.service.notification.NotificationListenerService.requestRebind(new android.content.ComponentName(this, NotifListener.class)); } catch (Exception e) { log("请求绑定通知服务失败：" + e.getMessage()); }
        try {
            File dir = new File(getFilesDir(), "link");
            String name = prefs(this).getString("name", null);
            if (name == null || name.trim().isEmpty()) {
                name = Settings.Global.getString(getContentResolver(), "device_name");
                if (name == null) name = Build.MODEL;
                name = "群星·" + name;   // 和同一台设备上的 KDE Connect 区分开
            }
            String type = getResources().getConfiguration().smallestScreenWidthDp >= 600 ? "tablet" : "phone";
            Identity me = Identity.loadOrCreate(new File(dir, "id"), name, type);
            if (!name.equals(me.name)) { me.name = name; me.save(new File(dir, "id")); }
            List<String> caps = Arrays.asList(Packet.PING, Packet.CLIPBOARD, Packet.CLIPBOARD_CONNECT, SHARE, FIND, BATTERY,
                    CHAT, ACK, LinkManager.PRESENCE, LinkManager.PEERS, HUBCFG, WADB_PAIR, WADB_PAIR_RES, REPORT_REQ,
                    NotifListener.NOTIF, NotifListener.NREPLY, NotifListener.NREQ, RUNCMD, RUNREQ, Usage.REQ, Ctl.REQ, Photos.REQ);
            LinkManager l = new LinkManager(me, new TrustStore(new File(dir, "trusted")), this, caps, caps);
            for (String h : prefs(this).getString("unicast", "").split("[,\\s]+")) if (!h.trim().isEmpty()) l.addUnicastTarget(h.trim());
            for (String h : prefs(this).getString("host", "").split("[,\\s]+")) if (!h.trim().isEmpty()) l.addHostTarget(h.trim());
            l.start();
            lm = l;
            Shine sh = shine;
            if (sh != null) sh.refreshAdvertising();
            status = "运行中 · TCP " + l.tcpPort + " · " + me.name;
            log("我是 " + me.name + "（" + me.deviceId + "）");
        } catch (Exception e) {
            status = "启动失败：" + e;
            log("启动失败：" + e);
        }
        notifyUi();
    }

    @Override
    public int onStartCommand(final Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            final String a = intent.getAction(), id = intent.getStringExtra("id");
            if (A_STOPRING.equals(a)) { stopRing(); return START_STICKY; }
            if (A_RECOPY.equals(a)) {
                final String t = intent.getStringExtra("text");
                if (t != null && !t.isEmpty()) {
                    main.post(new Runnable() { public void run() {
                        try {
                            lastRemoteClip = t; lastRemoteClipAt = System.currentTimeMillis();
                            clip.setPrimaryClip(ClipData.newPlainText("群星", t));
                            log("横幅重新复制：" + preview(t));
                        } catch (Exception ignored) {}
                    } });
                }
                return START_STICKY;
            }
            if (A_BLE.equals(a)) {   // 蓝牙模块开关 / 权限刚给 / 改了名字 → 重启蓝牙
                if (intent.hasExtra("on")) prefs(this).edit().putBoolean("ble", intent.getBooleanExtra("on", true)).apply();
                Shine sh = shine;
                if (sh != null) sh.restart();
                return START_STICKY;
            }
            if (A_WADB_START.equals(a)) {
                startWadbPairingNotif();
                return START_STICKY;
            }
            if (A_WADB_CODE.equals(a)) {
                android.os.Bundle rb = android.app.RemoteInput.getResultsFromIntent(intent);
                String code = rb != null ? String.valueOf(rb.getCharSequence("wadb_code", "")) : intent.getStringExtra("code");
                handleWadbCodeInput(code == null ? "" : code.trim());
                return START_STICKY;
            }
            if (A_CONFIG.equals(a)) {   // adb 调试用：--es name … --es unicast … --es host "ip:1716"
                SharedPreferences.Editor e = prefs(this).edit();
                if (intent.hasExtra("name")) e.putString("name", intent.getStringExtra("name"));
                if (intent.hasExtra("unicast")) e.putString("unicast", intent.getStringExtra("unicast"));
                if (intent.hasExtra("host")) {
                    String hostVal = intent.getStringExtra("host");
                    e.putString("host", hostVal);
                    LinkManager curLm = lm;
                    if (curLm != null && hostVal != null) {
                        for (String hp : hostVal.split("[,\\s]+")) if (!hp.trim().isEmpty()) curLm.addHostTarget(hp.trim());
                        curLm.announce(false);
                    }
                }
                e.apply();
                log("设置已保存，重启服务后生效");
                return START_STICKY;
            }
            final LinkManager l = lm;
            if (l != null) {
                new Thread(new Runnable() { public void run() {
                    LinkManager.Device d = id == null ? null : l.device(id);
                    if (A_ACCEPT.equals(a)) { l.acceptPair(id); cancel(id); }
                    else if (A_REJECT.equals(a)) { l.rejectOrUnpair(id); cancel(id); }
                    else if (A_PAIR.equals(a)) l.requestPair(id);
                    else if (A_UNPAIR.equals(a)) l.rejectOrUnpair(id);
                    else if (A_PING.equals(a) && d != null)
                        log("Ping " + d.name + "：" + (d.send(new Packet(Packet.PING).set("message", "来自 " + l.identity().name + " 的 Ping")) ? "已发送" : "没发出去"));
                    else if (A_RING.equals(a) && d != null)
                        log("让 " + d.name + " 响铃：" + (d.send(new Packet(FIND)) ? "已发送" : "没发出去"));
                    else if (A_SENDCLIP.equals(a)) {
                        String t = intent.getStringExtra("text");
                        if (t != null) sendLocalClip(t, "手动");
                    } else if (A_CHAT.equals(a)) {
                        String t = intent.getStringExtra("text");
                        if (t != null) sendChat(t);
                    } else if (A_SENDFILE.equals(a) && d != null) {   // adb 调试：--es path <App 自己目录里的文件>
                        String path = intent.getStringExtra("path");
                        if (path != null) shareUris(LinkService.this, id, java.util.Collections.singletonList(Uri.fromFile(new File(path))));
                    } else if (A_ANNOUNCE.equals(a)) { l.announce(); log("已广播"); }
                } }).start();
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        LinkManager l = lm;
        lm = null;
        if (l != null) l.stop();
        if (mlock != null) mlock.release();
        try { unregisterReceiver(batteryRx); } catch (Exception ignored) {}
        try { getSystemService(ConnectivityManager.class).unregisterNetworkCallback(netCb); } catch (Exception ignored) {}
        stopRing();
        Shine sh = shine;
        shine = null;
        if (sh != null) sh.stop();
        status = "已停止";
        inst = null;
        notifyUi();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // ---------- LinkManager.Host ----------

    public void log(String msg) {
        Log.i(TAG, msg);
        synchronized (LOG) {
            LOG.add(new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + msg);
            while (LOG.size() > 150) LOG.remove(0);
        }
        notifyUi();
    }

    public void onDevicesChanged() {
        // 刚连上的电脑：要一次它的命令列表；断开的从「已要过」里去掉，下次连上再要
        LinkManager l = lm;
        if (l != null) for (final LinkManager.Device d : l.devices()) {
            if (!d.isConnected()) { CMD_ASKED.remove(d.id); continue; }
            if (d.isPaired() && d.supports(RUNREQ) && CMD_ASKED.add(d.id))
                NotifListener.IO.execute(new Runnable() { public void run() { d.send(new Packet(RUNREQ).set("requestCommandList", true)); } });
        }
        updateStatusNotif();
        notifyUi();
    }

    // 手机上点了某条电脑命令
    static void runCommand(String devId, final String key) {
        LinkManager l = lm; if (l == null) return;
        final LinkManager.Device d = l.device(devId); if (d == null) return;
        NotifListener.IO.execute(new Runnable() { public void run() {
            boolean ok = d.send(new Packet(RUNREQ).set("key", key));
            LinkService s = inst; if (s != null) s.log((ok ? "让 " : "发不出去：") + d.name + " 执行命令 " + key);
        } });
    }

    public void onPairRequest(LinkManager.Device d, String key) {
        Notification n = new Notification.Builder(this, CH_PAIR).setSmallIcon(statIcon(this))
                .setContentTitle(d.name + " 请求配对")
                .setContentText("验证码 " + key + "（和对方屏幕上的一致再接受）")
                .setContentIntent(openApp())
                .addAction(new Notification.Action.Builder(null, "接受", svc(A_ACCEPT, d.id, 1)).build())
                .addAction(new Notification.Action.Builder(null, "拒绝", svc(A_REJECT, d.id, 2)).build())
                .setAutoCancel(true).build();
        getSystemService(NotificationManager.class).notify(notifId(d.id), n);
        log(d.name + " 请求配对，验证码 " + key);
    }

    /** 连上 / 刚配对：告诉它我的电量；补发没送到的聊天 */
    public void onPaired(LinkManager.Device d) {
        if (d.supports(BATTERY) && batLevel >= 0) d.send(batteryPacket());
        ChatStore cs = chat;
        if (cs != null) {
            for (ChatStore.Msg m : cs.pendingFor(d.id)) {
                if (!d.supports(CHAT)) { cs.acked(m.id, d.id); continue; }   // 对方不是群星（比如 KDE），不用等它
                d.send(chatPacket(m));
            }
        }
        notifyUi();
    }

    public void onPacket(final LinkManager.Device d, final Packet p) {
        if (Packet.PING.equals(p.type)) {
            String msg = p.getString("message", "Ping！");
            notifyMsg(notifId(d.id) + 1, d.name, msg, null);
            log("收到 " + d.name + " 的 Ping：" + msg);
        } else if (Packet.CLIPBOARD.equals(p.type) || Packet.CLIPBOARD_CONNECT.equals(p.type)) {
            final String text = p.getString("content", "");
            if (text.isEmpty()) return;
            // clipboard.connect 是"连上时对方当前的剪贴板"：每次重连都会来一遍，直接写会盖掉本机后来复制的内容 → 不处理
            if (Packet.CLIPBOARD_CONNECT.equals(p.type)) return;
            writeClip(text, "剪贴板 ← " + d.name);
        } else if (SHARE.equals(p.type)) {
            if (p.payloadSize >= 0) {
                new Thread(new Runnable() { public void run() { receiveFile(d, p); } }, "starry-recv").start();
            } else if (p.has("text")) {
                String t = p.getString("text", "");
                writeClip(t, "文字 ← " + d.name);
                notifyMsg(notifId(d.id) + 2, d.name + " 发来文字（已复制）", t, null);
            } else if (p.has("url")) {
                String u = p.getString("url", "");
                Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                notifyMsg(notifId(d.id) + 3, d.name + " 发来链接", u,
                        PendingIntent.getActivity(this, (u.hashCode() & 0xFFFF), view, PendingIntent.FLAG_IMMUTABLE));
                log("链接 ← " + d.name + "：" + u);
            }
        } else if (FIND.equals(p.type)) {
            startRing(d.name);
        } else if (BATTERY.equals(p.type)) {
            long lv = p.getLong("currentCharge", -1);
            if (lv >= 0) BATTERY_OF.put(d.id, lv + "%" + (p.getBool("isCharging", false) ? " ⚡" : ""));
            updateStatusNotif();
            notifyUi();
        } else if (CHAT.equals(p.type)) {
            String id = p.getString("msgId", "");
            d.send(new Packet(ACK).set("id", id));
            ChatStore cs = chat;
            if (cs != null && cs.addIncoming(id, d.id, p.getString("fromName", d.name), p.getString("text", ""), p.getLong("ts", System.currentTimeMillis())) != null) {
                if (chatListener == null) notifyMsg(notifId(d.id) + 4, "群星聊天 · " + d.name, p.getString("text", ""),
                        PendingIntent.getActivity(this, 7, new Intent(this, ChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE));
                notifyChat();
            }
        } else if (REPORT_REQ.equals(p.type)) {
            final String rid = p.getString("rid", "");
            new Thread(new Runnable() { public void run() {
                Packet r = new Packet(REPORT).set("rid", rid).set("ts", System.currentTimeMillis());
                try { r.set("sections", Report.build(LinkService.this)); } catch (Exception e) { r.set("error", String.valueOf(e)); }
                d.send(r);
            } }, "starry-report").start();
        } else if (Ctl.REQ.equals(p.type)) {   // 星链控制：已配对的群星电脑要读屏幕 / 点 / 输入（不用 adb）
            final String rid = p.getString("rid", ""), op = p.getString("op", "");
            final Object args = p.body.get("args");
            new Thread(new Runnable() { public void run() {
                @SuppressWarnings("unchecked") java.util.Map<String, Object> a = args instanceof java.util.Map ? (java.util.Map<String, Object>) args : new java.util.LinkedHashMap<String, Object>();
                java.util.Map<String, Object> r = Ctl.run(op, a);
                Packet out = new Packet(Ctl.RES).set("rid", rid);
                for (java.util.Map.Entry<String, Object> e : r.entrySet()) out.set(e.getKey(), e.getValue());
                d.send(out);
            } }, "starry-ctl-sl").start();
        } else if (Photos.REQ.equals(p.type)) {   // 电脑来要照片：list 列出新照片 / get 发一张
            final String rid = p.getString("rid", ""), op = p.getString("op", "");
            final long since = p.getLong("since", 0), id = p.getLong("id", 0); final int limit = (int) p.getLong("limit", 300); final boolean video = p.getBool("video", false);
            final LinkManager l = lm;
            new Thread(new Runnable() { public void run() {
                Packet r = new Packet(Photos.RES).set("rid", rid).set("op", op);
                try {
                    if ("list".equals(op)) Photos.list(LinkService.this, since, limit, r);
                    else if ("get".equals(op)) { Photos.send(LinkService.this, l, d, id, video, rid); r.set("ok", true); }
                } catch (Exception e) { r.set("error", String.valueOf(e.getMessage())); }
                d.send(r);
            } }, "starry-photos").start();
        } else if (Usage.REQ.equals(p.type)) {   // 电脑要使用记录（群星学习：电脑没开的那段时间手机在干啥）
            final String rid = p.getString("rid", ""); final long since = p.getLong("since", 0);
            new Thread(new Runnable() { public void run() {
                Packet r = new Packet(Usage.RES).set("rid", rid);
                try { Usage.fill(LinkService.this, since, r); } catch (Exception e) { r.set("error", String.valueOf(e)); }
                d.send(r);
            } }, "starry-usage").start();
        } else if (HUBCFG.equals(p.type)) {
            String hubs = p.getString("hubs", ""), key = p.getString("key", ""), hid = p.getString("id", "");
            String slHost = p.getString("starlinkHost", "").trim();
            if (!slHost.isEmpty()) {
                String oldSl = prefs(this).getString("host", "");
                if (!oldSl.contains(slHost)) {
                    String nextSl = oldSl.isEmpty() ? slHost : (slHost + "," + oldSl);
                    prefs(this).edit().putString("host", nextSl).apply();
                }
                LinkManager curLm = lm;
                if (curLm != null) curLm.addHostTarget(slHost);
            }
            SharedPreferences hp = getSharedPreferences("hub", MODE_PRIVATE);
            if (p.has("clipNotify")) hp.edit().putBoolean("clip_notify", p.getBool("clipNotify", true)).apply();
            if (hubs.isEmpty() || key.isEmpty()) return;
            // 保留已保存的 https:// 常驻主机地址，防止连一次纯局域网电脑被覆盖
            String prevHubs = hp.getString("hub", "");
            if (!prevHubs.isEmpty()) {
                for (String oldItem : prevHubs.split(",")) {
                    String t = oldItem.trim();
                    if (t.startsWith("https://") && !hubs.contains(t)) hubs = hubs + "," + t;
                }
            }
            boolean changed = !hubs.equals(prevHubs) || !key.equals(hp.getString("secret", "")) || (!hid.isEmpty() && !hid.equals(hp.getString("id", "")));
            if (!changed) return;
            // 判断是否仅地址顺序抖动（集合一致且 key/id 未变）：静默更新持久化配置但不发广播，避免打断或重启前台面板
            java.util.Set<String> oldSet = new java.util.HashSet<String>();
            for (String x : prevHubs.split(",")) { String t = x.trim(); if (!t.isEmpty()) oldSet.add(t); }
            java.util.Set<String> newSet = new java.util.HashSet<String>();
            for (String x : hubs.split(",")) { String t = x.trim(); if (!t.isEmpty()) newSet.add(t); }
            boolean needBroadcast = prevHubs.isEmpty() || !key.equals(hp.getString("secret", ""))
                    || (!hid.isEmpty() && !hid.equals(hp.getString("id", ""))) || !oldSet.equals(newSet);
            SharedPreferences.Editor e = hp.edit().putString("hub", hubs).putString("secret", key);
            if (!hid.isEmpty()) e.putString("id", hid);
            else if (hp.getString("id", "").isEmpty()) e.putString("id", Build.MODEL.toLowerCase().replace(' ', '-'));
            e.apply();
            if (needBroadcast) {
                sendBroadcast(new Intent("com.starry.link.HUBCFG").setPackage(getPackageName()));
                log("从 " + d.name + " 收到群星面板地址，已自动设置");
            }
            Shine sh = shine;
            if (sh != null) sh.refreshAdvertising();
        } else if (NotifListener.NREPLY.equals(p.type)) {
            String err = NotifListener.reply(p.getString("requestReplyId", ""), p.getString("message", ""));
            log(err == null ? "已替 " + d.name + " 回复通知" : err);
        } else if (NotifListener.NREQ.equals(p.type)) {
            if (p.has("open")) NotifListener.open(p.getString("open", ""));
            if (p.has("cancel")) NotifListener.dismiss(p.getString("cancel", ""));
            if (p.getBool("request", false)) NotifListener.sendAllTo(d);
        } else if (RUNCMD.equals(p.type)) {
            if (p.has("commandList")) { CMDS.put(d.id, p.getString("commandList", "{}")); notifyUi(); }
        } else if (WADB_PAIR_RES.equals(p.type)) {
            boolean ok = p.getBool("ok", false);
            String msg = p.getString("msg", ok ? "无线 ADB 配对并授权成功" : "无线 ADB 配对失败");
            log("无线调试配对结果：" + msg);
            notifyMsg(7702, ok ? "✓ 无线调试已就绪" : "无线调试配对未完成", msg, openApp());
            notifyUi();
        } else if (ACK.equals(p.type)) {
            ChatStore cs = chat;
            if (cs != null) { cs.acked(p.getString("id", ""), d.id); notifyChat(); }
        } else {
            log("收到 " + d.name + " 的 " + p.type);
        }
    }

    // ---------- 剪贴板 ----------

    private void writeClip(final String text, final String logMsg) {
        long now = System.currentTimeMillis();
        // 短时间内收到相同内容（如直连与电脑中台同时推来，或刚发出的内容回弹）→ 跳过重复写入
        if ((text.equals(lastRemoteClip) && now - lastRemoteClipAt < 5000)
                || (text.equals(lastSentClip) && now - lastSentClipAt < 5000)) return;
        lastRemoteClip = text;
        lastRemoteClipAt = now;
        lastSentClip = null;
        main.post(new Runnable() { public void run() {
            try {
                clip.setPrimaryClip(ClipData.newPlainText("群星", text));
                log(logMsg + "：" + preview(text));
                if (logMsg.startsWith("剪贴板") && getSharedPreferences("hub", MODE_PRIVATE).getBoolean("clip_notify", true)) {
                    showClipBanner(logMsg, text);
                }
            }
            catch (Exception e) { log("写剪贴板失败：" + e.getMessage()); }
        } });
    }

    private void onLocalClip() {
        String text = null;
        try {
            ClipData cd = clip.getPrimaryClip();
            if (cd != null && cd.getItemCount() > 0) {
                CharSequence cs = cd.getItemAt(0).coerceToText(this);
                if (cs != null) text = cs.toString();
            }
        } catch (Exception e) { return; }   // 后台读会被拒：交给 starry_clip 拉起读取窗
        if (text != null) sendLocalClip(text, "监听");
    }

    /** 本机复制的内容 → 所有在线的已配对设备（去掉"刚从别处收到的"和"刚发过的"；手动发送允许重发） */
    static void sendLocalClip(final String text, final String src) {
        if (text == null || text.isEmpty()) return;
        boolean manual = "手动".equals(src);
        if (!manual && (text.equals(lastRemoteClip) || text.equals(lastSentClip))) return;
        lastSentClip = text;
        lastSentClipAt = System.currentTimeMillis();
        lastRemoteClip = null;
        new Thread(new Runnable() { public void run() {
            LinkManager l = lm;
            LinkService s = inst;
            if (l == null) return;
            int n = 0;
            for (LinkManager.Device d : l.devices())
                if (d.isPaired() && d.isConnected() && d.supports(Packet.CLIPBOARD) && d.send(new Packet(Packet.CLIPBOARD).set("content", text))) n++;
            if (s != null && n > 0) s.log("剪贴板 → " + n + " 台（" + src + "）：" + preview(text));
        } }).start();
    }

    // ---------- 文件 / 文字 / 链接 ----------

    static String saveDirLabel(Context c) {
        SharedPreferences sp = prefs(c);
        String tree = sp.getString("save_tree_uri", "");
        if (tree != null && !tree.isEmpty()) {
            String lbl = sp.getString("save_tree_label", "");
            return (lbl != null && !lbl.isEmpty()) ? lbl : "自定义目录";
        }
        return "Download/群星";
    }

    private void receiveFile(LinkManager.Device d, Packet p) {
        String name = p.getString("filename", "file").replaceAll("[\\\\/:*?\"<>|]", "_");
        ContentResolver cr = getContentResolver();
        Uri uri = null;
        String saveLabel = saveDirLabel(this);
        boolean usedMediaStore = false;
        try {
            String treeStr = prefs(this).getString("save_tree_uri", "");
            if (treeStr != null && !treeStr.isEmpty()) {
                try {
                    Uri treeUri = Uri.parse(treeStr);
                    String docId = DocumentsContract.getTreeDocumentId(treeUri);
                    Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                    String ext = "";
                    int dot = name.lastIndexOf('.');
                    if (dot > 0 && dot < name.length() - 1) ext = name.substring(dot + 1).toLowerCase(Locale.US);
                    String mime = ext.isEmpty() ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                    if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
                    uri = DocumentsContract.createDocument(cr, parentUri, mime, name);
                } catch (Exception ex) {
                    log("自定义目录不可用，回退到 Download/群星：" + ex.getMessage());
                    uri = null;
                }
            }
            if (uri == null) {
                usedMediaStore = true;
                saveLabel = "Download/群星";
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/群星");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            }
            OutputStream out = cr.openOutputStream(uri);
            final int nid = notifId(d.id) + 5 + (name.hashCode() & 0xFF) * 8;
            final String dn = d.name, fn = name;
            log("开始接收 " + name + "（" + human(p.payloadSize) + "）← " + d.name);
            long t0 = System.currentTimeMillis();
            long n = Payloads.receive(lm, d, p, out, new Payloads.Progress() {
                public void update(long done, long total) { progressNotif(nid, "接收 " + fn + " ← " + dn, done, total); }
            });
            out.close();
            if (usedMediaStore) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(uri, v, null, null);
            }
            long ms = Math.max(1, System.currentTimeMillis() - t0);
            log("收到 " + name + "（" + human(n) + "，" + human(n * 1000 / ms) + "/s）→ " + saveLabel);
            Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, cr.getType(uri))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            Notification nn = new Notification.Builder(this, CH_MSG).setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("📥 收到 " + name).setContentText("来自 " + d.name + " · 存至 " + saveLabel)
                    .setCategory(Notification.CATEGORY_MESSAGE).setPriority(Notification.PRIORITY_HIGH)
                    .setContentIntent(PendingIntent.getActivity(this, nid, view, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                    .setAutoCancel(true).build();
            getSystemService(NotificationManager.class).notify(nid, nn);
        } catch (Exception e) {
            log("接收 " + name + " 失败：" + e.getMessage());
            if (uri != null && usedMediaStore) try { cr.delete(uri, null, null); } catch (Exception ignored) {}
        }
    }

    static void shareText(final String id, final String text) {
        new Thread(new Runnable() { public void run() {
            LinkManager l = lm;
            LinkService s = inst;
            if (l == null || s == null) return;
            LinkManager.Device d = l.device(id);
            if (d == null) return;
            boolean url = text.matches("(?s)^\\s*https?://\\S+\\s*$");
            Packet p = new Packet(SHARE).set(url ? "url" : "text", text.trim());
            boolean ok = d.send(p);
            String kind = url ? "链接" : "文字";
            s.log(kind + " → " + d.name + "：" + (ok ? "已发送" : "没发出去"));
            s.notifyMsg(51000 + (d.id.hashCode() & 0xFF),
                    (ok ? "✓ 已发送" + kind + " → " : "✗ 发送失败 → ") + d.name,
                    preview(text), null);
        } }).start();
    }

    /** 在 ShareActivity / 选择器尚未关闭、临时 content:// 读权限仍有效时立即捕获内核 FD 或缓存副本 */
    static final class StagedItem {
        final String name;
        final long size;
        ParcelFileDescriptor pfd;
        final File file;
        final boolean deleteAfter;
        final String error;

        StagedItem(String name, long size, ParcelFileDescriptor pfd, File file, boolean deleteAfter, String error) {
            this.name = name;
            this.size = size;
            this.pfd = pfd;
            this.file = file;
            this.deleteAfter = deleteAfter;
            this.error = error;
        }

        InputStream open() throws Exception {
            if (error != null) throw new Exception(error);
            if (pfd != null) {
                ParcelFileDescriptor cur = pfd;
                pfd = null;
                return new ParcelFileDescriptor.AutoCloseInputStream(cur);
            }
            if (file != null) return new FileInputStream(file);
            throw new Exception("无法打开待发送文件");
        }

        void closeQuietly() {
            if (pfd != null) {
                try { pfd.close(); } catch (Exception ignored) {}
                pfd = null;
            }
            if (deleteAfter && file != null) {
                try { file.delete(); } catch (Exception ignored) {}
            }
        }
    }

    /** 必须在调用方 Activity finish() 之前同步调用，锁定每个 URI 的读权限，避免多文件排队期间被系统回收 */
    static List<StagedItem> stageUris(Context c, List<Uri> uris) {
        List<StagedItem> out = new ArrayList<StagedItem>();
        if (uris == null || uris.isEmpty()) return out;
        ContentResolver cr = c.getContentResolver();
        File outboxDir = new File(c.getCacheDir(), "share_outbox");
        for (int i = 0; i < uris.size(); i++) {
            Uri u = uris.get(i);
            if (u == null) continue;
            if ("file".equals(u.getScheme())) {
                File f = new File(u.getPath());
                out.add(new StagedItem(f.getName(), f.length(), null, f, false, null));
                continue;
            }
            String name = "file";
            long size = -1;
            Cursor cur = null;
            try {
                cur = cr.query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null);
                if (cur != null && cur.moveToFirst()) {
                    String dn = cur.getString(0);
                    if (dn != null && !dn.isEmpty()) name = dn;
                    size = cur.isNull(1) ? -1 : cur.getLong(1);
                }
            } catch (Exception ignored) {
            } finally {
                if (cur != null) cur.close();
            }
            if ("file".equals(name) && u.getLastPathSegment() != null) {
                String seg = u.getLastPathSegment();
                int sl = seg.lastIndexOf('/');
                if (sl >= 0 && sl + 1 < seg.length()) seg = seg.substring(sl + 1);
                if (!seg.isEmpty()) name = seg;
            }
            ParcelFileDescriptor pfd = null;
            try {
                pfd = cr.openFileDescriptor(u, "r");
            } catch (Exception ignored) {}
            if (pfd != null) {
                if (size <= 0) {
                    long st = pfd.getStatSize();
                    if (st > 0) size = st;
                }
                if (size >= 0) {
                    out.add(new StagedItem(name, size, pfd, null, false, null));
                    continue;
                }
                // 管道类虚拟流（statSize < 0）：落盘到私有 outbox 缓存以拿到准确字节数
                InputStream pin = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
                out.add(stageStreamToCache(outboxDir, i, name, pin));
                continue;
            }
            // openFileDescriptor 不可用时，趁权限有效直接读取流暂存到私有缓存
            try {
                InputStream raw = cr.openInputStream(u);
                if (raw == null) {
                    out.add(new StagedItem(name, -1, null, null, false, "无法读取共享文件流"));
                } else {
                    out.add(stageStreamToCache(outboxDir, i, name, raw));
                }
            } catch (Exception e) {
                out.add(new StagedItem(name, -1, null, null, false, String.valueOf(e.getMessage())));
            }
        }
        return out;
    }

    private static StagedItem stageStreamToCache(File outboxDir, int idx, String name, InputStream in) {
        OutputStream os = null;
        File tmp = null;
        try {
            outboxDir.mkdirs();
            String safe = name.replaceAll("[\\\\/:*?\"<>|]", "_");
            tmp = new File(outboxDir, System.currentTimeMillis() + "_" + idx + "_" + safe);
            os = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                total += n;
            }
            os.flush();
            return new StagedItem(name, total, null, tmp, true, null);
        } catch (Exception e) {
            if (tmp != null) { try { tmp.delete(); } catch (Exception ignored) {} }
            return new StagedItem(name, -1, null, null, false, String.valueOf(e.getMessage()));
        } finally {
            try { in.close(); } catch (Exception ignored) {}
            try { if (os != null) os.close(); } catch (Exception ignored) {}
        }
    }

    static void shareUris(final Context c, final String id, final List<Uri> uris) {
        // 在调用线程（ShareActivity / MainActivity 尚未销毁前）立刻捕获 FD，避免后台排队期间临时 URI 权限过期
        final List<StagedItem> staged = stageUris(c, uris);
        shareStaged(id, staged);
    }

    static void shareStaged(final String id, final List<StagedItem> items) {
        if (items == null || items.isEmpty()) return;
        new Thread(new Runnable() { public void run() {
            try {
                LinkManager l = lm;
                LinkService s = inst;
                if (l == null || s == null) return;
                LinkManager.Device d = l.device(id);
                if (d == null) return;
                long total = 0;
                for (StagedItem it : items) {
                    if (it.size > 0) total += it.size;
                }
                for (int k = 0; k < items.size(); k++) {
                    final StagedItem it = items.get(k);
                    final String name = it.name;
                    final long size = it.size;
                    try {
                        // 批量发送间隙若连接短暂重连，最多等待 6 秒并主动广播唤醒
                        if (!d.isConnected()) {
                            l.announce();
                            for (int w = 0; w < 12 && !d.isConnected(); w++) {
                                try { Thread.sleep(500); } catch (InterruptedException ignored) { break; }
                            }
                        }
                        InputStream in = it.open();
                        Packet p = new Packet(SHARE).set("filename", name).set("numberOfFiles", items.size()).set("totalPayloadSize", total)
                                .set("lastModified", System.currentTimeMillis()).set("open", false);
                        final int nid = 50000 + (name.hashCode() & 0xFFF);
                        final String dn = d.name;
                        long t0 = System.currentTimeMillis();
                        boolean ok = Payloads.send(l, d, p, in, size, new Payloads.Progress() {
                            public void update(long done, long t) { s.progressNotif(nid, "发送 " + name + " → " + dn, done, t); }
                        });
                        long ms = Math.max(1, System.currentTimeMillis() - t0);
                        s.getSystemService(NotificationManager.class).cancel(nid);
                        String detail = ok ? ("发往 " + d.name + "（" + human(size) + "，" + human(size * 1000 / ms) + "/s）") : ("发往 " + d.name + " 失败");
                        s.log("发送 " + name + " → " + d.name + "：" + (ok ? "完成" : "失败"));
                        s.notifyMsg(52000 + (name.hashCode() & 0xFF), (ok ? "✓ 已发送 " : "✗ 发送失败：") + name, detail, null);
                    } catch (Exception e) {
                        s.log("发送 " + name + " 失败：" + e.getMessage());
                        s.notifyMsg(52000 + (name.hashCode() & 0xFF), "✗ 发送失败：" + name, String.valueOf(e.getMessage()), null);
                    } finally {
                        it.closeQuietly();
                    }
                }
            } finally {
                for (StagedItem it : items) it.closeQuietly();
            }
        } }).start();
    }

    private void progressNotif(int id, String title, long done, long total) {
        int pct = total > 0 ? (int) (done * 100 / total) : 0;
        Notification n = new Notification.Builder(this, CH_FILE).setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title).setContentText(human(done) + " / " + human(total))
                .setProgress(100, pct, total <= 0).setOngoing(done < total).setOnlyAlertOnce(true).build();
        getSystemService(NotificationManager.class).notify(id, n);
    }

    // ---------- 找手机 ----------

    private void startRing(String from) {
        log(from + " 在找这台设备，响铃");
        main.post(new Runnable() { public void run() {
            try {
                stopRingInternal();
                AudioManager am = getSystemService(AudioManager.class);
                savedAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM);
                am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
                Uri u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
                if (u == null) u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
                ring = new MediaPlayer();
                ring.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
                ring.setDataSource(LinkService.this, u);
                ring.setLooping(true);
                ring.prepare();
                ring.start();
                main.postDelayed(new Runnable() { public void run() { stopRingInternal(); } }, 60000);
            } catch (Exception e) { log("响铃失败：" + e.getMessage()); }
        } });
        Intent full = new Intent(this, FindPhoneActivity.class).putExtra("from", from)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 9, full, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CH_FIND).setSmallIcon(statIcon(this))
                .setContentTitle("✨ " + from + " 在找这台设备").setContentText("点这里或点「找到了」停止响铃")
                .setCategory(Notification.CATEGORY_ALARM).setFullScreenIntent(pi, true).setContentIntent(pi)
                .addAction(new Notification.Action.Builder(null, "找到了", svc(A_STOPRING, "x", 3)).build())
                .setOngoing(true).build();
        getSystemService(NotificationManager.class).notify(42, n);
    }

    static void stopRing() {
        final LinkService s = inst;
        if (s == null) return;
        s.main.post(new Runnable() { public void run() { s.stopRingInternal(); } });
    }

    private void stopRingInternal() {
        if (ring != null) { try { ring.stop(); ring.release(); } catch (Exception ignored) {} ring = null; }
        if (savedAlarmVol >= 0) {
            try { getSystemService(AudioManager.class).setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVol, 0); } catch (Exception ignored) {}
            savedAlarmVol = -1;
        }
        getSystemService(NotificationManager.class).cancel(42);
    }

    // ---------- 电量 ----------

    private final BroadcastReceiver batteryRx = new BroadcastReceiver() {
        public void onReceive(Context c, Intent i) {
            int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int pct = level < 0 ? -1 : level * 100 / Math.max(1, scale);
            boolean ch = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
            if (pct == batLevel && ch == batCharging) return;
            batLevel = pct; batCharging = ch;
            final Packet p = batteryPacket();
            new Thread(new Runnable() { public void run() {
                LinkManager l = lm;
                if (l != null) for (LinkManager.Device d : l.devices())
                    if (d.isPaired() && d.isConnected() && d.supports(BATTERY)) d.send(p);
            } }).start();
        }
    };

    private Packet batteryPacket() {
        return new Packet(BATTERY).set("currentCharge", batLevel).set("isCharging", batCharging)
                .set("thresholdEvent", batLevel >= 0 && batLevel <= 15 && !batCharging ? 1 : 0);
    }

    // ---------- 群星聊天 ----------

    static Packet chatPacket(ChatStore.Msg m) {
        return new Packet(CHAT).set("msgId", m.id).set("text", m.text).set("ts", m.ts).set("fromName", m.fromName);
    }

    static void sendChat(final String text) {
        new Thread(new Runnable() { public void run() {
            LinkManager l = lm;
            ChatStore cs = chat;
            LinkService s = inst;
            if (l == null || cs == null) return;
            List<String> to = new ArrayList<String>();
            for (LinkManager.Device d : l.devices()) if (d.isPaired() && (!d.isConnected() || d.supports(CHAT))) to.add(d.id);
            ChatStore.Msg m = cs.addOutgoing(l.identity().deviceId, l.identity().name, text, to);
            int n = 0;
            for (LinkManager.Device d : l.devices())
                if (d.isPaired() && d.isConnected() && d.supports(CHAT) && d.send(chatPacket(m))) n++;
            if (s != null) { s.log("聊天 → " + n + " 台在线（其余上线后补发）：" + preview(text)); s.notifyChat(); }
        } }).start();
    }

    private void notifyChat() { Runnable r = chatListener; if (r != null) main.post(r); }

    // ---------- 小工具 ----------

    private void showClipBanner(String title, String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        // 先取消旧横幅再发新横幅，确保 ColorOS / Android 每次都以顶部悬浮横幅滑出而不是静默更新
        nm.cancel(43);
        Intent recopy = new Intent(this, LinkService.class).setAction(A_RECOPY).putExtra("text", text);
        PendingIntent piRecopy = PendingIntent.getService(this, 4301, recopy,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, CH_MSG)
                .setSmallIcon(statIcon(this))
                .setContentTitle("📋 " + title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setPriority(Notification.PRIORITY_HIGH)
                .setOnlyAlertOnce(false)
                .setAutoCancel(true)
                .setContentIntent(piRecopy)
                .addAction(new Notification.Action.Builder(null, "重新复制", piRecopy).build());
        String trim = text == null ? "" : text.trim();
        if (trim.startsWith("http://") || trim.startsWith("https://")) {
            Intent openUrl = new Intent(Intent.ACTION_VIEW, Uri.parse(trim)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent piUrl = PendingIntent.getActivity(this, 4302, openUrl,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(new Notification.Action.Builder(null, "打开链接", piUrl).build());
        }
        nm.notify(43, b.build());
    }

    // ---------- 状态栏常驻快捷分享通知（实时显示每台在线设备） ----------

    private Notification buildStatusNotif() {
        LinkManager l = lm;
        List<String> lines = new ArrayList<String>();
        if (l != null) {
            for (LinkManager.Device d : l.devices()) {
                if (d.isPaired() && d.isConnected()) {
                    String icon = "tablet".equals(d.type) ? "📟" : ("phone".equals(d.type) ? "📱" : "💻");
                    String bat = BATTERY_OF.get(d.id);
                    lines.add(icon + " " + d.name + " · 在线" + (bat != null ? " " + bat : ""));
                }
            }
        }
        String title = lines.isEmpty() ? "✦ 群星 · 等待设备连接" : ("✦ 群星 · " + lines.size() + " 台设备在线");
        String summary = lines.isEmpty() ? "点击打开群星或等待附近设备上线" : lines.get(0) + (lines.size() > 1 ? " 等 " + lines.size() + " 台" : "");
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) big.append('\n');
            big.append(lines.get(i));
        }
        if (lines.isEmpty()) big.append("正在局域网 / Tailscale 寻找已配对设备");

        Intent shareIn = new Intent(this, ShareActivity.class)
                .setAction("com.starry.link.ACTION_QUICK_SHARE")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent piShare = PendingIntent.getActivity(this, 101, shareIn,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new Notification.Builder(this, CH_SVC)
                .setSmallIcon(statIcon(this))
                .setContentTitle(title)
                .setContentText(summary)
                .setStyle(new Notification.BigTextStyle().bigText(big.toString()))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(piShare)
                .addAction(new Notification.Action.Builder(null, "发文件/文字", piShare).build())
                .addAction(new Notification.Action.Builder(null, "打开群星", openApp()).build())
                .build();
    }

    private void updateStatusNotif() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(1, buildStatusNotif());
    }

    private void notifyMsg(int id, String title, String text, PendingIntent pi) {
        Notification.Builder b = new Notification.Builder(this, CH_MSG).setSmallIcon(statIcon(this))
                .setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(true);
        if (pi != null) b.setContentIntent(pi);
        getSystemService(NotificationManager.class).notify(id, b.build());
    }

    static String human(long b) {
        if (b < 0) return "?";
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", b / 1048576.0);
        return String.format(Locale.US, "%.2f GB", b / 1073741824.0);
    }

    private static String preview(String s) { s = s.replace('\n', ' '); return s.length() > 30 ? s.substring(0, 30) + "…" : s; }

    private static int notifId(String id) { return 1000 + (id.hashCode() & 0xFFFF) * 2; }

    private void cancel(String id) { getSystemService(NotificationManager.class).cancel(notifId(id)); }

    private PendingIntent svc(String action, String id, int req) {
        Intent i = new Intent(this, LinkService.class).setAction(action).putExtra("id", id);
        return PendingIntent.getService(this, req * 100000 + (id.hashCode() & 0xFFFF), i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private PendingIntent openApp() {
        return PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void notifyUi() { Runnable r = uiListener; if (r != null) main.post(r); }

    void uiChanged() { notifyUi(); }

    /** 蓝牙看到一颗新星 → 链接内核广播一次（多半回到了同一个局域网，马上连上） */
    void bleSaw(Shine.Peer p) {
        log("蓝牙发现 " + p.name + "（" + Shine.typeLabel(p.type) + "，" + p.rssi + " dBm）");
        final LinkManager l = lm;
        if (l != null) new Thread(new Runnable() { public void run() { l.announce(); } }).start();
    }

    /** 蓝牙解出 v2 加密广播里的 IP + 端口 → 直接走 TCP/TLS 建连（绕过校园网广播隔离） */
    void bleSawEncrypted(String ip, int port, String shortId, int rssi) {
        log("蓝牙加密发现 " + ip + ":" + port + "（id=" + shortId + "，" + rssi + " dBm），尝试直连");
        final LinkManager l = lm;
        if (l != null) l.dialDirect(ip, port);
    }

    // ---------- 无线调试通知栏 6 位验证码配对（Shizuku 同款交互） ----------
    private android.net.nsd.NsdManager nsdMgr;
    private android.net.nsd.NsdManager.DiscoveryListener wadbNsdListener;
    private volatile int wadbPairingPort = 0;

    private void startWadbPairingNotif() {
        wadbPairingPort = 0;
        startWadbNsd();
        showWadbPairingNotification("点「输入 6 位配对码」直接回复，无需离开无线调试界面");
    }

    private void startWadbNsd() {
        stopWadbNsd();
        try {
            nsdMgr = (android.net.nsd.NsdManager) getSystemService(Context.NSD_SERVICE);
            if (nsdMgr == null) return;
            wadbNsdListener = new android.net.nsd.NsdManager.DiscoveryListener() {
                public void onDiscoveryStarted(String t) {}
                public void onServiceFound(android.net.nsd.NsdServiceInfo info) {
                    try {
                        nsdMgr.resolveService(info, new android.net.nsd.NsdManager.ResolveListener() {
                            public void onResolveFailed(android.net.nsd.NsdServiceInfo s, int err) {}
                            public void onServiceResolved(android.net.nsd.NsdServiceInfo s) {
                                int p = s.getPort();
                                if (p > 0) {
                                    wadbPairingPort = p;
                                    log("检测到本机无线调试配对端口：" + p);
                                    showWadbPairingNotification("已发现配对端口 " + p + "，点「输入 6 位配对码」直接输入即可");
                                }
                            }
                        });
                    } catch (Exception ignored) {}
                }
                public void onServiceLost(android.net.nsd.NsdServiceInfo info) {}
                public void onDiscoveryStopped(String t) {}
                public void onStartDiscoveryFailed(String t, int err) { stopWadbNsd(); }
                public void onStopDiscoveryFailed(String t, int err) {}
            };
            nsdMgr.discoverServices("_adb-tls-pairing._tcp.", android.net.nsd.NsdManager.PROTOCOL_DNS_SD, wadbNsdListener);
        } catch (Exception e) {
            log("监听无线调试配对端口失败：" + e.getMessage());
        }
    }

    private void stopWadbNsd() {
        try {
            if (nsdMgr != null && wadbNsdListener != null) nsdMgr.stopServiceDiscovery(wadbNsdListener);
        } catch (Exception ignored) {}
        wadbNsdListener = null;
    }

    private void showWadbPairingNotification(String text) {
        android.app.RemoteInput ri = new android.app.RemoteInput.Builder("wadb_code")
                .setLabel("输入 6 位无线调试配对码（如 123456）")
                .build();
        Intent replyIntent = new Intent(this, LinkService.class).setAction(A_WADB_CODE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        PendingIntent pi = PendingIntent.getService(this, 7701, replyIntent, flags);
        Notification.Action act = new Notification.Action.Builder(null, "输入 6 位配对码", pi)
                .addRemoteInput(ri)
                .build();
        Notification n = new Notification.Builder(this, CH_PAIR)
                .setSmallIcon(statIcon(this))
                .setContentTitle("群星 · 无线调试配对")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(false)
                .setAutoCancel(false)
                .addAction(act)
                .build();
        try { getSystemService(NotificationManager.class).notify(7701, n); } catch (SecurityException ignored) {}
    }

    private void handleWadbCodeInput(final String raw) {
        final String code = raw.replaceAll("[^0-9]", "");
        if (code.length() != 6) {
            showWadbPairingNotification("配对码必须是 6 位数字（你输入了「" + raw + "」），请重新输入");
            return;
        }
        stopWadbNsd();
        final String ip = com.starry.link.core.BleCrypto.pickLanIp(LinkManager.localAddrs());
        final int port = wadbPairingPort;
        showWadbPairingNotification("已收到配对码 " + code + "，正在通知已配对电脑执行无线 ADB 配对与授权…");
        new Thread(new Runnable() {
            public void run() {
                LinkManager l = lm;
                int sent = 0;
                if (l != null) {
                    Packet pkt = new Packet(WADB_PAIR).set("code", code).set("ip", ip == null ? "" : ip).set("port", port);
                    for (LinkManager.Device d : l.devices()) {
                        if (d.isPaired() && d.isConnected() && d.send(pkt)) sent++;
                    }
                }
                if (sent > 0) {
                    log("已把无线调试配对码发给 " + sent + " 台电脑（" + (ip == null ? "?" : ip) + ":" + port + "）");
                } else {
                    log("无线调试配对码提交失败：当前没有在线的已配对群星电脑");
                    showWadbPairingNotification("还没连上群星电脑：请先在向导最后一步配对电脑，再输入 6 位配对码");
                }
            }
        }, "starry-wadb-pair").start();
    }
}

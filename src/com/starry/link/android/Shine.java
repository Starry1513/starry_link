package com.starry.link.android;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import com.starry.link.core.BleCrypto;
import com.starry.link.core.LinkManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 群星闪耀（蓝牙模块，原 com.starry.shine，现在内嵌在群星链接里，由 LinkService 带着跑）。
 * 一边 BLE 广播"我在这"，一边扫描别的群星设备；一颗星第一次出现在身边（或离开 15 分钟后再回来）→ 通知「群星闪耀 ✨」，
 * 顺便让链接内核广播一次（附近来了星 = 多半回到了同一个局域网，马上去连）。
 *
 * 广播格式（v1，和电脑端 starry_shine.py 相同）：厂商数据，厂商 ID 0xFFFF
 *   "STAR" | 版本 1 | 类型(1 手机 2 平板 3 电脑 4 Mac) | 4 字节 id | 名字 UTF-8 ≤12 字节
 */
public class Shine {
    static final String TAG = "StarryShine", CH_SHINE = "shine";
    static final int COMPANY_ID = 0xFFFF, MAX_NAME_BYTES = 12, DEFAULT_RSSI = -85;
    static final byte[] MAGIC = {'S', 'T', 'A', 'R'};
    static final long GONE_MS = 15 * 60 * 1000L;
    static final long ROTATE_MS = 60 * 1000L;
    static final long V2_THROTTLE_MS = 15 * 1000L;

    public static final class Peer {
        public int type, rssi;
        public String id, name;
        public long firstSeen, lastSeen;
    }

    /** 附近的星（给界面看） */
    static final Map<String, Peer> PEERS = Collections.synchronizedMap(new LinkedHashMap<String, Peer>());
    static volatile String status = "蓝牙模块未启动";
    static volatile boolean on;

    private final LinkService svc;
    private final Handler h = new Handler(Looper.getMainLooper());
    private BluetoothAdapter adapter;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothLeScanner scanner;
    private boolean advertising, scanning, started, encryptedAdv;
    private String selfId, selfId2;
    private int nameLimit = MAX_NAME_BYTES;
    private final Map<String, Long> v2Seen = Collections.synchronizedMap(new HashMap<String, Long>());

    Shine(LinkService s) { svc = s; }

    static boolean enabled(Context c) { return LinkService.prefs(c).getBoolean("ble", true); }
    static int rssiThreshold(Context c) { return LinkService.prefs(c).getInt("rssi", DEFAULT_RSSI); }

    static String[] permissions() {
        List<String> l = new ArrayList<String>();
        if (Build.VERSION.SDK_INT >= 31) {
            l.add(Manifest.permission.BLUETOOTH_SCAN);
            l.add(Manifest.permission.BLUETOOTH_ADVERTISE);
            l.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else l.add(Manifest.permission.ACCESS_FINE_LOCATION);
        return l.toArray(new String[0]);
    }

    static boolean hasPermissions(Context c) {
        for (String p : permissions()) if (c.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    void start() {
        if (started) return;
        started = true;
        NotificationManager nm = svc.getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CH_SHINE, "群星闪耀", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("附近出现其他群星设备时提醒");
        nm.createNotificationChannel(ch);
        BluetoothManager bm = (BluetoothManager) svc.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm == null ? null : bm.getAdapter();
        try { svc.registerReceiver(btRx, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)); } catch (Exception ignored) {}
        h.postDelayed(sweeper, 60_000);
        restart();
    }

    void stop() {
        h.removeCallbacksAndMessages(null);
        stopBle();
        try { svc.unregisterReceiver(btRx); } catch (Exception ignored) {}
        started = false;
        on = false;
        set("蓝牙模块已关闭");
    }

    void restart() {
        stopBle();
        if (!enabled(svc)) { set("蓝牙模块已关闭"); return; }
        if (!hasPermissions(svc)) { set("缺蓝牙权限：在 App 里点一下「打开蓝牙发现」授权"); return; }
        if (adapter == null) { set("这台设备没有蓝牙"); return; }
        if (!adapter.isEnabled()) { set("蓝牙没开，打开后自动恢复"); return; }
        startAdvertising();
        startScanning();
    }

    /** 网络 IP / TCP 端口 / 共享密钥更新时，仅刷新广播负载（轮换 Nonce 防追踪） */
    void refreshAdvertising() {
        h.post(new Runnable() {
            public void run() {
                if (!started || !enabled(svc) || !hasPermissions(svc) || adapter == null || !adapter.isEnabled()) return;
                stopAdvertisingOnly();
                startAdvertising();
            }
        });
    }

    @SuppressWarnings("MissingPermission")
    private void stopAdvertisingOnly() {
        try { if (advertiser != null) advertiser.stopAdvertising(advCb); } catch (Exception ignored) {}
        advertising = false;
    }

    private String sharedSecret() {
        String s = svc.getSharedPreferences("hub", Context.MODE_PRIVATE).getString("secret", "");
        return s == null ? "" : s.trim();
    }

    @SuppressWarnings("MissingPermission")
    private void startAdvertising() {
        try {
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) { set("不支持 BLE 广播（只能发现别人）"); return; }
            byte[] id = makeId(androidId());
            selfId = hex(id);
            selfId2 = BleCrypto.hex(new byte[]{id[0], id[1]});

            byte[] payload = null;
            encryptedAdv = false;
            String secret = sharedSecret();
            LinkManager l = LinkService.lm;
            int port = l != null ? l.tcpPort : 0;
            if (!secret.isEmpty() && port > 0) {
                String lanIp = BleCrypto.pickLanIp(LinkManager.localAddrs());
                if (lanIp != null) {
                    payload = BleCrypto.encodeV2(secret, lanIp, port, new byte[]{id[0], id[1]});
                    encryptedAdv = true;
                }
            }
            if (payload == null) {
                payload = encode(type(), id, shortName());
            }

            AdvertiseSettings st = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                    .setConnectable(false).setTimeout(0).build();
            AdvertiseData data = new AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
                    .addManufacturerData(COMPANY_ID, payload).build();
            advertiser.startAdvertising(st, data, advCb);
        } catch (Exception e) {
            Log.e(TAG, "广播失败", e);
            set("广播失败：" + e.getMessage());
        }
    }

    private final AdvertiseCallback advCb = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings s) { advertising = true; set(summary()); }
        @Override public void onStartFailure(int code) {
            advertising = false;
            if (code == ADVERTISE_FAILED_DATA_TOO_LARGE && nameLimit > 0) {
                nameLimit = Math.max(0, nameLimit - 4);
                h.post(new Runnable() { public void run() { startAdvertising(); } });
                return;
            }
            if (code == ADVERTISE_FAILED_ALREADY_STARTED) { advertising = true; return; }
            set("广播启动失败，错误码 " + code);
        }
    };

    @SuppressWarnings("MissingPermission")
    private void startScanning() {
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) { set("拿不到 BLE 扫描器"); return; }
            List<ScanFilter> f = new ArrayList<ScanFilter>();
            // 仅按厂商 ID 0xFFFF 过滤，同时兼容 v2 加密广播("S2")与旧版 v1 明文("STAR")
            f.add(new ScanFilter.Builder().setManufacturerData(COMPANY_ID, new byte[0]).build());
            ScanSettings st = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES).build();
            scanner.startScan(f, st, scanCb);
            scanning = true;
            set(summary());
        } catch (Exception e) {
            Log.e(TAG, "扫描失败", e);
            set("扫描失败：" + e.getMessage());
        }
    }

    private final ScanCallback scanCb = new ScanCallback() {
        @Override public void onScanResult(int t, ScanResult r) { handle(r); }
        @Override public void onBatchScanResults(List<ScanResult> rs) { for (ScanResult r : rs) handle(r); }
        @Override public void onScanFailed(int code) { scanning = false; set("扫描失败，错误码 " + code + "（等半分钟再试）"); }
    };

    @SuppressWarnings("MissingPermission")
    private void stopBle() {
        try { if (advertiser != null) advertiser.stopAdvertising(advCb); } catch (Exception ignored) {}
        try { if (scanner != null && scanning) scanner.stopScan(scanCb); } catch (Exception ignored) {}
        advertising = scanning = false;
        on = false;
    }

    private void handle(ScanResult r) {
        ScanRecord rec = r.getScanRecord();
        if (rec == null) return;
        byte[] raw = rec.getManufacturerSpecificData(COMPANY_ID);
        if (raw == null || raw.length == 0) return;
        if (r.getRssi() < rssiThreshold(svc)) return;
        long now = System.currentTimeMillis();

        // 优先解 v2 加密广播（24 字节 "S2"）
        String secret = sharedSecret();
        if (!secret.isEmpty()) {
            BleCrypto.PacketV2 v2 = BleCrypto.decodeV2(secret, raw);
            if (v2 != null) {
                if (v2.id.equals(selfId2)) return;
                String k = v2.id + ":" + v2.ip + ":" + v2.port;
                Long last = v2Seen.get(k);
                if (last == null || now - last >= V2_THROTTLE_MS) {
                    v2Seen.put(k, now);
                    svc.bleSawEncrypted(v2.ip, v2.port, v2.id, r.getRssi());
                }
                return;
            }
        }

        Peer p = decode(raw);
        if (p == null || p.id.equals(selfId)) return;
        boolean fresh;
        synchronized (PEERS) {
            Peer old = PEERS.get(p.id);
            fresh = old == null || now - old.lastSeen > GONE_MS;
            p.firstSeen = fresh ? now : old.firstSeen;
            p.lastSeen = now;
            p.rssi = r.getRssi();
            PEERS.put(p.id, p);
        }
        if (fresh) {
            shine(p);
            svc.bleSaw(p);
            set(summary());
        } else svc.uiChanged();
    }

    private void shine(Peer p) {
        Log.i(TAG, "发现 " + p.name + " " + p.id + " rssi=" + p.rssi);
        if (!LinkService.prefs(svc).getBoolean("bleNotify", true)) return;
        Intent i = new Intent(svc, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Notification n = new Notification.Builder(svc, CH_SHINE).setSmallIcon(LinkService.statIcon(svc))
                .setContentTitle("群星闪耀 ✨").setContentText(p.name + "（" + typeLabel(p.type) + "）就在附近")
                .setContentIntent(PendingIntent.getActivity(svc, 7, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setAutoCancel(true).setCategory(Notification.CATEGORY_SOCIAL).build();
        try { svc.getSystemService(NotificationManager.class).notify(0x5000 + (p.id.hashCode() & 0xFFF), n); }
        catch (SecurityException ignored) {}
    }

    private final Runnable sweeper = new Runnable() {
        public void run() {
            long now = System.currentTimeMillis();
            synchronized (PEERS) {
                Iterator<Peer> it = PEERS.values().iterator();
                while (it.hasNext()) if (now - it.next().lastSeen > GONE_MS) it.remove();
            }
            // 每 60 秒轮换一次 v2 加密广播的动态 Nonce（顺便刷新变化后的局域网 IP）
            if (advertising && !sharedSecret().isEmpty()) {
                stopAdvertisingOnly();
                startAdvertising();
            }
            set(summary());
            h.postDelayed(this, ROTATE_MS);
        }
    };

    private final BroadcastReceiver btRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int s = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            if (s == BluetoothAdapter.STATE_ON) h.postDelayed(new Runnable() { public void run() { restart(); } }, 1500);
            else if (s == BluetoothAdapter.STATE_OFF) { stopBle(); set("蓝牙没开，打开后自动恢复"); }
        }
    };

    private String summary() {
        int n = PEERS.size();
        String advTxt = advertising ? (encryptedAdv ? "v2加密广播中" : "广播中") : "未广播";
        String me = advTxt + " · " + (scanning ? "扫描中" : "未扫描");
        return n == 0 ? me + " · 附近还没有星" : me + " · 附近 " + n + " 颗星";
    }

    private void set(String s) { status = s; on = advertising || scanning; svc.uiChanged(); }

    // ---------- 工具 ----------
    private String androidId() {
        String id = Settings.Secure.getString(svc.getContentResolver(), Settings.Secure.ANDROID_ID);
        return id == null ? Build.MODEL : id;
    }
    private int type() { return svc.getResources().getConfiguration().smallestScreenWidthDp >= 600 ? 2 : 1; }

    /** 广播里的短名字：用户单独设的 > 链接名去掉"群星·" > 系统名；按字节截断 */
    private String shortName() {
        String n = LinkService.prefs(svc).getString("bleName", "");
        if (n == null || n.trim().isEmpty()) {
            n = LinkService.prefs(svc).getString("name", "");
            if (n == null || n.trim().isEmpty()) n = Settings.Global.getString(svc.getContentResolver(), "device_name");
            if (n == null) n = Build.MODEL;
            n = n.replace("群星·", "");
        }
        return new String(truncate(n.trim(), nameLimit), StandardCharsets.UTF_8);
    }

    static byte[] encode(int type, byte[] id4, String name) {
        byte[] nb = truncate(name == null ? "" : name, MAX_NAME_BYTES);
        byte[] out = new byte[10 + nb.length];
        System.arraycopy(MAGIC, 0, out, 0, 4);
        out[4] = 1;
        out[5] = (byte) type;
        System.arraycopy(id4, 0, out, 6, 4);
        System.arraycopy(nb, 0, out, 10, nb.length);
        return out;
    }

    static Peer decode(byte[] d) {
        if (d == null || d.length < 10) return null;
        for (int i = 0; i < 4; i++) if (d[i] != MAGIC[i]) return null;
        if (d[4] < 1) return null;
        Peer p = new Peer();
        p.type = d[5] & 0xFF;
        p.id = hex(Arrays.copyOfRange(d, 6, 10));
        p.name = new String(d, 10, d.length - 10, StandardCharsets.UTF_8).trim();
        if (p.name.isEmpty()) p.name = "星 " + p.id.substring(0, 4);
        return p;
    }

    static byte[] makeId(String seed) {
        try { return Arrays.copyOf(MessageDigest.getInstance("SHA-256").digest(("starry:" + seed).getBytes(StandardCharsets.UTF_8)), 4); }
        catch (Exception e) { return new byte[]{1, 2, 3, 4}; }
    }

    static String hex(byte[] b) { StringBuilder sb = new StringBuilder(); for (byte x : b) sb.append(String.format("%02x", x & 0xFF)); return sb.toString(); }

    static String typeLabel(int t) {
        switch (t) { case 1: return "手机"; case 2: return "平板"; case 3: return "电脑"; case 4: return "Mac"; case 5: return "手表"; case 6: return "车机"; default: return "设备"; }
    }

    static byte[] truncate(String s, int max) {
        byte[] all = s.getBytes(StandardCharsets.UTF_8);
        if (all.length <= max) return all;
        int end = max;
        while (end > 0 && (all[end] & 0xC0) == 0x80) end--;
        return Arrays.copyOf(all, end);
    }
}

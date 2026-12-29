package com.starry.hub;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Build;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 群星信标（和电脑上的 lib/beacon.js 对应）：
 *   电脑 → 广播 {"t":"starry.who","nonce"}，设备原路回 {"t":"starry.here",id,name,…,"sig"}
 *   sig = HMAC-SHA256(口令, "starry|id|ts|nonce")；每 30 秒还会 POST /api/beacon 报一次电量（body 整体签名）
 * 口令 = 群星 config.json 里的 beacon.secret。不用手填：和电脑在「星链」里配对后，电脑经群星链接（starry.hubcfg）自动发过来。
 */
final class Beacon {
    static final int PORT = 47820;

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("hub", Context.MODE_PRIVATE); }
    static String id(Context c) { return prefs(c).getString("id", ""); }
    static String name(Context c) { return prefs(c).getString("name", Build.MODEL); }
    static String secret(Context c) { return prefs(c).getString("secret", ""); }
    /** 群星电脑地址，逗号分隔、按顺序试："192.168.0.229:8787,100.79.92.113:8787" */
    static String hubs(Context c) { return prefs(c).getString("hub", ""); }
    static boolean configured(Context c) { return !id(c).isEmpty() && !secret(c).isEmpty(); }

    static JSONObject status(Context c, String nonce) throws Exception {
        String n = nonce == null ? "" : nonce;
        long ts = System.currentTimeMillis();
        JSONObject o = new JSONObject();
        o.put("t", "starry.here").put("v", 1).put("id", id(c)).put("name", name(c))
         .put("model", Build.MODEL).put("brand", Build.BRAND).put("ts", ts).put("nonce", n);
        Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) {
            int lv = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int st = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            if (lv >= 0) o.put("battery", Math.round(lv * 100f / sc));
            o.put("charging", st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL);
        }
        return o;
    }

    static byte[] here(Context c, String nonce) throws Exception {
        JSONObject o = status(c, nonce);
        o.put("sig", hex(hmac(secret(c), ("starry|" + o.getString("id") + "|" + o.getLong("ts") + "|" + o.getString("nonce")).getBytes(StandardCharsets.UTF_8))));
        return o.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 群星地址归一化：支持 https://domain、http://ip:port 或裸 ip:port（兼容旧写法） */
    static String baseUrl(String raw) {
        String s = raw == null ? "" : raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.startsWith("http://") || s.startsWith("https://")) return s;
        return "http://" + s;
    }

    static void post(Context c, String hostPort) throws Exception {
        byte[] body = status(c, "").toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection h = (HttpURLConnection) new URL(baseUrl(hostPort) + "/api/beacon").openConnection();
        h.setConnectTimeout(3000); h.setReadTimeout(4000);
        h.setRequestMethod("POST"); h.setDoOutput(true);
        h.setRequestProperty("Content-Type", "application/json");
        h.setRequestProperty("X-Starry-Sig", hex(hmac(secret(c), body)));
        OutputStream os = h.getOutputStream(); os.write(body); os.close();
        int code = h.getResponseCode();
        h.disconnect();
        if (code != 200) throw new Exception("HTTP " + code);
    }

    static byte[] hmac(String key, byte[] msg) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return m.doFinal(msg);
    }
    static String hex(byte[] r) { StringBuilder sb = new StringBuilder(); for (byte x : r) sb.append(String.format("%02x", x)); return sb.toString(); }

    /** 合进群星（com.starry.link）后：常驻的是群星链接服务（同一个前台通知），信标 UDP 不再单独开服务 */
    static void start(Context c) {
        try { com.starry.link.android.LinkService.start(c, null, null); } catch (Exception ignored) { }
    }
    static final String CFG_ACTION = "com.starry.link.HUBCFG";
}

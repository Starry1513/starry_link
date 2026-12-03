package com.starry.link.android;

import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本机信息报告（starry.report）：电脑面板「设备详情」要看这台手机时，经群星链接发来 starry.report.request，
 * 这里用普通 App 能拿到的系统接口（不需要 adb / root）收集一遍，排成和面板 adb 版一样的「分区 + 行」回过去。
 * 只读：系统、电池、内存存储、屏幕网络、开关、已装应用、今天的使用时长（要先在系统里给「使用情况访问」）。
 */
final class Report {
    static List<Object> build(Context c) {
        List<Object> sec = new ArrayList<Object>();
        // ---- 系统
        List<Object> sys = new ArrayList<Object>();
        String mkt = prop("ro.product.marketname");
        sys.add(row("型号", join(" · ", mkt.isEmpty() || mkt.equals(Build.MODEL) ? "" : mkt, Build.MODEL, Build.BRAND)));
        sys.add(row("安卓", "Android " + Build.VERSION.RELEASE + "（SDK " + Build.VERSION.SDK_INT + "）"));
        sys.add(row("安全补丁", Build.VERSION.SECURITY_PATCH));
        sys.add(row("版本号", Build.DISPLAY));
        sys.add(row("处理器", (Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE) + " · " + Runtime.getRuntime().availableProcessors() + " 核"));
        sys.add(row("已开机", dur(SystemClock.elapsedRealtime() / 1000)));
        sys.add(row("Root", new File("/system/bin/su").exists() || new File("/system/xbin/su").exists() ? "可能有" : "没有"));
        sec.add(section("系统", sys));
        // ---- 电池
        List<Object> bat = new ArrayList<Object>();
        Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) {
            int lv = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int st = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1), pl = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            int t = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1), v = b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1), h = b.getIntExtra(BatteryManager.EXTRA_HEALTH, -1);
            bat.add(row("电量", (lv >= 0 ? Math.round(lv * 100f / sc) : -1) + "%"));
            bat.add(row("状态", st == 2 ? "充电中" : st == 3 ? "放电" : st == 4 ? "未充电" : st == 5 ? "已充满" : "?"));
            bat.add(row("电源", pl == BatteryManager.BATTERY_PLUGGED_AC ? "充电器" : pl == BatteryManager.BATTERY_PLUGGED_USB ? "USB" : pl == BatteryManager.BATTERY_PLUGGED_WIRELESS ? "无线" : "电池"));
            bat.add(row("温度", t >= 0 ? String.format("%.1f°C", t / 10f) : "?"));
            bat.add(row("电压", v > 0 ? String.format("%.2f V", v / 1000f) : "?"));
            bat.add(row("健康", h == 2 ? "良好" : h == 3 ? "过热" : h == 4 ? "损坏" : h == 5 ? "过压" : h == 7 ? "过冷" : "?"));
        }
        BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
        if (bm != null && Build.VERSION.SDK_INT >= 34) { try { int cyc = b == null ? -1 : b.getIntExtra("android.os.extra.CYCLE_COUNT", -1); if (cyc >= 0) bat.add(row("循环次数", cyc + " 次")); } catch (Exception ignored) { } }
        sec.add(section("电池", bat));
        // ---- 存储与内存
        List<Object> mem = new ArrayList<Object>();
        ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo(); am.getMemoryInfo(mi);
        mem.add(row("内存", "可用 " + gb(mi.availMem) + " / 共 " + gb(mi.totalMem)));
        long[] sw = swap();
        mem.add(row("虚拟内存", sw[0] > 0 ? "已用 " + gb(sw[0] - sw[1]) + " / " + gb(sw[0]) : "—"));
        StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
        long tot = fs.getTotalBytes(), free = fs.getAvailableBytes();
        mem.add(row("存储", "已用 " + gb(tot - free) + " / " + gb(tot) + "（" + Math.round((tot - free) * 100.0 / tot) + "%）"));
        PackageManager pm = c.getPackageManager();
        List<ApplicationInfo> apps = pm.getInstalledApplications(0);
        int own = 0; for (ApplicationInfo a : apps) if ((a.flags & ApplicationInfo.FLAG_SYSTEM) == 0) own++;
        mem.add(row("应用", own + " 个自己装的 / 共 " + apps.size()));
        sec.add(section("存储与内存", mem));
        // ---- 屏幕与网络
        List<Object> net = new ArrayList<Object>();
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        net.add(row("分辨率", Math.min(dm.widthPixels, dm.heightPixels) + "x" + Math.max(dm.widthPixels, dm.heightPixels) + " · " + dm.densityDpi + "dpi"));
        int bmode = sysInt(c, Settings.System.SCREEN_BRIGHTNESS_MODE), bri = sysInt(c, Settings.System.SCREEN_BRIGHTNESS), to = sysInt(c, Settings.System.SCREEN_OFF_TIMEOUT);
        net.add(row("亮度", bmode == 1 ? "自动（" + bri + "）" : String.valueOf(bri)));
        net.add(row("自动息屏", to > 0 ? (to / 1000) + " 秒" : "?"));
        String wifi = "关";
        if (glob(c, "wifi_on") != 0) {
            wifi = "开";
            try {
                WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                WifiInfo wi = wm.getConnectionInfo(); int ip = wi.getIpAddress();
                if (ip != 0) wifi += " · " + (ip & 255) + "." + (ip >> 8 & 255) + "." + (ip >> 16 & 255) + "." + (ip >> 24 & 255);
                String ssid = wi.getSSID(); if (ssid != null && !ssid.contains("unknown")) wifi += " · " + ssid.replace("\"", "");
            } catch (Exception ignored) { }
        }
        net.add(row("Wi-Fi", wifi));
        net.add(row("蓝牙", glob(c, "bluetooth_on") != 0 ? "开" : "关"));
        net.add(row("飞行模式", glob(c, "airplane_mode_on") != 0 ? "开" : "关"));
        net.add(row("勿扰", glob(c, "zen_mode") != 0 ? "开" : "关"));
        net.add(row("定位", Settings.Secure.getInt(c.getContentResolver(), "location_mode", 0) != 0 ? "开" : "关"));
        net.add(row("无线调试", glob(c, "adb_wifi_enabled") == 1 ? "开" : "关"));
        net.add(row("自动旋转", sysInt(c, Settings.System.ACCELEROMETER_ROTATION) == 1 ? "开" : "关"));
        sec.add(section("屏幕与网络", net));
        // ---- 今天的使用
        List<Object> use = new ArrayList<Object>();
        if (!usageGranted(c)) {
            use.add(row("今天的使用", "没授权：手机 设置 → 隐私 → 特殊权限 → 使用情况访问 → 群星 打开"));
        } else {
            UsageStatsManager um = (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
            Calendar cal = Calendar.getInstance(); cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0);
            Map<String, UsageStats> m = um.queryAndAggregateUsageStats(cal.getTimeInMillis(), System.currentTimeMillis());
            List<UsageStats> list = new ArrayList<UsageStats>(m.values());
            Collections.sort(list, new Comparator<UsageStats>() { public int compare(UsageStats x, UsageStats y) { return Long.compare(y.getTotalTimeInForeground(), x.getTotalTimeInForeground()); } });
            long total = 0; for (UsageStats u : list) total += u.getTotalTimeInForeground();
            use.add(row("合计", dur(total / 1000)));
            int n = 0;
            for (UsageStats u : list) {
                if (u.getTotalTimeInForeground() < 60000 || n >= 12) break;
                String label = u.getPackageName();
                try { label = pm.getApplicationLabel(pm.getApplicationInfo(u.getPackageName(), 0)).toString(); } catch (Exception ignored) { }
                use.add(row(label, dur(u.getTotalTimeInForeground() / 1000))); n++;
            }
        }
        sec.add(section("今天的使用", use));
        return sec;
    }

    static boolean usageGranted(Context c) {
        try {
            AppOpsManager ao = (AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
            return ao.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.getPackageName()) == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) { return false; }
    }

    private static Map<String, Object> section(String t, List<Object> rows) { Map<String, Object> m = new LinkedHashMap<String, Object>(); m.put("title", t); m.put("rows", rows); return m; }
    private static List<Object> row(String k, String v) { List<Object> r = new ArrayList<Object>(); r.add(k); r.add(v == null ? "" : v); return r; }
    private static String join(String sep, String... xs) { StringBuilder sb = new StringBuilder(); for (String x : xs) if (x != null && !x.isEmpty()) { if (sb.length() > 0) sb.append(sep); sb.append(x); } return sb.toString(); }
    private static int sysInt(Context c, String k) { try { return Settings.System.getInt(c.getContentResolver(), k); } catch (Exception e) { return -1; } }
    private static int glob(Context c, String k) { try { return Settings.Global.getInt(c.getContentResolver(), k); } catch (Exception e) { return 0; } }
    private static String gb(long b) { return String.format("%.1f GB", b / 1073741824.0); }
    private static String dur(long s) { long d = s / 86400, h = s % 86400 / 3600, m = s % 3600 / 60; return d > 0 ? d + " 天 " + h + " 小时" : h > 0 ? h + " 小时 " + m + " 分" : m + " 分钟"; }
    private static String prop(String k) {
        try { java.lang.reflect.Method g = Class.forName("android.os.SystemProperties").getMethod("get", String.class); Object v = g.invoke(null, k); return v == null ? "" : v.toString(); }
        catch (Exception e) { return ""; }
    }
    private static long[] swap() {
        long t = 0, f = 0;
        try { BufferedReader r = new BufferedReader(new FileReader("/proc/meminfo")); String l;
            while ((l = r.readLine()) != null) { if (l.startsWith("SwapTotal:")) t = kb(l); else if (l.startsWith("SwapFree:")) f = kb(l); } r.close(); }
        catch (Exception ignored) { }
        return new long[] { t, f };
    }
    private static long kb(String l) { return Long.parseLong(l.replaceAll("[^0-9]", "")) * 1024; }
}

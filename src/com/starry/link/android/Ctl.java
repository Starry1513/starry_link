package com.starry.link.android;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.starry.link.core.Json;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 星链控制（原 Play Trigger 控制，搬进群星）：无障碍服务，读屏幕控件、按文字点、输入、返回 / 主屏、滑动、截屏、打开 App。
 *  两条路进来：① 星链包 starry.ctl.request（已配对的群星电脑，局域网 / Tailscale 都行，不用 adb）
 *            ② adb：本机抽象套接字 starry_ctl（电脑 adb forward 过来；只认 shell / root 的连接），一行 JSON 进一行 JSON 出 */
public class Ctl extends AccessibilityService {
    static final String REQ = "starry.ctl.request", RES = "starry.ctl", SOCK = "starry_ctl";
    static volatile Ctl inst;
    private LocalServerSocket server;

    static boolean on() { return inst != null; }

    /** 自愈：系统杀过两次的无障碍服务会被标成「崩溃」不再绑定。有 WRITE_SECURE_SETTINGS（电脑 adb 授过一次）就把设置重写一遍，系统会重新绑定。 */
    static void heal(android.content.Context c) {
        if (inst != null) return;
        try {
            if (c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
            android.content.ContentResolver cr = c.getContentResolver();
            String me = c.getPackageName() + "/" + Ctl.class.getName();
            String cur = android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur == null || !cur.contains(me)) return;   // 用户自己关掉的：不动
            StringBuilder rest = new StringBuilder();
            for (String x : cur.split(":")) if (!x.isEmpty() && !x.equals(me)) { if (rest.length() > 0) rest.append(':'); rest.append(x); }
            android.provider.Settings.Secure.putString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, rest.toString());
            Thread.sleep(800);
            android.provider.Settings.Secure.putString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, rest.length() > 0 ? rest + ":" + me : me);
        } catch (Exception ignored) { }
    }

    @Override protected void onServiceConnected() {
        inst = this;
        new Thread(new Runnable() { public void run() { serve(); } }, "starry-ctl").start();
        new Thread(new Runnable() { public void run() { acceptVd(); } }, "starry-vd-up").start();
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) { }
    @Override public void onInterrupt() { }
    @Override public void onDestroy() { inst = null; try { if (server != null) server.close(); } catch (Exception e) { } super.onDestroy(); }
    @Override public boolean onUnbind(Intent i) { inst = null; try { if (server != null) server.close(); } catch (Exception e) { } return super.onUnbind(i); }

    // ---------- adb 入口 ----------
    private void serve() {
        try { server = new LocalServerSocket(SOCK); } catch (Exception e) { return; }
        while (inst == this) {
            final LocalSocket s;
            try { s = server.accept(); } catch (Exception e) { break; }
            new Thread(new Runnable() { public void run() { client(s); } }, "starry-ctl-c").start();
        }
    }
    private void client(LocalSocket s) {
        try {
            int uid = s.getPeerCredentials().getUid();
            OutputStream out = s.getOutputStream();
            if (uid != 0 && uid != 2000 && uid != android.os.Process.myUid()) { out.write("{\"ok\":false,\"error\":\"只接受 adb\"}\n".getBytes(StandardCharsets.UTF_8)); return; }
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String line = in.readLine();
            Map<String, Object> req = line == null ? new LinkedHashMap<String, Object>() : Json.parseObject(line);
            Object a = req.get("args");
            @SuppressWarnings("unchecked") Map<String, Object> args = a instanceof Map ? (Map<String, Object>) a : new LinkedHashMap<String, Object>();
            out.write((Json.stringify(run(Json.asString(req.get("op"), ""), args)) + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception e) {
        } finally { try { s.close(); } catch (Exception e) { } }
    }

    /** 两个入口共用：返回 {ok:true, result} / {ok:false, error} */
    static Map<String, Object> run(String op, Map<String, Object> a) {
        Map<String, Object> r = new LinkedHashMap<String, Object>();
        Ctl c = inst;
        try {
            if (c == null) throw new IllegalStateException("off：手机上没打开「群星 · 星链控制」无障碍服务");
            r.put("result", c.exec(op, a)); r.put("ok", true);
        } catch (Exception e) { r.put("ok", false); r.put("error", e.getMessage() == null ? String.valueOf(e) : e.getMessage()); }
        return r;
    }

    // ---------- 后台屏（Vd 守护进程建的虚拟屏） ----------
    private static final ThreadLocal<Integer> DISP = new ThreadLocal<Integer>();
    private int disp() { Integer d = DISP.get(); return d == null ? -1 : d; }

    // 后台屏守护进程（root）主动连过来的那条连接；SELinux 不让 App 去连 root 的套接字，只能反过来
    private static final Object VD_LOCK = new Object();
    private static LocalSocket vdSock; private static BufferedReader vdIn; private static OutputStream vdOut;
    private static volatile int vdDisplay = -1;
    private void acceptVd() {
        LocalServerSocket ss;
        try { ss = new LocalServerSocket(Vd.UP); } catch (Exception e) { return; }
        while (inst == this) {
            try {
                LocalSocket s = ss.accept();
                int uid = s.getPeerCredentials().getUid();
                if (uid != 0 && uid != 1000) { s.close(); continue; }
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String hello = in.readLine();
                if (hello == null || !hello.startsWith("HELLO ")) { s.close(); continue; }
                synchronized (VD_LOCK) { try { if (vdSock != null) vdSock.close(); } catch (Exception e) { } vdSock = s; vdIn = in; vdOut = s.getOutputStream(); vdDisplay = Integer.parseInt(hello.substring(6).trim()); }
            } catch (Exception e) { if (inst != this) break; }
        }
        try { ss.close(); } catch (Exception e) { }
    }
    /** 和后台屏守护进程说一句话 */
    static Map<String, Object> vdCall(Map<String, Object> q) throws Exception {
        synchronized (VD_LOCK) {
            if (vdSock == null) throw new IllegalStateException("后台屏没起来");
            try {
                vdSock.setSoTimeout(15000);
                vdOut.write((Json.stringify(q) + "\n").getBytes(StandardCharsets.UTF_8)); vdOut.flush();
                String line = vdIn.readLine();
                if (line == null) throw new java.io.IOException("断了");
                return Json.parseObject(line);
            } catch (java.io.IOException e) {
                try { vdSock.close(); } catch (Exception x) { } vdSock = null; vdDisplay = -1;
                throw new IllegalStateException("后台屏没起来（连接断了）");
            }
        }
    }
    private Object vd(String op, Map<String, Object> a) throws Exception {
        Map<String, Object> q = new LinkedHashMap<String, Object>(a); q.put("op", op);
        Map<String, Object> r = vdCall(q);
        if (!Json.asBool(r.get("ok"), false)) throw new IllegalStateException(Json.asString(r.get("error"), "后台屏出错"));
        return r.get("result");
    }
    /** 确保后台屏开着（没开就用 root 起守护进程），返回 displayId */
    private int vdEnsure() throws Exception {
        try { Object i = vd("info", new LinkedHashMap<String, Object>()); return (int) Json.asLong(((Map<?, ?>) i).get("display"), -1); } catch (Exception ignored) { }
        if (Build.VERSION.SDK_INT < 30) throw new IllegalStateException("后台屏要安卓 11 以上");
        DisplayMetrics dm = new DisplayMetrics();
        ((android.view.WindowManager) getSystemService(WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        int w = Math.min(dm.widthPixels, dm.heightPixels), h = Math.max(dm.widthPixels, dm.heightPixels);
        String cmd = "CLASSPATH=" + getPackageCodePath() + " nohup app_process /system/bin " + Vd.class.getName() + " " + w + " " + h + " " + dm.densityDpi + " " + android.os.Process.myUid() + " >/data/local/tmp/starry_vd.log 2>&1 &";
        Process p = Runtime.getRuntime().exec(new String[]{ "su", "-c", cmd });
        if (!p.waitFor(4, TimeUnit.SECONDS)) { p.destroy(); throw new IllegalStateException("后台屏没起来：群星链接没有 root 授权（在 KernelSU / Magisk 里给「群星」授权，或用电脑 adb 开）"); }
        for (int i = 0; i < 48; i++) {
            Thread.sleep(250);
            try { Object info = vd("info", new LinkedHashMap<String, Object>()); return (int) Json.asLong(((Map<?, ?>) info).get("display"), -1); } catch (Exception ignored) { }
        }
        throw new IllegalStateException("后台屏没起来（要 root；日志在 /data/local/tmp/starry_vd.log）");
    }
    private Object bg(String op, Map<String, Object> a) throws Exception {
        if ("bg.stop".equals(op)) { try { return vd("stop", a); } catch (Exception e) { return "后台屏本来就没开"; } }
        if ("bg.tomain".equals(op)) return vd("tomain", a);
        int id = vdEnsure();
        if ("bg.start".equals(op) || "info".equals(op)) return vd("info", a);
        if ("open".equals(op)) return vd("open", a);
        if ("shot".equals(op)) return vd("shot", a);
        if ("key".equals(op)) return vd("key", a);
        if ("swipe".equals(op)) return vd("swipe", a);
        DISP.set(id);
        try {
            if ("ui".equals(op)) {
                Map<String, Object> m = ui(Json.asBool(a.get("all"), false));
                for (int i = 0; i < 8 && ((List<?>) m.get("nodes")).isEmpty(); i++) { Thread.sleep(150); m = ui(Json.asBool(a.get("all"), false)); }   // 刚开的 App 窗口要一会儿才出现
                Object info = vd("info", new LinkedHashMap<String, Object>()); m.put("pkg", ((Map<?, ?>) info).get("top")); m.put("display", id); if (Build.VERSION.SDK_INT >= 30) { java.util.List<AccessibilityWindowInfo> ws = getWindowsOnAllDisplays().get(id); m.put("windows", ws == null ? 0 : ws.size()); m.put("displays", getWindowsOnAllDisplays().size()); } return m; }
            if ("tap".equals(op)) {
                if (a.get("x") != null && a.get("y") != null) return vd("tap", a);
                AccessibilityNodeInfo t = find(a);
                if (t == null) throw new IllegalStateException("后台屏上没找到：" + (a.get("text") != null ? a.get("text") : a.get("id") != null ? a.get("id") : a.get("desc")));
                String label = t.getText() != null ? t.getText().toString() : t.getContentDescription() != null ? t.getContentDescription().toString() : "控件";
                AccessibilityNodeInfo c = t; while (c != null && !c.isClickable()) c = c.getParent();
                if (c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "（后台屏）点了「" + label + "」";
                Rect b = new Rect(); t.getBoundsInScreen(b);
                Map<String, Object> xy = new LinkedHashMap<String, Object>(); xy.put("x", b.centerX()); xy.put("y", b.centerY());
                vd("tap", xy); return "（后台屏）按位置点了「" + label + "」";
            }
            if ("input".equals(op)) {
                try { return input(a); } catch (IllegalStateException e) { Map<String, Object> q = new LinkedHashMap<String, Object>(); q.put("value", a.get("value")); return vd("text", q); }
            }
        } finally { DISP.remove(); }
        throw new IllegalArgumentException("后台屏不支持：" + op);
    }

    private Object exec(String op, Map<String, Object> a) throws Exception {
        if (op.startsWith("bg.") || Json.asBool(a.get("bg"), false)) return bg(op, a);
        if ("info".equals(op)) return info();
        if ("ui".equals(op)) return ui(Json.asBool(a.get("all"), false));
        if ("tap".equals(op)) return tap(a);
        if ("input".equals(op)) return input(a);
        if ("key".equals(op)) return key(Json.asString(a.get("key"), ""));
        if ("swipe".equals(op)) return swipe(n(a, "x1"), n(a, "y1"), n(a, "x2"), n(a, "y2"), Json.asLong(a.get("ms"), 300));
        if ("open".equals(op)) return open(Json.asString(a.get("pkg"), ""));
        if ("shot".equals(op)) return shot((int) Json.asLong(a.get("width"), 720));
        throw new IllegalArgumentException("不认识的操作：" + op);
    }
    private static float n(Map<String, Object> a, String k) { Object v = a.get(k); return v instanceof Number ? ((Number) v).floatValue() : Float.parseFloat(String.valueOf(v)); }

    private Map<String, Object> info() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        DisplayMetrics dm = getResources().getDisplayMetrics();
        m.put("w", dm.widthPixels); m.put("h", dm.heightPixels);
        AccessibilityNodeInfo root = getRootInActiveWindow();
        m.put("pkg", root != null && root.getPackageName() != null ? root.getPackageName().toString() : "");
        m.put("sdk", Build.VERSION.SDK_INT);
        return m;
    }

    // ---------- 读屏幕 ----------
    private List<AccessibilityNodeInfo> roots() {
        List<AccessibilityNodeInfo> out = new ArrayList<AccessibilityNodeInfo>();
        int d = disp();
        if (d >= 0) {   // 只看后台屏上的窗口
            if (Build.VERSION.SDK_INT >= 30) {
                List<AccessibilityWindowInfo> ws = getWindowsOnAllDisplays().get(d);
                if (ws != null) for (AccessibilityWindowInfo w : ws) { AccessibilityNodeInfo r = w.getRoot(); if (r != null) out.add(r); }
            }
            return out;
        }
        try { for (AccessibilityWindowInfo w : getWindows()) { AccessibilityNodeInfo r = w.getRoot(); if (r != null) out.add(r); } } catch (Exception e) { }
        if (out.isEmpty()) { AccessibilityNodeInfo r = getRootInActiveWindow(); if (r != null) out.add(r); }
        return out;
    }
    private Map<String, Object> ui(boolean all) {
        List<Object> nodes = new ArrayList<Object>();
        String pkg = "";
        AccessibilityNodeInfo act = disp() >= 0 ? null : getRootInActiveWindow();
        if (act != null && act.getPackageName() != null) pkg = act.getPackageName().toString();
        for (AccessibilityNodeInfo r : roots()) walk(r, nodes, all, 0);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("pkg", pkg); m.put("nodes", nodes);
        return m;
    }
    private void walk(AccessibilityNodeInfo n, List<Object> out, boolean all, int depth) {
        if (n == null || out.size() >= 600 || depth > 60) return;
        if (!n.isVisibleToUser() && disp() < 0) return;   // 后台屏上的控件系统会标成「看不见」，不能按这个过滤
        String t = n.getText() == null ? "" : n.getText().toString();
        String d = n.getContentDescription() == null ? "" : n.getContentDescription().toString();
        boolean act = n.isClickable() || n.isLongClickable() || n.isEditable() || n.isScrollable() || n.isCheckable();
        if (all || !t.isEmpty() || !d.isEmpty() || act) {
            Rect b = new Rect(); n.getBoundsInScreen(b);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            if (!t.isEmpty()) m.put("text", t.length() > 200 ? t.substring(0, 200) : t);
            if (!d.isEmpty()) m.put("desc", d.length() > 120 ? d.substring(0, 120) : d);
            String id = n.getViewIdResourceName(); if (id != null) m.put("id", id.replaceFirst("^.*:id/", ""));
            CharSequence cls = n.getClassName(); if (cls != null) m.put("cls", cls.toString().replaceFirst("^.*\\.", ""));
            m.put("b", listOf(b.left, b.top, b.right, b.bottom));
            String f = (n.isClickable() ? "c" : "") + (n.isEditable() ? "e" : "") + (n.isScrollable() ? "s" : "") + (n.isCheckable() ? (n.isChecked() ? "X" : "x") : "") + (n.isFocused() ? "f" : "") + (n.isSelected() ? "S" : "");
            if (!f.isEmpty()) m.put("f", f);
            out.add(m);
        }
        for (int i = 0; i < n.getChildCount(); i++) walk(n.getChild(i), out, all, depth + 1);
    }
    private static List<Object> listOf(int... v) { List<Object> l = new ArrayList<Object>(); for (int x : v) l.add(x); return l; }

    // ---------- 找控件 ----------
    private AccessibilityNodeInfo find(Map<String, Object> a) {
        final String text = Json.asString(a.get("text"), null), id = Json.asString(a.get("id"), null), desc = Json.asString(a.get("desc"), null);
        final boolean exact = Json.asBool(a.get("exact"), false);
        int index = (int) Json.asLong(a.get("index"), 0);
        List<AccessibilityNodeInfo> hits = new ArrayList<AccessibilityNodeInfo>();
        for (AccessibilityNodeInfo r : roots()) collect(r, text, id, desc, exact, hits, 0);
        // 完全相等的排前面
        if (text != null && !exact) {
            List<AccessibilityNodeInfo> eq = new ArrayList<AccessibilityNodeInfo>(), rest = new ArrayList<AccessibilityNodeInfo>();
            for (AccessibilityNodeInfo h : hits) { CharSequence t = h.getText() != null ? h.getText() : h.getContentDescription(); if (t != null && t.toString().trim().equalsIgnoreCase(text.trim())) eq.add(h); else rest.add(h); }
            eq.addAll(rest); hits = eq;
        }
        return index < hits.size() ? hits.get(index) : null;
    }
    private void collect(AccessibilityNodeInfo n, String text, String id, String desc, boolean exact, List<AccessibilityNodeInfo> out, int depth) {
        if (n == null || depth > 60 || out.size() > 50) return;
        if (n.isVisibleToUser() || disp() >= 0) {
            boolean ok = true;
            if (text != null) ok = match(n.getText(), text, exact) || match(n.getContentDescription(), text, exact);
            if (ok && desc != null) ok = match(n.getContentDescription(), desc, exact);
            if (ok && id != null) { String v = n.getViewIdResourceName(); ok = v != null && (v.equals(id) || v.endsWith(":id/" + id)); }
            if (ok && (text != null || desc != null || id != null)) out.add(n);
        }
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), text, id, desc, exact, out, depth + 1);
    }
    private static boolean match(CharSequence v, String q, boolean exact) {
        if (v == null) return false;
        String s = v.toString().trim();
        return exact ? s.equals(q) : s.toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT));
    }

    // ---------- 动作 ----------
    private Object tap(Map<String, Object> a) throws Exception {
        boolean lng = Json.asBool(a.get("long"), false);
        if (a.get("x") != null && a.get("y") != null) { gesture(n(a, "x"), n(a, "y"), n(a, "x"), n(a, "y"), lng ? 700 : 60); return "点了 (" + a.get("x") + "," + a.get("y") + ")"; }
        AccessibilityNodeInfo t = find(a);
        if (t == null) throw new IllegalStateException("屏幕上没找到：" + (a.get("text") != null ? a.get("text") : a.get("id") != null ? a.get("id") : a.get("desc")));
        String label = t.getText() != null ? t.getText().toString() : t.getContentDescription() != null ? t.getContentDescription().toString() : "控件";
        AccessibilityNodeInfo c = t;
        while (c != null && !(lng ? c.isLongClickable() : c.isClickable())) c = c.getParent();
        if (c != null && c.performAction(lng ? AccessibilityNodeInfo.ACTION_LONG_CLICK : AccessibilityNodeInfo.ACTION_CLICK)) return "点了「" + label + "」";
        Rect b = new Rect(); t.getBoundsInScreen(b);   // 控件不让点：按位置点
        gesture(b.exactCenterX(), b.exactCenterY(), b.exactCenterX(), b.exactCenterY(), lng ? 700 : 60);
        return "按位置点了「" + label + "」";
    }
    private Object input(Map<String, Object> a) throws Exception {
        String text = Json.asString(a.get("value"), "");
        AccessibilityNodeInfo t = null;
        if (a.get("text") != null || a.get("id") != null || a.get("desc") != null) t = find(a);
        if (t == null) for (AccessibilityNodeInfo r : roots()) { AccessibilityNodeInfo f = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT); if (f != null) { t = f; break; } }
        if (t == null) throw new IllegalStateException("没找到输入框（先点一下输入框）");
        if (Json.asBool(a.get("append"), false) && t.getText() != null) text = t.getText().toString() + text;
        Bundle b = new Bundle(); b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (!t.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) throw new IllegalStateException("这个输入框不让写");
        if (Json.asBool(a.get("enter"), false) && Build.VERSION.SDK_INT >= 30) t.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        return "已输入";
    }
    private Object key(String k) {
        int g;
        switch (k) {
            case "back": g = GLOBAL_ACTION_BACK; break;
            case "home": g = GLOBAL_ACTION_HOME; break;
            case "recents": g = GLOBAL_ACTION_RECENTS; break;
            case "notifications": g = GLOBAL_ACTION_NOTIFICATIONS; break;
            case "quick": g = GLOBAL_ACTION_QUICK_SETTINGS; break;
            case "power": g = GLOBAL_ACTION_POWER_DIALOG; break;
            case "lock": if (Build.VERSION.SDK_INT < 28) throw new IllegalStateException("系统太旧"); g = GLOBAL_ACTION_LOCK_SCREEN; break;
            default: throw new IllegalArgumentException("不认识的键：" + k + "（back/home/recents/notifications/quick/power/lock）");
        }
        if (!performGlobalAction(g)) throw new IllegalStateException("系统没执行");
        return "按了 " + k;
    }
    private Object swipe(float x1, float y1, float x2, float y2, long ms) throws Exception { gesture(x1, y1, x2, y2, Math.max(50, Math.min(ms, 5000))); return "滑了"; }
    private void gesture(float x1, float y1, float x2, float y2, long ms) throws Exception {
        Path p = new Path(); p.moveTo(x1, y1); if (x1 != x2 || y1 != y2) p.lineTo(x2, y2);
        GestureDescription g = new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(p, 0, ms)).build();
        final CountDownLatch l = new CountDownLatch(1); final boolean[] ok = { false };
        boolean sent = dispatchGesture(g, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) { ok[0] = true; l.countDown(); }
            @Override public void onCancelled(GestureDescription d) { l.countDown(); }
        }, null);
        if (!sent) throw new IllegalStateException("系统不让做手势");
        l.await(ms + 3000, TimeUnit.MILLISECONDS);
        if (!ok[0]) throw new IllegalStateException("手势被打断了");
    }
    private Object open(String pkg) {
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) throw new IllegalStateException("没装这个 App：" + pkg);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        return "打开了 " + pkg;
    }
    private Object shot(final int width) throws Exception {
        if (Build.VERSION.SDK_INT < 30) throw new IllegalStateException("安卓 11 以下不能用无障碍截屏");
        final CountDownLatch l = new CountDownLatch(1); final Object[] res = { null };
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult s) {
                try {
                    Bitmap hw = Bitmap.wrapHardwareBuffer(s.getHardwareBuffer(), s.getColorSpace());
                    Bitmap bm = hw.copy(Bitmap.Config.ARGB_8888, false); hw.recycle(); s.getHardwareBuffer().close();
                    if (width > 0 && bm.getWidth() > width) { Bitmap sc = Bitmap.createScaledBitmap(bm, width, Math.round(bm.getHeight() * (width / (float) bm.getWidth())), true); bm.recycle(); bm = sc; }
                    ByteArrayOutputStream o = new ByteArrayOutputStream(); bm.compress(Bitmap.CompressFormat.JPEG, 80, o); bm.recycle();
                    res[0] = Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
                } catch (Exception e) { res[0] = e; }
                l.countDown();
            }
            @Override public void onFailure(int code) { res[0] = new IllegalStateException("截屏失败（" + code + "，两次截屏要隔 1 秒）"); l.countDown(); }
        });
        if (!l.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("截屏超时");
        if (res[0] instanceof Exception) throw (Exception) res[0];
        return res[0];
    }
}

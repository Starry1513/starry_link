package com.starry.link.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;

import com.starry.link.core.Json;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** 后台屏守护进程：root 用 app_process 跑（类路径 = 群星链接自己的 APK），建一块看不见的「受信任虚拟屏」，
 *  App 在上面跑、群星在上面点，不抢你正在用的屏幕（独立焦点、不弹输入法）。
 *  思路参考 Eta（GPL-3.0）的后台虚拟屏，这里是群星自己的实现。
 *  用法：su -c "CLASSPATH=<apk> app_process /system/bin com.starry.link.android.Vd <宽> <高> <dpi> <群星链接 uid>"
 *  它主动连群星链接的套接字 starry_vd_up，一行 JSON 进 {op, ...}，一行 JSON 出 {ok, result|error} */
public final class Vd {
    // DisplayManager 的虚拟屏 flag（部分是隐藏常量）
    static final int F_PUBLIC = 1, F_OWN_CONTENT_ONLY = 1 << 3, F_SUPPORTS_TOUCH = 1 << 6, F_TRUSTED = 1 << 10,
            F_OWN_DISPLAY_GROUP = 1 << 11, F_ALWAYS_UNLOCKED = 1 << 12, F_TOUCH_FEEDBACK_DISABLED = 1 << 13,
            F_OWN_FOCUS = 1 << 14, F_STEAL_TOP_FOCUS_DISABLED = 1 << 16;
    static int FLAGS = F_PUBLIC | F_OWN_CONTENT_ONLY | F_SUPPORTS_TOUCH | F_TRUSTED | F_OWN_DISPLAY_GROUP
            | F_ALWAYS_UNLOCKED | F_TOUCH_FEEDBACK_DISABLED | F_OWN_FOCUS | F_STEAL_TOP_FOCUS_DISABLED;

    static volatile VirtualDisplay vd;   // 静态强引用，防止被回收
    static ImageReader ir;
    static int id = -1, W, H, DPI, appUid;
    static volatile Bitmap last;
    static volatile long lastAt;

    public static void main(String[] a) {
        try {
            W = Integer.parseInt(a[0]); H = Integer.parseInt(a[1]); DPI = Integer.parseInt(a[2]);
            appUid = a.length > 3 ? Integer.parseInt(a[3]) : -1;
            if (a.length > 4) FLAGS = Integer.parseInt(a[4], 16);   // 调试用：自定义 flag
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
            HandlerThread ht = new HandlerThread("vd-frames"); ht.start();
            ir = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 2);
            ir.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                public void onImageAvailable(ImageReader r) { grab(r); }
            }, new Handler(ht.getLooper()));
            // 切成 system uid：建受信任虚拟屏要 ADD_TRUSTED_DISPLAY
            try { if (android.os.Process.myUid() == 0) android.system.Os.setuid(1000); } catch (Throwable ignored) { }
            vd = create();
            if (vd == null || vd.getDisplay() == null) { System.out.println("STARRY_VD_FAIL create"); System.exit(1); }
            id = vd.getDisplay().getDisplayId();
            imeHide(id);
            System.out.println("STARRY_VD_READY " + id + " flags=0x" + Integer.toHexString(vd.getDisplay().getFlags()));
            System.out.flush();
            new Thread(new Runnable() { public void run() { serve(); } }, "vd-sock").start();
            Looper.loop();
        } catch (Throwable t) {
            System.out.println("STARRY_VD_FAIL " + t);
            System.exit(1);
        }
    }

    static VirtualDisplay create() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object th = at.getMethod("systemMain").invoke(null);
        Context ctx = (Context) at.getMethod("getSystemContext").invoke(th);
        VirtualDisplayConfig cfg = new VirtualDisplayConfig.Builder("starry-bg", W, H, DPI).setSurface(ir.getSurface()).setFlags(FLAGS).build();
        Class<?> dmg = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object g = dmg.getMethod("getInstance").invoke(null);
        for (Method m : dmg.getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("createVirtualDisplay") && p.length >= 3 && p[0] == Context.class && p[2] == VirtualDisplayConfig.class) {
                Object[] args = new Object[p.length]; args[0] = ctx; args[2] = cfg;
                return (VirtualDisplay) m.invoke(g, args);
            }
        }
        android.hardware.display.DisplayManager dm = ctx.getSystemService(android.hardware.display.DisplayManager.class);
        return dm.createVirtualDisplay(cfg);
    }

    /** 这块屏上不弹输入法（写字靠无障碍直接填） */
    static void imeHide(int displayId) {
        try {
            IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            Object wms = Class.forName("android.view.IWindowManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
            for (Method m : wms.getClass().getMethods()) if (m.getName().equals("setDisplayImePolicy") && m.getParameterCount() == 2) { m.invoke(wms, displayId, 2); break; }
        } catch (Throwable ignored) { }
    }

    static void grab(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage(); if (img == null) return;
            Image.Plane p = img.getPlanes()[0]; ByteBuffer buf = p.getBuffer();
            int ps = p.getPixelStride(), rs = p.getRowStride(), w = img.getWidth(), h = img.getHeight();
            Bitmap bm = Bitmap.createBitmap(rs / ps, h, Bitmap.Config.ARGB_8888); bm.copyPixelsFromBuffer(buf);
            Bitmap out = rs / ps == w ? bm : Bitmap.createBitmap(bm, 0, 0, w, h);
            Bitmap old = last; last = out; lastAt = System.currentTimeMillis();
            if (old != null && old != out) old.recycle();
            if (out != bm) bm.recycle();
        } catch (Throwable ignored) {
        } finally { if (img != null) img.close(); }
    }

    // ---------- 连接 ----------
    // SELinux 不让普通 App 连 root 进程开的套接字，所以反过来：群星链接开套接字 starry_vd_up，守护进程主动连过去，
    // 连上后在这条连接上一问一答。断了就每 2 秒重连。
    static final String UP = "starry_vd_up";
    static void serve() {
        while (true) {
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new android.net.LocalSocketAddress(UP));
                OutputStream out = s.getOutputStream();
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                out.write(("HELLO " + id + "\n").getBytes(StandardCharsets.UTF_8)); out.flush();
                String line;
                while ((line = in.readLine()) != null) {
                    Map<String, Object> r = new LinkedHashMap<String, Object>();
                    try {
                        Map<String, Object> q = Json.parseObject(line);
                        r.put("result", run(Json.asString(q.get("op"), ""), q)); r.put("ok", true);
                    } catch (Exception e) { r.put("ok", false); r.put("error", e.getMessage() == null ? String.valueOf(e) : e.getMessage()); }
                    out.write((Json.stringify(r) + "\n").getBytes(StandardCharsets.UTF_8)); out.flush();
                }
            } catch (Exception ignored) {
            } finally { try { s.close(); } catch (Exception ignored) { } }
            try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
        }
    }

    static int n(Map<String, Object> q, String k) { Object v = q.get(k); return v instanceof Number ? Math.round(((Number) v).floatValue()) : Math.round(Float.parseFloat(String.valueOf(v))); }

    static Object run(String op, Map<String, Object> q) throws Exception {
        String D = " -d " + id + " ";
        if ("info".equals(op)) { Map<String, Object> m = new LinkedHashMap<String, Object>(); m.put("display", id); m.put("w", W); m.put("h", H); m.put("dpi", DPI); m.put("frameAge", lastAt == 0 ? -1 : System.currentTimeMillis() - lastAt); m.put("top", top()); m.put("screen", screen()); return m; }
        if ("open".equals(op)) {
            String pkg = Json.asString(q.get("pkg"), "");
            if (!pkg.matches("[\\w.]+")) throw new IllegalArgumentException("包名不对");
            String comp = sh("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER " + pkg + " | tail -n 1").trim();
            if (!comp.contains("/")) throw new IllegalStateException("没装这个 App：" + pkg);
            String o = sh("am start --display " + id + " -n " + comp + " -f 0x10200000");   // NEW_TASK | RESET_TASK_IF_NEEDED
            if (o.contains("Error")) throw new IllegalStateException(o.trim());
            return "已在后台屏打开 " + pkg;
        }
        if ("tap".equals(op)) { sh("input" + D + (Json.asBool(q.get("long"), false) ? "swipe " + n(q, "x") + " " + n(q, "y") + " " + n(q, "x") + " " + n(q, "y") + " 700" : "tap " + n(q, "x") + " " + n(q, "y"))); return "点了 (" + n(q, "x") + "," + n(q, "y") + ")"; }
        if ("swipe".equals(op)) { sh("input" + D + "swipe " + n(q, "x1") + " " + n(q, "y1") + " " + n(q, "x2") + " " + n(q, "y2") + " " + (q.get("ms") == null ? 300 : n(q, "ms"))); return "滑了"; }
        if ("key".equals(op)) {
            String k = Json.asString(q.get("key"), "");
            String code = "back".equals(k) ? "4" : "home".equals(k) ? "3" : "recents".equals(k) ? "187" : "enter".equals(k) ? "66" : null;
            if (code == null) throw new IllegalArgumentException("后台屏只支持 back / home / recents / enter");
            sh("input" + D + "keyevent " + code); return "按了 " + k;
        }
        if ("text".equals(op)) { String v = Json.asString(q.get("value"), ""); if (!v.matches("[\\x20-\\x7e]*")) throw new IllegalArgumentException("只能输入英文 / 数字，中文请用控制服务写入"); sh("input" + D + "text '" + v.replace("'", "'\\''").replace(" ", "%s") + "'"); return "已输入"; }
        if ("shot".equals(op)) {
            Bitmap b = last; if (b == null) throw new IllegalStateException("还没有画面（后台屏上还没打开 App，或者手机熄屏了）");
            int w = q.get("width") == null ? 720 : n(q, "width");
            Bitmap s = w > 0 && b.getWidth() > w ? Bitmap.createScaledBitmap(b, w, Math.round(b.getHeight() * (w / (float) b.getWidth())), true) : b;
            ByteArrayOutputStream o = new ByteArrayOutputStream(); s.compress(Bitmap.CompressFormat.JPEG, 80, o); if (s != b) s.recycle();
            return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
        }
        if ("tomain".equals(op)) {   // 遇到付款、验证码：把后台屏上的 App 移回你的主屏
            String t = sh("am stack list 2>/dev/null; cmd activity stack list 2>/dev/null");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("RootTask id=(\\d+).*?displayId=(\\d+)").matcher(t);
            String task = null;
            while (m.find()) if (Integer.parseInt(m.group(2)) == id) { task = m.group(1); break; }
            if (task == null) throw new IllegalStateException("后台屏上没有 App");
            sh("am display move-stack " + task + " 0");
            return "已移到主屏";
        }
        if ("stop".equals(op)) { new Thread(new Runnable() { public void run() { try { Thread.sleep(300); } catch (Exception e) { } try { vd.release(); } catch (Throwable t) { } System.exit(0); } }).start(); return "后台屏已关"; }
        throw new IllegalArgumentException("不认识：" + op);
    }

    /** 后台屏最上面是哪个 App：dumpsys 里「Display #id」那一段的第一个 Task */
    static String top() {
        try {
            String t = sh("dumpsys activity activities");
            int a = t.indexOf("Display #" + id + " ("); if (a < 0) return "";
            int b = t.indexOf("\nDisplay #", a + 10), c = t.indexOf("ResumedActivity", a);
            int e = b < 0 ? t.length() : b; if (c > 0 && c < e) e = c;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\* Task\\{[^}]*?(?:A=\\d+:|I=)([\\w.]+)").matcher(t.substring(a, e));
            if (m.find()) return m.group(1);
        } catch (Exception ignored) { }
        return "";
    }
    /** 手机亮着屏吗：熄屏（Dozing / Asleep）时后台屏上的 App 也不画画面 */
    static String screen() {
        try { java.util.regex.Matcher m = java.util.regex.Pattern.compile("mWakefulness=(\\w+)").matcher(sh("dumpsys power | grep -m1 mWakefulness=")); if (m.find()) return m.group(1); } catch (Exception ignored) { }
        return "";
    }

    static String sh(String cmd) throws Exception {
        Process p = Runtime.getRuntime().exec(new String[]{ "sh", "-c", cmd });
        ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int k;
        java.io.InputStream in = p.getInputStream(); while ((k = in.read(b)) > 0) o.write(b, 0, k);
        java.io.InputStream er = p.getErrorStream(); while ((k = er.read(b)) > 0) o.write(b, 0, k);
        p.waitFor();
        return o.toString("UTF-8");
    }
}

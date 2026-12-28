package com.starry.link.android;

import android.app.Notification;
import android.app.RemoteInput;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import com.starry.link.core.LinkManager;
import com.starry.link.core.Packet;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通知同步（和 KDE Connect 同一套包，电脑上的群星、KDE Connect 都能收）：
 *   手机来通知 → kdeconnect.notification {id, appName, title, text, time, isClearable, requestReplyId?}
 *   通知被划掉 → kdeconnect.notification {id, isCancel:true}
 *   电脑回复   ← kdeconnect.notification.reply {requestReplyId, message}：用这条通知自带的「回复」按钮发出去（微信、短信、Telegram…）
 *   电脑划掉   ← kdeconnect.notification.request {cancel:id}；要全部 ← {request:true}
 * 要在系统设置里给「群星」打开「通知使用权」（root 设备上群星中台会用 adb 帮你打开）。
 */
public class NotifListener extends NotificationListenerService {
    static final String NOTIF = "kdeconnect.notification", NREPLY = "kdeconnect.notification.reply", NREQ = "kdeconnect.notification.request";
    static volatile NotifListener inst;
    // requestReplyId → 那条通知的「回复」动作（最多记 200 个）
    static final Map<String, Notification.Action> REPLY = Collections.synchronizedMap(new LinkedHashMap<String, Notification.Action>() {
        protected boolean removeEldestEntry(Map.Entry<String, Notification.Action> e) { return size() > 200; }
    });
    // 通知 key → 点击通知打开对应私信页面的 PendingIntent（用于小红书/抖音等无 RemoteInput 的星枢代回）
    static final Map<String, android.app.PendingIntent> OPEN = Collections.synchronizedMap(new LinkedHashMap<String, android.app.PendingIntent>() {
        protected boolean removeEldestEntry(Map.Entry<String, android.app.PendingIntent> e) { return size() > 200; }
    });
    // 通知 key → 已分配的 requestReplyId（同一条通知更新时复用，电脑那边的回复框不会失效）
    static final Map<String, String> RID_OF = Collections.synchronizedMap(new HashMap<String, String>());
    // 通知回调在主线程，网络发送挪到后台线程
    static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Pattern OTP_KW = Pattern.compile("(验证码|校验码|动态码|动态密码|登录码|安全码|确认码|短信码|取件码|verification\\s*code|security\\s*code|login\\s*code|passcode|\\bOTP\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern OTP_AFTER = Pattern.compile("(?:验证码|校验码|动态码|动态密码|登录码|安全码|确认码|短信码|取件码|verification\\s*code|security\\s*code|login\\s*code|passcode|\\bOTP\\b)[^0-9A-Za-z]{0,10}(?:为|是|is|:|：)?[^0-9]{0,4}(\\d{4,8})(?!\\d)", Pattern.CASE_INSENSITIVE);
    private static final Pattern OTP_BEFORE = Pattern.compile("(?<!\\d)(\\d{4,8})[^0-9]{0,12}(?:是您的|是你的|为您的|为你的|is your)?[^0-9]{0,6}(?:验证码|校验码|动态码|登录码|verification\\s*code|security\\s*code|\\bOTP\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOISE_RE = Pattern.compile("(赞了你|点赞了|收藏了你|关注了你|新粉丝|开播了|正在直播|直播间|热搜|热点|推荐给你|猜你喜欢|为你推荐|限时优惠|满减|领红包|领券|签到|福利|抽奖|活动开始|精选内容|更新了作品|发布了新|新动态|广告|推广|营销|系统通知|发现新版本)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DM_HINT_RE = Pattern.compile("(私信|发来一条|给你发了|发来消息|发来图片|发来语音|发来视频|发来表情|请求添加你|回复了你的|评论了你|@了你|提到了你|聊天消息|sent you a message|direct message|\\bDM\\b)", Pattern.CASE_INSENSITIVE);

    @Override public void onListenerConnected() { inst = this; log("通知同步已连上"); sendAllTo(null); }
    @Override public void onListenerDisconnected() { if (inst == this) inst = null; }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        final Packet p = build(sbn);
        if (p != null) broadcast(p, null);
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        if (skip(sbn)) return;
        RID_OF.remove(sbn.getKey());
        broadcast(new Packet(NOTIF).set("id", sbn.getKey()).set("isCancel", true), null);
    }

    private boolean skip(StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        if (pkg.equals(getPackageName()) || pkg.equals("android") || pkg.equals("com.android.systemui")) return true;
        Notification n = sbn.getNotification();
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return true;   // 分组摘要：里面的每条会单独来
        return sbn.isOngoing();                                                // 常驻通知（音乐、下载、后台服务）不同步
    }

    private Packet build(StatusBarNotification sbn) {
        if (skip(sbn)) return null;
        Notification n = sbn.getNotification();
        Bundle e = n.extras;
        CharSequence title = e.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence text = e.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (text == null || text.length() == 0) text = e.getCharSequence(Notification.EXTRA_TEXT);
        if ((title == null || title.length() == 0) && (text == null || text.length() == 0)) return null;
        String pkg = sbn.getPackageName();
        String app = appName(pkg);
        String t = title == null ? "" : title.toString(), x = text == null ? "" : text.toString();
        Packet p = new Packet(NOTIF).set("id", sbn.getKey()).set("appName", app).set("package", pkg)
                .set("title", t).set("text", x).set("ticker", app + ": " + t + (x.isEmpty() ? "" : " — " + x))
                .set("isClearable", sbn.isClearable()).set("time", String.valueOf(sbn.getPostTime())).set("silent", false);
        if (n.category != null && !n.category.isEmpty()) p.set("category", n.category);
        if (n.contentIntent != null) OPEN.put(sbn.getKey(), n.contentIntent);
        boolean hasReply = false;
        if (n.actions != null) for (Notification.Action a : n.actions) {
            RemoteInput[] ris = a.getRemoteInputs();
            if (ris != null && ris.length > 0 && a.actionIntent != null) {
                String rid = RID_OF.get(sbn.getKey());
                if (rid == null) { rid = UUID.randomUUID().toString(); RID_OF.put(sbn.getKey(), rid); }
                REPLY.put(rid, a);
                p.set("requestReplyId", rid);
                hasReply = true;
                break;
            }
        }
        String otp = extractOtp(t, x);
        String kind = classify(pkg, n.category, t, x, hasReply, otp);
        p.set("kind", kind);
        if (otp != null) p.set("otp", otp);
        return p;
    }

    private static String extractOtp(String title, String text) {
        String full = ((title == null ? "" : title) + " " + (text == null ? "" : text)).replace('\n', ' ').trim();
        if (full.isEmpty() || !OTP_KW.matcher(full).find()) return null;
        Matcher m1 = OTP_AFTER.matcher(full);
        if (m1.find()) return m1.group(1);
        Matcher m2 = OTP_BEFORE.matcher(full);
        if (m2.find()) return m2.group(1);
        return null;
    }

    private static String classify(String pkg, String cat, String title, String text, boolean hasReply, String otp) {
        if (otp != null) return "otp";
        String full = ((title == null ? "" : title) + " " + (text == null ? "" : text)).trim();
        boolean isNoise = NOISE_RE.matcher(full).find();
        boolean isDmHint = DM_HINT_RE.matcher(full).find();
        if (hasReply) return (isNoise && !isDmHint) ? "other" : "dm";
        if (Notification.CATEGORY_MESSAGE.equals(cat) && (!isNoise || isDmHint)) return "dm";
        if ("com.xingin.xhs".equals(pkg) || "com.ss.android.ugc.aweme".equals(pkg)
                || "com.ss.android.ugc.aweme.lite".equals(pkg) || "tv.danmaku.bili".equals(pkg)
                || "com.sina.weibo".equals(pkg) || "com.zhihu.android".equals(pkg)) {
            return isDmHint ? "dm" : "other";
        }
        if ("com.tencent.mm".equals(pkg) || "com.tencent.mobileqq".equals(pkg) || "com.tencent.wework".equals(pkg)
                || "com.alibaba.android.rimet".equals(pkg) || "com.ss.android.lark".equals(pkg)
                || "org.telegram.messenger".equals(pkg) || "com.whatsapp".equals(pkg)
                || "com.discord".equals(pkg) || "com.discord.canary".equals(pkg) || "com.discord.beta".equals(pkg)) {
            if (isNoise && !isDmHint) return "other";
            if (full.contains("已登录") || full.contains("正在运行")) return "other";
            return "dm";
        }
        return "other";
    }

    private String appName(String pkg) {
        try { PackageManager pm = getPackageManager(); ApplicationInfo ai = pm.getApplicationInfo(pkg, 0); return String.valueOf(pm.getApplicationLabel(ai)); }
        catch (Exception ex) { return pkg; }
    }

    // to = null：发给所有已配对、在线、收通知的设备
    static void broadcast(final Packet p, final LinkManager.Device to) {
        IO.execute(new Runnable() { public void run() {
            LinkManager l = LinkService.lm;
            if (l == null) return;
            for (LinkManager.Device d : l.devices())
                if ((to == null || d == to) && d.isPaired() && d.isConnected() && d.supports(NOTIF)) d.send(p);
        } });
    }

    // 电脑刚连上 / 要全部：把现在通知栏里的都发过去
    static void sendAllTo(LinkManager.Device d) {
        NotifListener s = inst;
        if (s == null) return;
        try { for (StatusBarNotification sbn : s.getActiveNotifications()) { Packet p = s.build(sbn); if (p != null) broadcast(p, d); } }
        catch (Exception ex) { log("读当前通知失败：" + ex.getMessage()); }
    }

    // 电脑上回复：填进这条通知的回复框，再点它的发送
    static String reply(String rid, String message) {
        NotifListener s = inst;
        Notification.Action a = REPLY.get(rid);
        if (s == null || a == null) return "这条通知已经不在了，没法回复";
        try {
            RemoteInput[] ris = a.getRemoteInputs();
            Intent in = new Intent();
            Bundle b = new Bundle();
            for (RemoteInput ri : ris) b.putCharSequence(ri.getResultKey(), message);
            RemoteInput.addResultsToIntent(ris, in, b);
            a.actionIntent.send(s, 0, in);
            return null;
        } catch (Exception ex) { return "回复失败：" + ex.getMessage(); }
    }

    static void open(String key) {
        android.app.PendingIntent pi = OPEN.get(key);
        if (pi == null) return;
        try { pi.send(); } catch (Exception ex) { log("打开通知对应会话失败：" + ex.getMessage()); }
    }

    static void dismiss(String key) {
        OPEN.remove(key);
        NotifListener s = inst;
        if (s != null) try { s.cancelNotification(key); } catch (Exception ignored) {}
    }

    static boolean enabled(android.content.Context c) {
        String flat = android.provider.Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        return flat != null && flat.contains(c.getPackageName() + "/");
    }

    private static void log(String m) { LinkService s = LinkService.inst; if (s != null) s.log(m); }
}

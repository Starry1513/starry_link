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
    // 通知 key → 已分配的 requestReplyId（同一条通知更新时复用，电脑那边的回复框不会失效）
    static final Map<String, String> RID_OF = Collections.synchronizedMap(new HashMap<String, String>());
    // 通知回调在主线程，网络发送挪到后台线程
    static final ExecutorService IO = Executors.newSingleThreadExecutor();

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
        String app = appName(sbn.getPackageName());
        String t = title == null ? "" : title.toString(), x = text == null ? "" : text.toString();
        Packet p = new Packet(NOTIF).set("id", sbn.getKey()).set("appName", app).set("package", sbn.getPackageName())
                .set("title", t).set("text", x).set("ticker", app + ": " + t + (x.isEmpty() ? "" : " — " + x))
                .set("isClearable", sbn.isClearable()).set("time", String.valueOf(sbn.getPostTime())).set("silent", false);
        if (n.actions != null) for (Notification.Action a : n.actions) {
            RemoteInput[] ris = a.getRemoteInputs();
            if (ris != null && ris.length > 0 && a.actionIntent != null) {
                String rid = RID_OF.get(sbn.getKey());
                if (rid == null) { rid = UUID.randomUUID().toString(); RID_OF.put(sbn.getKey(), rid); }
                REPLY.put(rid, a);
                p.set("requestReplyId", rid);
                break;
            }
        }
        return p;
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

    static void dismiss(String key) {
        NotifListener s = inst;
        if (s != null) try { s.cancelNotification(key); } catch (Exception ignored) {}
    }

    static boolean enabled(android.content.Context c) {
        String flat = android.provider.Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        return flat != null && flat.contains(c.getPackageName() + "/");
    }

    private static void log(String m) { LinkService s = LinkService.inst; if (s != null) s.log(m); }
}

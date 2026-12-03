package com.starry.link.android;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;

import java.util.ArrayList;
import java.util.List;

/** 手机自己的使用记录：系统 UsageStats 里存着最近几天每个 App 切前台 / 切走、亮屏 / 熄屏的事件。
 *  电脑（群星中台）经星链要「从 since 起的事件」→ 回 starry.usage，电脑据此补上这段时间手机在干啥。
 *  不靠 adb，电脑关机那几天的记录也在手机上，下次连上一次补齐。 */
final class Usage {
    static final String REQ = "starry.usage.request", RES = "starry.usage";
    static final int MAX = 20000;   // 一包最多这么多条，多了电脑会接着要

    /** 事件：[时间毫秒, 类型, 包名, 界面类名] */
    static void fill(Context c, long since, com.starry.link.core.Packet r) {
        if (!Report.usageGranted(c)) { r.set("error", "没有「使用情况访问」权限"); return; }
        UsageStatsManager um = (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE);
        long now = System.currentTimeMillis();
        if (since <= 0 || since > now) since = now - 7L * 86400000L;
        UsageEvents ev = um.queryEvents(since, now);
        UsageEvents.Event e = new UsageEvents.Event();
        List<Object> out = new ArrayList<Object>();
        long last = since; boolean more = false;
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e);
            int t = e.getEventType();
            // 1 切到前台 2 暂停 23 停止 15 亮屏可操作 16 熄屏 17 锁屏 18 解锁 26 关机
            if (t != 1 && t != 2 && t != 23 && t != 15 && t != 16 && t != 17 && t != 18 && t != 26) continue;
            if (out.size() >= MAX) { more = true; break; }
            List<Object> x = new ArrayList<Object>(4);
            x.add(e.getTimeStamp()); x.add(t); x.add(e.getPackageName()); x.add(e.getClassName() == null ? "" : e.getClassName());
            out.add(x); last = e.getTimeStamp();
        }
        r.set("since", since).set("until", more ? last : now).set("more", more).set("events", out);
    }
}

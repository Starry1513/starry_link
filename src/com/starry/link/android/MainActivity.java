package com.starry.link.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.starry.link.core.LinkManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** 群星链接主界面：宇宙背景 + 玻璃卡片。快捷操作 / 附近的星（蓝牙）/ 设备 / 设置 / 日志 */
public class MainActivity extends Activity {
    private Ui ui;
    private LinearLayout devList, bleCard, settingsCard, logCard;
    private TextView statusText, meText, logView;
    private View statusDot;
    private EditText nameEdit, bleNameEdit, uniEdit, rssiEdit;
    private String fileTarget;
    private final android.os.Handler refreshHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean refreshScheduled;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinkService.start(this, null, null);
        ui = new Ui(this);

        FrameLayout root = new FrameLayout(this);
        root.addView(ui.sky(), new FrameLayout.LayoutParams(-1, -1));
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(ui.dp(18), ui.dp(22), ui.dp(18), ui.dp(28));
        sv.addView(col);
        root.addView(sv, new FrameLayout.LayoutParams(-1, -1));

        // ---- 顶部 ----
        LinearLayout head = ui.row(10);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(ui.bold("群星链接", 28, Ui.TEXT));
        meText = ui.text("", 13, Ui.SUB);
        meText.setPadding(0, ui.dp(2), 0, 0);
        titles.addView(meText);
        ui.addWeighted(head, titles);
        LinearLayout st = ui.row(6);
        st.setPadding(ui.dp(10), ui.dp(5), ui.dp(12), ui.dp(5));
        st.setBackground(ui.pillBg(0x16FFFFFF, 0x22FFFFFF, 999));
        statusDot = ui.dot(Ui.DIM, 8);
        ui.add(st, statusDot);
        statusText = ui.bold("启动中", 12, Ui.SUB);
        ui.add(st, statusText);
        ui.add(head, st);
        TextView wizBtn = ui.pill("向导", 0, new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SetupWizardActivity.class));
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            }
        });
        ui.add(head, wizBtn);
        col.addView(head);

        // ---- 快捷操作 ----
        LinearLayout tiles = ui.row(10);
        tiles.setPadding(0, ui.dp(18), 0, ui.dp(4));
        ui.addWeighted(tiles, ui.tile("💬", "群星聊天", new View.OnClickListener() { public void onClick(View v) {
            startActivity(new Intent(MainActivity.this, ChatActivity.class)); } }));
        ui.addWeighted(tiles, ui.tile("📤", "发文件", new View.OnClickListener() { public void onClick(View v) { pickFiles(null); } }));
        ui.addWeighted(tiles, ui.tile("📋", "发剪贴板", new View.OnClickListener() { public void onClick(View v) { sendClipboard(); } }));
        ui.addWeighted(tiles, ui.tile("✨", "刷新", new View.OnClickListener() { public void onClick(View v) {
            LinkService.start(MainActivity.this, LinkService.A_ANNOUNCE, null);
            Toast.makeText(MainActivity.this, "已向附近广播", Toast.LENGTH_SHORT).show(); } }));
        col.addView(tiles);

        // ---- 附近的星（蓝牙） ----
        col.addView(ui.section("附近的星 · 蓝牙"));
        bleCard = ui.card();
        col.addView(bleCard);

        // ---- 设备 ----
        col.addView(ui.section("设备"));
        devList = new LinearLayout(this);
        devList.setOrientation(LinearLayout.VERTICAL);
        col.addView(devList);

        // ---- 设置（折叠） ----
        col.addView(foldHeader("设置", 0));
        settingsCard = ui.card();
        settingsCard.setVisibility(View.GONE);
        buildSettings(settingsCard);
        col.addView(settingsCard);

        // ---- 日志（折叠） ----
        col.addView(foldHeader("日志", 1));
        logCard = ui.card();
        logCard.setVisibility(View.GONE);
        logView = ui.text("", 11.5f, Ui.SUB);
        logView.setTextIsSelectable(true);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logCard.addView(logView);
        col.addView(logCard);

        setContentView(root);
    }

    private TextView foldHeader(final String title, final int which) {
        final TextView t = ui.section(title + "  ▸");
        t.setClickable(true);
        t.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            LinearLayout c = which == 0 ? settingsCard : logCard;
            boolean show = c.getVisibility() != View.VISIBLE;
            c.setVisibility(show ? View.VISIBLE : View.GONE);
            t.setText(title + (show ? "  ▾" : "  ▸"));
        } });
        return t;
    }

    private void buildSettings(LinearLayout c) {
        c.addView(ui.text("这台设备在别人那里显示的名字", 12.5f, Ui.SUB));
        nameEdit = ui.input(LinkService.prefs(this).getString("name", ""), "留空 = 群星·系统设备名");
        c.addView(nameEdit);
        c.addView(ui.text("蓝牙广播里的短名字（最多 4 个汉字）", 12.5f, Ui.SUB));
        bleNameEdit = ui.input(LinkService.prefs(this).getString("bleName", ""), "留空 = 用上面的名字");
        c.addView(bleNameEdit);
        c.addView(ui.text("单播地址（逗号分隔：电脑的局域网 IP、Tailscale IP）", 12.5f, Ui.SUB));
        uniEdit = ui.input(LinkService.prefs(this).getString("unicast", ""), "192.168.0.229, 100.79.92.113");
        c.addView(uniEdit);
        c.addView(ui.text("蓝牙信号门槛（dBm，越大越要靠近才算\"在身边\"）", 12.5f, Ui.SUB));
        rssiEdit = ui.input(String.valueOf(Shine.rssiThreshold(this)), "-85");
        rssiEdit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        c.addView(rssiEdit);

        c.addView(ui.text("主题", 12.5f, Ui.SUB));
        LinearLayout themes = ui.row(12);
        themes.setPadding(0, ui.dp(6), 0, ui.dp(14));
        for (int k = 0; k < Ui.THEMES.length; k++) {
            final int t = k;
            View dot = new View(this);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(Color.parseColor(Ui.THEMES[k][1]));
            if (k == ui.theme) g.setStroke(ui.dp(3), Color.WHITE);
            dot.setBackground(g);
            dot.setLayoutParams(new LinearLayout.LayoutParams(ui.dp(30), ui.dp(30)));
            dot.setContentDescription(Ui.THEMES[k][0]);
            dot.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                LinkService.prefs(MainActivity.this).edit().putInt("theme", t).apply();
                recreate();
            } });
            ui.add(themes, dot);
        }
        c.addView(themes);

        LinearLayout btns = ui.row(10);
        ui.add(btns, ui.pill("保存并重启", 1, new View.OnClickListener() { public void onClick(View v) {
            int rssi;
            try { rssi = Math.max(-110, Math.min(-30, Integer.parseInt(rssiEdit.getText().toString().trim()))); } catch (Exception e) { rssi = Shine.DEFAULT_RSSI; }
            LinkService.prefs(MainActivity.this).edit()
                    .putString("name", nameEdit.getText().toString().trim())
                    .putString("bleName", bleNameEdit.getText().toString().trim())
                    .putString("unicast", uniEdit.getText().toString().trim())
                    .putInt("rssi", rssi).apply();
            stopService(new Intent(MainActivity.this, LinkService.class));
            devList.postDelayed(new Runnable() { public void run() { LinkService.start(MainActivity.this, null, null); } }, 800);
            Toast.makeText(MainActivity.this, "已保存", Toast.LENGTH_SHORT).show();
        } }));
        ui.add(btns, ui.pill("电池白名单", 0, new View.OnClickListener() { public void onClick(View v) {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
            }
        } }));
        c.addView(btns);
    }

    @Override
    protected void onResume() {
        super.onResume();
        LinkService.uiListener = new Runnable() { public void run() { scheduleRefresh(); } };
        refresh();
    }

    @Override
    protected void onPause() {
        LinkService.uiListener = null;
        refreshHandler.removeCallbacksAndMessages(null);
        refreshScheduled = false;
        super.onPause();
    }

    /** 150ms 防抖合并刷新：避免蓝牙扫描/日志频繁重建 View 导致滚动卡顿或按钮点不中 */
    private void scheduleRefresh() {
        if (refreshScheduled) return;
        refreshScheduled = true;
        refreshHandler.postDelayed(new Runnable() {
            public void run() {
                refreshScheduled = false;
                refresh();
            }
        }, 150);
    }

    private void refresh() {
        LinkManager lm = LinkService.lm;
        boolean running = lm != null;
        statusText.setText(running ? "运行中" : LinkService.status.length() > 8 ? "未运行" : LinkService.status);
        statusText.setTextColor(running ? Ui.ONLINE : Ui.WARN);
        ((GradientDrawable) statusDot.getBackground()).setColor(running ? Ui.ONLINE : Ui.WARN);
        meText.setText(running ? lm.identity().name + " · TCP " + lm.tcpPort : LinkService.status);

        drawBle();
        drawDevices(lm);

        if (logCard.getVisibility() == View.VISIBLE) {
            StringBuilder sb = new StringBuilder();
            synchronized (LinkService.LOG) {
                for (int k = LinkService.LOG.size() - 1; k >= 0 && k >= LinkService.LOG.size() - 60; k--) sb.append(LinkService.LOG.get(k)).append('\n');
            }
            logView.setText(sb.toString());
        }
    }

    private void drawBle() {
        bleCard.removeAllViews();
        LinearLayout top = ui.row(8);
        ui.add(top, ui.dot(Shine.on ? Ui.ONLINE : Ui.DIM, 8));
        TextView s = ui.text(Shine.status, 13, Shine.on ? Ui.TEXT : Ui.SUB);
        ui.addWeighted(top, s);
        boolean enabled = Shine.enabled(this);
        if (enabled && !Shine.hasPermissions(this)) {
            ui.add(top, ui.pill("授权", 1, new View.OnClickListener() { public void onClick(View v) {
                requestPermissions(Shine.permissions(), 2); } }));
        } else {
            ui.add(top, ui.pill(enabled ? "关闭" : "打开", enabled ? 0 : 1, new View.OnClickListener() { public void onClick(View v) {
                Intent i = new Intent(MainActivity.this, LinkService.class).setAction(LinkService.A_BLE).putExtra("on", !Shine.enabled(MainActivity.this));
                startService(i);
            } }));
        }
        bleCard.addView(top);

        List<Shine.Peer> peers;
        synchronized (Shine.PEERS) { peers = new ArrayList<Shine.Peer>(Shine.PEERS.values()); }
        if (peers.isEmpty()) {
            if (enabled && Shine.on) {
                TextView e = ui.text("同一屋子里的群星设备会出现在这里，第一次出现时会弹「群星闪耀 ✨」", 12.5f, Ui.DIM);
                e.setPadding(0, ui.dp(8), 0, 0);
                bleCard.addView(e);
            }
            return;
        }
        Collections.sort(peers, new Comparator<Shine.Peer>() { public int compare(Shine.Peer x, Shine.Peer y) { return y.rssi - x.rssi; } });
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = ui.row(8);
        chips.setPadding(0, ui.dp(10), 0, 0);
        long now = System.currentTimeMillis();
        for (Shine.Peer p : peers) {
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.VERTICAL);
            chip.setPadding(ui.dp(12), ui.dp(8), ui.dp(14), ui.dp(8));
            chip.setBackground(ui.pillBg(Ui.alpha(ui.acc, 0x1E), Ui.alpha(ui.acc, 0x55), 14));
            chip.addView(ui.bold((p.type == 2 ? "📟 " : p.type == 3 || p.type == 4 ? "💻 " : "📱 ") + p.name, 13.5f, Ui.TEXT));
            long ago = (now - p.lastSeen) / 1000;
            chip.addView(ui.text(bars(p.rssi) + "  " + p.rssi + " dBm · " + (ago < 60 ? "刚刚" : (ago / 60) + " 分钟前"), 11.5f, Ui.SUB));
            ui.add(chips, chip);
        }
        hs.addView(chips);
        bleCard.addView(hs);
    }

    private static String bars(int rssi) { return rssi > -60 ? "▮▮▮▮" : rssi > -70 ? "▮▮▮▯" : rssi > -80 ? "▮▮▯▯" : "▮▯▯▯"; }

    private void drawDevices(LinkManager lm) {
        devList.removeAllViews();
        if (lm == null) return;
        List<LinkManager.Device> ds = new ArrayList<LinkManager.Device>(lm.devices());
        Collections.sort(ds, new Comparator<LinkManager.Device>() { public int compare(LinkManager.Device x, LinkManager.Device y) { return score(y) - score(x); } });
        // 统一紧凑的权限/连接向导条（替代原来堆在设备列表顶部的多张大警告卡）
        int missingCore = SetupWizardActivity.missingCoreCount(this);
        int missingExtra = (NotifListener.enabled(this) ? 0 : 1) + (Ctl.on() ? 0 : 1)
                + (Report.usageGranted(this) ? 0 : 1) + (Photos.granted(this) ? 0 : 1);
        if (missingCore > 0 || missingExtra > 0) {
            LinearLayout banner = ui.card();
            LinearLayout brow = ui.row(10);
            LinearLayout binfo = new LinearLayout(this);
            binfo.setOrientation(LinearLayout.VERTICAL);
            String title = missingCore > 0
                    ? ("还有 " + missingCore + " 项基础权限未开启")
                    : ("基础权限已就绪 · 还有 " + missingExtra + " 项进阶能力可开启");
            binfo.addView(ui.bold(title, 14.5f, missingCore > 0 ? Ui.WARN : Ui.TEXT));
            TextView bsub = ui.text("打开分步向导，逐项勾选并一键配对电脑", 12, Ui.SUB);
            bsub.setPadding(0, ui.dp(2), 0, 0);
            binfo.addView(bsub);
            ui.addWeighted(brow, binfo);
            final int jumpStep = missingCore > 0 ? 1 : 2;
            ui.add(brow, ui.pill("去配置", 1, new View.OnClickListener() {
                public void onClick(View v) {
                    startActivity(new Intent(MainActivity.this, SetupWizardActivity.class).putExtra("step", jumpStep));
                    overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
                }
            }));
            banner.addView(brow);
            devList.addView(banner);
        }
        for (LinkManager.Device d : ds) devList.addView(deviceCard(d));
        if (ds.isEmpty()) {
            LinearLayout c = ui.card();
            c.addView(ui.text("还没发现设备。\n确认电脑上的群星在运行，或者在「设置」里填电脑的 IP。", 13.5f, Ui.SUB));
            devList.addView(c);
        }
    }

    private static int score(LinkManager.Device d) {
        return (d.isPaired() ? 8 : 0) + (d.isConnected() ? 4 : 0) + (d.pair == LinkManager.PairState.REQUESTED_BY_PEER ? 16 : 0)
                + (d.supports(LinkManager.PRESENCE) ? 1 : 0);
    }

    private View deviceCard(final LinkManager.Device d) {
        LinearLayout c = ui.card();
        boolean online = d.isConnected();
        final String name = d.name == null ? d.id : d.name;

        LinearLayout top = ui.row(12);
        ui.add(top, ui.avatar(d.type, online));
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        LinearLayout nameRow = ui.row(6);
        TextView nt = ui.bold(name, 16, Ui.TEXT);
        nt.setSingleLine();
        nt.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nameRow.addView(nt, new LinearLayout.LayoutParams(0, -2, 1));
        boolean starry = d.supports(LinkManager.PRESENCE);
        ui.add(nameRow, ui.tag(starry ? "群星" : "KDE", starry ? ui.acc : Ui.SUB));
        String bat = LinkService.BATTERY_OF.get(d.id);
        if (bat != null) ui.add(nameRow, ui.tag("🔋 " + bat, bat.contains("⚡") ? Ui.ONLINE : Ui.TEXT));
        info.addView(nameRow);
        String pr;
        switch (d.pair) {
            case PAIRED: pr = "已配对"; break;
            case REQUESTED_BY_US: pr = "等对方确认"; break;
            case REQUESTED_BY_PEER: pr = "请求和你配对"; break;
            default: pr = "未配对";
        }
        TextView sub = ui.text((online ? "在线 · " + d.address : "离线") + " · " + pr
                + (d.protocolVersion > 0 ? " · v" + d.protocolVersion : ""), 12.5f, online ? Ui.SUB : Ui.DIM);
        sub.setPadding(0, ui.dp(3), 0, 0);
        info.addView(sub);
        ui.addWeighted(top, info);
        c.addView(top);

        if (d.pair == LinkManager.PairState.REQUESTED_BY_PEER || d.pair == LinkManager.PairState.REQUESTED_BY_US) {
            LinearLayout code = new LinearLayout(this);
            code.setOrientation(LinearLayout.VERTICAL);
            code.setGravity(Gravity.CENTER);
            code.setPadding(0, ui.dp(10), 0, ui.dp(10));
            code.setBackground(ui.pillBg(Ui.alpha(ui.acc, 0x18), Ui.alpha(ui.acc, 0x44), 14));
            code.addView(ui.text("两边的验证码一样再确认", 11.5f, Ui.SUB));
            TextView k = ui.bold(d.verificationKey(), 24, ui.acc);
            k.setLetterSpacing(.18f);
            code.addView(k);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = ui.dp(12);
            c.addView(code, lp);
        }

        LinearLayout btns = ui.row(8);
        btns.setPadding(0, ui.dp(12), 0, 0);
        if (d.pair == LinkManager.PairState.REQUESTED_BY_PEER) {
            ui.add(btns, ui.pill("接受", 1, act(LinkService.A_ACCEPT, d.id)));
            ui.add(btns, ui.pill("拒绝", 2, act(LinkService.A_REJECT, d.id)));
        } else if (d.isPaired()) {
            if (online) {
                ui.add(btns, ui.pill("Ping", 0, act(LinkService.A_PING, d.id)));
                if (d.supports(LinkService.FIND)) ui.add(btns, ui.pill("响铃", 0, act(LinkService.A_RING, d.id)));
                if (d.supports(LinkService.SHARE)) ui.add(btns, ui.pill("发文件", 0, new View.OnClickListener() { public void onClick(View v) { pickFiles(d.id); } }));
            }
            View sp = new View(this);
            btns.addView(sp, new LinearLayout.LayoutParams(0, 1, 1));
            ui.add(btns, ui.pill("取消配对", 2, new View.OnClickListener() { public void onClick(View v) {
                new AlertDialog.Builder(MainActivity.this, android.R.style.Theme_Material_Dialog_Alert)
                        .setMessage("取消和「" + name + "」的配对？")
                        .setPositiveButton("取消配对", new DialogInterface.OnClickListener() { public void onClick(DialogInterface di, int w) {
                            LinkService.start(MainActivity.this, LinkService.A_UNPAIR, d.id); } })
                        .setNegativeButton("算了", null).show();
            } }));
        } else if (online && d.pair == LinkManager.PairState.NONE) {
            ui.add(btns, ui.pill("配对", 1, act(LinkService.A_PAIR, d.id)));
        }
        if (btns.getChildCount() > 0) c.addView(btns);
        // 电脑命令：电脑发来的命令列表，点一下让电脑执行（锁屏、投屏这台手机、打开群星面板…）
        String cmds = LinkService.CMDS.get(d.id);
        if (online && d.isPaired() && cmds != null) try {
            org.json.JSONObject o = new org.json.JSONObject(cmds);
            if (o.length() > 0) {
                TextView ct = ui.text("电脑命令", 12, Ui.SUB); ct.setPadding(0, ui.dp(12), 0, ui.dp(4)); c.addView(ct);
                android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
                hs.setHorizontalScrollBarEnabled(false);
                LinearLayout cr = ui.row(8);
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    final String key = it.next();
                    String nm = o.optJSONObject(key) != null ? o.optJSONObject(key).optString("name", key) : key;
                    ui.add(cr, ui.pill(nm, 0, new View.OnClickListener() { public void onClick(View v) {
                        LinkService.runCommand(d.id, key); android.widget.Toast.makeText(MainActivity.this, "已发给 " + name, android.widget.Toast.LENGTH_SHORT).show(); } }));
                }
                hs.addView(cr); c.addView(hs);
            }
        } catch (Exception ignored) {}
        return c;
    }

    private View.OnClickListener act(final String action, final String id) {
        return new View.OnClickListener() { public void onClick(View v) { LinkService.start(MainActivity.this, action, id); } };
    }

    private void sendClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        ClipData cd = cm == null ? null : cm.getPrimaryClip();
        CharSequence t = cd != null && cd.getItemCount() > 0 ? cd.getItemAt(0).coerceToText(this) : null;
        if (t == null || t.length() == 0) { Toast.makeText(this, "剪贴板是空的", Toast.LENGTH_SHORT).show(); return; }
        Intent i = new Intent(this, LinkService.class).setAction(LinkService.A_SENDCLIP).putExtra("text", t.toString());
        startService(i);
        Toast.makeText(this, "已发给在线的设备", Toast.LENGTH_SHORT).show();
    }

    private void pickFiles(String target) {
        fileTarget = target;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, 5);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == 2) startService(new Intent(this, LinkService.class).setAction(LinkService.A_BLE));
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != 5 || res != RESULT_OK || data == null) return;
        ArrayList<Uri> l = new ArrayList<Uri>();
        if (data.getClipData() != null) for (int k = 0; k < data.getClipData().getItemCount(); k++) l.add(data.getClipData().getItemAt(k).getUri());
        else if (data.getData() != null) l.add(data.getData());
        if (l.isEmpty()) return;
        if (fileTarget != null) {
            LinkService.shareUris(this, fileTarget, l);
            Toast.makeText(this, "开始发送 " + l.size() + " 个文件", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent i = new Intent(this, ShareActivity.class);
        if (l.size() > 1) i.setAction(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, l);
        else i.setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, l.get(0));
        startActivity(i);
    }
}

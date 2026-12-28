package com.starry.link.android;

import android.Manifest;
import android.app.Activity;
import android.app.AppOpsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.starry.link.core.LinkManager;

import java.util.ArrayList;
import java.util.List;

/**
 * 群星分步新手引导（5 步丝滑版）：
 *   第 1 步：欢迎与流程总览
 *   第 2 步：第一阶段 · 基础必选权限（通知 / 蓝牙加密发现 / 电池白名单）
 *   第 3 步：第二阶段 · 进阶生态能力（通知同步 / 星链控制无障碍 / 剪贴板写入与同步 / 使用情况访问 / 相册备份）
 *   第 4 步：第三阶段 · 终极生态能力（无线调试通知栏 6 位配对码 / Shizuku / Root 一键终极授权）
 *   第 5 步：连接你的电脑（局域网 & 加密蓝牙自动发现 + 校园网/Tailscale 手动 IP 兜底）
 */
public class SetupWizardActivity extends Activity {
    private static final int TOTAL_STEPS = 5;
    private static final int REQ_NOTIF = 101, REQ_BLE = 102, REQ_PHOTOS = 103;
    private static final String HUBCFG_ACTION = "com.starry.link.HUBCFG";
    private static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";

    private Ui ui;
    private int step = 0;
    private LinearLayout stepBar, stage, footer, liveDevBox;
    private TextView stepHint, skipBtn, backBtn, nextBtn;
    private ScrollView scroll;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean refreshQueued;
    private BroadcastReceiver cfgRx;

    static boolean hubConfigured(Context c) {
        android.content.SharedPreferences p = c.getSharedPreferences("hub", MODE_PRIVATE);
        return !p.getString("hub", "").trim().isEmpty() && !p.getString("secret", "").trim().isEmpty();
    }

    /** 统计基础权限缺失数（供主界面轻量提示条调用） */
    static int missingCoreCount(Context c) {
        int m = 0;
        if (!hasNotifPerm(c)) m++;
        if (!Shine.hasPermissions(c)) m++;
        if (!isBatteryIgnored(c)) m++;
        return m;
    }

    static boolean hasNotifPerm(Context c) {
        if (Build.VERSION.SDK_INT < 33) return true;
        return c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean isBatteryIgnored(Context c) {
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        return pm == null || pm.isIgnoringBatteryOptimizations(c.getPackageName());
    }

    static boolean hasWriteSecureSettings(Context c) {
        return c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean hasWriteClipboard(Context c) {
        try {
            AppOpsManager aom = (AppOpsManager) c.getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) return false;
            int mode = aom.unsafeCheckOpNoThrow("android:write_clipboard", android.os.Process.myUid(), c.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable ignored) {
            return hasWriteSecureSettings(c);
        }
    }

    static boolean isShizukuInstalled(Context c) {
        try {
            c.getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinkService.start(this, null, null);
        step = Math.max(0, Math.min(TOTAL_STEPS - 1, getIntent().getIntExtra("step", 0)));
        ui = new Ui(this);

        FrameLayout root = new FrameLayout(this);
        root.addView(ui.sky(), new FrameLayout.LayoutParams(-1, -1));

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(18));

        // ---- 顶部：步骤条 + 跳过 ----
        LinearLayout top = ui.row(10);
        stepHint = ui.bold("步骤 1 / " + TOTAL_STEPS, 13, Ui.SUB);
        ui.addWeighted(top, stepHint);
        skipBtn = ui.bold("跳过", 13, Ui.DIM);
        skipBtn.setPadding(ui.dp(10), ui.dp(6), ui.dp(4), ui.dp(6));
        skipBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finishToMain(); }
        });
        ui.add(top, skipBtn);
        page.addView(top);

        stepBar = ui.row(6);
        stepBar.setPadding(0, ui.dp(10), 0, ui.dp(16));
        for (int i = 0; i < TOTAL_STEPS; i++) {
            View seg = new View(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(4), 1);
            if (i > 0) lp.leftMargin = ui.dp(6);
            seg.setLayoutParams(lp);
            stepBar.addView(seg);
        }
        page.addView(stepBar);

        // ---- 中间可滚动步骤内容 ----
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        stage = new LinearLayout(this);
        stage.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(stage);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        // ---- 底部导航栏 ----
        footer = ui.row(10);
        footer.setPadding(0, ui.dp(14), 0, 0);
        backBtn = ui.pill("上一步", 0, new View.OnClickListener() {
            public void onClick(View v) { if (step > 0) goStep(step - 1, -1); }
        });
        nextBtn = ui.pill("开始配置 →", 1, new View.OnClickListener() {
            public void onClick(View v) { onNextClick(); }
        });
        ui.add(footer, backBtn);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, -2, 1);
        nlp.leftMargin = ui.dp(10);
        footer.addView(nextBtn, nlp);
        page.addView(footer);

        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        cfgRx = new BroadcastReceiver() {
            public void onReceive(Context c, Intent i) {
                main.post(new Runnable() { public void run() { if (step == 4) renderStep(0); } });
            }
        };
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(cfgRx, new IntentFilter(HUBCFG_ACTION), Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(cfgRx, new IntentFilter(HUBCFG_ACTION));

        renderStep(0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        LinkService.uiListener = new Runnable() {
            public void run() { scheduleLiveRefresh(); }
        };
        if (step == 1 || step == 2 || step == 3) renderStep(0);
        else if (step == 4) refreshStepConnectDevices();
    }

    @Override
    protected void onPause() {
        LinkService.uiListener = null;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(cfgRx); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private void scheduleLiveRefresh() {
        if (refreshQueued) return;
        refreshQueued = true;
        main.postDelayed(new Runnable() {
            public void run() {
                refreshQueued = false;
                if (step == 4) refreshStepConnectDevices();
                else if (step == 3) renderStep(0);
            }
        }, 180);
    }

    private void goStep(int next, int dir) {
        step = next;
        scroll.smoothScrollTo(0, 0);
        renderStep(dir);
    }

    private void onNextClick() {
        if (step < TOTAL_STEPS - 1) {
            goStep(step + 1, 1);
        } else {
            LinkService.prefs(this).edit().putBoolean("wizard_done", true).apply();
            finishToMain();
        }
    }

    private void finishToMain() {
        LinkService.prefs(this).edit().putBoolean("wizard_done", true).apply();
        Intent i = new Intent(this, hubConfigured(this) ? com.starry.hub.MainActivity.class : MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(i);
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        finish();
    }

    private void renderStep(int dir) {
        String[] labels = {"欢迎", "基础权限", "进阶能力", "终极能力", "连接电脑"};
        stepHint.setText("步骤 " + (step + 1) + " / " + TOTAL_STEPS + " · " + labels[step]);
        for (int i = 0; i < TOTAL_STEPS; i++) {
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(ui.dp(4));
            g.setColor(i <= step ? ui.acc : 0x26FFFFFF);
            stepBar.getChildAt(i).setBackground(g);
        }

        stage.removeAllViews();
        liveDevBox = null;
        if (step == 0) buildWelcome();
        else if (step == 1) buildCorePerms();
        else if (step == 2) buildExtraPerms();
        else if (step == 3) buildUltimatePerms();
        else buildConnectPc();

        if (dir != 0) {
            stage.setAlpha(0f);
            stage.setTranslationX(dir * ui.dp(24));
            stage.animate().alpha(1f).translationX(0f).setDuration(220)
                    .setInterpolator(new DecelerateInterpolator()).start();
        } else {
            stage.setAlpha(1f);
            stage.setTranslationX(0f);
        }

        backBtn.setVisibility(step == 0 ? View.GONE : View.VISIBLE);
        if (step == 0) nextBtn.setText("开始配置 →");
        else if (step == 1) nextBtn.setText(missingCoreCount(this) == 0 ? "基础已齐 · 下一步 →" : "下一步：进阶能力 →");
        else if (step == 2) nextBtn.setText("下一步：终极生态能力 →");
        else if (step == 3) nextBtn.setText("下一步：连接电脑 →");
        else nextBtn.setText(hubConfigured(this) ? "✨ 进入群星面板" : "先进入星链主界面");
    }

    // ---------------- 第 1 步：欢迎 ----------------
    private void buildWelcome() {
        TextView hero = ui.bold("✦ 欢迎来到群星", 28, Ui.TEXT);
        hero.setPadding(0, ui.dp(8), 0, ui.dp(6));
        stage.addView(hero);
        TextView sub = ui.text("按 4 个清晰阶段一步步开启权限并连上电脑，之后剪贴板、通知回复、文件、无线调试保活和 AI 控机全部自动打通。", 13.5f, Ui.SUB);
        sub.setPadding(0, 0, 0, ui.dp(16));
        stage.addView(sub);

        stage.addView(stepPreview("1", "第一阶段 · 基础权限（3 项）", "通知、加密蓝牙发现与电池白名单，保证手机随时连得上、不掉线"));
        stage.addView(stepPreview("2", "第二阶段 · 进阶能力（5 项）", "通知同步与回复、无障碍控机、剪贴板写入、学习统计与相册备份"));
        stage.addView(stepPreview("3", "第三阶段 · 终极生态能力", "无线调试通知栏 6 位验证码配对 / Shizuku / Root，解锁免 Root 自愈与后台剪贴板"));
        stage.addView(stepPreview("4", "一键配对电脑", "自动发现同网或身边电脑，确认 6 位验证码后电脑自动推送配置，免输口令"));
    }

    private LinearLayout stepPreview(String num, String title, String desc) {
        LinearLayout c = ui.card();
        LinearLayout row = ui.row(12);
        TextView badge = ui.bold(num, 15, ui.acc);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(ui.pillBg(Ui.alpha(ui.acc, 0x24), Ui.alpha(ui.acc, 0x66), 999));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ui.dp(32), ui.dp(32));
        row.addView(badge, blp);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.addView(ui.bold(title, 15, Ui.TEXT));
        TextView d = ui.text(desc, 12, Ui.SUB);
        d.setPadding(0, ui.dp(3), 0, 0);
        info.addView(d);
        ui.addWeighted(row, info);
        c.addView(row);
        return c;
    }

    // ---------------- 第 2 步：第一阶段 · 基础必选权限 ----------------
    private void buildCorePerms() {
        stage.addView(ui.bold("第一阶段 · 基础权限", 22, Ui.TEXT));
        TextView sub = ui.text("推荐全部开启：保证星链后台常驻、配对提醒及时弹出，以及换 Wi-Fi 时通过加密蓝牙自动找回电脑。", 13, Ui.SUB);
        sub.setPadding(0, ui.dp(4), 0, ui.dp(14));
        stage.addView(sub);

        stage.addView(permCard("🔔", "通知权限", "显示后台在线状态、配对验证码弹窗和剪贴板悬浮横幅",
                hasNotifPerm(this), "去开启", new View.OnClickListener() {
                    public void onClick(View v) {
                        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
                    }
                }));

        stage.addView(permCard("📡", "蓝牙加密发现", "24 字节加密 BLE 广播自动发现身边电脑的新 IP（Android 12+ 免位置权限）",
                Shine.hasPermissions(this), "去开启", new View.OnClickListener() {
                    public void onClick(View v) { requestPermissions(Shine.permissions(), REQ_BLE); }
                }));

        stage.addView(permCard("🔋", "电池白名单", "避免锁屏几分钟后被系统省电策略杀掉星链后台和蓝牙扫描",
                isBatteryIgnored(this), "去开启", new View.OnClickListener() {
                    public void onClick(View v) {
                        try {
                            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
                        } catch (Exception e) {
                            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                        }
                    }
                }));
    }

    // ---------------- 第 3 步：第二阶段 · 进阶生态能力 ----------------
    private void buildExtraPerms() {
        stage.addView(ui.bold("第二阶段 · 进阶生态能力", 22, Ui.TEXT));
        TextView sub = ui.text("按需开启，用不到可直接点下一步。授权后返回本页会自动变绿。", 13, Ui.SUB);
        sub.setPadding(0, ui.dp(4), 0, ui.dp(14));
        stage.addView(sub);

        stage.addView(permCard("💬", "通知同步与电脑回复", "电脑实时查看手机通知、自动复制验证码，并直接快捷回复微信/私信",
                NotifListener.enabled(this), "去开启", new View.OnClickListener() {
                    public void onClick(View v) {
                        try { startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")); }
                        catch (Exception e) { Toast.makeText(SetupWizardActivity.this, "请在系统设置搜索「通知使用权」", Toast.LENGTH_SHORT).show(); }
                    }
                }));

        stage.addView(permCard("🤖", "星链控制（无障碍）", "免 ADB 远程读屏、按文字点击与输入，支持电脑端 AI（MCP）操作手机",
                Ctl.on(), "去开启", new View.OnClickListener() {
                    public void onClick(View v) {
                        try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
                        catch (Exception e) { Toast.makeText(SetupWizardActivity.this, "请在系统设置打开「无障碍 → 群星 · 星链控制」", Toast.LENGTH_SHORT).show(); }
                    }
                }));

        boolean clipOk = hasWriteClipboard(this);
        stage.addView(permCard("📋", "剪贴板写入与后台同步",
                clipOk ? "后台剪贴板写入已放行，电脑复制可无缝同步到本机"
                        : "Android 10+ 限制后台读写剪贴板：可先在应用权限里检查「剪贴板」，或下一步通过无线调试 / Shizuku / Root 一键永久放行",
                clipOk, "去终极解锁", new View.OnClickListener() {
                    public void onClick(View v) { goStep(3, 1); }
                }));

        stage.addView(permCard("📊", "使用情况访问", "为「群星学习 / 自律」提供手机前台应用时长统计，离线记录也会补齐",
                Report.usageGranted(this), "去开启", new View.OnClickListener() {
                    public void onClick(View v) {
                        try { startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)); }
                        catch (Exception e) { Toast.makeText(SetupWizardActivity.this, "请在系统设置搜索「使用情况访问权限」", Toast.LENGTH_SHORT).show(); }
                    }
                }));

        stage.addView(permCard("🖼️", "相册读取权限", "允许电脑一键增量备份手机相机和截图照片（只读不删改）",
                Photos.granted(this), "去开启", new View.OnClickListener() {
                    public void onClick(View v) {
                        if (Build.VERSION.SDK_INT >= 33) {
                            requestPermissions(new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO}, REQ_PHOTOS);
                        } else {
                            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_PHOTOS);
                        }
                    }
                }));
    }

    // ---------------- 第 4 步：第三阶段 · 终极生态能力 ----------------
    private void buildUltimatePerms() {
        stage.addView(ui.bold("第三阶段 · 终极生态能力", 22, Ui.TEXT));
        TextView sub = ui.text("任选一种方式解锁最高权限（剪贴板后台写入 + 无障碍防杀自愈 + 无线调试永不过期），不需要也可直接跳过。", 13, Ui.SUB);
        sub.setPadding(0, ui.dp(4), 0, ui.dp(12));
        stage.addView(sub);

        boolean secOk = hasWriteSecureSettings(this);
        boolean clipOk = hasWriteClipboard(this);
        if (secOk && clipOk) {
            LinearLayout ok = ui.card();
            ok.setBackground(ui.pillBg(Ui.alpha(Ui.ONLINE, 0x1A), Ui.alpha(Ui.ONLINE, 0x66), 20));
            ok.addView(ui.bold("✓ 终极权限已全部就绪！", 15.5f, Ui.ONLINE));
            TextView d = ui.text("已获得 WRITE_SECURE_SETTINGS 与后台剪贴板写入权限，无障碍自愈与无线调试保活均已激活。", 12.5f, Ui.TEXT);
            d.setPadding(0, ui.dp(4), 0, 0);
            ok.addView(d);
            stage.addView(ok);
        }

        // ---- 方式一：无线调试通知栏 6 位验证码配对（免 Root 推荐） ----
        LinearLayout wadb = ui.card();
        wadb.addView(ui.bold("⚡ 方式一：无线调试配对（免 Root 推荐）", 15.5f, Ui.TEXT));
        TextView wsteps = ui.text(
                "1. 若未开启开发者选项：点下方「关于手机」连续点击「版本号」7 次\n"
                + "2. 点「发配对通知并去开发者选项」→ 打开「无线调试」\n"
                + "3. 点进「使用配对码配对设备」看到 6 位数字（别关弹窗！）\n"
                + "4. 直接下拉通知栏，在「群星 · 无线调试配对」里输入 6 位验证码即可自动完成配对与剪贴板/自愈授权",
                12.5f, Ui.SUB);
        wsteps.setPadding(0, ui.dp(6), 0, ui.dp(12));
        wadb.addView(wsteps);

        LinearLayout wbtns = ui.row(8);
        ui.add(wbtns, ui.pill("发配对通知并去开发者选项", 1, new View.OnClickListener() {
            public void onClick(View v) {
                LinkService.start(SetupWizardActivity.this, LinkService.A_WADB_START, null);
                Toast.makeText(SetupWizardActivity.this, "已发配对通知，请在「无线调试」点配对码后下拉通知栏输入", Toast.LENGTH_LONG).show();
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                } catch (Exception e) {
                    try { startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)); } catch (Exception ignored) {}
                }
            }
        }));
        ui.add(wbtns, ui.pill("关于手机", 0, new View.OnClickListener() {
            public void onClick(View v) {
                try { startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)); }
                catch (Exception e) { Toast.makeText(SetupWizardActivity.this, "请打开系统设置 → 关于手机 → 连点 7 次版本号", Toast.LENGTH_SHORT).show(); }
            }
        }));
        wadb.addView(wbtns);
        stage.addView(wadb);

        // ---- 方式二：Shizuku（免 Root 备选） ----
        boolean hasShizuku = isShizukuInstalled(this);
        LinearLayout shiz = ui.card();
        LinearLayout srow = ui.row(10);
        LinearLayout sinfo = new LinearLayout(this);
        sinfo.setOrientation(LinearLayout.VERTICAL);
        sinfo.addView(ui.bold("🧩 方式二：Shizuku（免 Root 备选）", 15, Ui.TEXT));
        TextView sd = ui.text(hasShizuku
                ? "已检测到本机安装 Shizuku，启动 Shizuku 后在电脑端「星枢」切到 Shizuku 模式即可免 Root 授权全部能力。"
                : "如果你习惯用 Shizuku，可先安装 Shizuku 并通过无线调试启动，再配合群星免 Root 运行。",
                12, Ui.SUB);
        sd.setPadding(0, ui.dp(3), 0, 0);
        sinfo.addView(sd);
        ui.addWeighted(srow, sinfo);
        if (hasShizuku) {
            ui.add(srow, ui.pill("打开 Shizuku", 0, new View.OnClickListener() {
                public void onClick(View v) {
                    Intent i = getPackageManager().getLaunchIntentForPackage(SHIZUKU_PKG);
                    if (i != null) startActivity(i);
                }
            }));
        }
        shiz.addView(srow);
        stage.addView(shiz);

        // ---- 方式三：已 Root 一键终极授权 ----
        LinearLayout rootCard = ui.card();
        LinearLayout rrow = ui.row(10);
        LinearLayout rinfo = new LinearLayout(this);
        rinfo.setOrientation(LinearLayout.VERTICAL);
        rinfo.addView(ui.bold("👑 方式三：已 Root 一键终极授权", 15, Ui.TEXT));
        TextView rd = ui.text("若设备已获取 KernelSU / Magisk Root，点一下直接写入剪贴板放行、安全设置自愈和无线调试保活。", 12, Ui.SUB);
        rd.setPadding(0, ui.dp(3), 0, 0);
        rinfo.addView(rd);
        ui.addWeighted(rrow, rinfo);
        ui.add(rrow, ui.pill("Root 授权", 1, new View.OnClickListener() {
            public void onClick(View v) { runRootGrant(); }
        }));
        rootCard.addView(rrow);
        stage.addView(rootCard);
    }

    private void runRootGrant() {
        Toast.makeText(this, "正在请求 Root 授权…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                boolean ok = false;
                String err = "";
                try {
                    String cmd = "pm grant com.starry.link android.permission.WRITE_SECURE_SETTINGS; "
                            + "appops set com.starry.link WRITE_CLIPBOARD allow; "
                            + "appops set com.starry.link READ_CLIPBOARD allow; "
                            + "settings put global adb_allowed_connection_time 0; "
                            + "settings put global adb_wifi_enabled 1";
                    Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
                    int code = p.waitFor();
                    ok = (code == 0);
                    if (!ok) err = "su 返回码 " + code;
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final boolean fOk = ok;
                final String fErr = err;
                main.post(new Runnable() {
                    public void run() {
                        Toast.makeText(SetupWizardActivity.this,
                                fOk ? "✓ Root 终极授权成功！" : ("未获得 Root 权限（" + fErr + "）"),
                                Toast.LENGTH_LONG).show();
                        renderStep(0);
                    }
                });
            }
        }, "starry-root-grant").start();
    }

    private LinearLayout permCard(String icon, String title, String desc, boolean granted, String btnText, View.OnClickListener onGo) {
        LinearLayout c = ui.card();
        LinearLayout row = ui.row(12);
        TextView ic = ui.text(icon, 22, Ui.TEXT);
        ic.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34));
        row.addView(ic, ilp);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.addView(ui.bold(title, 15, Ui.TEXT));
        TextView d = ui.text(desc, 12, Ui.SUB);
        d.setPadding(0, ui.dp(3), 0, 0);
        info.addView(d);
        ui.addWeighted(row, info);

        if (granted) {
            TextView ok = ui.bold("✓ 已开启", 12.5f, Ui.ONLINE);
            ok.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
            ok.setBackground(ui.pillBg(Ui.alpha(Ui.ONLINE, 0x1E), Ui.alpha(Ui.ONLINE, 0x55), 999));
            ui.add(row, ok);
        } else {
            ui.add(row, ui.pill(btnText, 1, onGo));
        }
        c.addView(row);
        return c;
    }

    // ---------------- 第 5 步：连接电脑 ----------------
    private void buildConnectPc() {
        stage.addView(ui.bold("连接你的电脑", 22, Ui.TEXT));
        TextView sub = ui.text("请确保电脑上的「群星」正在运行。下面会自动扫描局域网和身边的电脑，点「配对」并在电脑上确认即可，中台地址和口令会自动同步过来。", 13, Ui.SUB);
        sub.setPadding(0, ui.dp(4), 0, ui.dp(14));
        stage.addView(sub);

        LinkService.start(this, LinkService.A_ANNOUNCE, null);

        liveDevBox = new LinearLayout(this);
        liveDevBox.setOrientation(LinearLayout.VERTICAL);
        stage.addView(liveDevBox);
        refreshStepConnectDevices();

        LinearLayout manual = ui.card();
        manual.addView(ui.bold("校园网搜不到电脑？直接填 IP 连接", 14.5f, Ui.TEXT));
        TextView tip = ui.text("校园网通常会开启客户端隔离（屏蔽局域网广播），填电脑的局域网 IP 或 Tailscale IP（100.x）即可直接握手。", 12, Ui.SUB);
        tip.setPadding(0, ui.dp(3), 0, ui.dp(10));
        manual.addView(tip);

        final EditText ipEdit = ui.input(LinkService.prefs(this).getString("unicast", ""), "如 192.168.1.25 或 100.x.x.x");
        manual.addView(ipEdit);

        LinearLayout row = ui.row(8);
        ui.add(row, ui.pill("直连该地址", 1, new View.OnClickListener() {
            public void onClick(View v) {
                String raw = ipEdit.getText().toString().trim();
                if (raw.isEmpty()) { Toast.makeText(SetupWizardActivity.this, "先输入电脑的 IP 地址", Toast.LENGTH_SHORT).show(); return; }
                LinkService.prefs(SetupWizardActivity.this).edit().putString("unicast", raw).apply();
                LinkManager l = LinkService.lm;
                if (l != null) {
                    for (String h : raw.split("[,\\s]+")) {
                        String host = h.trim();
                        if (!host.isEmpty()) l.dialDirect(host, LinkManager.UDP_PORT);
                    }
                    LinkService.start(SetupWizardActivity.this, LinkService.A_ANNOUNCE, null);
                }
                Toast.makeText(SetupWizardActivity.this, "正在连接 " + raw + "…", Toast.LENGTH_SHORT).show();
            }
        }));
        ui.add(row, ui.pill("重新扫描", 0, new View.OnClickListener() {
            public void onClick(View v) {
                LinkService.start(SetupWizardActivity.this, LinkService.A_ANNOUNCE, null);
                Toast.makeText(SetupWizardActivity.this, "已重新广播搜索", Toast.LENGTH_SHORT).show();
            }
        }));
        manual.addView(row);
        stage.addView(manual);
    }

    private void refreshStepConnectDevices() {
        if (liveDevBox == null) return;
        liveDevBox.removeAllViews();

        if (hubConfigured(this)) {
            LinearLayout ok = ui.card();
            ok.setBackground(ui.pillBg(Ui.alpha(Ui.ONLINE, 0x1A), Ui.alpha(Ui.ONLINE, 0x66), 20));
            ok.addView(ui.bold("✨ 已连上群星中台，配置同步完成！", 15.5f, Ui.ONLINE));
            TextView d = ui.text("电脑已自动把中台地址和加密口令同步到这台手机，点下方「进入群星面板」就能直接开始使用。", 12.5f, Ui.TEXT);
            d.setPadding(0, ui.dp(4), 0, 0);
            ok.addView(d);
            liveDevBox.addView(ok);
            nextBtn.setText("✨ 进入群星面板");
        }

        LinkManager lm = LinkService.lm;
        List<LinkManager.Device> ds = lm == null ? new ArrayList<LinkManager.Device>() : lm.devices();
        if (ds.isEmpty()) {
            LinearLayout wait = ui.card();
            wait.addView(ui.bold("正在搜索附近的群星电脑…", 14.5f, Ui.TEXT));
            TextView w = ui.text("• 确认手机和电脑连在同一个 Wi-Fi，或两边都已打开 Tailscale\n• 电脑端「群星」托盘/菜单栏正在运行", 12.5f, Ui.SUB);
            w.setPadding(0, ui.dp(4), 0, 0);
            wait.addView(w);
            liveDevBox.addView(wait);
            return;
        }

        for (final LinkManager.Device d : ds) {
            LinearLayout c = ui.card();
            LinearLayout row = ui.row(10);
            boolean online = d.isConnected();
            ui.add(row, ui.avatar(d.type, online));

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            info.addView(ui.bold(d.name == null ? d.id : d.name, 15.5f, Ui.TEXT));
            String stateTxt = d.isPaired() ? "✓ 已配对" : (d.pair == LinkManager.PairState.REQUESTED_BY_PEER ? "请求与你配对"
                    : d.pair == LinkManager.PairState.REQUESTED_BY_US ? "请在电脑上点同意" : "发现设备 · 待配对");
            TextView sub = ui.text((online ? "在线 · " + d.address : "离线") + " · " + stateTxt, 12, online ? Ui.SUB : Ui.DIM);
            sub.setPadding(0, ui.dp(2), 0, 0);
            info.addView(sub);
            ui.addWeighted(row, info);

            if (d.pair == LinkManager.PairState.REQUESTED_BY_PEER) {
                ui.add(row, ui.pill("接受配对", 1, new View.OnClickListener() {
                    public void onClick(View v) { LinkService.start(SetupWizardActivity.this, LinkService.A_ACCEPT, d.id); }
                }));
            } else if (d.isPaired()) {
                TextView ok = ui.bold("已配对", 12.5f, Ui.ONLINE);
                ok.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
                ok.setBackground(ui.pillBg(Ui.alpha(Ui.ONLINE, 0x1E), Ui.alpha(Ui.ONLINE, 0x55), 999));
                ui.add(row, ok);
            } else if (online) {
                ui.add(row, ui.pill("一键配对", 1, new View.OnClickListener() {
                    public void onClick(View v) { LinkService.start(SetupWizardActivity.this, LinkService.A_PAIR, d.id); }
                }));
            }
            c.addView(row);

            if (d.pair == LinkManager.PairState.REQUESTED_BY_PEER || d.pair == LinkManager.PairState.REQUESTED_BY_US) {
                LinearLayout code = new LinearLayout(this);
                code.setOrientation(LinearLayout.VERTICAL);
                code.setGravity(Gravity.CENTER);
                code.setPadding(0, ui.dp(8), 0, ui.dp(8));
                code.setBackground(ui.pillBg(Ui.alpha(ui.acc, 0x18), Ui.alpha(ui.acc, 0x44), 12));
                code.addView(ui.text("核对电脑与手机上的 6 位验证码一致", 11.5f, Ui.SUB));
                TextView k = ui.bold(d.verificationKey(), 22, ui.acc);
                k.setLetterSpacing(.18f);
                code.addView(k);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.topMargin = ui.dp(10);
                c.addView(code, lp);
            }
            liveDevBox.addView(c);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == REQ_BLE) startService(new Intent(this, LinkService.class).setAction(LinkService.A_BLE));
        renderStep(0);
    }
}

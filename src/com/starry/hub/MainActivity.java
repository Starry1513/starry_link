package com.starry.hub;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;

import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * 群星（安卓）：全屏打开电脑上的 Starry Hub 面板（和托盘面板同一个页面，所有功能都在），
 * 同时常驻"信标"让电脑在局域网里认出这台设备。
 * 地址按顺序试（先局域网再 Tailscale），用口令登录（局域网里也能用，不用开 Tailscale）。
 * 电脑可以用 adb 一键写入配置：am start -n com.starry.hub/.MainActivity --es id pad --es secret … --es hub "192.168.0.229:8787,100.79.92.113:8787"
 */
public class MainActivity extends Activity {
    private WebView web;
    private TextView msg;
    private LinearLayout cover;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private String hub = null;
    private boolean pageLoaded = false;
    private int connectGen = 0;
    private final Runnable retryConnect = new Runnable() { public void run() { if (!isFinishing() && !isDestroyed()) connect(); } };
    private ValueCallback<Uri[]> fileCb;
    private StarField sky;
    private LinearLayout waitActions;
    static final String[] THEME_KEYS = {"nebula", "aurora", "gold", "crimson", "ice", "deep"};
    private int themeIdx() { String t = Beacon.prefs(this).getString("theme", "nebula"); for (int i = 0; i < THEME_KEYS.length; i++) if (THEME_KEYS[i].equals(t)) return i; return 0; }
    private int accent() { try { return Color.parseColor(Beacon.prefs(this).getString("accent", "")); } catch (Exception e) { return StarField.accent(themeIdx()); } }

    /** 面板网页换主题时告诉 App：状态栏、加载页跟着变 */
    private Button star;
    public class Bridge {
        /** 面板「星链」页里的「本机星链」按钮：进原生的群星链接页（配对、聊天、发文件） */
        @JavascriptInterface public void openLink() { ui.post(new Runnable() { public void run() { MainActivity.this.openLink(); } }); }
        @JavascriptInterface public void theme(final String key, final String acc) {
            Beacon.prefs(MainActivity.this).edit().putString("theme", key).putString("accent", acc == null ? "" : acc).apply();
            ui.post(new Runnable() { public void run() { paintBars(); if (sky != null) sky.setTheme(themeIdx()); } });
        }
    }
    private void paintBars() { int b = StarField.base(themeIdx()); getWindow().setStatusBarColor(b); getWindow().setNavigationBarColor(b); if (web != null) web.setBackgroundColor(b); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        take(getIntent());

        FrameLayout root = new FrameLayout(this);
        sky = new StarField(this, themeIdx());
        root.addView(sky, new FrameLayout.LayoutParams(-1, -1));
        web = new WebView(this);
        web.addJavascriptInterface(new Bridge(), "StarryNative");
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setUserAgentString(s.getUserAgentString() + " StarryHubAndroid/1.0");
        web.setBackgroundColor(Color.TRANSPARENT);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame()) {
                    pageLoaded = false;
                    show("连不上群星：" + e.getDescription() + "\n重新找…");
                    ui.removeCallbacks(retryConnect);
                    ui.postDelayed(retryConnect, 3000);
                }
            }
            @Override public void onPageFinished(WebView v, String url) {
                if (url != null && !url.contains("/login")) {
                    pageLoaded = true;
                    cover.setVisibility(View.GONE);
                    if (star != null) star.setVisibility(View.GONE);
                    if (sky != null) sky.setVisibility(View.GONE);
                }
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (hub != null && sameOrigin(hub, u)) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }   // 外部链接交给浏览器
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {   // 面板里"发文件"
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                try { startActivityForResult(p.createIntent(), 9); } catch (Exception e) { fileCb = null; return false; }
                return true;
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));

        cover = new LinearLayout(this);
        cover.setOrientation(LinearLayout.VERTICAL);
        cover.setGravity(Gravity.CENTER);
        cover.setBackgroundColor(Color.TRANSPARENT);
        TextView t = new TextView(this);
        t.setText("✦  群 星");
        t.setTextSize(34);
        t.setLetterSpacing(0.2f);
        t.setTextColor(accent());
        t.setShadowLayer(24, 0, 0, accent());
        t.setGravity(Gravity.CENTER);
        cover.addView(t);
        TextView en = new TextView(this);
        en.setText("S T A R R Y   H U B");
        en.setTextSize(11);
        en.setTextColor(0x99A4ADC2);
        en.setGravity(Gravity.CENTER);
        cover.addView(en);
        msg = new TextView(this);
        msg.setTextColor(Color.rgb(164, 173, 194));
        msg.setGravity(Gravity.CENTER);
        msg.setPadding(40, 30, 40, 30);
        cover.addView(msg);
        root.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        paintBars();

        Beacon.start(this);    // = 群星链接常驻服务
        // 星链按钮：只在还没连上面板时显示（连上后入口在面板「星链」页的「本机星链」按钮，不和底栏重叠）
        star = new Button(this); star.setText("✦ 星链"); star.setAllCaps(false); star.setTextColor(Color.WHITE);
        star.setBackground(StarField.button(this, accent(), true));
        star.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { openLink(); } });
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        int m = (int) (16 * getResources().getDisplayMetrics().density); sp.setMargins(m, m, m, m + m);
        root.addView(star, sp);
        // 电脑经星链发来中台地址 + 口令（配对过才会发）→ 仅在尚未连上面板时就地重连，绝不调用 recreate() 造成反复重启与残影
        cfgRx = new BroadcastReceiver() {
            public void onReceive(Context c, Intent i) {
                ui.post(new Runnable() {
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        if (pageLoaded && hub != null && cover.getVisibility() != View.VISIBLE) return;
                        if (Beacon.configured(MainActivity.this)) {
                            if (waitActions != null) { cover.removeView(waitActions); waitActions = null; }
                            connect();
                        }
                    }
                });
            }
        };
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(cfgRx, new IntentFilter(Beacon.CFG_ACTION), Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(cfgRx, new IntentFilter(Beacon.CFG_ACTION));
        if (Beacon.configured(this)) connect(); else waitPairing();
    }
    private BroadcastReceiver cfgRx;
    @Override protected void onDestroy() {
        connectGen++;
        ui.removeCallbacksAndMessages(null);
        try { unregisterReceiver(cfgRx); } catch (Exception ignored) { }
        if (web != null) {
            try {
                web.stopLoading();
                ViewGroup p = (ViewGroup) web.getParent();
                if (p != null) p.removeView(web);
                web.destroy();
            } catch (Exception ignored) { }
            web = null;
        }
        super.onDestroy();
    }
    private void openLink() { startActivity(new Intent(this, com.starry.link.android.MainActivity.class)); }

    /** 还没拿到中台地址：引导进入分步新手向导（权限授权 → 配对电脑 → 自动下发地址和口令） */
    private void waitPairing() {
        cover.setVisibility(View.VISIBLE);
        if (sky != null) sky.setVisibility(View.VISIBLE);
        msg.setText("欢迎使用群星\n\n只需 3 步完成权限授权并连上你的电脑，\n电脑会自动同步地址与加密口令，无需手动填写");
        if (waitActions != null) { cover.removeView(waitActions); waitActions = null; }
        waitActions = new LinearLayout(this);
        waitActions.setOrientation(LinearLayout.VERTICAL);
        waitActions.setGravity(Gravity.CENTER_HORIZONTAL);
        Button start = new Button(this);
        start.setText("✨ 开始配置（3 步连上电脑）");
        start.setAllCaps(false);
        start.setTextColor(Color.WHITE);
        start.setBackground(StarField.button(this, accent(), true));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
        slp.topMargin = (int) (10 * getResources().getDisplayMetrics().density);
        start.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, com.starry.link.android.SetupWizardActivity.class));
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
            }
        });
        waitActions.addView(start, slp);

        Button manual = new Button(this); manual.setText("手动填写地址（备用）"); manual.setAllCaps(false); manual.setTextColor(0x99A4ADC2);
        manual.setBackgroundColor(Color.TRANSPARENT);
        manual.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { setupForm(); } });
        waitActions.addView(manual);
        cover.addView(waitActions);

        if (!getSharedPreferences("link", MODE_PRIVATE).getBoolean("wizard_done", false)) {
            ui.postDelayed(new Runnable() {
                public void run() {
                    if (!isFinishing() && !Beacon.configured(MainActivity.this)) {
                        startActivity(new Intent(MainActivity.this, com.starry.link.android.SetupWizardActivity.class));
                        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
                    }
                }
            }, 350);
        }
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); if (take(i)) { Beacon.start(this); connect(); } }

    /** 电脑用 adb 传进来的配置 */
    private boolean take(Intent in) {
        if (in == null || !in.hasExtra("secret")) return false;
        SharedPreferences.Editor e = Beacon.prefs(this).edit().putString("secret", in.getStringExtra("secret"));
        if (in.hasExtra("id")) e.putString("id", in.getStringExtra("id"));
        if (in.hasExtra("name")) e.putString("name", in.getStringExtra("name"));
        if (in.hasExtra("hub")) e.putString("hub", in.getStringExtra("hub"));
        e.apply();
        return true;
    }

    private void show(final String s) {
        ui.post(new Runnable() {
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                if (sky != null) sky.setVisibility(View.VISIBLE);
                cover.setVisibility(View.VISIBLE);
                if (star != null) star.setVisibility(View.VISIBLE);
                msg.setText(s);
            }
        });
    }

    private static boolean sameOrigin(String base, Uri u) {
        if (base == null || u == null || u.getHost() == null) return false;
        Uri bu = Uri.parse(Beacon.baseUrl(base));
        if (bu.getHost() == null || !bu.getHost().equalsIgnoreCase(u.getHost())) return false;
        int bp = bu.getPort() > 0 ? bu.getPort() : ("https".equalsIgnoreCase(bu.getScheme()) ? 443 : 80);
        int up = u.getPort() > 0 ? u.getPort() : ("https".equalsIgnoreCase(u.getScheme()) ? 443 : 80);
        return bp == up;
    }

    /** 按顺序试每个地址（内网直连 → 常驻主机 HTTPS/IP → Tailscale），第一个能连上的就用 */
    private void connect() {
        final int gen = ++connectGen;
        ui.removeCallbacks(retryConnect);
        show("正在找电脑或常驻主机上的群星…");
        new Thread(new Runnable() { public void run() {
            final String key = Beacon.secret(MainActivity.this);
            for (String h : Beacon.hubs(MainActivity.this).split(",")) {
                if (gen != connectGen || isFinishing() || isDestroyed()) return;
                h = h.trim(); if (h.isEmpty()) continue;
                final String base = Beacon.baseUrl(h);
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/agent/ping?id=" + Beacon.id(MainActivity.this)).openConnection();
                    c.setConnectTimeout(2500); c.setReadTimeout(3000);
                    c.setRequestProperty("Authorization", "Bearer " + key);
                    int code = c.getResponseCode(); c.disconnect();
                    if (code == 200) {
                        if (gen != connectGen || isFinishing() || isDestroyed()) return;
                        hub = base;
                        final String url = base + "/login?key=" + URLEncoder.encode(key, "UTF-8");
                        ui.post(new Runnable() { public void run() { if (gen == connectGen && web != null && !isFinishing() && !isDestroyed()) web.loadUrl(url); } });
                        return;
                    }
                } catch (Exception ignored) { }
            }
            if (gen != connectGen || isFinishing() || isDestroyed()) return;
            show("找不到群星主机\n（电脑或常驻服务器开着吗？网络或 Tailscale 连着吗？）\n10 秒后再试");
            ui.postDelayed(retryConnect, 10000);
        }}).start();
    }

    private void setupForm() {
        cover.removeAllViews();
        cover.setPadding(60, 60, 60, 60);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(48, 40, 48, 40);
        card.setBackground(StarField.glass(this, accent()));
        cover.addView(card, new LinearLayout.LayoutParams(Math.min(getResources().getDisplayMetrics().widthPixels - 120, 1100), -2));
        LinearLayout box = cover; cover = card;
        TextView t = new TextView(this); t.setText("✦ 连接群星"); t.setTextSize(24); t.setTextColor(accent()); t.setShadowLayer(16, 0, 0, accent()); cover.addView(t);
        final EditText h = new EditText(this); h.setHint("主机地址（逗号分隔，支持 https:// 常驻主机），如 192.168.0.229:8787,https://starry.example.com"); h.setText("192.168.0.229:8787,100.79.92.113:8787"); h.setTextColor(Color.WHITE); cover.addView(h);
        final EditText k = new EditText(this); k.setHint("口令（群星 config.json 的 beacon.secret）"); k.setTextColor(Color.WHITE); cover.addView(k);
        final EditText i = new EditText(this); i.setHint("这台设备在群星里的 id，例如 pad"); i.setText(Build.MODEL.toLowerCase().replace(' ', '-')); i.setTextColor(Color.WHITE); cover.addView(i);
        Button go = new Button(this); go.setText("连接"); go.setTextColor(Color.WHITE); go.setBackground(StarField.button(this, accent(), true));
        go.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            Beacon.prefs(MainActivity.this).edit().putString("hub", h.getText().toString().trim()).putString("secret", k.getText().toString().trim())
                .putString("id", i.getText().toString().trim()).apply();
            recreate();
        }});
        cover.addView(go);
        cover = box;
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req == 9 && fileCb != null) { fileCb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data)); fileCb = null; }
    }

    @Override public void onBackPressed() { if (web.canGoBack()) web.goBack(); else moveTaskToBack(true); }
}

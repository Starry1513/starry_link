package com.starry.link.android;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Random;

/** 群星统一的视觉：宇宙背景（和面板网页、群星闪耀同一套主题）+ 玻璃卡片 + 胶囊按钮 */
final class Ui {
    static final String[][] THEMES = {   // 名字, 强调色, 星云1, 星云2, 星云3, 底色
        {"星云紫", "#c9a7ff", "#7c4dff", "#266eff", "#ff5caa", "#05050f"},
        {"极光", "#7ef0c0", "#00be96", "#1e5adc", "#78ffd2", "#02080b"},
        {"星辉金", "#ffd98a", "#c88232", "#503cbe", "#ffbe64", "#06050a"},
        {"绯红", "#ff8fa8", "#d22864", "#5a1eaa", "#ff785a", "#080309"},
        {"冰蓝", "#8fd3ff", "#288cff", "#143caa", "#8ce1ff", "#02050d"},
        {"深空", "#e8ecf5", "#505a82", "#28325a", "#96a0c8", "#020204"}};
    static final int TEXT = 0xFFF2F3FA, SUB = 0xFF9EA3BC, DIM = 0xFF6C7090, ONLINE = 0xFF5BE3A4, WARN = 0xFFFFC46B;

    final Activity a;
    final float d;
    final int theme, acc, base;

    Ui(Activity a) {
        this.a = a;
        d = a.getResources().getDisplayMetrics().density;
        theme = Math.max(0, Math.min(THEMES.length - 1, LinkService.prefs(a).getInt("theme", 0)));
        acc = Color.parseColor(THEMES[theme][1]);
        base = Color.parseColor(THEMES[theme][5]);
        Window w = a.getWindow();
        w.setStatusBarColor(base);
        w.setNavigationBarColor(base);
    }

    int dp(float v) { return (int) (v * d + 0.5f); }
    static int alpha(int color, int a) { return (color & 0x00FFFFFF) | (a << 24); }

    // ---------- 背景 ----------
    StarField sky() { return new StarField(a, theme); }

    static final class StarField extends View {
        private final float[] sx = new float[120], sy = new float[120], sr = new float[120], sp = new float[120];
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String[] t;
        private int lastW, lastH;
        private RadialGradient g1, g2, g3;
        private final android.graphics.Matrix mat = new android.graphics.Matrix();
        private long meteorAt;
        private float mx, my;

        StarField(Context c, int theme) {
            super(c);
            t = THEMES[theme];
            Random r = new Random(7);
            for (int i = 0; i < sx.length; i++) { sx[i] = r.nextFloat(); sy[i] = r.nextFloat(); sr[i] = (float) (Math.pow(r.nextFloat(), 2.2) * 2.2 + .5); sp[i] = r.nextFloat() * 6.28f; }
        }

        private RadialGradient makeBlob(float r, String col, int alpha) {
            int b = Color.parseColor(col) & 0x00FFFFFF;
            return new RadialGradient(0, 0, Math.max(1f, r),
                    new int[]{b | (alpha << 24), b | ((alpha / 3) << 24), b},
                    new float[]{0, .5f, 1}, Shader.TileMode.CLAMP);
        }

        private void drawCachedBlob(Canvas c, RadialGradient g, float x, float y, float r) {
            mat.setTranslate(x, y);
            g.setLocalMatrix(mat);
            p.setShader(g);
            c.drawCircle(x, y, r, p);
            p.setShader(null);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float m = Math.max(w, h);
            if (w != lastW || h != lastH || g1 == null) {
                lastW = w; lastH = h;
                g1 = makeBlob(m * .55f, t[2], 0x50);
                g2 = makeBlob(m * .50f, t[3], 0x46);
                g3 = makeBlob(m * .26f, t[4], 0x26);
            }
            c.drawColor(Color.parseColor(t[5]));
            long now = SystemClock.uptimeMillis();
            float drift = (float) Math.sin(now / 30000.0) * 0.03f;
            drawCachedBlob(c, g1, w * (.85f + drift), h * .10f, m * .55f);
            drawCachedBlob(c, g2, w * (.10f - drift), h * .80f, m * .50f);
            drawCachedBlob(c, g3, w * .55f, h * (.48f + drift), m * .26f);
            for (int i = 0; i < sx.length; i++) {
                float k = .45f + .55f * (float) Math.sin(sp[i] + now / 1000.0 * (.5 + sr[i] * .4));
                p.setColor(Color.argb((int) (210 * k), 255, 255, 255));
                c.drawCircle(sx[i] * w, sy[i] * h, sr[i] * .7f, p);
                if (sr[i] > 1.9f) { p.setColor(Color.argb((int) (36 * k), 255, 255, 255)); c.drawCircle(sx[i] * w, sy[i] * h, sr[i] * 2.6f, p); }
            }
            if (now - meteorAt > 9000 + (sx[(int) (now % sx.length)] * 6000)) { meteorAt = now; mx = w * (.4f + sy[(int) (now % sx.length)] * .6f); my = h * .05f; }
            float life = (now - meteorAt) / 900f;
            if (life < 1) {
                float x = mx - life * w * .35f, y = my + life * h * .18f;
                p.setStrokeWidth(2.5f); p.setColor(Color.argb((int) (230 * (1 - life)), 255, 245, 225));
                c.drawLine(x, y, x + w * .08f, y - h * .04f, p);
            }
            postInvalidateDelayed(48);
        }
    }

    // ---------- 形状 ----------
    GradientDrawable glass(float radius) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0x2E20223F, 0x66090A18});
        g.setCornerRadius(dp(radius));
        g.setStroke(Math.max(1, dp(1)), 0x1FFFFFFF);
        return g;
    }

    GradientDrawable pillBg(int fill, int stroke, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(radius));
        g.setColor(fill);
        if (stroke != 0) g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    RippleDrawable ripple(GradientDrawable bg) {
        return new RippleDrawable(ColorStateList.valueOf(alpha(acc, 0x55)), bg, null);
    }

    // ---------- 组件 ----------
    LinearLayout card() {
        LinearLayout l = new LinearLayout(a);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(glass(20));
        l.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(12);
        l.setLayoutParams(lp);
        return l;
    }

    TextView text(String s, float sp, int color) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(dp(2), 1f);
        return t;
    }

    TextView bold(String s, float sp, int color) {
        TextView t = text(s, sp, color);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    /** 小节标题（卡片外面的那种，带一点字距） */
    TextView section(String s) {
        TextView t = bold(s, 13, SUB);
        t.setLetterSpacing(.12f);
        t.setPadding(dp(4), dp(14), 0, dp(8));
        return t;
    }

    /** 丝滑按压微缩反馈（避免生硬点击） */
    static void pressScale(final View v) {
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, android.view.MotionEvent e) {
                int act = e.getActionMasked();
                if (act == android.view.MotionEvent.ACTION_DOWN) {
                    view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
                } else if (act == android.view.MotionEvent.ACTION_UP || act == android.view.MotionEvent.ACTION_CANCEL) {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
                }
                return false;
            }
        });
    }

    /** 胶囊按钮。kind：0 普通 1 主色 2 危险 */
    TextView pill(String s, int kind, View.OnClickListener l) {
        TextView b = bold(s, 13.5f, kind == 1 ? TEXT : kind == 2 ? 0xFFFF9AA8 : TEXT);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        int fill = kind == 1 ? alpha(acc, 0x4A) : kind == 2 ? 0x22FF5A78 : 0x16FFFFFF;
        int stroke = kind == 1 ? alpha(acc, 0xAA) : kind == 2 ? 0x55FF6E87 : 0x24FFFFFF;
        b.setBackground(ripple(pillBg(fill, stroke, 999)));
        b.setOnClickListener(l);
        b.setClickable(true);
        pressScale(b);
        return b;
    }

    /** 快捷方块：大图标 + 小字 */
    LinearLayout tile(String icon, String label, View.OnClickListener l) {
        LinearLayout t = new LinearLayout(a);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(12), 0, dp(10));
        t.setBackground(ripple(glass(18)));
        t.setClickable(true);
        t.setOnClickListener(l);
        pressScale(t);
        TextView i = text(icon, 22, TEXT);
        i.setGravity(Gravity.CENTER);
        t.addView(i);
        TextView s = text(label, 12, SUB);
        s.setGravity(Gravity.CENTER);
        s.setPadding(0, dp(4), 0, 0);
        t.addView(s);
        return t;
    }

    /** 小圆点 */
    View dot(int color, int sizeDp) {
        View v = new View(a);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        v.setBackground(g);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return v;
    }

    /** 小标签（"群星" / "KDE" / 电量） */
    TextView tag(String s, int color) {
        TextView t = bold(s, 11, color);
        t.setPadding(dp(8), dp(2), dp(8), dp(2));
        t.setBackground(pillBg(alpha(color, 0x22), alpha(color, 0x55), 999));
        return t;
    }

    EditText input(String value, String hint) {
        EditText e = new EditText(a);
        e.setText(value);
        e.setHint(hint);
        e.setTextColor(TEXT);
        e.setHintTextColor(DIM);
        e.setTextSize(14.5f);
        e.setSingleLine();
        e.setInputType(InputType.TYPE_CLASS_TEXT);
        e.setPadding(dp(14), dp(10), dp(14), dp(10));
        e.setBackground(pillBg(0x14FFFFFF, 0x24FFFFFF, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(10);
        e.setLayoutParams(lp);
        return e;
    }

    /** 横向一排，子项之间留空 */
    LinearLayout row(int gapDp) {
        LinearLayout r = new LinearLayout(a);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setTag(gapDp);
        return r;
    }

    void add(LinearLayout row, View v) {
        LinearLayout.LayoutParams lp = v.getLayoutParams() instanceof LinearLayout.LayoutParams
                ? (LinearLayout.LayoutParams) v.getLayoutParams() : new LinearLayout.LayoutParams(-2, -2);
        if (row.getChildCount() > 0) lp.leftMargin = dp((Integer) row.getTag());
        row.addView(v, lp);
    }

    void addWeighted(LinearLayout row, View v) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        if (row.getChildCount() > 0) lp.leftMargin = dp((Integer) row.getTag());
        row.addView(v, lp);
    }

    /** 圆形头像：设备类型图标，在线时外圈亮 */
    TextView avatar(String type, boolean online) {
        String ic = "phone".equals(type) ? "📱" : "tablet".equals(type) ? "📟" : "desktop".equals(type) || "laptop".equals(type) ? "💻" : "✦";
        TextView t = text(ic, 20, TEXT);
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(online ? alpha(acc, 0x30) : 0x14FFFFFF);
        g.setStroke(dp(1.5f), online ? alpha(acc, 0xCC) : 0x22FFFFFF);
        t.setBackground(g);
        t.setLayoutParams(new LinearLayout.LayoutParams(dp(46), dp(46)));
        return t;
    }
}

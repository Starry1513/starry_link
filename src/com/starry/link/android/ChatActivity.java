package com.starry.link.android;

import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 群星聊天区：所有装了群星的设备共用一个对话（像给自己发消息）。宇宙背景 + 气泡 */
public class ChatActivity extends Activity {
    private Ui ui;
    private LinearLayout list;
    private ScrollView sv;
    private EditText input;
    private int lastCount = -1;
    private String lastKey = "";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        ui = new Ui(this);
        FrameLayout root = new FrameLayout(this);
        root.addView(ui.sky(), new FrameLayout.LayoutParams(-1, -1));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        // 顶栏
        LinearLayout bar = ui.row(12);
        bar.setPadding(ui.dp(10), ui.dp(14), ui.dp(18), ui.dp(10));
        TextView back = ui.bold("‹", 30, Ui.TEXT);
        back.setPadding(ui.dp(8), 0, ui.dp(8), ui.dp(4));
        back.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { finish(); } });
        ui.add(bar, back);
        LinearLayout t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        t.addView(ui.bold("群星聊天", 20, Ui.TEXT));
        t.addView(ui.text("所有群星设备共用 · 电脑会同步到 Koofr", 12, Ui.SUB));
        ui.addWeighted(bar, t);
        col.addView(bar);

        sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(ui.dp(14), ui.dp(4), ui.dp(14), ui.dp(12));
        sv.addView(list);
        col.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));

        // 输入栏
        LinearLayout in = ui.row(10);
        in.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(14));
        input = ui.input("", "说点什么，发给所有群星设备");
        input.setSingleLine(false);
        input.setMaxLines(4);
        input.setBackground(ui.pillBg(0x1EFFFFFF, 0x30FFFFFF, 22));
        input.setPadding(ui.dp(18), ui.dp(11), ui.dp(18), ui.dp(11));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, -2, 1);
        in.addView(input, ilp);
        TextView send = ui.bold("➤", 18, Ui.TEXT);
        send.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(Ui.alpha(ui.acc, 0x70));
        g.setStroke(ui.dp(1), Ui.alpha(ui.acc, 0xCC));
        send.setBackground(ui.ripple(g));
        send.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            String s = input.getText().toString().trim();
            if (s.isEmpty()) return;
            input.setText("");
            LinkService.sendChat(s);
        } });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ui.dp(46), ui.dp(46));
        slp.leftMargin = ui.dp(10);
        in.addView(send, slp);
        col.addView(in);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        LinkService.chatListener = new Runnable() { public void run() { refresh(); } };
        refresh();
    }

    @Override
    protected void onPause() {
        LinkService.chatListener = null;
        super.onPause();
    }

    private void refresh() {
        ChatStore cs = LinkService.chat;
        if (cs == null) return;
        java.util.List<ChatStore.Msg> all = cs.all();
        StringBuilder key = new StringBuilder();
        for (ChatStore.Msg m : all) key.append(m.id).append(m.pending.size());
        if (key.toString().equals(lastKey)) return;
        lastKey = key.toString();
        boolean grew = all.size() != lastCount;
        lastCount = all.size();

        list.removeAllViews();
        if (all.isEmpty()) {
            TextView e = ui.text("还没有消息。\n这里发的话，手机、平板、电脑都能看到。", 13.5f, Ui.SUB);
            e.setGravity(Gravity.CENTER);
            e.setPadding(0, ui.dp(80), 0, 0);
            list.addView(e, new LinearLayout.LayoutParams(-1, -2));
            return;
        }
        SimpleDateFormat f = new SimpleDateFormat("M月d日 HH:mm", Locale.CHINA);
        String lastDay = "";
        SimpleDateFormat day = new SimpleDateFormat("M月d日", Locale.CHINA);
        for (ChatStore.Msg m : all) {
            String dd = day.format(new Date(m.ts));
            if (!dd.equals(lastDay)) {
                lastDay = dd;
                TextView dt = ui.text(dd, 11.5f, Ui.DIM);
                dt.setGravity(Gravity.CENTER);
                dt.setPadding(0, ui.dp(12), 0, ui.dp(6));
                list.addView(dt, new LinearLayout.LayoutParams(-1, -2));
            }
            LinearLayout bubble = new LinearLayout(this);
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(ui.dp(14), ui.dp(9), ui.dp(14), ui.dp(9));
            GradientDrawable bg = new GradientDrawable();
            float r = ui.dp(18), s = ui.dp(5);
            bg.setCornerRadii(m.out ? new float[]{r, r, s, s, r, r, r, r} : new float[]{s, s, r, r, r, r, r, r});
            bg.setColor(m.out ? Ui.alpha(ui.acc, 0x40) : 0x2AFFFFFF);
            bg.setStroke(Math.max(1, ui.dp(1)), m.out ? Ui.alpha(ui.acc, 0x77) : 0x22FFFFFF);
            bubble.setBackground(bg);
            if (!m.out) bubble.addView(ui.bold(m.fromName, 12, ui.acc));
            TextView body = ui.text(m.text, 15, Ui.TEXT);
            body.setTextIsSelectable(true);
            bubble.addView(body);
            String meta = f.format(new Date(m.ts)).substring(dd.length()).trim()
                    + (m.out ? (m.pending.isEmpty() ? "  ✓ 已送达" : "  · 等 " + m.pending.size() + " 台上线") : "");
            TextView mt = ui.text(meta, 10.5f, Ui.SUB);
            mt.setGravity(m.out ? Gravity.END : Gravity.START);
            bubble.addView(mt);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.gravity = m.out ? Gravity.END : Gravity.START;
            lp.topMargin = ui.dp(6);
            if (m.out) lp.leftMargin = ui.dp(56); else lp.rightMargin = ui.dp(56);
            list.addView(bubble, lp);
        }
        if (grew) sv.post(new Runnable() { public void run() { sv.fullScroll(View.FOCUS_DOWN); } });
    }
}

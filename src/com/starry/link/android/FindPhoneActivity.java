package com.starry.link.android;

import android.app.Activity;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 找手机：全屏、锁屏上也能显示，点"找到了"停止响铃 */
public class FindPhoneActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#14112b"));
        TextView t = new TextView(this);
        String from = getIntent().getStringExtra("from");
        t.setText("✨ 在这里！\n" + (from == null ? "" : from + " 在找这台设备"));
        t.setTextColor(Color.WHITE);
        t.setTextSize(28);
        t.setGravity(Gravity.CENTER);
        root.addView(t);
        Button ok = new Button(this);
        ok.setText("找到了");
        ok.setTextSize(22);
        ok.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { LinkService.stopRing(); finish(); } });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = 80;
        root.addView(ok, lp);
        setContentView(root);
    }

    @Override
    protected void onDestroy() {
        LinkService.stopRing();
        super.onDestroy();
    }
}

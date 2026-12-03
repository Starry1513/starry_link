package com.starry.link.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

/**
 * 透明、一闪而过的读取窗：安卓 10+ 只有前台窗口能读剪贴板。
 * 由 root 守护进程（starry_clip）在"别的 App 写了剪贴板"时用独立任务拉起：拿到焦点 → 读 → 发给已配对设备 → 立刻关掉。
 * 清单里：透明主题、taskAffinity=""、excludeFromRecents、noHistory —— 关掉后回到原来的界面，不会把群星主界面带出来。
 */
public class ClipReadActivity extends Activity {
    private boolean done;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() { public void run() { finishQuietly(); } }, 1500);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus || done) return;
        done = true;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            ClipData cd = cm.getPrimaryClip();
            if (cd != null && cd.getItemCount() > 0) {
                CharSequence t = cd.getItemAt(0).coerceToText(this);
                if (t != null) LinkService.sendLocalClip(t.toString(), "读取窗");
            }
        } catch (Exception ignored) {}
        finishQuietly();
    }

    private void finishQuietly() {
        if (isFinishing()) return;
        finish();
        overridePendingTransition(0, 0);
    }
}

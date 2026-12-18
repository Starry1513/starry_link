package com.starry.link.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.starry.link.core.LinkManager;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 系统分享菜单 / 划词菜单里的「群星」底部弹出界面：
 *  - 支持 ACTION_SEND / ACTION_SEND_MULTIPLE（文字、链接、图片、任意文件，兼容 EXTRA_STREAM 与 ClipData）
 *  - 支持 ACTION_PROCESS_TEXT（在任意 App 选中文字直接点「群星」跨端发送）
 *  - 可在弹窗里先编辑文字或添加附言，再一键发给指定设备（手机 / 平板 / 电脑）或全部在线设备
 *  - 若星链服务未启动会自动唤醒并刷新在线设备列表
 */
public class ShareActivity extends Activity {
    private static final int REQ_PICK_FILES = 901;
    private static final int REQ_PICK_DIR = 902;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayList<Uri> uris = new ArrayList<Uri>();
    private String initialText = "";
    private Ui ui;
    private EditText textInput;
    private LinearLayout fileListBox;
    private LinearLayout devListBox;
    private TextView statusTxt;
    private TextView saveDirTxt;
    private boolean destroyed;
    private int pollCount;

    private final Runnable uiRefresh = new Runnable() {
        public void run() {
            if (!destroyed) renderDevices();
        }
    };

    private final Runnable pollDevices = new Runnable() {
        public void run() {
            if (destroyed) return;
            renderDevices();
            if (onlineDevices().isEmpty() && pollCount < 8) {
                pollCount++;
                main.postDelayed(this, 600);
            }
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        parseIncomingIntent(getIntent());

        // 确保星链常驻服务在线并立刻广播发现局域网/Tailscale 设备
        LinkService.start(this, LinkService.A_ANNOUNCE, null);

        ui = new Ui(this);
        buildUi();
        renderFiles();
        renderSaveDir();
        renderDevices();
        main.postDelayed(pollDevices, 500);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_PICK_FILES) {
            Set<Uri> seen = new LinkedHashSet<Uri>(uris);
            ClipData cd = data.getClipData();
            if (cd != null) {
                for (int i = 0; i < cd.getItemCount(); i++) {
                    ClipData.Item it = cd.getItemAt(i);
                    if (it != null && it.getUri() != null) seen.add(it.getUri());
                }
            } else if (data.getData() != null) {
                seen.add(data.getData());
            }
            uris.clear();
            uris.addAll(seen);
            renderFiles();
        } else if (req == REQ_PICK_DIR) {
            Uri tree = data.getData();
            if (tree != null) {
                try {
                    int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                    getContentResolver().takePersistableUriPermission(tree, flags);
                } catch (Exception ignored) {}
                String label = tree.getLastPathSegment();
                if (label != null && label.contains(":")) label = label.substring(label.indexOf(':') + 1);
                if (label == null || label.isEmpty()) label = "自定义目录";
                LinkService.prefs(this).edit()
                        .putString("save_tree_uri", tree.toString())
                        .putString("save_tree_label", label)
                        .apply();
                renderSaveDir();
                Toast.makeText(this, "接收保存路径已改为：" + label, Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        main.removeCallbacks(pollDevices);
        main.removeCallbacks(uiRefresh);
        super.onDestroy();
    }

    private void parseIncomingIntent(Intent in) {
        if (in == null) return;
        String action = in.getAction();
        Set<Uri> seen = new LinkedHashSet<Uri>();

        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) seen.add(u);
            CharSequence t = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (t != null && t.length() > 0) initialText = t.toString();
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) seen.addAll(l);
            CharSequence t = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (t != null && t.length() > 0) initialText = t.toString();
        } else if (Build.VERSION.SDK_INT >= 23 && Intent.ACTION_PROCESS_TEXT.equals(action)) {
            CharSequence t = in.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
            if (t != null && t.length() > 0) initialText = t.toString();
        } else if (in.getData() != null) {
            seen.add(in.getData());
        }

        // 兼容通过 ClipData 传入的文件 URI 或文字（ColorOS 文件管理、相册、浏览器常见）
        ClipData cd = in.getClipData();
        if (cd != null) {
            for (int i = 0; i < cd.getItemCount(); i++) {
                ClipData.Item it = cd.getItemAt(i);
                if (it == null) continue;
                if (it.getUri() != null) seen.add(it.getUri());
                if (initialText.isEmpty() && it.getText() != null && it.getText().length() > 0) {
                    initialText = it.getText().toString();
                }
            }
        }
        uris.addAll(seen);
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0x9905060E);
        root.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(0xF5101222);
        float r = ui.dp(24);
        sheetBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        sheetBg.setStroke(ui.dp(1), Ui.alpha(ui.acc, 0x55));
        sheet.setBackground(sheetBg);
        sheet.setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(22));
        sheet.setClickable(true);

        // 顶部拖拽小横条
        View handle = new View(this);
        GradientDrawable hb = new GradientDrawable();
        hb.setColor(0x44FFFFFF);
        hb.setCornerRadius(ui.dp(3));
        handle.setBackground(hb);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ui.dp(40), ui.dp(4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = ui.dp(12);
        sheet.addView(handle, hlp);

        // 标题行：✦ 群星 · 跨端分享 + 刷新 + 关闭
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("✦ 群星 · 跨端分享");
        title.setTextColor(Ui.TEXT);
        title.setTextSize(17);
        title.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        top.addView(title, tlp);

        top.addView(makeChip("刷新设备", false, new View.OnClickListener() {
            public void onClick(View v) {
                pollCount = 0;
                LinkService.start(ShareActivity.this, LinkService.A_ANNOUNCE, null);
                Toast.makeText(ShareActivity.this, "正在重新广播发现设备…", Toast.LENGTH_SHORT).show();
                main.postDelayed(pollDevices, 450);
            }
        }));

        View sp = new View(this);
        top.addView(sp, new LinearLayout.LayoutParams(ui.dp(8), 1));
        top.addView(makeChip("取消", false, new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        }));
        sheet.addView(top);

        // 内容预览区（文件清单 + 选择文件 + 可编辑文字/附言框）
        LinearLayout contentCard = new LinearLayout(this);
        contentCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cbg = new GradientDrawable();
        cbg.setColor(0xCC181B30);
        cbg.setCornerRadius(ui.dp(16));
        cbg.setStroke(ui.dp(1), 0x22FFFFFF);
        contentCard.setBackground(cbg);
        contentCard.setPadding(ui.dp(13), ui.dp(11), ui.dp(13), ui.dp(11));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.topMargin = ui.dp(12);

        LinearLayout fBar = new LinearLayout(this);
        fBar.setGravity(Gravity.CENTER_VERTICAL);
        TextView fLabel = new TextView(this);
        fLabel.setText("文字 / 文件内容");
        fLabel.setTextColor(Ui.SUB);
        fLabel.setTextSize(12);
        fBar.addView(fLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        fBar.addView(makeChip("+ 选文件", false, new View.OnClickListener() {
            public void onClick(View v) {
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");
                pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { startActivityForResult(pick, REQ_PICK_FILES); }
                catch (Exception e) { Toast.makeText(ShareActivity.this, "无法打开文件选择器", Toast.LENGTH_SHORT).show(); }
            }
        }));
        contentCard.addView(fBar);

        fileListBox = new LinearLayout(this);
        fileListBox.setOrientation(LinearLayout.VERTICAL);
        contentCard.addView(fileListBox);

        textInput = new EditText(this);
        textInput.setText(initialText);
        textInput.setHint("输入要发送的文字/链接，或为文件加一段附言…");
        textInput.setTextColor(Ui.TEXT);
        textInput.setHintTextColor(Ui.DIM);
        textInput.setTextSize(13.5f);
        textInput.setMaxLines(4);
        textInput.setMinLines(2);
        textInput.setGravity(Gravity.TOP | Gravity.START);
        GradientDrawable ibg = new GradientDrawable();
        ibg.setColor(0x66060812);
        ibg.setCornerRadius(ui.dp(11));
        ibg.setStroke(ui.dp(1), 0x1FFFFFFF);
        textInput.setBackground(ibg);
        textInput.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = ui.dp(8);
        contentCard.addView(textInput, ilp);

        // 接收保存路径栏（默认 Download/群星，支持自选目录）
        LinearLayout dirRow = new LinearLayout(this);
        dirRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = ui.dp(9);
        saveDirTxt = new TextView(this);
        saveDirTxt.setTextColor(Ui.SUB);
        saveDirTxt.setTextSize(11.5f);
        saveDirTxt.setSingleLine(true);
        saveDirTxt.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        dirRow.addView(saveDirTxt, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        dirRow.addView(makeChip("改保存路径", false, new View.OnClickListener() {
            public void onClick(View v) {
                Intent dirIn = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                dirIn.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try { startActivityForResult(dirIn, REQ_PICK_DIR); }
                catch (Exception e) { Toast.makeText(ShareActivity.this, "系统不支持目录选择", Toast.LENGTH_SHORT).show(); }
            }
        }));
        View dsp = new View(this);
        dirRow.addView(dsp, new LinearLayout.LayoutParams(ui.dp(6), 1));
        dirRow.addView(makeChip("默认", false, new View.OnClickListener() {
            public void onClick(View v) {
                LinkService.prefs(ShareActivity.this).edit().remove("save_tree_uri").remove("save_tree_label").apply();
                renderSaveDir();
                Toast.makeText(ShareActivity.this, "已恢复默认：Download/群星", Toast.LENGTH_SHORT).show();
            }
        }));
        contentCard.addView(dirRow, dlp);
        sheet.addView(contentCard, clp);

        // 目标设备标题 + 状态
        LinearLayout secRow = new LinearLayout(this);
        secRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = ui.dp(14);
        slp.bottomMargin = ui.dp(8);

        TextView sec = new TextView(this);
        sec.setText("选择目标设备（点击即发）");
        sec.setTextColor(Ui.SUB);
        sec.setTextSize(12);
        secRow.addView(sec, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        statusTxt = new TextView(this);
        statusTxt.setTextColor(Ui.ONLINE);
        statusTxt.setTextSize(11.5f);
        secRow.addView(statusTxt);
        sheet.addView(secRow, slp);

        // 可滚动设备列表
        ScrollView sv = new ScrollView(this);
        devListBox = new LinearLayout(this);
        devListBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(devListBox);
        LinearLayout.LayoutParams svlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        svlp.weight = 0;
        sheet.addView(sv, svlp);

        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        root.addView(sheet, flp);
        setContentView(root);
    }

    private void renderFiles() {
        if (fileListBox == null) return;
        fileListBox.removeAllViews();
        if (uris.isEmpty()) return;
        TextView fHead = new TextView(this);
        fHead.setText("📄 已选文件（" + uris.size() + " 个）");
        fHead.setTextColor(ui.acc);
        fHead.setTextSize(12);
        fHead.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = ui.dp(6);
        fileListBox.addView(fHead, hlp);

        int showMax = Math.min(uris.size(), 4);
        for (int i = 0; i < showMax; i++) {
            TextView fi = new TextView(this);
            fi.setText("• " + describeUri(uris.get(i)));
            fi.setTextColor(Ui.TEXT);
            fi.setTextSize(12);
            fi.setSingleLine(true);
            fi.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            LinearLayout.LayoutParams filp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            filp.topMargin = ui.dp(3);
            fileListBox.addView(fi, filp);
        }
        if (uris.size() > showMax) {
            TextView more = new TextView(this);
            more.setText("… 还有 " + (uris.size() - showMax) + " 个文件");
            more.setTextColor(Ui.SUB);
            more.setTextSize(11);
            fileListBox.addView(more);
        }
    }

    private void renderSaveDir() {
        if (saveDirTxt != null) {
            saveDirTxt.setText("📁 接收存至：" + LinkService.saveDirLabel(this));
        }
    }

    private List<LinkManager.Device> onlineDevices() {
        List<LinkManager.Device> ds = new ArrayList<LinkManager.Device>();
        LinkManager lm = LinkService.lm;
        if (lm != null) {
            for (LinkManager.Device d : lm.devices()) {
                if (d.isPaired() && d.isConnected() && d.supports(LinkService.SHARE)) ds.add(d);
            }
        }
        return ds;
    }

    private void renderDevices() {
        if (devListBox == null) return;
        devListBox.removeAllViews();
        final List<LinkManager.Device> ds = onlineDevices();
        statusTxt.setText(ds.isEmpty() ? "搜索中…" : ds.size() + " 台在线");
        statusTxt.setTextColor(ds.isEmpty() ? Ui.WARN : Ui.ONLINE);

        if (ds.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("正在等待已配对的手机 / 平板 / 电脑上线…\n确认它们在同一 Wi-Fi 或 Tailscale 下，可点右上角「刷新设备」。");
            empty.setTextColor(Ui.SUB);
            empty.setTextSize(12.5f);
            empty.setPadding(ui.dp(6), ui.dp(14), ui.dp(6), ui.dp(14));
            devListBox.addView(empty);
            return;
        }

        // 多台在线时顶部提供「发给全部在线设备」一键按钮
        if (ds.size() > 1) {
            LinearLayout allRow = makeDeviceRow("✨", "发给全部在线设备", ds.size() + " 台已配对设备同步接收", "群发", true, new View.OnClickListener() {
                public void onClick(View v) {
                    sendToDevices(ds, "全部 " + ds.size() + " 台在线设备");
                }
            });
            devListBox.addView(allRow);
        }

        for (int i = 0; i < ds.size(); i++) {
            final LinkManager.Device d = ds.get(i);
            String icon = "tablet".equals(d.type) ? "📟" : ("phone".equals(d.type) ? "📱" : "💻");
            String sub = "● 在线" + (d.address != null ? " · " + d.address : "");
            final List<LinkManager.Device> single = new ArrayList<LinkManager.Device>();
            single.add(d);
            devListBox.addView(makeDeviceRow(icon, d.name, sub, "发送", false, new View.OnClickListener() {
                public void onClick(View v) {
                    sendToDevices(single, d.name);
                }
            }));
        }

        // 仅文字分享时额外提供「发到群星聊天」按钮
        if (uris.isEmpty()) {
            LinearLayout chatRow = makeDeviceRow("💬", "发到群星聊天", "所有在线设备立收，离线设备上线自动补发", "发聊天", false, new View.OnClickListener() {
                public void onClick(View v) {
                    String txt = textInput.getText().toString().trim();
                    if (txt.isEmpty()) {
                        Toast.makeText(ShareActivity.this, "内容是空的", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    LinkService.sendChat(txt);
                    Toast.makeText(ShareActivity.this, "已发到群星聊天", Toast.LENGTH_SHORT).show();
                    finish();
                }
            });
            devListBox.addView(chatRow);
        }
    }

    private void sendToDevices(List<LinkManager.Device> targets, String label) {
        String txt = textInput == null ? initialText : textInput.getText().toString().trim();
        if (uris.isEmpty() && txt.isEmpty()) {
            Toast.makeText(this, "没有可发送的内容", Toast.LENGTH_SHORT).show();
            return;
        }
        for (LinkManager.Device d : targets) {
            if (!uris.isEmpty()) {
                LinkService.shareUris(this, d.id, new ArrayList<Uri>(uris));
            }
            if (!txt.isEmpty()) {
                LinkService.shareText(d.id, txt);
            }
        }
        Toast.makeText(this, "已发送给 " + label, Toast.LENGTH_SHORT).show();
        finish();
    }

    private LinearLayout makeDeviceRow(String icon, String name, String sub, String btnText, boolean primary, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(primary ? Ui.alpha(ui.acc, 0x26) : 0xAA191C32);
        bg.setCornerRadius(ui.dp(15));
        bg.setStroke(ui.dp(1), primary ? Ui.alpha(ui.acc, 0x88) : 0x20FFFFFF);
        row.setBackground(bg);
        row.setPadding(ui.dp(13), ui.dp(11), ui.dp(13), ui.dp(11));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = ui.dp(8);
        row.setLayoutParams(rlp);
        row.setOnClickListener(onClick);

        TextView ico = new TextView(this);
        ico.setText(icon);
        ico.setTextSize(19);
        ico.setPadding(0, 0, ui.dp(10), 0);
        row.addView(ico);

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        TextView nm = new TextView(this);
        nm.setText(name);
        nm.setTextColor(Ui.TEXT);
        nm.setTextSize(14.5f);
        nm.setTypeface(null, Typeface.BOLD);
        mid.addView(nm);

        TextView sb = new TextView(this);
        sb.setText(sub);
        sb.setTextColor(primary ? ui.acc : Ui.SUB);
        sb.setTextSize(11.5f);
        mid.addView(sb);
        row.addView(mid, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        row.addView(makeChip(btnText, primary, onClick));
        return row;
    }

    private TextView makeChip(String text, boolean primary, View.OnClickListener onClick) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(primary ? 0xFF0B0B14 : Ui.TEXT);
        b.setTextSize(12);
        b.setTypeface(null, primary ? Typeface.BOLD : Typeface.NORMAL);
        b.setGravity(Gravity.CENTER);
        b.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(primary ? ui.acc : 0x22FFFFFF);
        bg.setCornerRadius(ui.dp(99));
        if (!primary) bg.setStroke(ui.dp(1), 0x33FFFFFF);
        b.setBackground(bg);
        b.setOnClickListener(onClick);
        return b;
    }

    private String describeUri(Uri u) {
        if (u == null) return "未知文件";
        if ("file".equals(u.getScheme())) {
            File f = new File(u.getPath());
            return f.getName() + "（" + LinkService.human(f.length()) + "）";
        }
        ContentResolver cr = getContentResolver();
        Cursor cur = null;
        try {
            cur = cr.query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null);
            if (cur != null && cur.moveToFirst()) {
                String name = cur.getString(0);
                long sz = cur.isNull(1) ? -1 : cur.getLong(1);
                if (name != null && !name.isEmpty()) {
                    return sz >= 0 ? name + "（" + LinkService.human(sz) + "）" : name;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cur != null) cur.close();
        }
        String last = u.getLastPathSegment();
        return last != null ? last : u.toString();
    }
}

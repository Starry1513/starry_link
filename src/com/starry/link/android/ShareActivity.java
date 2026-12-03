package com.starry.link.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import com.starry.link.core.LinkManager;

import java.util.ArrayList;
import java.util.List;

/** 系统分享菜单里的「群星链接」：选一台设备，把文字 / 链接 / 文件发过去 */
public class ShareActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        final Intent in = getIntent();
        final ArrayList<Uri> uris = new ArrayList<Uri>();
        String text = null;
        if (Intent.ACTION_SEND.equals(in.getAction())) {
            Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
            else text = in.getStringExtra(Intent.EXTRA_TEXT);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(in.getAction())) {
            ArrayList<Uri> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) uris.addAll(l);
        } else if (in.getData() != null) {
            uris.add(in.getData());
        }
        final String ftext = text;
        LinkManager lm = LinkService.lm;
        final List<LinkManager.Device> ds = new ArrayList<LinkManager.Device>();
        if (lm != null) for (LinkManager.Device d : lm.devices())
            if (d.isPaired() && d.isConnected() && d.supports(LinkService.SHARE)) ds.add(d);
        if (ds.isEmpty() || (uris.isEmpty() && (ftext == null || ftext.isEmpty()))) {
            Toast.makeText(this, ds.isEmpty() ? "没有在线的已配对设备" : "没有可以发送的内容", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        String[] names = new String[ds.size()];
        for (int k = 0; k < ds.size(); k++) names[k] = ds.get(k).name;
        new AlertDialog.Builder(this).setTitle("发给哪台？")
                .setItems(names, new DialogInterface.OnClickListener() { public void onClick(DialogInterface di, int which) {
                    String id = ds.get(which).id;
                    if (!uris.isEmpty()) LinkService.shareUris(ShareActivity.this, id, uris);
                    else LinkService.shareText(id, ftext);
                    Toast.makeText(ShareActivity.this, "开始发送", Toast.LENGTH_SHORT).show();
                    finish();
                } })
                .setOnCancelListener(new DialogInterface.OnCancelListener() { public void onCancel(DialogInterface di) { finish(); } })
                .show();
    }
}

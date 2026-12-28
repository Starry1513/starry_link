package com.starry.link.android;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import com.starry.link.core.LinkManager;
import com.starry.link.core.Packet;
import com.starry.link.core.Payloads;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 相册备份：电脑（群星中台）问「from 之后新加了哪些照片 / 视频」→ 回列表；再一张张要 → 用文件传输发过去。
 *  只读相机、截图、Pictures 里的东西；不删、不改手机上的文件。 */
final class Photos {
    static final String REQ = "starry.photos.request", RES = "starry.photos";

    static boolean granted(Context c) {
        if (Build.VERSION.SDK_INT >= 33) return c.checkSelfPermission("android.permission.READ_MEDIA_IMAGES") == 0;
        return c.checkSelfPermission("android.permission.READ_EXTERNAL_STORAGE") == 0;
    }

    /** since = DATE_ADDED（秒），只要比它新的；最多 limit 条，按加入时间从旧到新 */
    static void list(Context c, long since, int limit, Packet r) {
        if (!granted(c)) { r.set("error", "手机上没给「群星」读照片的权限"); return; }
        Uri u = MediaStore.Files.getContentUri("external");
        String[] cols = { MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.MIME_TYPE, MediaStore.Files.FileColumns.MEDIA_TYPE };
        String sel = "(" + MediaStore.Files.FileColumns.MEDIA_TYPE + "=? OR " + MediaStore.Files.FileColumns.MEDIA_TYPE + "=?) AND "
                + MediaStore.MediaColumns.DATE_ADDED + ">? AND (" + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE 'DCIM/%' OR "
                + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE 'Pictures/%')";
        String[] args = { String.valueOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE), String.valueOf(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO), String.valueOf(since) };
        List<Object> items = new ArrayList<Object>();
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(u, cols, sel, args, MediaStore.MediaColumns.DATE_ADDED + " ASC");
            while (cur != null && cur.moveToNext() && items.size() < limit) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", cur.getLong(0)); m.put("name", cur.getString(1)); m.put("size", cur.getLong(2));
                m.put("added", cur.getLong(3)); m.put("taken", cur.isNull(4) ? cur.getLong(3) * 1000 : cur.getLong(4));
                m.put("rel", cur.getString(5)); m.put("mime", cur.getString(6)); m.put("video", cur.getInt(7) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO);
                items.add(m);
            }
        } finally { if (cur != null) cur.close(); }
        r.set("items", items);
    }

    /** 把一张照片 / 一个视频发给电脑（文件包上带 backup 标记，电脑存到备份目录，不弹「收到文件」） */
    static void send(Context c, LinkManager lm, LinkManager.Device d, long id, boolean video, String rid) throws Exception {
        Uri u = ContentUris.withAppendedId(video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
        ContentResolver cr = c.getContentResolver();
        String name = "photo"; long size = -1, taken = 0; String rel = "";
        Cursor cur = cr.query(u, new String[]{ MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATE_ADDED }, null, null, null);
        try { if (cur != null && cur.moveToFirst()) { name = cur.getString(0); size = cur.getLong(1); taken = cur.isNull(2) ? cur.getLong(4) * 1000 : cur.getLong(2); rel = cur.getString(3); } } finally { if (cur != null) cur.close(); }
        if (size <= 0) throw new IllegalStateException("找不到这个文件");
        InputStream in = cr.openInputStream(u);
        Packet p = new Packet(LinkService.SHARE).set("filename", name).set("numberOfFiles", 1).set("totalPayloadSize", size)
                .set("lastModified", taken).set("open", false).set("backup", rel == null ? "" : rel).set("taken", taken).set("rid", rid).set("mediaId", id);
        if (!Payloads.send(lm, d, p, in, size, null)) throw new IllegalStateException("发送失败");
    }
}

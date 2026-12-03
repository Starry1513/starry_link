package com.starry.link.android;

import com.starry.link.core.Json;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 群星聊天区（starry.chat）：所有设备共用一个对话流。先存本机 files/chat.jsonl；
 * Koofr 同步留到电脑端内核（设计：每台设备每天一个加密文件，读的时候合并）。
 */
public final class ChatStore {
    public static final class Msg {
        public String id, fromId, fromName, text;
        public long ts;
        public boolean out;
        public List<String> pending = new ArrayList<String>();   // 还没回执的设备
    }

    private final File file;
    private final List<Msg> msgs = new ArrayList<Msg>();

    public ChatStore(File file) {
        this.file = file;
        try {
            if (file.exists()) {
                String all = new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                for (String line : all.split("\n")) {
                    if (line.trim().isEmpty()) continue;
                    Map<String, Object> m = Json.parseObject(line);
                    if ("ack".equals(m.get("k"))) {
                        Msg x = find(Json.asString(m.get("id"), ""));
                        if (x != null) x.pending.remove(Json.asString(m.get("dev"), ""));
                        continue;
                    }
                    Msg x = new Msg();
                    x.id = Json.asString(m.get("id"), "");
                    x.fromId = Json.asString(m.get("fromId"), "");
                    x.fromName = Json.asString(m.get("fromName"), "");
                    x.text = Json.asString(m.get("text"), "");
                    x.ts = Json.asLong(m.get("ts"), 0);
                    x.out = Json.asBool(m.get("out"), false);
                    Object p = m.get("pending");
                    if (p instanceof List) for (Object o : (List<?>) p) x.pending.add(String.valueOf(o));
                    if (find(x.id) == null) msgs.add(x);
                }
            }
        } catch (Exception ignored) {}
    }

    public synchronized List<Msg> all() { return new ArrayList<Msg>(msgs); }

    public synchronized Msg find(String id) {
        for (Msg m : msgs) if (m.id.equals(id)) return m;
        return null;
    }

    public synchronized Msg addOutgoing(String myId, String myName, String text, List<String> recipients) {
        Msg m = new Msg();
        m.id = UUID.randomUUID().toString().replace("-", "");
        m.fromId = myId; m.fromName = myName; m.text = text; m.ts = System.currentTimeMillis(); m.out = true;
        m.pending.addAll(recipients);
        msgs.add(m);
        append(m);
        return m;
    }

    /** 收到别人的消息；已经有了（重发）就返回 null */
    public synchronized Msg addIncoming(String id, String fromId, String fromName, String text, long ts) {
        if (find(id) != null) return null;
        Msg m = new Msg();
        m.id = id; m.fromId = fromId; m.fromName = fromName; m.text = text; m.ts = ts; m.out = false;
        msgs.add(m);
        append(m);
        return m;
    }

    public synchronized void acked(String id, String dev) {
        Msg m = find(id);
        if (m == null || !m.pending.remove(dev)) return;
        Map<String, Object> a = new LinkedHashMap<String, Object>();
        a.put("k", "ack"); a.put("id", id); a.put("dev", dev);
        write(Json.stringify(a));
    }

    public synchronized List<Msg> pendingFor(String dev) {
        List<Msg> l = new ArrayList<Msg>();
        for (Msg m : msgs) if (m.out && m.pending.contains(dev)) l.add(m);
        return l;
    }

    private void append(Msg m) {
        Map<String, Object> o = new LinkedHashMap<String, Object>();
        o.put("id", m.id); o.put("fromId", m.fromId); o.put("fromName", m.fromName); o.put("text", m.text);
        o.put("ts", m.ts); o.put("out", m.out); o.put("pending", m.pending);
        write(Json.stringify(o));
    }

    private void write(String line) {
        try {
            FileOutputStream out = new FileOutputStream(file, true);
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {}
    }
}

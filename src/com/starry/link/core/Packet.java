package com.starry.link.core;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** KDE Connect 网络包：一行 UTF-8 JSON + '\n' —— {"id":毫秒,"type":"kdeconnect.xxx","body":{…}} */
public final class Packet {
    public static final String IDENTITY = "kdeconnect.identity";
    public static final String PAIR = "kdeconnect.pair";
    public static final String PING = "kdeconnect.ping";
    public static final String CLIPBOARD = "kdeconnect.clipboard";
    public static final String CLIPBOARD_CONNECT = "kdeconnect.clipboard.connect";

    public long id;
    public String type;
    public Map<String, Object> body = new LinkedHashMap<String, Object>();
    public long payloadSize = -1;
    public Map<String, Object> payloadTransferInfo;

    public Packet(String type) {
        this.type = type;
        this.id = System.currentTimeMillis();
    }

    public Packet set(String k, Object v) { body.put(k, v); return this; }

    public String getString(String k, String def) { return Json.asString(body.get(k), def); }
    public long getLong(String k, long def) { return Json.asLong(body.get(k), def); }
    public boolean getBool(String k, boolean def) { return Json.asBool(body.get(k), def); }
    public boolean has(String k) { return body.containsKey(k); }

    public byte[] serialize() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("type", type);
        m.put("body", body);
        if (payloadSize >= 0) {
            m.put("payloadSize", payloadSize);
            if (payloadTransferInfo != null) m.put("payloadTransferInfo", payloadTransferInfo);
        }
        return (Json.stringify(m) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unchecked")
    public static Packet parse(String line) {
        Map<String, Object> m = Json.parseObject(line.trim());
        Packet p = new Packet(Json.asString(m.get("type"), ""));
        p.id = Json.asLong(m.get("id"), 0);
        Object b = m.get("body");
        if (b instanceof Map) p.body = (Map<String, Object>) b;
        if (m.containsKey("payloadSize")) p.payloadSize = Json.asLong(m.get("payloadSize"), -1);
        Object ti = m.get("payloadTransferInfo");
        if (ti instanceof Map) p.payloadTransferInfo = (Map<String, Object>) ti;
        return p;
    }

    @Override public String toString() { return new String(serialize(), StandardCharsets.UTF_8).trim(); }
}

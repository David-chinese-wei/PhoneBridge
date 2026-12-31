package com.dianxing.phonebridge.trackpad;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 触控板触点线协议编解码（与 PC 端 PhoneBridge.Core.Input.TouchpadWire 完全一致）：
 * byte0=1(版本), byte1=kind(1=触点帧), byte2=count(0..5)，随后每个触点 int32 id + uint16 x + uint16 y（小端）。
 * 纯 Java 无 Android 依赖，便于 JUnit 单元测试。
 */
public final class TrackpadPacket {
    public static final int VERSION = 1;
    public static final int KIND_CONTACTS = 1;
    public static final int KIND_BUTTON = 2;
    public static final int MAX_CONTACTS = 5;

    public static final class Contact {
        public final int id;
        public final float x;
        public final float y;

        public Contact(int id, float x, float y) {
            this.id = id;
            this.x = x;
            this.y = y;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Contact)) return false;
            Contact other = (Contact) o;
            return id == other.id
                    && Math.abs(x - other.x) < 1.0e-4f
                    && Math.abs(y - other.y) < 1.0e-4f;
        }
    }

    private TrackpadPacket() {}

    /** 专用鼠标按键包：不携带触点坐标（不移动光标），PC 端只做一次标准按下+抬起。 */
    public static byte[] encodeButton(boolean right) {
        return new byte[]{ (byte) VERSION, (byte) KIND_BUTTON, (byte) (right ? 1 : 0) };
    }

    public static byte[] encode(List<Contact> contacts) {
        int n = contacts == null ? 0 : Math.min(contacts.size(), MAX_CONTACTS);
        ByteArrayOutputStream out = new ByteArrayOutputStream(3 + n * 8);
        out.write(VERSION);
        out.write(KIND_CONTACTS);
        out.write(n);
        for (int i = 0; i < n; i++) {
            Contact c = contacts.get(i);
            int id = c.id;
            out.write(id & 0xFF);
            out.write((id >> 8) & 0xFF);
            out.write((id >> 16) & 0xFF);
            out.write((id >> 24) & 0xFF);
            int xi = Math.round(Math.max(0f, Math.min(1f, c.x)) * 65535f);
            int yi = Math.round(Math.max(0f, Math.min(1f, c.y)) * 65535f);
            out.write(xi & 0xFF);
            out.write((xi >> 8) & 0xFF);
            out.write(yi & 0xFF);
            out.write((yi >> 8) & 0xFF);
        }
        return out.toByteArray();
    }

    public static List<Contact> decode(byte[] data) {
        List<Contact> out = new ArrayList<Contact>();
        if (data == null || data.length < 3 || (data[0] & 0xFF) != VERSION || (data[1] & 0xFF) != KIND_CONTACTS) {
            return out;
        }
        int n = data[2] & 0xFF;
        if (n > MAX_CONTACTS || data.length < 3 + n * 8) return out;
        for (int i = 0; i < n; i++) {
            int off = 3 + i * 8;
            int id = (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8)
                    | ((data[off + 2] & 0xFF) << 16) | ((data[off + 3] & 0xFF) << 24);
            int xi = (data[off + 4] & 0xFF) | ((data[off + 5] & 0xFF) << 8);
            int yi = (data[off + 6] & 0xFF) | ((data[off + 7] & 0xFF) << 8);
            out.add(new Contact(id, xi / 65535f, yi / 65535f));
        }
        return out;
    }
}

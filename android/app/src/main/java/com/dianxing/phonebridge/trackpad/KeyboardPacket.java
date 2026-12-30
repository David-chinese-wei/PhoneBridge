package com.dianxing.phonebridge.trackpad;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 电脑键盘线协议 v1（与 PC 端 PhoneBridge.Core.Input.KeyboardWire 严格一致，小端）：
 * byte0 = 1 (version)
 * byte1 = kind：1=Text(UTF-8 提交文本)，2=KeyDown，3=KeyUp，4=KeyTap
 * byte2 = mods：bit0 Ctrl(1)、bit1 Shift(2)、bit2 Alt(4)、bit3 Win(8)
 * byte3 = 0 (reserved)
 * byte4..7 = int32 LE vkCode（Windows 虚拟键码 VK，Text 帧为 0）
 * kind=1 时 byte8..end 为 UTF-8 字节。
 * 纯 Java 无 Android 依赖，供 JUnit 单元测试。
 */
public final class KeyboardPacket {
    public static final int VERSION = 1;
    public static final int KIND_TEXT = 1;
    public static final int KIND_KEY_DOWN = 2;
    public static final int KIND_KEY_UP = 3;
    public static final int KIND_KEY_TAP = 4;

    public static final int MOD_NONE = 0;
    public static final int MOD_CTRL = 1;
    public static final int MOD_SHIFT = 2;
    public static final int MOD_ALT = 4;
    public static final int MOD_WIN = 8;

    public static final int HEADER_SIZE = 8;
    public static final int MAX_TEXT_BYTES = 2048;

    // 常用 Windows 虚拟键码 VK
    public static final int VK_BACK = 0x08;
    public static final int VK_TAB = 0x09;
    public static final int VK_RETURN = 0x0D;
    public static final int VK_SHIFT = 0x10;
    public static final int VK_CONTROL = 0x11;
    public static final int VK_MENU = 0x12;
    public static final int VK_ESCAPE = 0x1B;
    public static final int VK_SPACE = 0x20;
    public static final int VK_PRIOR = 0x21;
    public static final int VK_NEXT = 0x22;
    public static final int VK_END = 0x23;
    public static final int VK_HOME = 0x24;
    public static final int VK_LEFT = 0x25;
    public static final int VK_UP = 0x26;
    public static final int VK_RIGHT = 0x27;
    public static final int VK_DOWN = 0x28;
    public static final int VK_DELETE = 0x2E;
    public static final int VK_LWIN = 0x5B;

    private KeyboardPacket() {
    }

    public static byte[] encodeText(String text) {
        if (text == null || text.length() == 0) {
            throw new IllegalArgumentException("文本不能为空");
        }
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException("单帧文本超过 " + MAX_TEXT_BYTES + " 字节，请先分片");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(HEADER_SIZE + utf8.length);
        writeHeader(out, KIND_TEXT, MOD_NONE, 0);
        out.write(utf8, 0, utf8.length);
        return out.toByteArray();
    }

    public static byte[] encodeKey(int kind, int vkCode) {
        return encodeKey(kind, vkCode, MOD_NONE);
    }

    public static byte[] encodeKey(int kind, int vkCode, int mods) {
        if (kind < KIND_KEY_DOWN || kind > KIND_KEY_TAP) {
            throw new IllegalArgumentException("非法键盘事件类型：" + kind);
        }
        if (vkCode < 1 || vkCode > 0xFE) {
            throw new IllegalArgumentException("非法 VK 键码：" + vkCode);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(HEADER_SIZE);
        writeHeader(out, kind, mods, vkCode);
        return out.toByteArray();
    }

    private static void writeHeader(ByteArrayOutputStream out, int kind, int mods, int vk) {
        out.write(VERSION);
        out.write(kind & 0xFF);
        out.write(mods & 0x0F);
        out.write(0);
        out.write(vk & 0xFF);
        out.write((vk >> 8) & 0xFF);
        out.write((vk >> 16) & 0xFF);
        out.write((vk >> 24) & 0xFF);
    }

    /**
     * 将任意长文本按 Unicode 码点切分为若干段，保证每段 UTF-8 字节数不超过 maxBytes，
     * 绝不拆开 emoji 等代理对（surrogate pair）。空文本返回空列表。
     */
    public static List<String> splitUtf8(String text, int maxBytes) {
        List<String> parts = new ArrayList<String>();
        if (text == null || text.isEmpty()) return parts;
        int limit = Math.max(4, maxBytes); // 单个 Unicode 码点最大 4 UTF-8 字节

        StringBuilder cur = new StringBuilder();
        int curBytes = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int chCount = Character.charCount(cp);
            String s = new String(Character.toChars(cp));
            int b = s.getBytes(StandardCharsets.UTF_8).length;
            if (cur.length() > 0 && curBytes + b > limit) {
                parts.add(cur.toString());
                cur.setLength(0);
                curBytes = 0;
            }
            cur.append(text, i, i + chCount);
            curBytes += b;
            i += chCount;
        }
        if (cur.length() > 0) parts.add(cur.toString());
        return parts;
    }

    /** 测试辅助解码（检查帧结构合法性）。 */
    public static byte[] decodePayload(byte[] data) {
        if (data == null || data.length < HEADER_SIZE || (data[0] & 0xFF) != VERSION) return null;
        int kind = data[1] & 0xFF;
        if (kind == KIND_TEXT) {
            if (data.length <= HEADER_SIZE || data.length > HEADER_SIZE + MAX_TEXT_BYTES) return null;
            byte[] body = new byte[data.length - HEADER_SIZE];
            System.arraycopy(data, HEADER_SIZE, body, 0, body.length);
            return body;
        }
        if (kind < KIND_KEY_DOWN || kind > KIND_KEY_TAP) return null;
        int vk = (data[4] & 0xFF) | ((data[5] & 0xFF) << 8) | ((data[6] & 0xFF) << 16) | ((data[7] & 0xFF) << 24);
        if (vk < 1 || vk > 0xFE) return null;
        byte[] body = new byte[4];
        System.arraycopy(data, 4, body, 0, 4);
        return body;
    }
}

package com.dianxing.phonebridge.trackpad;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.Test;

public class KeyboardPacketTest {

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    @Test
    public void textUtf8_matchesWindowsFixture() {
        byte[] b = KeyboardPacket.encodeText("你好");
        assertEquals("0101000000000000e4bda0e5a5bd", hex(b));
        assertArrayEquals("你好".getBytes(StandardCharsets.UTF_8), KeyboardPacket.decodePayload(b));

        assertEquals("010100000000000061", hex(KeyboardPacket.encodeText("a")));
    }

    @Test
    public void keyEvents_matchWindowsFixture() {
        assertEquals("0104010043000000", hex(KeyboardPacket.encodeKey(KeyboardPacket.KIND_KEY_TAP, 0x43, KeyboardPacket.MOD_CTRL)));
        assertEquals("0104000008000000", hex(KeyboardPacket.encodeKey(KeyboardPacket.KIND_KEY_TAP, 0x08)));
        assertEquals("010200001b000000", hex(KeyboardPacket.encodeKey(KeyboardPacket.KIND_KEY_DOWN, 0x1B)));
        assertEquals("010300001b000000", hex(KeyboardPacket.encodeKey(KeyboardPacket.KIND_KEY_UP, 0x1B)));
        assertEquals("0104040025000000", hex(KeyboardPacket.encodeKey(KeyboardPacket.KIND_KEY_TAP, 0x25, KeyboardPacket.MOD_ALT)));

        assertNull(KeyboardPacket.decodePayload(new byte[7]));
        assertNull(KeyboardPacket.decodePayload(new byte[]{2, 1, 0, 0, 0, 0, 0, 0, 0x61}));
        assertNull(KeyboardPacket.decodePayload(new byte[]{1, 4, 0, 0, 0, 0, 0, 0}));
    }

    @Test
    public void splitUtf8_neverBreaksSurrogatePairs() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 100; i++) sb.append("中😀abc");
        String longText = sb.toString();
        List<String> chunks = KeyboardPacket.splitUtf8(longText, 128);
        assertTrue(chunks.size() >= 8);
        StringBuilder rejoined = new StringBuilder();
        for (String part : chunks) {
            assertTrue(part.getBytes(StandardCharsets.UTF_8).length <= 128);
            // 每个分片独立编码解码后必须与原字符串完全相等，且不会出现替换字符 \uFFFD
            assertFalse(part.contains("\uFFFD"));
            KeyboardPacket.encodeText(part); // 不超过 2048 限制
            rejoined.append(part);
        }
        assertEquals(longText, rejoined.toString());

        assertTrue(KeyboardPacket.splitUtf8("", 100).isEmpty());
        assertEquals(1, KeyboardPacket.splitUtf8("😀", 1).size()); // 最小限制兜底不拆码点
    }

    @Test(expected = IllegalArgumentException.class)
    public void encodeText_rejectsOversize() {
        char[] arr = new char[3000];
        java.util.Arrays.fill(arr, 'a');
        KeyboardPacket.encodeText(new String(arr));
    }
}

package com.dianxing.phonebridge.trackpad;

import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class TrackpadPacketTest {

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    @Test
    public void exactWireFormatMatchesPcFixture() {
        List<TrackpadPacket.Contact> list = new ArrayList<TrackpadPacket.Contact>();
        list.add(new TrackpadPacket.Contact(1, 0.5f, 0.25f));
        list.add(new TrackpadPacket.Contact(3, 1.0f, 0.0f));
        byte[] encoded = TrackpadPacket.encode(list);
        Assert.assertEquals(3 + 16, encoded.length);
        // 与 C# TouchpadWire.Encode 断言完全相同的字节序列
        Assert.assertEquals("010102010000000080004003000000ffff0000", hex(encoded));
    }

    @Test
    public void roundTripPreservesContacts() {
        List<TrackpadPacket.Contact> list = new ArrayList<TrackpadPacket.Contact>();
        list.add(new TrackpadPacket.Contact(0, 0.1234f, 0.9876f));
        list.add(new TrackpadPacket.Contact(7, 0.42f, 0.55f));
        List<TrackpadPacket.Contact> back = TrackpadPacket.decode(TrackpadPacket.encode(list));
        Assert.assertEquals(2, back.size());
        Assert.assertEquals(list.get(0), back.get(0));
        Assert.assertEquals(list.get(1), back.get(1));
    }

    @Test
    public void emptyAndMalformedHandled() {
        byte[] empty = TrackpadPacket.encode(new ArrayList<TrackpadPacket.Contact>());
        Assert.assertEquals("010100", hex(empty)); // "010100"
        Assert.assertEquals(0, TrackpadPacket.decode(empty).size());
        Assert.assertEquals(0, TrackpadPacket.decode(null).size());
        Assert.assertEquals(0, TrackpadPacket.decode(new byte[]{1, 1}).size());
        // 声称 3 个触点但长度不够
        Assert.assertEquals(0, TrackpadPacket.decode(new byte[]{1, 1, 3, 0}).size());
    }

    @Test
    public void clampsToFiveContactsAndUnitRange() {
        List<TrackpadPacket.Contact> list = new ArrayList<TrackpadPacket.Contact>();
        for (int i = 0; i < 8; i++) list.add(new TrackpadPacket.Contact(i, i == 0 ? -1f : 2f, 0.5f));
        byte[] encoded = TrackpadPacket.encode(list);
        Assert.assertEquals(3 + 5 * 8, encoded.length);
        List<TrackpadPacket.Contact> back = TrackpadPacket.decode(encoded);
        Assert.assertEquals(5, back.size());
        Assert.assertEquals(0f, back.get(0).x, 1e-6f);
        Assert.assertEquals(1f, back.get(1).x, 1e-6f);
    }
}

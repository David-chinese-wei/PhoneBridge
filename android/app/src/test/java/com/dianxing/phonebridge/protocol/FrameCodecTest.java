package com.dianxing.phonebridge.protocol;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 帧编解码单元测试：金样字节、往返、半包/粘包、异常分支、心跳负载。 */
public class FrameCodecTest {

    private static byte[] hex(String s) {
        String clean = s.replace(" ", "");
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /** 每次 read 只返回 1 个字节，用于模拟半包/分片到达。 */
    private static class TrickleInputStream extends InputStream {
        private final byte[] data;
        private int pos;

        TrickleInputStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            return pos < data.length ? (data[pos++] & 0xFF) : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (pos >= data.length) {
                return -1;
            }
            if (len == 0) {
                return 0;
            }
            b[off] = data[pos++];
            return 1;
        }
    }

    @Test
    public void goldenHeaderBytesForHello() {
        Frame f = new Frame(Protocol.TYPE_HELLO, Protocol.CH_CONTROL, Protocol.FLAG_JSON, 0, new byte[]{'{', '}'});
        byte[] wire = FrameCodec.encode(f);
        byte[] expected = hex("50 42 52 47 01 01 00 02 00 00 00 00 00 00 00 02 00 00 00 00 00 00 00 00 7B 7D");
        assertArrayEquals(expected, wire);
    }

    @Test
    public void goldenHeaderWithSeqAndTimestamp() {
        // type=VIDEO_FRAME(0x20), channel=1, flags=KEYFRAME(0x01), seq=0x01020304, timestamp=0x0000018F00000010
        byte[] h = FrameCodec.encodeHeader(Protocol.TYPE_VIDEO_FRAME, Protocol.CH_VIDEO, Protocol.FLAG_KEYFRAME,
                0x01020304L, 3, 0x0000018F00000010L);
        byte[] expected = hex("50 42 52 47 01 20 01 01 01 02 03 04 00 00 00 03 00 00 01 8F 00 00 00 10");
        assertArrayEquals(expected, h);
    }

    @Test
    public void encodeDecodeRoundTrip() throws IOException {
        byte[] payload = new byte[300];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 7 + 3);
        }
        Frame in = new Frame(Protocol.TYPE_AUDIO_FRAME, Protocol.CH_MICROPHONE, 0, 1730000000123456L, payload);
        in.seq = 0xFFFFFFFEL;
        byte[] wire = FrameCodec.encode(in);
        assertEquals(Protocol.HEADER_SIZE + payload.length, wire.length);

        Frame out = FrameCodec.decode(wire);
        assertEquals(Protocol.TYPE_AUDIO_FRAME, out.type);
        assertEquals(Protocol.CH_MICROPHONE, out.channel);
        assertEquals(0, out.flags);
        assertEquals(0xFFFFFFFEL, out.seq);
        assertEquals(1730000000123456L, out.timestamp);
        assertArrayEquals(payload, out.payload);
    }

    @Test
    public void emptyPayloadRoundTrip() throws IOException {
        Frame in = new Frame(Protocol.TYPE_BYE, Protocol.CH_CONTROL, Protocol.FLAG_JSON, 0, new byte[0]);
        in.seq = 7;
        byte[] wire = FrameCodec.encode(in);
        assertEquals(24, wire.length);
        Frame out = FrameCodec.decode(wire);
        assertEquals(Protocol.TYPE_BYE, out.type);
        assertEquals(7, out.seq);
        assertEquals(0, out.payload.length);
    }

    @Test
    public void halfPacketTrickleRead() throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        Frame a = new Frame(Protocol.TYPE_STREAM_STATE, Protocol.CH_CONTROL, Protocol.FLAG_JSON, 0, "{\"channel\":\"video\",\"state\":\"off\"}".getBytes(Messages.UTF8));
        a.seq = 3;
        Frame b = new Frame(Protocol.TYPE_VIDEO_FRAME, Protocol.CH_VIDEO, Protocol.FLAG_KEYFRAME, 123456789L, new byte[]{(byte) 0xFF, (byte) 0xD8, 1, 2, 3, (byte) 0xFF, (byte) 0xD9});
        b.seq = 4;
        FrameCodec.writeFrame(bos, a);
        FrameCodec.writeFrame(bos, b);

        // 每次只给 1 个字节：通过 readFrame(InputStream) 内部循环读满
        InputStream in = new TrickleInputStream(bos.toByteArray());
        Frame ra = FrameCodec.readFrame(in);
        assertNotNull(ra);
        assertEquals(a.type, ra.type);
        assertEquals(a.seq, ra.seq);
        assertEquals(new String(a.payload, Messages.UTF8), new String(ra.payload, Messages.UTF8));

        Frame rb = FrameCodec.readFrame(in);
        assertNotNull(rb);
        assertEquals(b.type, rb.type);
        assertEquals(b.channel, rb.channel);
        assertEquals(b.flags, rb.flags);
        assertEquals(b.seq, rb.seq);
        assertEquals(123456789L, rb.timestamp);
        assertArrayEquals(b.payload, rb.payload);

        assertNull(FrameCodec.readFrame(in)); // 干净结束
    }

    @Test
    public void stickyPacketMultipleFramesInOneBuffer() throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        for (int i = 0; i < 5; i++) {
            Frame f = new Frame(Protocol.TYPE_HEARTBEAT, Protocol.CH_HEARTBEAT, 0, 0, FrameCodec.heartbeatPayload(1000L + i));
            f.seq = i;
            FrameCodec.writeFrame(bos, f);
        }
        ByteArrayInputStream in = new ByteArrayInputStream(bos.toByteArray());
        for (int i = 0; i < 5; i++) {
            Frame r = FrameCodec.readFrame(in);
            assertNotNull(r);
            assertEquals(Protocol.TYPE_HEARTBEAT, r.type);
            assertEquals(Protocol.CH_HEARTBEAT, r.channel);
            assertEquals(i, r.seq);
            assertEquals(1000L + i, FrameCodec.parseHeartbeat(r.payload));
        }
        assertNull(FrameCodec.readFrame(in));
    }

    @Test
    public void unknownTypeAndFlagsStillDecode() throws IOException {
        Frame in = new Frame(0x7A, 9, 0xF0, 0, new byte[]{1, 2, 3});
        Frame out = FrameCodec.decode(FrameCodec.encode(in));
        assertEquals(0x7A, out.type);
        assertEquals(9, out.channel);
        assertEquals(0xF0, out.flags);
        assertArrayEquals(new byte[]{1, 2, 3}, out.payload);
    }

    @Test
    public void badMagicThrows() {
        byte[] wire = FrameCodec.encode(new Frame(Protocol.TYPE_HELLO, 0, Protocol.FLAG_JSON, 0, new byte[]{1}));
        wire[0] = 'X';
        try {
            FrameCodec.decode(wire);
            fail("expected FrameException");
        } catch (IOException e) {
            assertTrue(e instanceof FrameCodec.FrameException);
            assertEquals(FrameCodec.FrameException.KIND_MAGIC, ((FrameCodec.FrameException) e).kind);
        }
    }

    @Test
    public void payloadTooLargeThrows() throws IOException {
        byte[] header = FrameCodec.encodeHeader(Protocol.TYPE_VIDEO_FRAME, Protocol.CH_VIDEO, 0, 0,
                Protocol.MAX_PAYLOAD + 1, 0);
        try {
            FrameCodec.readFrame(new ByteArrayInputStream(header));
            fail("expected FrameException");
        } catch (FrameCodec.FrameException e) {
            assertEquals(FrameCodec.FrameException.KIND_LENGTH, e.kind);
        }
    }

    @Test
    public void maxPayloadLengthAcceptedByHeader() throws IOException {
        // 仅验证上限值本身不会触发 LENGTH 错误（用较小负载模拟：把 length 写为 0 但检查边界常量）
        assertEquals(8388608, Protocol.MAX_PAYLOAD);
        byte[] header = FrameCodec.encodeHeader(Protocol.TYPE_VIDEO_FRAME, Protocol.CH_VIDEO, 0, 0, Protocol.MAX_PAYLOAD, 0);
        assertEquals(Protocol.MAX_PAYLOAD, FrameCodec.getInt(header, 12));
    }

    @Test
    public void unsupportedVersionThrowsAfterConsumingPayload() throws IOException {
        Frame ok = new Frame(Protocol.TYPE_HELLO, 0, Protocol.FLAG_JSON, 0, new byte[]{1, 2, 3, 4, 5});
        byte[] wire = FrameCodec.encode(ok);
        wire[4] = 2; // version = 2
        ByteArrayInputStream in = new ByteArrayInputStream(wire);
        try {
            FrameCodec.readFrame(in);
            fail("expected FrameException");
        } catch (FrameCodec.FrameException e) {
            assertEquals(FrameCodec.FrameException.KIND_VERSION, e.kind);
        }
        // 负载已被完整读取，流中没有残留字节
        assertEquals(-1, in.read());
    }

    @Test(expected = EOFException.class)
    public void truncatedPayloadThrowsEof() throws IOException {
        Frame ok = new Frame(Protocol.TYPE_HELLO, 0, Protocol.FLAG_JSON, 0, new byte[]{1, 2, 3, 4});
        byte[] wire = FrameCodec.encode(ok);
        byte[] cut = new byte[wire.length - 2];
        System.arraycopy(wire, 0, cut, 0, cut.length);
        FrameCodec.readFrame(new ByteArrayInputStream(cut));
    }

    @Test(expected = EOFException.class)
    public void truncatedHeaderThrowsEof() throws IOException {
        byte[] header = FrameCodec.encodeHeader(Protocol.TYPE_HELLO, 0, 0, 0, 0, 0);
        FrameCodec.readFrame(new ByteArrayInputStream(header, 0, 10));
    }

    @Test
    public void heartbeatPayloadBigEndianRoundTrip() {
        byte[] p = FrameCodec.heartbeatPayload(0x0102030405060708L);
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, p);
        assertEquals(0x0102030405060708L, FrameCodec.parseHeartbeat(p));
        assertEquals(0L, FrameCodec.parseHeartbeat(new byte[0]));
        assertEquals(0L, FrameCodec.parseHeartbeat(null));
        // 当前毫秒时间戳（可为负以外的正常值）往返
        long now = System.currentTimeMillis();
        assertEquals(now, FrameCodec.parseHeartbeat(FrameCodec.heartbeatPayload(now)));
    }

    @Test
    public void readFullyHandlesZeroLengthReads() throws IOException {
        // 一个先返回 0（要求重试）再返回数据的 InputStream
        final byte[] data = {9, 8, 7, 6};
        InputStream tricky = new InputStream() {
            private int pos;
            private boolean zeroOnce;

            @Override
            public int read() {
                return pos < data.length ? (data[pos++] & 0xFF) : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (!zeroOnce) {
                    zeroOnce = true;
                    return 0;
                }
                if (pos >= data.length) {
                    return -1;
                }
                b[off] = data[pos++];
                return 1;
            }
        };
        byte[] out = new byte[4];
        FrameCodec.readFully(tricky, out, 0, 4);
        assertArrayEquals(data, out);
    }

    @Test
    public void writeFrameUnflushedMatchesEncodeAndRoundTrips() throws IOException {
        byte[] payload = new byte[64 * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 13 + 7);
        }
        Frame f = new Frame(Protocol.TYPE_VIDEO_FRAME, Protocol.CH_VIDEO,
                Protocol.FLAG_VIDEO_H264, 0x1A2B3C4DL, payload);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        FrameCodec.writeFrameUnflushed(bos, f);
        byte[] wire = bos.toByteArray();
        assertArrayEquals(FrameCodec.encode(f), wire);
        Frame decoded = FrameCodec.readFrame(new ByteArrayInputStream(wire));
        assertNotNull(decoded);
        assertArrayEquals(payload, decoded.payload);
        assertEquals(Protocol.TYPE_VIDEO_FRAME, decoded.type);
        assertEquals(Protocol.CH_VIDEO, decoded.channel);
        assertEquals(Protocol.FLAG_VIDEO_H264, decoded.flags);
    }
}

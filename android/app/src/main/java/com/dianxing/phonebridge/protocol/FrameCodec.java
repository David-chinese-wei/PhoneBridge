package com.dianxing.phonebridge.protocol;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 帧编解码：大端 24 字节帧头 + 负载。
 * 读端按帧顺序读取，支持半包（read 返回部分字节）与粘包（一次 read 多帧）。
 */
public final class FrameCodec {
    private FrameCodec() {
    }

    /** 协议/IO 层异常，kind 用于区分处理策略。 */
    public static class FrameException extends IOException {
        public static final int KIND_MAGIC = 1;
        public static final int KIND_VERSION = 2;
        public static final int KIND_LENGTH = 3;
        public static final int KIND_EOF = 4;
        public final int kind;

        public FrameException(int kind, String message) {
            super(message);
            this.kind = kind;
        }
    }

    public static byte[] encodeHeader(int type, int channel, int flags, long seq, int payloadLength, long timestamp) {
        byte[] h = new byte[Protocol.HEADER_SIZE];
        h[0] = 'P';
        h[1] = 'B';
        h[2] = 'R';
        h[3] = 'G';
        h[4] = (byte) Protocol.VERSION;
        h[5] = (byte) type;
        h[6] = (byte) channel;
        h[7] = (byte) flags;
        putInt(h, 8, (int) seq);
        putInt(h, 12, payloadLength);
        putLong(h, 16, timestamp);
        return h;
    }

    public static byte[] encode(Frame f) {
        int len = f.payload == null ? 0 : f.payload.length;
        if (len > Protocol.MAX_PAYLOAD) {
            throw new IllegalArgumentException("payload too large: " + len);
        }
        byte[] out = new byte[Protocol.HEADER_SIZE + len];
        System.arraycopy(encodeHeader(f.type, f.channel, f.flags, f.seq, len, f.timestamp), 0, out, 0, Protocol.HEADER_SIZE);
        if (len > 0) {
            System.arraycopy(f.payload, 0, out, Protocol.HEADER_SIZE, len);
        }
        return out;
    }

    /** 将一帧完整写入输出流并 flush。调用方负责同步。 */
    public static void writeFrame(OutputStream out, Frame f) throws IOException {
        writeFrameUnflushed(out, f);
        out.flush();
    }

    /**
     * 帧头与负载分离写入，避免每帧分配并拷贝一份 24+len 的大数组。
     * 调用方负责同步；是否需要 flush 由调用方按延迟/吞吐策略决定。
     */
    public static void writeFrameUnflushed(OutputStream out, Frame f) throws IOException {
        int len = f.payload == null ? 0 : f.payload.length;
        if (len > Protocol.MAX_PAYLOAD) {
            throw new IllegalArgumentException("payload too large: " + len);
        }
        out.write(encodeHeader(f.type, f.channel, f.flags, f.seq, len, f.timestamp));
        if (len > 0) {
            out.write(f.payload, 0, len);
        }
    }

    /**
     * 从输入流读取一帧。
     * 帧边界处遇到流结束返回 null；帧中途 EOF 抛出 EOFException。
     */
    public static Frame readFrame(InputStream in) throws IOException {
        byte[] header = new byte[Protocol.HEADER_SIZE];
        int first = in.read();
        if (first < 0) {
            return null; // 干净的流结束
        }
        header[0] = (byte) first;
        readFully(in, header, 1, Protocol.HEADER_SIZE - 1);
        if (header[0] != 'P' || header[1] != 'B' || header[2] != 'R' || header[3] != 'G') {
            throw new FrameException(FrameException.KIND_MAGIC, "bad magic");
        }
        int version = header[4] & 0xFF;
        int type = header[5] & 0xFF;
        int channel = header[6] & 0xFF;
        int flags = header[7] & 0xFF;
        long seq = getInt(header, 8) & 0xFFFFFFFFL;
        long length = getInt(header, 12) & 0xFFFFFFFFL;
        long timestamp = getLong(header, 16);
        if (length > Protocol.MAX_PAYLOAD) {
            throw new FrameException(FrameException.KIND_LENGTH, "payload too large: " + length);
        }
        byte[] payload = new byte[(int) length];
        if (length > 0) {
            readFully(in, payload, 0, (int) length);
        }
        if (version != Protocol.VERSION) {
            // 负载已按 length 读完，调用方可以安全地回发 ERROR 后断开
            throw new FrameException(FrameException.KIND_VERSION, "unsupported version: " + version);
        }
        Frame f = new Frame();
        f.type = type;
        f.channel = channel;
        f.flags = flags;
        f.seq = seq;
        f.timestamp = timestamp;
        f.payload = payload;
        return f;
    }

    /** 从字节数组解码单帧（测试/调试辅助）。 */
    public static Frame decode(byte[] data) throws IOException {
        Frame f = readFrame(new ByteArrayInputStream(data));
        if (f == null) {
            throw new FrameException(FrameException.KIND_EOF, "empty data");
        }
        return f;
    }

    /** 严格读满 len 字节；读到 EOF 抛 EOFException。 */
    public static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int done = 0;
        while (done < len) {
            int n = in.read(buf, off + done, len - done);
            if (n < 0) {
                throw new EOFException("unexpected end of stream (" + done + "/" + len + ")");
            }
            if (n == 0) {
                int b = in.read();
                if (b < 0) {
                    throw new EOFException("unexpected end of stream");
                }
                buf[off + done] = (byte) b;
                done++;
                continue;
            }
            done += n;
        }
    }

    public static byte[] heartbeatPayload(long ms) {
        byte[] b = new byte[8];
        putLong(b, 0, ms);
        return b;
    }

    public static long parseHeartbeat(byte[] payload) {
        if (payload == null || payload.length < 8) {
            return 0;
        }
        return getLong(payload, 0);
    }

    public static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    public static int getInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    public static void putLong(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 56);
        b[off + 1] = (byte) (v >>> 48);
        b[off + 2] = (byte) (v >>> 40);
        b[off + 3] = (byte) (v >>> 32);
        b[off + 4] = (byte) (v >>> 24);
        b[off + 5] = (byte) (v >>> 16);
        b[off + 6] = (byte) (v >>> 8);
        b[off + 7] = (byte) v;
    }

    public static long getLong(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 56)
                | ((long) (b[off + 1] & 0xFF) << 48)
                | ((long) (b[off + 2] & 0xFF) << 40)
                | ((long) (b[off + 3] & 0xFF) << 32)
                | ((long) (b[off + 4] & 0xFF) << 24)
                | ((long) (b[off + 5] & 0xFF) << 16)
                | ((long) (b[off + 6] & 0xFF) << 8)
                | ((long) (b[off + 7] & 0xFF));
    }
}

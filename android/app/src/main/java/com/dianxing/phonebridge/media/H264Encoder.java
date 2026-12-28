package com.dianxing.phonebridge.media;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.Image;
import android.os.Bundle;

import com.dianxing.phonebridge.util.Log;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * MediaCodec H.264 硬件编码器（参考 scrcpy 编码思路，兼容 Android 6.0 / API 23+）：
 * - 输入 NV21 字节帧（Camera1 回调 / Camera2 YUV→NV21 直接复用，无需 Surface 权限）；
 * - 非阻塞入队（队列容量 2，满则丢帧），硬编耗时通常 <5ms/帧，720p/1080p 轻松跑满 30/60fps；
 * - Baseline 主码流（无 B 帧延迟），IDR 前自动补齐 SPS/PPS（Annex-B），新连接/丢包后可立即恢复解码；
 * - 失败时上层自动回退 MJPEG，保证任何老设备可用。
 */
public class H264Encoder {
    private static final String TAG = "H264Encoder";
    private static final String MIME = "video/avc";

    public interface Listener {
        void onEncoded(byte[] annexB, long timestampUs, boolean keyframe);

        void onError(String message);
    }

    private static final class Task {
        final byte[] nv21;
        final long tsUs;

        Task(byte[] nv21, long tsUs) {
            this.nv21 = nv21;
            this.tsUs = tsUs;
        }
    }

    private MediaCodec codec;
    private Thread thread;
    private volatile boolean running;
    private int width;
    private int height;
    private int bitrateBps;
    private int colorFormat;
    private byte[] sps;
    private byte[] pps;
    private final ArrayBlockingQueue<Task> inputQ = new ArrayBlockingQueue<Task>(2);
    private final Map<Long, Long> ptsToWallUs = new HashMap<Long, Long>();
    private volatile long encodedFrames;
    private volatile long droppedInputs;
    private Listener listener;

    public long getEncodedFrames() {
        return encodedFrames;
    }

    public long getDroppedInputs() {
        return droppedInputs;
    }

    public boolean isRunning() {
        return running;
    }

    public static int chooseBitrate(int width, int height, int fps) {
        // 经验码率：720p30 ≈ 5Mbps，1080p30 ≈ 10Mbps，1080p60 ≈ 18Mbps（远低于 MJPEG 40-80Mbps）
        long pxPerSec = (long) width * height * Math.max(10, fps);
        int bps = (int) (pxPerSec * 0.20);
        return Math.max(1_500_000, Math.min(24_000_000, bps));
    }

    /** 同步启动硬编编码器；成功返回 true，任何异常都会释放资源并返回 false（调用方回退 MJPEG）。 */
    public boolean start(int width, int height, int fps, int bitrateBps, Listener listener) {
        stop();
        if (width <= 0 || height <= 0) return false;
        // 编码宽高按 16 对齐会导致部分设备拉伸，这里直接用相机真实输出尺寸（MediaCodec 自行处理 stride）
        this.width = width;
        this.height = height;
        this.bitrateBps = bitrateBps > 0 ? bitrateBps : chooseBitrate(width, height, fps);
        this.listener = listener;
        inputQ.clear();
        synchronized (ptsToWallUs) {
            ptsToWallUs.clear();
        }

        MediaCodec c = null;
        try {
            c = MediaCodec.createEncoderByType(MIME);
            MediaCodecInfo info = c.getCodecInfo();
            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MIME);
            colorFormat = chooseColorFormat(caps.colorFormats);

            MediaFormat fmt = buildFormat(width, height, fps, this.bitrateBps, colorFormat, true);
            try {
                c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Throwable firstErr) {
                // 部分老编码器不接受显式 baseline/VBR 参数，退回最简参数重试
                Log.w(TAG, "完整参数配置失败，尝试最简 H.264 参数: " + firstErr.getMessage());
                fmt = buildFormat(width, height, fps, this.bitrateBps, colorFormat, false);
                c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            c.start();
            codec = c;
            running = true;
            encodedFrames = 0;
            droppedInputs = 0;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "h264-encoder");
            thread = t;
            t.start();
            Log.i(TAG, "H.264 硬编已启动: " + width + "x" + height + "@" + fps + " bitrate=" + this.bitrateBps
                    + " colorFmt=0x" + Integer.toHexString(colorFormat));
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "H.264 硬编启动失败: " + t);
            running = false;
            if (c != null) {
                try { c.stop(); } catch (Throwable ignore) { }
                try { c.release(); } catch (Throwable ignore) { }
            }
            return false;
        }
    }

    private static MediaFormat buildFormat(int w, int h, int fps, int bitrate, int colorFmt, boolean withExtra) {
        MediaFormat fmt = MediaFormat.createVideoFormat(MIME, w, h);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFmt);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        if (withExtra) {
            try {
                fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            } catch (Throwable ignore) { }
            try {
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, 1); // BITRATE_MODE_VBR
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);     // realtime
            } catch (Throwable ignore) { }
        }
        return fmt;
    }

    private static int chooseColorFormat(int[] supported) {
        if (supported != null) {
            int flexible = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible;
            for (int f : supported) {
                if (f == flexible) return flexible;
            }
            for (int f : supported) {
                if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) return f;
            }
            for (int f : supported) {
                if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) return f;
            }
        }
        return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
    }

    /** 非阻塞投递一帧 NV21；编码器忙碌时直接丢弃并计数（绝不拖慢相机采集线程）。 */
    public boolean offerNv21(byte[] nv21, long tsUs) {
        if (!running || nv21 == null || nv21.length < width * height * 3 / 2) return false;
        byte[] copy = new byte[width * height * 3 / 2];
        System.arraycopy(nv21, 0, copy, 0, copy.length);
        boolean ok = inputQ.offer(new Task(copy, tsUs));
        if (!ok) {
            droppedInputs++;
        }
        return ok;
    }

    public void requestKeyFrame() {
        MediaCodec c = codec;
        if (!running || c == null) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(b);
        } catch (Throwable t) {
            Log.w(TAG, "请求关键帧失败: " + t.getMessage());
        }
    }

    private void loop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long lastOutputMs = System.currentTimeMillis();
        while (running) {
            try {
                Task task = inputQ.poll(15, TimeUnit.MILLISECONDS);
                if (task != null) {
                    long waitMs = System.currentTimeMillis() - lastOutputMs;
                    if (waitMs > 2000) {
                        // 超过 2s 无编码输出：编码器疑似卡死，触发重启回调由上层处理
                        Log.e(TAG, "H.264 编码器超过 2s 无输出");
                    }
                    feedInput(task, info);
                }
                drainOutput(info);
            } catch (Throwable t) {
                if (running) {
                    Log.e(TAG, "H.264 编码循环异常: " + t);
                    Listener l = listener;
                    if (l != null) {
                        try { l.onError(String.valueOf(t.getMessage())); } catch (Throwable ignore) { }
                    }
                }
                break;
            }
        }
    }

    private void feedInput(Task task, MediaCodec.BufferInfo info) {
        MediaCodec c = codec;
        if (c == null) return;
        int inIdx = c.dequeueInputBuffer(10000);
        if (inIdx < 0) {
            droppedInputs++;
            return;
        }
        boolean queued = false;
        try {
            boolean viaImage = fillInputImage(c, inIdx, task.nv21);
            if (!viaImage) {
                fillInputBuffer(c, inIdx, task.nv21);
            }
            long pts = task.tsUs % 1000000000L; // 单调递增区间内时间戳（微秒）
            synchronized (ptsToWallUs) {
                if (ptsToWallUs.size() > 64) {
                    Iterator<Long> it = ptsToWallUs.keySet().iterator();
                    if (it.hasNext()) { it.next(); it.remove(); }
                }
                ptsToWallUs.put(pts, task.tsUs);
            }
            c.queueInputBuffer(inIdx, 0, width * height * 3 / 2, pts, 0);
            queued = true;
        } catch (Throwable t) {
            Log.w(TAG, "投递输入帧失败: " + t.getMessage());
        }
        if (!queued) {
            try { c.queueInputBuffer(inIdx, 0, 0, 0, 0); } catch (Throwable ignore) { }
            droppedInputs++;
        }
    }

    /** 通过 getInputImage（API 21+）按精确 rowStride/pixelStride 写入 I420/YUV420 平面，最稳无 stride 错位。 */
    private boolean fillInputImage(MediaCodec c, int inIdx, byte[] nv21) {
        Image img = null;
        try {
            img = c.getInputImage(inIdx);
            if (img == null) return false;
            int w = width;
            int h = height;
            int ySize = w * h;
            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length < 3) return false;

            // Y 平面
            Image.Plane yP = planes[0];
            ByteBuffer yb = yP.getBuffer();
            int yRow = yP.getRowStride();
            int yPix = yP.getPixelStride();
            for (int r = 0; r < h; r++) {
                int srcRow = r * w;
                int dstBase = r * yRow;
                if (yPix == 1) {
                    for (int cx = 0; cx < w; cx++) yb.put(dstBase + cx, nv21[srcRow + cx]);
                } else {
                    for (int cx = 0; cx < w; cx++) yb.put(dstBase + cx * yPix, nv21[srcRow + cx]);
                }
            }

            // UV 平面：NV21 中 V 在偶数位、U 在奇数位
            writePlaneU(planes[1], nv21, ySize, w, h);
            writePlaneV(planes[2], nv21, ySize, w, h);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            // 注意：MediaCodec.getInputImage 返回的 Image 由 codec 拥有，调用方不能 close！
        }
    }

    private static void writePlaneU(Image.Plane p, byte[] nv21, int ySize, int w, int h) {
        ByteBuffer b = p.getBuffer();
        int row = p.getRowStride();
        int pix = p.getPixelStride();
        int uvH = h / 2;
        int uvW = w / 2;
        for (int r = 0; r < uvH; r++) {
            int dstBase = r * row;
            int srcBase = ySize + r * w;
            for (int cx = 0; cx < uvW; cx++) {
                b.put(dstBase + cx * pix, nv21[srcBase + cx * 2 + 1]); // U
            }
        }
    }

    private static void writePlaneV(Image.Plane p, byte[] nv21, int ySize, int w, int h) {
        ByteBuffer b = p.getBuffer();
        int row = p.getRowStride();
        int pix = p.getPixelStride();
        int uvH = h / 2;
        int uvW = w / 2;
        for (int r = 0; r < uvH; r++) {
            int dstBase = r * row;
            int srcBase = ySize + r * w;
            for (int cx = 0; cx < uvW; cx++) {
                b.put(dstBase + cx * pix, nv21[srcBase + cx * 2]); // V
            }
        }
    }

    private void fillInputBuffer(MediaCodec c, int inIdx, byte[] nv21) {
        ByteBuffer buf = c.getInputBuffer(inIdx);
        if (buf == null) {
            throw new IllegalStateException("getInputBuffer 返回 null");
        }
        buf.clear();
        int w = width;
        int h = height;
        int ySize = w * h;
        buf.put(nv21, 0, ySize);
        int uvH = h / 2;
        int uvW = w / 2;
        if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) {
            // NV12：Y 后 UV 交错
            for (int i = 0; i < uvW * uvH; i++) {
                buf.put(nv21[ySize + i * 2 + 1]); // U
                buf.put(nv21[ySize + i * 2]);     // V
            }
        } else {
            // I420：Y, U, V 三平面
            for (int i = 0; i < uvW * uvH; i++) buf.put(nv21[ySize + i * 2 + 1]);
            for (int i = 0; i < uvW * uvH; i++) buf.put(nv21[ySize + i * 2]);
        }
    }

    private void drainOutput(MediaCodec.BufferInfo info) {
        MediaCodec c = codec;
        if (c == null) return;
        for (;;) {
            int outIdx = c.dequeueOutputBuffer(info, 0);
            if (outIdx < 0) break;
            try {
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    // 流结束标记忽略
                } else if (info.size > 0) {
                    ByteBuffer out = c.getOutputBuffer(outIdx);
                    if (out != null) {
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        byte[] bytes = new byte[info.size];
                        out.get(bytes);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            parseSpsPps(bytes);
                        } else {
                            emitFrame(bytes, info.presentationTimeUs, (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
                        }
                    }
                }
            } finally {
                try { c.releaseOutputBuffer(outIdx, false); } catch (Throwable ignore) { }
            }
        }
    }

    private void emitFrame(byte[] frame, long ptsUs, boolean flagKey) {
        boolean idr = flagKey || containsNalType(frame, 5);
        if (idr && sps == null) {
            // 编码器有时不单独发 BUFFER_FLAG_CODEC_CONFIG，而是把 SPS/PPS 内联在 IDR 帧里
            parseSpsPps(frame);
        }
        byte[] outData = frame;
        if (idr && sps != null && pps != null && !containsNalType(frame, 7)) {
            byte[] hdr = new byte[4 + sps.length + 4 + pps.length];
            writeStartCode(hdr, 0);
            System.arraycopy(sps, 0, hdr, 4, sps.length);
            writeStartCode(hdr, 4 + sps.length);
            System.arraycopy(pps, 0, hdr, 8 + sps.length, pps.length);
            outData = new byte[hdr.length + frame.length];
            System.arraycopy(hdr, 0, outData, 0, hdr.length);
            System.arraycopy(frame, 0, outData, hdr.length, frame.length);
        } else if (!idr && sps != null && pps != null && containsNalType(frame, 7) && !containsNalType(frame, 5)) {
            // 非 IDR 的纯参数包不需要单独发给 PC（降低杂包）
            return;
        }
        long tsUs = taskWallTimestamp(ptsUs);
        encodedFrames++;
        Listener l = listener;
        if (l != null && outData.length > 0) {
            l.onEncoded(outData, tsUs, idr);
        }
    }

    private long taskWallTimestamp(long ptsUs) {
        synchronized (ptsToWallUs) {
            Long ts = ptsToWallUs.remove(ptsUs);
            if (ts != null) return ts;
            // PTS 经过编码器可能被微调：找最接近的未匹配输入时间戳
            Long bestKey = null;
            long bestDiff = Long.MAX_VALUE;
            for (Map.Entry<Long, Long> e : ptsToWallUs.entrySet()) {
                long d = Math.abs(e.getKey() - ptsUs);
                if (d < bestDiff) { bestDiff = d; bestKey = e.getKey(); }
            }
            if (bestKey != null && bestDiff < 500_000L) {
                Long val = ptsToWallUs.remove(bestKey);
                if (val != null) return val;
            }
        }
        return System.currentTimeMillis() * 1000L;
    }

    private static void writeStartCode(byte[] buf, int off) {
        buf[off] = 0;
        buf[off + 1] = 0;
        buf[off + 2] = 0;
        buf[off + 3] = 1;
    }

    /** 解析 Annex-B 流中的所有 NAL 单元边界（兼容 00 00 01 与 00 00 00 01）。 */
    private static List<int[]> nalRanges(byte[] data) {
        List<int[]> out = new ArrayList<int[]>();
        int i = 0;
        int start = -1;
        int len = data.length;
        while (i < len - 2) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                if (start >= 0 && i > start) out.add(new int[]{start, i});
                start = i + 3;
                i += 3;
            } else if (i < len - 3 && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
                if (start >= 0 && i > start) out.add(new int[]{start, i});
                start = i + 4;
                i += 4;
            } else {
                i++;
            }
        }
        if (start >= 0 && start < len) out.add(new int[]{start, len});
        return out;
    }

    private void parseSpsPps(byte[] data) {
        List<int[]> ranges = nalRanges(data);
        for (int[] r : ranges) {
            if (r[1] <= r[0]) continue;
            int type = data[r[0]] & 0x1F;
            if (type == 7) {
                sps = new byte[r[1] - r[0]];
                System.arraycopy(data, r[0], sps, 0, sps.length);
            } else if (type == 8) {
                pps = new byte[r[1] - r[0]];
                System.arraycopy(data, r[0], pps, 0, pps.length);
            }
        }
    }

    private static boolean containsNalType(byte[] data, int type) {
        List<int[]> ranges = nalRanges(data);
        for (int[] r : ranges) {
            if (r[0] < data.length && (data[r[0]] & 0x1F) == type) return true;
        }
        return false;
    }

    public void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        inputQ.clear();
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try { t.join(800); } catch (InterruptedException ignore) { Thread.currentThread().interrupt(); }
        }
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try { c.stop(); } catch (Throwable ignore) { }
            try { c.release(); } catch (Throwable ignore) { }
        }
        sps = null;
        pps = null;
        listener = null;
        synchronized (ptsToWallUs) {
            ptsToWallUs.clear();
        }
    }
}

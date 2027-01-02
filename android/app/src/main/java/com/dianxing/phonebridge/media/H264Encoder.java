package com.dianxing.phonebridge.media;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.Image;
import android.os.Build;
import android.os.Bundle;
import android.view.Surface;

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
 * MediaCodec H.264 硬件编码器（参考 scrcpy / Grafika 编码思路，兼容 Android 6.0 / API 23+）：
 * - 两种输入模式：
 *   1) Surface 零拷贝模式（startWithSurface）：相机画面直接进编码器输入 Surface，无 CPU YUV 拷贝（API 18+）；
 *   2) ByteBuffer 模式（start）：NV21 帧以“批量 put”写入编码器（严禁逐字节 ByteBuffer.put，旧实现单帧上百万次 JNI 调用导致 3~4fps）。
 * - 非阻塞入队（队列容量 2，满则丢帧且不额外复制数组），Baseline 无 B 帧，IDR 前补齐 SPS/PPS（Annex-B）。
 * - Android 6.0（API 23）老编码器对 Flexible YUV 支持不稳，字节模式优先显式 NV12 再回退 I420/Flexible。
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
    private Surface inputSurface;
    private boolean surfaceMode;
    private Thread thread;
    private volatile boolean running;
    private int width;
    private int height;
    private int bitrateBps;
    private int colorFormat;
    private byte[] sps;
    private byte[] pps;
    private byte[] uvScratch;
    private final ArrayBlockingQueue<Task> inputQ = new ArrayBlockingQueue<Task>(2);
    /** 复用 3 块 NV21 输入缓冲，避免每帧 new 1.4MB 造成 GC 卡顿。 */
    private final ArrayBlockingQueue<byte[]> freeInputBuffers = new ArrayBlockingQueue<byte[]>(3);
    private final Map<Long, Long> ptsToWallUs = new HashMap<Long, Long>();
    private volatile long encodedFrames;
    private volatile long droppedInputs;
    private volatile long lastOutputMs;
    private volatile long lastInputQueuedMs;
    private volatile long startedAtMs;
    private volatile long lastKeyFrameReqMs;
    private volatile long lastBitrateMs;
    private volatile boolean errorNotified;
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

    public Surface getInputSurface() {
        return inputSurface;
    }

    /**
     * 按分辨率/帧率给出起步码率，不设任何带宽上限。
     * 留足余量（约 0.40 bit/pixel），使 VBR 硬编一开始就有足够压缩空间；
     * 真正的码率天花板由链路实测吞吐与拥塞信号动态探测，绝不用固定 Mbps 封顶
     * （否则硬编实际输出常只有设定值的百分之几十，永远跑不满链路）。
     * 仅做 int 类型溢出保护，不代表带宽限制。
     */
    public static int chooseBitrate(int width, int height, int fps) {
        long pxPerSec = (long) width * height * Math.max(10, fps);
        long bps = pxPerSec * 40L / 100L;
        // 高分辨率档位（≥2K）初始码率给一个务实上限（50Mbps），避免首个关键帧过大拖垮 Wi-Fi/USB 链路；
        // 运行期 ABR 仍按实测吞吐继续上调/退让，不是固定码率上限。
        long ceiling = ((long) width * height >= 2560L * 1440L) ? 50_000_000L : Integer.MAX_VALUE;
        return (int) Math.max(2_000_000L, Math.min(ceiling, bps));
    }

    /** 运行中动态调整 H.264 目标码率（API 19+，老设备不支持时安全忽略）。不设人为上限。 */
    public void setBitrate(int bps) {
        MediaCodec c = codec;
        if (!running || c == null || bps <= 0) return;
        long now = System.currentTimeMillis();
        if (now - lastBitrateMs < 900) return;
        lastBitrateMs = now;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaFormat.KEY_BIT_RATE, bps);
            c.setParameters(b);
            bitrateBps = bps;
        } catch (Throwable t) {
            Log.w(TAG, "动态调整编码码率失败: " + t.getMessage());
        }
    }

    /** 字节缓冲输入模式启动（兼容老设备 / Camera1 回退路径）。 */
    public boolean start(int width, int height, int fps, int bitrateBps, Listener listener) {
        return startInternal(width, height, fps, bitrateBps, listener, false);
    }

    /** Surface 零拷贝输入模式启动（必须先 startWithSurface 再 getInputSurface 交给相机会话）。 */
    public boolean startWithSurface(int width, int height, int fps, int bitrateBps, Listener listener) {
        return startInternal(width, height, fps, bitrateBps, listener, true);
    }

    private boolean startInternal(int width, int height, int fps, int bitrateBps, Listener listener, boolean useSurface) {
        stop();
        if (width <= 0 || height <= 0) return false;
        this.width = width;
        this.height = height;
        this.bitrateBps = bitrateBps > 0 ? bitrateBps : chooseBitrate(width, height, fps);
        this.listener = listener;
        this.surfaceMode = useSurface;
        this.uvScratch = new byte[(width * height) / 2];
        inputQ.clear();
        freeInputBuffers.clear();
        int nv21Size = width * height * 3 / 2;
        for (int i = 0; i < 3; i++) freeInputBuffers.offer(new byte[nv21Size]);
        synchronized (ptsToWallUs) {
            ptsToWallUs.clear();
        }

        MediaCodec c = null;
        try {
            c = MediaCodec.createEncoderByType(MIME);
            MediaCodecInfo info = c.getCodecInfo();
            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MIME);
            if (useSurface) {
                colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
                MediaFormat fmt = buildFormat(width, height, fps, this.bitrateBps, colorFormat, true);
                try {
                    c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (Throwable firstErr) {
                    Log.w(TAG, "Surface 完整参数配置失败，尝试最简参数: " + firstErr.getMessage());
                    fmt = buildFormat(width, height, fps, this.bitrateBps, colorFormat, false);
                    c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
                // 必须在 configure 之后、start 之前调用 createInputSurface
                inputSurface = c.createInputSurface();
                if (inputSurface == null) {
                    throw new IllegalStateException("createInputSurface 返回 null");
                }
            } else {
                colorFormat = chooseByteColorFormat(caps.colorFormats);
                MediaFormat fmt = buildFormat(width, height, fps, this.bitrateBps, colorFormat, true);
                try {
                    c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (Throwable firstErr) {
                    Log.w(TAG, "完整参数配置失败，尝试最简 H.264 参数: " + firstErr.getMessage());
                    fmt = buildFormat(width, height, fps, this.bitrateBps, colorFormat, false);
                    c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
            }
            c.start();
            codec = c;
            running = true;
            encodedFrames = 0;
            droppedInputs = 0;
            startedAtMs = System.currentTimeMillis();
            lastOutputMs = startedAtMs;
            lastInputQueuedMs = 0;
            lastKeyFrameReqMs = 0;
            lastBitrateMs = 0;
            errorNotified = false;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "h264-encoder");
            thread = t;
            t.start();
            Log.i(TAG, "H.264 硬编已启动(" + (useSurface ? "Surface零拷贝" : "ByteBuffer") + "): " + width + "x" + height + "@" + fps
                    + " bitrate=" + this.bitrateBps + " colorFmt=0x" + Integer.toHexString(colorFormat));
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "H.264 硬编启动失败: " + t);
            running = false;
            if (inputSurface != null) {
                try { inputSurface.release(); } catch (Throwable ignore) { }
                inputSurface = null;
            }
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
        // GOP 2 秒：避免每秒一次大关键帧造成瞬时码率尖峰；丢帧/切链路时按需 requestKeyFrame 立即出 IDR
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        try {
            // scrcpy 同款：超过 100ms 无新输入帧时编码器重发上一帧，防止静止画面/掉帧导致码流停更
            fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L);
        } catch (Throwable ignore) { }
        try {
            // scrcpy max-fps-to-encoder（部分 API 23 编码器为内部键，失败安全忽略）
            fmt.setFloat("max-fps-to-encoder", fps);
        } catch (Throwable ignore) { }
        if (withExtra) {
            try {
                // 1080p 及以下强制 Baseline（兼容老机/低延迟）；超过 1080p 显式请求 High + 按宏块率计算的 Level
                // （2560×1440@60 需要 Level 5.1，Baseline 4.0 会被部分编码器拒绝）；配置失败由调用方自动回退最简参数。
                if ((long) w * h <= 1920L * 1080L) {
                    fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                } else {
                    fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                    long mbPerSec = ((long) ((w + 15) / 16) * ((h + 15) / 16)) * Math.max(1, fps);
                    int level = mbPerSec > 589824L
                            ? MediaCodecInfo.CodecProfileLevel.AVCLevel51
                            : MediaCodecInfo.CodecProfileLevel.AVCLevel5;
                    fmt.setInteger(MediaFormat.KEY_LEVEL, level);
                }
            } catch (Throwable ignore) { }
            try {
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, 1); // BITRATE_MODE_VBR
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);     // realtime
                fmt.setInteger("operating-rate", Math.max(1, fps)); // 提示编码器按目标帧率高性能运行
            } catch (Throwable ignore) { }
        }
        return fmt;
    }

    /** 字节缓冲模式优先显式 NV12（老 Android 6.0 编码器对 Flexible 支持不完整），再回退 I420 / Flexible。 */
    private static int chooseByteColorFormat(int[] supported) {
        int nv12 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
        int i420 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar;
        int flexible = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible;
        if (supported != null) {
            for (int f : supported) if (f == nv12) return nv12;
            for (int f : supported) if (f == i420) return i420;
            if (Build.VERSION.SDK_INT >= 24) {
                for (int f : supported) if (f == flexible) return flexible;
            }
        }
        return nv12;
    }

    /** 非阻塞投递一帧 NV21；队列满直接丢帧（先检查剩余容量再复制数组，避免白做 1.4MB memcpy）。 */
    public boolean offerNv21(byte[] nv21, long tsUs) {
        if (!running || surfaceMode || nv21 == null || nv21.length < width * height * 3 / 2) return false;
        if (inputQ.remainingCapacity() == 0) {
            droppedInputs++;
            return false;
        }
        byte[] copy = freeInputBuffers.poll();
        if (copy == null) {
            droppedInputs++;
            return false;
        }
        System.arraycopy(nv21, 0, copy, 0, width * height * 3 / 2);
        boolean ok = inputQ.offer(new Task(copy, tsUs));
        if (ok) {
            lastInputQueuedMs = System.currentTimeMillis();
        } else {
            freeInputBuffers.offer(copy);
            droppedInputs++;
        }
        return ok;
    }

    public void requestKeyFrame() {
        MediaCodec c = codec;
        if (!running || c == null) return;
        long now = System.currentTimeMillis();
        if (now - lastKeyFrameReqMs < 120) return;
        lastKeyFrameReqMs = now;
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
        while (running) {
            try {
                if (surfaceMode) {
                    int produced = drainOutput(info);
                    if (produced == 0) Thread.sleep(2);
                    continue;
                }
                Task task = inputQ.poll(10, TimeUnit.MILLISECONDS);
                if (task != null) {
                    try {
                        feedInput(task);
                    } finally {
                        freeInputBuffers.offer(task.nv21);
                    }
                }
                drainOutput(info);
                long now = System.currentTimeMillis();
                if (now - startedAtMs > 4000L && now - lastOutputMs > 3500L
                        && lastInputQueuedMs > lastOutputMs && now - lastInputQueuedMs < 2000L) {
                    failFromLoop("H.264 编码器超过 3.5s 无输出");
                    break;
                }
            } catch (Throwable t) {
                if (running) {
                    failFromLoop(String.valueOf(t.getMessage()));
                }
                break;
            }
        }
        running = false;
    }

    private void failFromLoop(String message) {
        running = false;
        if (errorNotified) return;
        errorNotified = true;
        Log.e(TAG, "H.264 编码器失效，通知上层回退: " + message);
        Listener l = listener;
        if (l != null) {
            try { l.onError(message); } catch (Throwable ignore) { }
        }
    }

    private void feedInput(Task task) {
        MediaCodec c = codec;
        if (c == null) return;
        int inIdx = c.dequeueInputBuffer(8000);
        if (inIdx < 0) {
            droppedInputs++;
            return;
        }
        boolean queued = false;
        try {
            boolean filled = fillInputBuffer(c, inIdx, task.nv21);
            if (!filled) {
                filled = fillInputImage(c, inIdx, task.nv21);
            }
            if (filled) {
                long pts = task.tsUs;
                synchronized (ptsToWallUs) {
                    if (ptsToWallUs.size() > 64) {
                        Iterator<Long> it = ptsToWallUs.keySet().iterator();
                        if (it.hasNext()) { it.next(); it.remove(); }
                    }
                    ptsToWallUs.put(pts, task.tsUs);
                }
                c.queueInputBuffer(inIdx, 0, width * height * 3 / 2, pts, 0);
                queued = true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "投递输入帧失败: " + t.getMessage());
        }
        if (!queued) {
            try { c.queueInputBuffer(inIdx, 0, 0, 0, 0); } catch (Throwable ignore) { }
            droppedInputs++;
        }
    }

    static byte[] convertUvPayload(byte[] nv21, int width, int height, boolean nv12, byte[] out) {
        int ySize = width * height;
        int uvW = width / 2;
        int uvH = height / 2;
        int uvLen = uvW * uvH * 2;
        if (out == null || out.length < uvLen) out = new byte[uvLen];
        if (nv12) {
            System.arraycopy(nv21, ySize, out, 0, uvLen);
            for (int i = 0; i < uvLen; i += 2) {
                byte t = out[i];
                out[i] = out[i + 1];
                out[i + 1] = t;
            }
        } else {
            for (int r = 0; r < uvH; r++) {
                int src = ySize + r * width;
                int dstU = r * uvW;
                int dstV = uvW * uvH + r * uvW;
                for (int c = 0; c < uvW; c++) {
                    out[dstU + c] = nv21[src + c * 2 + 1]; // U
                    out[dstV + c] = nv21[src + c * 2];     // V
                }
            }
        }
        return out;
    }

    private boolean fillInputBuffer(MediaCodec c, int inIdx, byte[] nv21) {
        ByteBuffer buf = c.getInputBuffer(inIdx);
        if (buf == null) return false;
        buf.clear();
        int need = width * height * 3 / 2;
        if (buf.capacity() < need || buf.remaining() < need) return false;
        boolean nv12 = colorFormat != MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar;
        buf.put(nv21, 0, width * height);
        byte[] uv = convertUvPayload(nv21, width, height, nv12, uvScratch);
        buf.put(uv, 0, (width * height) / 2);
        buf.position(need);
        return true;
    }

    private boolean fillInputImage(MediaCodec c, int inIdx, byte[] nv21) {
        Image img = null;
        try {
            img = c.getInputImage(inIdx);
            if (img == null) return false;
            int w = width;
            int h = height;
            int ySize = w * h;
            int uvW = w / 2;
            int uvH = h / 2;
            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length < 3) return false;

            Image.Plane yP = planes[0];
            ByteBuffer yb = yP.getBuffer();
            int yRow = yP.getRowStride();
            int yPix = Math.max(1, yP.getPixelStride());
            int yLimit = Math.min(yb.limit(), yb.capacity());
            if (yPix == 1) {
                for (int r = 0; r < h; r++) {
                    int dstBase = r * yRow;
                    if (dstBase + w > yLimit) return false;
                    yb.position(dstBase);
                    yb.put(nv21, r * w, w);
                }
            } else {
                byte[] yLine = new byte[yRow];
                for (int r = 0; r < h; r++) {
                    for (int cx = 0; cx < w; cx++) yLine[cx * yPix] = nv21[r * w + cx];
                    int dstBase = r * yRow;
                    int span = (w - 1) * yPix + 1;
                    if (dstBase + span > yLimit) return false;
                    yb.position(dstBase);
                    yb.put(yLine, 0, span);
                }
            }

            if (planes[1].getPixelStride() == 2 && planes[2].getPixelStride() == 2
                    && planes[1].getRowStride() == planes[2].getRowStride()) {
                ByteBuffer ub = planes[1].getBuffer();
                int uRow = planes[1].getRowStride();
                int uLimit = Math.min(ub.limit(), ub.capacity());
                byte[] inter = new byte[uRow];
                for (int r = 0; r < uvH; r++) {
                    int srcBase = ySize + r * w;
                    for (int cx = 0; cx < uvW; cx++) {
                        inter[cx * 2] = nv21[srcBase + cx * 2 + 1];
                        inter[cx * 2 + 1] = nv21[srcBase + cx * 2];
                    }
                    int dstBase = r * uRow;
                    int span = uvW * 2;
                    if (dstBase + span > uLimit) return false;
                    ub.position(dstBase);
                    ub.put(inter, 0, span);
                }
                return true;
            }

            if (!writeSinglePlaneBulk(planes[1], nv21, ySize, uvW, uvH, true)) return false;
            if (!writeSinglePlaneBulk(planes[2], nv21, ySize, uvW, uvH, false)) return false;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean writeSinglePlaneBulk(Image.Plane p, byte[] nv21, int ySize, int uvW, int uvH, boolean isU) {
        ByteBuffer b = p.getBuffer();
        int row = p.getRowStride();
        int pix = Math.max(1, p.getPixelStride());
        int limit = Math.min(b.limit(), b.capacity());
        int span = (uvW - 1) * pix + 1;
        byte[] line = new byte[row];
        for (int r = 0; r < uvH; r++) {
            int srcBase = ySize + r * uvW * 2;
            for (int cx = 0; cx < uvW; cx++) {
                byte v = isU ? nv21[srcBase + cx * 2 + 1] : nv21[srcBase + cx * 2];
                line[cx * pix] = v;
            }
            int dstBase = r * row;
            if (dstBase + span > limit) return false;
            b.position(dstBase);
            b.put(line, 0, span);
        }
        return true;
    }

    private int drainOutput(MediaCodec.BufferInfo info) {
        MediaCodec c = codec;
        if (c == null) return 0;
        int produced = 0;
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
                        byte[] annexB = ensureAnnexB(bytes);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            parseSpsPps(annexB);
                        } else {
                            emitFrame(annexB, info.presentationTimeUs, (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
                            produced++;
                        }
                    }
                }
            } finally {
                try { c.releaseOutputBuffer(outIdx, false); } catch (Throwable ignore) { }
            }
        }
        return produced;
    }

    private void emitFrame(byte[] frame, long ptsUs, boolean flagKey) {
        lastOutputMs = System.currentTimeMillis();
        boolean idr = flagKey || containsNalType(frame, 5);
        if (idr && sps == null) {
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
        if (surfaceMode) {
            return System.currentTimeMillis() * 1000L;
        }
        synchronized (ptsToWallUs) {
            Long ts = ptsToWallUs.remove(ptsUs);
            if (ts != null) return ts;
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

    static byte[] ensureAnnexB(byte[] data) {
        if (data == null || data.length < 4) return data;
        if (data[0] == 0 && data[1] == 0 && (data[2] == 1 || (data[2] == 0 && data[3] == 1))) {
            return data;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(data.length + 64);
        int pos = 0;
        int count = 0;
        while (pos + 4 <= data.length) {
            int nalLen = ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16)
                    | ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (nalLen <= 0 || pos + 4 + nalLen > data.length) {
                return data;
            }
            out.write(0); out.write(0); out.write(0); out.write(1);
            out.write(data, pos + 4, nalLen);
            pos += 4 + nalLen;
            count++;
        }
        if (count == 0 || pos != data.length) return data;
        return out.toByteArray();
    }

    private static void writeStartCode(byte[] buf, int off) {
        buf[off] = 0;
        buf[off + 1] = 0;
        buf[off + 2] = 0;
        buf[off + 3] = 1;
    }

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
            try { t.join(600); } catch (InterruptedException ignore) { Thread.currentThread().interrupt(); }
        } else if (t != null) {
            t.interrupt();
        }
        MediaCodec c = codec;
        codec = null;
        Surface sf = inputSurface;
        inputSurface = null;
        if (sf != null) {
            try { sf.release(); } catch (Throwable ignore) { }
        }
        if (c != null) {
            try { c.stop(); } catch (Throwable ignore) { }
            try { c.release(); } catch (Throwable ignore) { }
        }
        sps = null;
        pps = null;
        uvScratch = null;
        listener = null;
        synchronized (ptsToWallUs) {
            ptsToWallUs.clear();
        }
    }
}

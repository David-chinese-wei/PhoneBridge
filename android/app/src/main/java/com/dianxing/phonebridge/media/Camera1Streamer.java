package com.dianxing.phonebridge.media;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.WindowManager;

import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Camera1（android.hardware.Camera）采集：
 * NV21 预览回调 → YuvImage.compressToJpeg（质量 70）→ JPEG；按目标 fps 节流；
 * rotation/mirror 按传感器方向与前/后摄计算（JPEG 像素不旋转，由电脑端应用）。
 */
@SuppressWarnings("deprecation")
public class Camera1Streamer {
    public static final String ENGINE = "Camera1";
    private static final String TAG = "Camera1";
    /** 降低 MJPEG 编码耗时与每帧体积，显著降低端到端延迟（720p+ 更激进）。 */
    private static final int JPEG_QUALITY_SD = 65;
    private static final int JPEG_QUALITY_HD = 58;

    private final Object lock = new Object();
    private HandlerThread thread;
    private Handler handler;
    private volatile Camera camera;
    private Context appCtx;
    private int cameraId = -1;
    private boolean front;
    private int previewWidth;
    private int previewHeight;
    private volatile long frameIntervalNs = 33333333L;
    /** 相机实际可输出的帧率（由 preview-fps-range 上限定），编码器与 STREAM_STATE 如实使用。 */
    private int actualFps;
    private long nextFrameNs;
    private final long wallClockOffsetUs = System.currentTimeMillis() * 1000L - System.nanoTime() / 1000L;
    /** 3 个回调缓冲轮换，采集不因编码阻塞；JPEG 压缩在独立编码线程执行。 */
    private byte[] callbackBuffers;
    private SurfaceTexture dummyTexture;
    private Surface dummySurface;
    private SurfaceHolder previewHolder;
    private int displayDegrees;
    private HandlerThread encodeThread;
    private Handler encodeHandler;
    /** 交给编码线程的相机回调缓冲区数量（不再先 memcpy 到第二组缓冲）。 */
    private final AtomicInteger encodeInFlight = new AtomicInteger(0);
    private volatile CameraCallback cb;
    private volatile boolean stopped;
    private volatile boolean torchOn;
    private volatile H264Encoder h264;
    private volatile Messages.VideoConfig lastActual;

    /** 启动采集（异步，结果通过回调返回）。 */
    public void start(Context ctx, int cameraId, final Messages.VideoConfig req, SurfaceHolder holder, CameraCallback callback) {
        this.appCtx = ctx.getApplicationContext();
        this.cameraId = cameraId;
        this.previewHolder = holder;
        this.cb = callback;
        this.stopped = false;
        this.torchOn = false;
        this.displayDegrees = computeDisplayDegrees(this.appCtx);
        int fps = req == null ? 30 : Math.max(1, req.fps);
        this.frameIntervalNs = 1000000000L / fps;
        this.nextFrameNs = 0;
        final Messages.VideoConfig request = req == null ? new Messages.VideoConfig() : req;
        final HandlerThread ht = new HandlerThread("camera1");
        ht.start();
        thread = ht;
        handler = new Handler(ht.getLooper());
        encodeThread = new HandlerThread("camera1-encode");
        encodeThread.start();
        encodeHandler = new Handler(encodeThread.getLooper());
        handler.post(new Runnable() {
            @Override
            public void run() {
                open(request);
            }
        });
    }

    private void log(String msg) {
        Log.i(TAG, msg);
        CameraCallback c = cb;
        if (c != null) {
            c.onLog(msg);
        }
    }

    private static int computeDisplayDegrees(Context ctx) {
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) {
                return 0;
            }
            Display d = wm.getDefaultDisplay();
            int rot = d.getRotation();
            if (rot == Surface.ROTATION_90) {
                return 90;
            }
            if (rot == Surface.ROTATION_180) {
                return 180;
            }
            if (rot == Surface.ROTATION_270) {
                return 270;
            }
        } catch (Throwable ignore) {
            // 忽略
        }
        return 0;
    }

    /** 相机文档推荐的前/后摄预览显示方向计算（前摄已补偿镜像）。 */
    private static int calcDisplayOrientation(Camera.CameraInfo info, int degrees) {
        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            int result = (info.orientation + degrees) % 360;
            result = (360 - result) % 360;
            return result;
        }
        return (info.orientation - degrees + 360) % 360;
    }

    /** 从支持尺寸中选最接近请求值的预览尺寸：精确匹配 → 同宽高比最近面积 → 最近面积。 */
    static Camera.Size chooseSize(List<Camera.Size> sizes, int reqW, int reqH) {
        if (sizes == null || sizes.isEmpty()) {
            return null;
        }
        long reqArea = (long) reqW * reqH;
        // 1. 精确匹配
        for (int i = 0; i < sizes.size(); i++) {
            Camera.Size s = sizes.get(i);
            if (s.width == reqW && s.height == reqH) {
                return s;
            }
        }
        // 2. 同宽高比最近面积
        Camera.Size bestAspect = null;
        long bestAspectDiff = Long.MAX_VALUE;
        for (int i = 0; i < sizes.size(); i++) {
            Camera.Size s = sizes.get(i);
            if ((long) s.width * reqH == (long) s.height * reqW) {
                long diff = Math.abs((long) s.width * s.height - reqArea);
                if (diff < bestAspectDiff) {
                    bestAspectDiff = diff;
                    bestAspect = s;
                }
            }
        }
        if (bestAspect != null) {
            return bestAspect;
        }
        // 3. 最近面积
        Camera.Size best = sizes.get(0);
        long bestDiff = Long.MAX_VALUE;
        for (int i = 0; i < sizes.size(); i++) {
            Camera.Size s = sizes.get(i);
            long diff = Math.abs((long) s.width * s.height - reqArea);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    private void open(Messages.VideoConfig req) {
        if (stopped) {
            return;
        }
        try {
            int count = Camera.getNumberOfCameras();
            if (cameraId < 0 || cameraId >= count) {
                fail("camera_failed", "无可用摄像头 (id=" + cameraId + ", count=" + count + ")");
                return;
            }
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(cameraId, info);
            front = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
            Camera c;
            try {
                c = Camera.open(cameraId);
            } catch (RuntimeException re) {
                fail(mapOpenError(re), String.valueOf(re.getMessage()));
                return;
            }
            if (c == null) {
                fail("camera_failed", "Camera.open 返回 null");
                return;
            }
            camera = c;
            Camera.Parameters p = c.getParameters();
            if (p == null) {
                fail("camera_failed", "getParameters 返回 null");
                return;
            }
            Camera.Size chosen = chooseSize(p.getSupportedPreviewSizes(), req.width, req.height);
            if (chosen == null) {
                fail("camera_failed", "无可用预览尺寸");
                return;
            }
            // 能力日志：Camera1 预览尺寸受 HAL 限制（部分机型最高仅 1080p），记录真实最大尺寸便于排查 2K 回退
            int maxPrevW = 0;
            int maxPrevH = 0;
            long maxPrevArea = 0;
            List<Camera.Size> supportedSizes = p.getSupportedPreviewSizes();
            if (supportedSizes != null) {
                for (int i = 0; i < supportedSizes.size(); i++) {
                    Camera.Size s = supportedSizes.get(i);
                    long area = (long) s.width * s.height;
                    if (area > maxPrevArea) {
                        maxPrevArea = area;
                        maxPrevW = s.width;
                        maxPrevH = s.height;
                    }
                }
            }
            log("Camera1 预览尺寸: 候选=" + (supportedSizes == null ? 0 : supportedSizes.size())
                    + " 最大=" + maxPrevW + "x" + maxPrevH + " 请求=" + req.width + "x" + req.height
                    + " 命中=" + chosen.width + "x" + chosen.height);
            if (chosen.width != req.width || chosen.height != req.height) {
                log("Camera1 请求分辨率 " + req.width + "x" + req.height + " 不支持，已自动回退到最近可用尺寸 "
                        + chosen.width + "x" + chosen.height);
            }
            previewWidth = chosen.width;
            previewHeight = chosen.height;
            p.setPreviewSize(previewWidth, previewHeight);
            p.setPreviewFormat(ImageFormat.NV21);
            // 显式固定到目标帧率的 preview-fps-range（以前没设置，MTK 相机默认范围只跑到 ~10fps）。
            try {
                int wantFps = Math.max(1, req.fps) * 1000;
                List<int[]> ranges = p.getSupportedPreviewFpsRange();
                int[] pick = null;
                if (ranges != null) {
                    for (int[] rg : ranges) {
                        if (rg == null || rg.length < 2) continue;
                        if (rg[1] == wantFps && (pick == null || rg[0] > pick[0])) pick = rg;
                    }
                    if (pick == null) {
                        for (int[] rg : ranges) {
                            if (rg == null || rg.length < 2) continue;
                            if (rg[1] >= wantFps && (pick == null || rg[1] < pick[1]
                                    || (rg[1] == pick[1] && rg[0] > pick[0]))) pick = rg;
                        }
                    }
                    if (pick == null) {
                        // 本机最高帧率不足目标值：回退到上限最高的区间（不虚报请求帧率）
                        for (int[] rg : ranges) {
                            if (rg == null || rg.length < 2) continue;
                            if (pick == null || rg[1] > pick[1] || (rg[1] == pick[1] && rg[0] > pick[0])) pick = rg;
                        }
                    }
                }
                if (pick != null) {
                    p.setPreviewFpsRange(pick[0], pick[1]);
                    actualFps = Math.max(1, pick[1] / 1000);
                    frameIntervalNs = 1000000000L / actualFps;
                    log("相机 preview fps range=" + pick[0] + "-" + pick[1]
                            + (actualFps != req.fps ? "（请求 " + req.fps + "fps 不支持，已回退到 " + actualFps + "fps）" : ""));
                }
            } catch (Throwable ignore) {
                // 个别机型不支持设置预览帧率范围，保持默认
            }
            if (actualFps <= 0) {
                actualFps = Math.max(1, req.fps);
            }
            try {
                List<String> focusModes = p.getSupportedFocusModes();
                if (focusModes != null && focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
                }
            } catch (Throwable ignore) {
                // 对焦模式设置失败不影响采集
            }
            c.setParameters(p);

            // 预览显示：优先本地 SurfaceView，否则用离屏 SurfaceTexture 保证预览仍在出帧
            boolean previewSet = false;
            try {
                if (previewHolder != null && previewHolder.getSurface() != null && previewHolder.getSurface().isValid()) {
                    c.setPreviewDisplay(previewHolder);
                    previewSet = true;
                }
            } catch (Throwable t) {
                log("setPreviewDisplay 失败，改用离屏预览: " + t.getMessage());
            }
            if (!previewSet) {
                dummyTexture = new SurfaceTexture(0);
                dummyTexture.setDefaultBufferSize(previewWidth, previewHeight);
                dummySurface = new Surface(dummyTexture);
                c.setPreviewTexture(dummyTexture);
            }
            c.setDisplayOrientation(calcDisplayOrientation(info, displayDegrees));

            int bufSize = previewWidth * previewHeight * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
            callbackBuffers = new byte[bufSize];
            c.addCallbackBuffer(callbackBuffers);
            c.addCallbackBuffer(new byte[bufSize]);
            c.addCallbackBuffer(new byte[bufSize]);
            c.addCallbackBuffer(new byte[bufSize]);
            c.setPreviewCallbackWithBuffer(previewCallback);
            c.startPreview();

            int rot = front ? (360 - info.orientation) % 360 : info.orientation % 360;
            if (rot == 360) {
                rot = 0;
            }
            startH264IfRequested(req, previewWidth, previewHeight);
            Messages.VideoConfig actual = new Messages.VideoConfig(previewWidth, previewHeight, actualFps, rot, front);
            actual.format = (h264 != null && h264.isRunning()) ? "h264" : "mjpeg";
            lastActual = actual.copy();
            log("已开启 cameraId=" + cameraId + " " + actual);
            CameraCallback ccb = cb;
            if (!stopped && ccb != null) {
                ccb.onStarted(actual, ENGINE);
            }
        } catch (Throwable t) {
            fail(mapOpenError(t), String.valueOf(t.getMessage()));
        }
    }

    private static String mapOpenError(Throwable t) {
        String m = t.getMessage();
        if (m != null) {
            String low = m.toLowerCase(java.util.Locale.ROOT);
            if (low.contains("in use") || low.contains("being used") || low.contains("disabled")) {
                return "camera_in_use";
            }
        }
        return "camera_failed";
    }

    private void fail(String code, String message) {
        log("相机失败: " + code + " " + message);
        releaseInternal();
        CameraCallback c = cb;
        if (c != null && !stopped) {
            c.onError(code, message);
        }
    }

    private final Camera.PreviewCallback previewCallback = new Camera.PreviewCallback() {
        @Override
        public void onPreviewFrame(byte[] data, Camera cam) {
            if (cam == null || data == null) {
                return;
            }
            long nowNs = System.nanoTime();
            if (nowNs < nextFrameNs) {
                // 节流：丢弃多余帧，立即归还缓冲区
                safeAddBuffer(cam, data);
                return;
            }
            // 相位推进式节流：nextFrameNs += interval（不是 now+interval）。
            // 以前在 20fps 输入下选 15fps 会把每个可用帧都跳过一帧 → 只剩 ~10fps；
            // 正确累加后平均正好 ~15fps（丢掉的是多余帧，不是目标帧）。
            long nextDue = nextFrameNs + frameIntervalNs;
            if (nextDue < nowNs) nextDue = nowNs; // 长时间停顿后重新对齐，不补帧风暴
            nextFrameNs = nextDue;
            CameraCallback callback = cb;
            int w = previewWidth;
            int h = previewHeight;
            try {
                if (callback != null && !stopped && w > 0 && h > 0 && data.length >= w * h * 3 / 2) {
                    // 零拷贝交接：相机回调缓冲直接交给编码线程，等它用完再 addCallbackBuffer 归还。
                    if (encodeInFlight.get() >= 2) {
                        callback.onFrameDropped();
                        return; // finally 中会归还相机回调缓冲
                    }
                    int size = w * h * 3 / 2;
                    final byte[] frame = data;
                    final long tsUs = (System.nanoTime() / 1000L) + wallClockOffsetUs;
                    final int quality = (w >= 1280 || h >= 720) ? JPEG_QUALITY_HD : JPEG_QUALITY_SD;
                    final CameraCallback fc = callback;
                    final Camera cm = cam;
                    encodeInFlight.incrementAndGet();
                    boolean posted = encodeHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                if (stopped) {
                                    return;
                                }
                                // 编码排队过久的帧直接丢弃，避免发送过期画面造成累积延迟
                                if ((System.nanoTime() / 1000L) + wallClockOffsetUs - tsUs > 80000L) {
                                    fc.onFrameDropped();
                                    return;
                                }
                                H264Encoder enc = h264;
                                if (enc != null && enc.isRunning()) {
                                    enc.offerNv21(frame, tsUs);
                                    return;
                                }
                                YuvImage yuv = new YuvImage(frame, ImageFormat.NV21, w, h, null);
                                ByteArrayOutputStream baos = new ByteArrayOutputStream(w * h / 6);
                                yuv.compressToJpeg(new Rect(0, 0, w, h), quality, baos);
                                fc.onFrame(baos.toByteArray(), tsUs);
                            } catch (Throwable t) {
                                log("JPEG 编码失败: " + t.getMessage());
                            } finally {
                                encodeInFlight.decrementAndGet();
                                safeAddBuffer(cm, frame);
                            }
                        }
                    });
                    if (!posted) {
                        encodeInFlight.decrementAndGet();
                        safeAddBuffer(cam, data);
                    }
                    cam = null; // already returned by the encode task (or immediately above)
                }
            } catch (Throwable t) {
                log("帧处理失败: " + t.getMessage());
            } finally {
                if (cam != null) safeAddBuffer(cam, data);
            }
        }
    };

    private void safeAddBuffer(Camera cam, byte[] data) {
        try {
            cam.addCallbackBuffer(data);
        } catch (Throwable ignore) {
            // 相机已释放
        }
    }

    /** 开关闪光灯（手电筒模式）；返回是否支持并设置成功。 */
    public boolean setTorch(final boolean on) {
        final Camera c = camera;
        final Handler h = handler;
        if (c == null || h == null) {
            return false;
        }
        if (!on) {
            // 关闭不需要设备支持闪光灯
            torchOn = false;
        }
        final boolean[] ok = {false};
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = h.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Camera cam = camera;
                    if (cam == null) {
                        return;
                    }
                    Camera.Parameters p = cam.getParameters();
                    List<String> modes = p.getSupportedFlashModes();
                    if (!on) {
                        if (modes != null && modes.contains(Camera.Parameters.FLASH_MODE_TORCH)) {
                            p.setFlashMode(Camera.Parameters.FLASH_MODE_OFF);
                            cam.setParameters(p);
                        }
                        ok[0] = true;
                        return;
                    }
                    if (modes == null || !modes.contains(Camera.Parameters.FLASH_MODE_TORCH)) {
                        ok[0] = false;
                        return;
                    }
                    p.setFlashMode(Camera.Parameters.FLASH_MODE_TORCH);
                    cam.setParameters(p);
                    ok[0] = true;
                    torchOn = true;
                } catch (Throwable t) {
                    log("闪光灯设置失败: " + t.getMessage());
                    ok[0] = false;
                } finally {
                    latch.countDown();
                }
            }
        });
        if (!posted) {
            return false;
        }
        try {
            latch.await(1500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignore) {
            Thread.currentThread().interrupt();
        }
        return ok[0];
    }

    public void requestKeyFrame() {
        H264Encoder h = h264;
        if (h != null) h.requestKeyFrame();
    }

    /** 运行时调整 H.264 目标码率，由自适应码率控制器按实测吞吐调用。 */
    public void setVideoBitrate(int bps) {
        H264Encoder h = h264;
        if (h != null) h.setBitrate(bps);
    }

    private void startH264IfRequested(final Messages.VideoConfig req, int w, int h) {
        H264Encoder old = h264;
        h264 = null;
        if (old != null) old.stop();
        if ("mjpeg".equalsIgnoreCase(req.format)) return;
        final H264Encoder enc = new H264Encoder();
        boolean ok = enc.start(w, h, actualFps > 0 ? actualFps : req.fps, 0, new H264Encoder.Listener() {
            @Override
            public void onEncoded(byte[] annexB, long timestampUs, boolean keyframe) {
                CameraCallback c = cb;
                if (!stopped && h264 == enc && c != null) c.onH264Frame(annexB, timestampUs, keyframe);
            }

            @Override
            public void onError(String message) {
                // 编码线程异常或 2.5s 无输出：立即摘除 h264 引用并回退 MJPEG，保证后续相机帧走 JPEG 持续输出
                if (stopped || h264 != enc) return;
                Log.w(TAG, "H.264 编码异常，自动回退 MJPEG: " + message);
                h264 = null;
                try { enc.stop(); } catch (Throwable ignore) { }
                Messages.VideoConfig prev = lastActual;
                if (prev != null && !stopped) {
                    Messages.VideoConfig mjpeg = prev.copy();
                    mjpeg.format = "mjpeg";
                    lastActual = mjpeg;
                    CameraCallback c = cb;
                    if (c != null) c.onStarted(mjpeg, ENGINE);
                }
            }
        });
        if (ok) {
            h264 = enc;
        } else {
            Log.w(TAG, "H.264 硬编不可用，回退 MJPEG");
            try { enc.stop(); } catch (Throwable ignore) { }
        }
    }

    public boolean isFront() {
        return front;
    }

    /** 停止并释放相机（阻塞直到释放完成）。 */
    public void stop() {
        stopped = true;
        Handler h = handler;
        final CountDownLatch latch = new CountDownLatch(1);
        if (h != null) {
            boolean posted = h.post(new Runnable() {
                @Override
                public void run() {
                    releaseInternal();
                    latch.countDown();
                }
            });
            if (posted) {
                try {
                    latch.await(2000, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignore) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        HandlerThread t = thread;
        thread = null;
        handler = null;
        HandlerThread et = encodeThread;
        encodeThread = null;
        encodeHandler = null;
        if (t != null) {
            t.quitSafely();
            try {
                t.join(800);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        }
        if (et != null) {
            et.quitSafely();
            try {
                et.join(800);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        }
        if (camera != null) {
            releaseInternal();
        }
        cb = null;
    }

    private void releaseInternal() {
        H264Encoder h = h264;
        h264 = null;
        if (h != null) { try { h.stop(); } catch (Throwable ignore) { } }
        Camera c = camera;
        camera = null;
        if (c != null) {
            try {
                c.setPreviewCallbackWithBuffer(null);
            } catch (Throwable ignore) {
                // 忽略
            }
            try {
                c.stopPreview();
            } catch (Throwable ignore) {
                // 忽略
            }
            try {
                c.release();
            } catch (Throwable ignore) {
                // 忽略
            }
            log("相机已释放");
        }
        Surface ds = dummySurface;
        dummySurface = null;
        if (ds != null) {
            try {
                ds.release();
            } catch (Throwable ignore) {
                // 忽略
            }
        }
        SurfaceTexture dt = dummyTexture;
        dummyTexture = null;
        if (dt != null) {
            try {
                dt.release();
            } catch (Throwable ignore) {
                // 忽略
            }
        }
        callbackBuffers = null;
    }
}

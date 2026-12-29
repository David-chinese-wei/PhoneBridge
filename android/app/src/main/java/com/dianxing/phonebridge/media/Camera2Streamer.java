package com.dianxing.phonebridge.media;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.WindowManager;

import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Camera2（camera2 API）采集：TEMPLATE_PREVIEW + ImageReader(YUV_420_888, maxImages=3)
 * → 按 rowStride/pixelStride 正确转换为 NV21（处理 padding 与 pixelStride=2）→ YuvImage JPEG。
 * 所有相机回调都在后台 HandlerThread；每帧 Image 必关闭；按目标 fps 节流。
 */
public class Camera2Streamer {
    public static final String ENGINE = "Camera2";
    private static final String TAG = "Camera2";
    /** 降低 MJPEG 编码时间与网络传输体积，改善视频端到端延迟。 */
    private static final int JPEG_QUALITY_SD = 65;
    private static final int JPEG_QUALITY_HD = 58;

    private HandlerThread thread;
    private Handler handler;
    private Context appCtx;
    private CameraManager manager;
    private String cameraId;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private Surface previewSurface;
    private Surface dummySurface;
    private SurfaceTexture dummyTexture;
    private boolean previewIncluded;
    private CaptureRequest.Builder reqBuilder;
    private CameraCharacteristics characteristics;
    private SurfaceHolder previewHolder;
    private Messages.VideoConfig req = new Messages.VideoConfig();
    private final long wallClockOffsetUs = System.currentTimeMillis() * 1000L - System.nanoTime() / 1000L;

    private int width;
    private int height;
    private int rotation;
    private boolean mirror;
    private boolean hasFlash;
    private long frameIntervalNs = 33333333L;
    private long nextFrameNs;
    private byte[] nv21;
    private ByteArrayOutputStream baos;
    private int displayDegrees;

    /** 异步编码：NV21 转换在相机回调线程（memcpy 级），JPEG 压缩在独立编码线程，避免阻塞采集。 */
    private HandlerThread encodeThread;
    private Handler encodeHandler;
    /** 双缓冲池：encodeBusy[i]=true 表示该 buffer 正在被编码线程使用。 */
    private byte[][] encodeBufs;
    private final boolean[] encodeBusy = new boolean[2];
    private int bufIdx;

    private volatile CameraCallback cb;
    private volatile boolean stopped;
    private volatile boolean started;
    private volatile boolean reportedError;
    private volatile H264Encoder h264;
    private volatile Messages.VideoConfig lastActual;

    /** 启动采集（异步，结果通过回调返回）。 */
    public void start(Context ctx, String cameraId, Messages.VideoConfig request, SurfaceHolder holder, CameraCallback callback) {
        this.appCtx = ctx.getApplicationContext();
        this.cameraId = cameraId;
        this.req = request == null ? new Messages.VideoConfig() : request;
        this.previewHolder = holder;
        this.cb = callback;
        this.stopped = false;
        this.started = false;
        this.reportedError = false;
        this.displayDegrees = computeDisplayDegrees(this.appCtx);
        int fps = Math.max(1, this.req.fps);
        this.frameIntervalNs = 1000000000L / fps;
        this.nextFrameNs = 0;
        HandlerThread ht = new HandlerThread("camera2");
        ht.start();
        thread = ht;
        handler = new Handler(ht.getLooper());
        encodeThread = new HandlerThread("camera2-encode");
        encodeThread.start();
        encodeHandler = new Handler(encodeThread.getLooper());
        encodeBufs = new byte[2][];
        encodeBusy[0] = false;
        encodeBusy[1] = false;
        bufIdx = 0;
        handler.post(new Runnable() {
            @Override
            public void run() {
                open();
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

    /** 从支持尺寸中选最接近请求值的输出尺寸：精确匹配 → 同宽高比最近面积 → 最近面积。 */
    static Size chooseSize(Size[] sizes, int reqW, int reqH) {
        if (sizes == null || sizes.length == 0) {
            return null;
        }
        long reqArea = (long) reqW * reqH;
        for (int i = 0; i < sizes.length; i++) {
            if (sizes[i].getWidth() == reqW && sizes[i].getHeight() == reqH) {
                return sizes[i];
            }
        }
        Size bestAspect = null;
        long bestAspectDiff = Long.MAX_VALUE;
        for (int i = 0; i < sizes.length; i++) {
            Size s = sizes[i];
            if ((long) s.getWidth() * reqH == (long) s.getHeight() * reqW) {
                long diff = Math.abs((long) s.getWidth() * s.getHeight() - reqArea);
                if (diff < bestAspectDiff) {
                    bestAspectDiff = diff;
                    bestAspect = s;
                }
            }
        }
        if (bestAspect != null) {
            return bestAspect;
        }
        Size best = sizes[0];
        long bestDiff = Long.MAX_VALUE;
        for (int i = 0; i < sizes.length; i++) {
            Size s = sizes[i];
            long diff = Math.abs((long) s.getWidth() * s.getHeight() - reqArea);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    /** 判断某摄像头是否支持 Camera2 增强能力（非 LEGACY）。 */
    public static boolean isEnhancedSupported(Context ctx, String cameraId) {
        try {
            CameraManager cm = (CameraManager) ctx.getApplicationContext().getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) {
                return false;
            }
            CameraCharacteristics ch = cm.getCameraCharacteristics(cameraId);
            Integer level = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
            return level != null && level != CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY;
        } catch (Throwable t) {
            return false;
        }
    }

    private void open() {
        if (stopped) {
            return;
        }
        try {
            manager = (CameraManager) appCtx.getSystemService(Context.CAMERA_SERVICE);
            if (manager == null) {
                fail("camera_failed", "CameraManager 不可用");
                return;
            }
            characteristics = manager.getCameraCharacteristics(cameraId);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            int lensFacing = facing == null ? CameraCharacteristics.LENS_FACING_BACK : facing;
            mirror = lensFacing == CameraCharacteristics.LENS_FACING_FRONT;
            Integer sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            int orientation = sensorOrientation == null ? 90 : sensorOrientation;
            rotation = mirror ? (360 - orientation) % 360 : orientation % 360;
            if (rotation == 360) {
                rotation = 0;
            }
            Boolean flash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            hasFlash = flash != null && flash;
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                fail("camera_failed", "无 SCALER_STREAM_CONFIGURATION_MAP");
                return;
            }
            Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            if (sizes == null) {
                sizes = map.getOutputSizes(ImageReader.class);
            }
            Size chosen = chooseSize(sizes, req.width, req.height);
            if (chosen == null) {
                fail("camera_failed", "无可用输出尺寸");
                return;
            }
            width = chosen.getWidth();
            height = chosen.getHeight();
            reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3);
            reader.setOnImageAvailableListener(onImageAvailable, handler);

            previewSurface = null;
            try {
                if (previewHolder != null && previewHolder.getSurface() != null && previewHolder.getSurface().isValid()) {
                    previewSurface = previewHolder.getSurface();
                }
            } catch (Throwable ignore) {
                previewSurface = null;
            }
            if (previewSurface == null) {
                dummyTexture = new SurfaceTexture(0);
                dummyTexture.setDefaultBufferSize(width, height);
                dummySurface = new Surface(dummyTexture);
                previewSurface = dummySurface;
            }
            manager.openCamera(cameraId, stateCallback, handler);
        } catch (SecurityException se) {
            fail("camera_permission_denied", "缺少 CAMERA 权限");
        } catch (Throwable t) {
            fail("camera_failed", String.valueOf(t.getMessage()));
        }
    }

    private final CameraDevice.StateCallback stateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            if (stopped) {
                try {
                    camera.close();
                } catch (Throwable ignore) {
                    // 忽略
                }
                return;
            }
            device = camera;
            createSession(true);
        }

        @Override
        public void onDisconnected(CameraDevice camera) {
            try {
                camera.close();
            } catch (Throwable ignore) {
                // 忽略
            }
            if (device == camera) {
                device = null;
            }
            if (!stopped) {
                fail("camera_failed", "相机连接断开（可能被其他应用占用）");
            }
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            try {
                camera.close();
            } catch (Throwable ignore) {
                // 忽略
            }
            if (device == camera) {
                device = null;
            }
            if (!stopped) {
                fail("camera_failed", "CameraDevice error " + error);
            }
        }
    };

    private void createSession(final boolean withPreview) {
        final CameraDevice d = device;
        if (d == null || reader == null || stopped) {
            return;
        }
        try {
            List<Surface> targets = new ArrayList<Surface>();
            if (withPreview && previewSurface != null) {
                targets.add(previewSurface);
            }
            targets.add(reader.getSurface());
            d.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (stopped) {
                        try {
                            s.close();
                        } catch (Throwable ignore) {
                            // 忽略
                        }
                        return;
                    }
                    session = s;
                    previewIncluded = withPreview;
                    startPreview(s);
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (withPreview) {
                        log("预览+图像组合失败，退回仅 ImageReader 会话");
                        createSession(false);
                    } else {
                        fail("camera_failed", "createCaptureSession 配置失败");
                    }
                }
            }, handler);
        } catch (Throwable t) {
            fail("camera_failed", String.valueOf(t.getMessage()));
        }
    }

    private void startPreview(CameraCaptureSession s) {
        try {
            CameraDevice d = device;
            if (d == null) {
                fail("camera_failed", "CameraDevice 已关闭");
                return;
            }
            CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(reader.getSurface());
            if (previewIncluded && previewSurface != null) {
                b.addTarget(previewSurface);
            }
            b.set(CaptureRequest.CONTROL_MODE, CameraCharacteristics.CONTROL_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraCharacteristics.CONTROL_AE_MODE_ON);
            b.set(CaptureRequest.FLASH_MODE, CameraCharacteristics.FLASH_MODE_OFF);
            try {
                Range<Integer>[] ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                if (ranges != null && ranges.length > 0) {
                    Range<Integer> best = null;
                    int bestScore = Integer.MAX_VALUE;
                    int want = Math.max(1, req.fps);
                    for (int i = 0; i < ranges.length; i++) {
                        int upper = ranges[i].getUpper();
                        int lower = ranges[i].getLower();
                        if (upper > want * 2) {
                            continue;
                        }
                        int score = Math.abs(upper - want) * 10 + Math.abs(lower - Math.min(lower, want));
                        if (score < bestScore) {
                            bestScore = score;
                            best = ranges[i];
                        }
                    }
                    if (best != null) {
                        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best);
                    }
                }
            } catch (Throwable ignore) {
                // 帧率区间设置失败不影响采集
            }
            reqBuilder = b;
            s.setRepeatingRequest(b.build(), null, handler);
            nextFrameNs = 0;
            startH264IfRequested(req, width, height);
            Messages.VideoConfig actual = new Messages.VideoConfig(width, height, req.fps, rotation, mirror);
            actual.format = (h264 != null && h264.isRunning()) ? "h264" : "mjpeg";
            lastActual = actual.copy();
            started = true;
            log("已开启 cameraId=" + cameraId + " " + actual + " preview=" + previewIncluded);
            CameraCallback c = cb;
            if (!stopped && c != null) {
                c.onStarted(actual, ENGINE);
            }
        } catch (Throwable t) {
            fail("camera_failed", String.valueOf(t.getMessage()));
        }
    }

    private final ImageReader.OnImageAvailableListener onImageAvailable = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader r) {
            Image img = null;
            try {
                img = r.acquireLatestImage();
            } catch (Throwable t) {
                return;
            }
            if (img == null) {
                return;
            }
            try {
                if (stopped) {
                    return;
                }
                long nowNs = System.nanoTime();
                if (nowNs < nextFrameNs) {
                    return; // 节流丢帧
                }
                nextFrameNs = nowNs + frameIntervalNs;
                CameraCallback c = cb;
                if (c == null) {
                    return;
                }
                // 双缓冲：拿一块空闲 NV21 buffer；都被编码线程占用则视为编码积压，丢帧并计数
                int idx = -1;
                for (int i = 0; i < 2; i++) {
                    int cand = (bufIdx + i) % 2;
                    if (!encodeBusy[cand]) {
                        idx = cand;
                        break;
                    }
                }
                if (idx < 0) {
                    c.onFrameDropped();
                    return;
                }
                bufIdx = (idx + 1) % 2;
                int ySize = width * height;
                int size = ySize + ySize / 2;
                byte[] buf = encodeBufs[idx];
                if (buf == null || buf.length < size) {
                    buf = new byte[size];
                    encodeBufs[idx] = buf;
                }
                nv21 = convertYuv420ToNv21(img, width, height, buf);
                final byte[] frame = nv21;
                final int w = width;
                final int h = height;
                final int fIdx = idx;
                final long tsUs = (System.nanoTime() / 1000L) + wallClockOffsetUs;
                final int quality = (w >= 1280 || h >= 720) ? JPEG_QUALITY_HD : JPEG_QUALITY_SD;
                final CameraCallback fc = c;
                encodeBusy[fIdx] = true;
                final long thisFrameNs = nowNs;
                encodeHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (stopped) {
                                return;
                            }
                            // 排队超过 80ms 的过期帧直接丢弃，避免延迟持续累积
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
                            if (baos == null) {
                                baos = new ByteArrayOutputStream(w * h / 6);
                            }
                            baos.reset();
                            yuv.compressToJpeg(new Rect(0, 0, w, h), quality, baos);
                            fc.onFrame(baos.toByteArray(), tsUs);
                        } catch (Throwable t) {
                            log("帧编码失败: " + t.getMessage());
                        } finally {
                            encodeBusy[fIdx] = false;
                        }
                    }
                });
            } catch (Throwable t) {
                log("帧处理失败: " + t.getMessage());
            } finally {
                try {
                    img.close();
                } catch (Throwable ignore) {
                    // 忽略
                }
            }
        }
    };

    /**
     * YUV_420_888 → NV21。
     * 正确处理 rowStride 填充（可能大于 width）与 pixelStride（1 或 2，Semi-Planar 设备为 2）。
     * NV21 布局：Y 平面后接 VU 交错。
     */
    static byte[] convertYuv420ToNv21(Image image, int width, int height, byte[] out) {
        int ySize = width * height;
        int size = ySize + ySize / 2;
        if (out == null || out.length < size) {
            out = new byte[size];
        }
        Image.Plane[] planes = image.getPlanes();
        Image.Plane yP = planes[0];
        Image.Plane uP = planes[1];
        Image.Plane vP = planes[2];
        ByteBuffer yB = yP.getBuffer();
        ByteBuffer uB = uP.getBuffer();
        ByteBuffer vB = vP.getBuffer();
        int yRow = yP.getRowStride();
        int yPix = yP.getPixelStride();
        int uRow = uP.getRowStride();
        int uPix = uP.getPixelStride();
        int vRow = vP.getRowStride();
        int vPix = vP.getPixelStride();
        int yLimit = yB.limit();
        int uLimit = uB.limit();
        int vLimit = vB.limit();
        int pos = 0;
        if (yPix == 1) {
            for (int r = 0; r < height; r++) {
                int base = r * yRow;
                if (base + width <= yLimit) {
                    yB.position(base);
                    yB.get(out, pos, width);
                    pos += width;
                } else {
                    for (int c = 0; c < width; c++) {
                        int idx = base + c;
                        out[pos++] = idx < yLimit ? yB.get(idx) : 0;
                    }
                }
            }
        } else {
            for (int r = 0; r < height; r++) {
                int base = r * yRow;
                for (int c = 0; c < width; c++) {
                    int idx = base + c * yPix;
                    out[pos++] = idx < yLimit ? yB.get(idx) : 0;
                }
            }
        }
        int uvH = height / 2;
        int uvW = width / 2;
        for (int r = 0; r < uvH; r++) {
            int uBase = r * uRow;
            int vBase = r * vRow;
            for (int c = 0; c < uvW; c++) {
                int vi = vBase + c * vPix;
                int ui = uBase + c * uPix;
                // NV21: V 在前 U 在后
                out[pos++] = vi < vLimit ? vB.get(vi) : (byte) 128;
                out[pos++] = ui < uLimit ? uB.get(ui) : (byte) 128;
            }
        }
        return out;
    }

    public void requestKeyFrame() {
        H264Encoder h = h264;
        if (h != null) h.requestKeyFrame();
    }

    private void startH264IfRequested(final Messages.VideoConfig req, int w, int h) {
        H264Encoder old = h264;
        h264 = null;
        if (old != null) old.stop();
        if ("mjpeg".equalsIgnoreCase(req.format)) return;
        final H264Encoder enc = new H264Encoder();
        boolean ok = enc.start(w, h, req.fps, 0, new H264Encoder.Listener() {
            @Override
            public void onEncoded(byte[] annexB, long timestampUs, boolean keyframe) {
                CameraCallback c = cb;
                if (!stopped && h264 == enc && c != null) c.onH264Frame(annexB, timestampUs, keyframe);
            }

            @Override
            public void onError(String message) {
                // 编码器线程死亡或卡死：自动回落 MJPEG 并通知引擎更新 videoActual.format，避免只开相机不出帧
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

    /** 开关闪光灯（通过重复请求 FLASH_MODE_TORCH；无会话时退回 setTorchMode）。 */
    public boolean setTorch(final boolean on) {
        final Handler h = handler;
        if (h == null) {
            return false;
        }
        final boolean[] ok = {false};
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = h.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!on) {
                        CaptureRequest.Builder rb = reqBuilder;
                        CameraCaptureSession ss = session;
                        if (rb != null && ss != null) {
                            rb.set(CaptureRequest.FLASH_MODE, CameraCharacteristics.FLASH_MODE_OFF);
                            ss.setRepeatingRequest(rb.build(), null, handler);
                        }
                        ok[0] = true;
                        return;
                    }
                    if (!hasFlash) {
                        ok[0] = false;
                        return;
                    }
                    CaptureRequest.Builder rb = reqBuilder;
                    CameraCaptureSession ss = session;
                    if (rb != null && ss != null) {
                        rb.set(CaptureRequest.CONTROL_AE_MODE, CameraCharacteristics.CONTROL_AE_MODE_ON);
                        rb.set(CaptureRequest.FLASH_MODE, CameraCharacteristics.FLASH_MODE_TORCH);
                        ss.setRepeatingRequest(rb.build(), null, handler);
                        ok[0] = true;
                    } else if (manager != null && cameraId != null) {
                        manager.setTorchMode(cameraId, true);
                        ok[0] = true;
                    } else {
                        ok[0] = false;
                    }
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

    private void fail(String code, String message) {
        if (stopped || reportedError) {
            return;
        }
        reportedError = true;
        log("相机失败: " + code + " " + message);
        releaseInternal();
        CameraCallback c = cb;
        if (c != null) {
            c.onError(code, message);
        }
    }

    /** 停止并释放相机（阻塞直到资源释放）。 */
    public void stop() {
        stopped = true;
        Handler h = handler;
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] hadDevice = {false};
        if (h != null) {
            boolean posted = h.post(new Runnable() {
                @Override
                public void run() {
                    hadDevice[0] = (device != null || session != null);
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
        if (session != null || device != null || reader != null) {
            releaseInternal();
        }
        if (hadDevice[0]) {
            // 给 CameraService 一点时间完成异步 close，避免紧接着打开相机报 in use
            try {
                Thread.sleep(80);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        }
        cb = null;
    }

    private void releaseInternal() {
        H264Encoder h = h264;
        h264 = null;
        if (h != null) { try { h.stop(); } catch (Throwable ignore) { } }
        CameraCaptureSession s = session;
        session = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignore) {
                // 忽略
            }
        }
        CameraDevice d = device;
        device = null;
        if (d != null) {
            try {
                d.close();
            } catch (Throwable ignore) {
                // 忽略
            }
            log("相机已释放");
        }
        ImageReader r = reader;
        reader = null;
        if (r != null) {
            try {
                r.setOnImageAvailableListener(null, null);
            } catch (Throwable ignore) {
                // 忽略
            }
            try {
                r.close();
            } catch (Throwable ignore) {
                // 忽略
            }
        }
        reqBuilder = null;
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
        nv21 = null;
        baos = null;
        encodeBufs = null;
    }
}

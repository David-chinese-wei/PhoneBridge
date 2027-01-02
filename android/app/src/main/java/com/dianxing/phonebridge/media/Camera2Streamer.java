package com.dianxing.phonebridge.media;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession;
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
    /** 相机实际可输出的帧率（由 AE_TARGET_FPS_RANGE 选中区间上限定），用于编码器与 STREAM_STATE 如实回传。 */
    private int actualFps;
    private Range<Integer> selectedFpsRange;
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
    /** Surface 零拷贝编码模式：相机直接输出到 MediaCodec 输入 Surface，不经过 ImageReader/CPU YUV 转换。 */
    private volatile boolean h264SurfaceActive;
    /** Surface 会话/编码失败后降级到 ImageReader 会话（字节 H.264 → MJPEG），避免反复重试。 */
    private volatile boolean surfaceAttemptFailed;
    /** 普通会话 HAL 帧率上限不足请求值时（如 K60 至尊版 2K 仅 30fps），尝试 CameraConstrainedHighSpeedCaptureSession 高帧率会话。 */
    private boolean highSpeedMode;
    private Range<Integer> highSpeedRange;
    private boolean highSpeedFailed;
    private StreamConfigurationMap streamMap;
    /** 普通会话可达到的最高帧率（AE 目标帧率区间最大上限），用于判断是否需要高速会话。 */
    private int normalMaxFps = 30;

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
            Size[] sizes = null;
            if (!"mjpeg".equalsIgnoreCase(this.req.format)) {
                // Surface 零拷贝模式优先取 MediaCodec 原生支持的编码尺寸（scrcpy CameraCapture 做法）
                sizes = map.getOutputSizes(android.media.MediaCodec.class);
            }
            Size[] codecSizes = sizes;
            if (sizes == null) sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            if (sizes == null) sizes = map.getOutputSizes(ImageReader.class);
            if (sizes == null || sizes.length == 0) {
                fail("camera_failed", "无可用输出尺寸");
                return;
            }
            Size chosen = chooseSize(sizes, req.width, req.height);
            if (chosen == null) {
                fail("camera_failed", "无可用输出尺寸");
                return;
            }
            // 能力日志：记录本机相机真实支持尺寸与最大分辨率，便于高分辨率档位（2K/60fps）排查与回退依据
            int maxW = 0;
            int maxH = 0;
            long maxArea = 0;
            for (int i = 0; i < sizes.length; i++) {
                long area = (long) sizes[i].getWidth() * sizes[i].getHeight();
                if (area > maxArea) {
                    maxArea = area;
                    maxW = sizes[i].getWidth();
                    maxH = sizes[i].getHeight();
                }
            }
            log("相机输出尺寸: 候选=" + sizes.length + (codecSizes != null ? " (MediaCodec=" + codecSizes.length + ")" : "")
                    + " 最大=" + maxW + "x" + maxH + " 请求=" + req.width + "x" + req.height
                    + " 命中=" + chosen.getWidth() + "x" + chosen.getHeight());
            if (chosen.getWidth() != req.width || chosen.getHeight() != req.height) {
                log("请求分辨率 " + req.width + "x" + req.height + " 不在相机支持列表，已自动回退到最近可用尺寸 "
                        + chosen.getWidth() + "x" + chosen.getHeight());
            }
            // 能力日志：记录本机 AE 目标帧率区间（上限决定能否跑到 60fps），供高帧率排查与自动回退参考
            try {
                Range<Integer>[] fpsRanges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                StringBuilder sb = new StringBuilder();
                int maxUpper = 0;
                if (fpsRanges != null) {
                    for (int i = 0; i < fpsRanges.length; i++) {
                        if (i > 0) sb.append(',');
                        sb.append(fpsRanges[i].getLower()).append('-').append(fpsRanges[i].getUpper());
                        if (fpsRanges[i].getUpper() > maxUpper) maxUpper = fpsRanges[i].getUpper();
                    }
                }
                normalMaxFps = maxUpper > 0 ? maxUpper : Math.max(1, req.fps);
                streamMap = map;
                log("相机帧率区间: 最大上限=" + normalMaxFps + "fps 列表=" + sb);
                // 高速会话能力：部分机型普通会话封顶 30fps，只能通过 constrained high speed 跑到 60fps
                Size[] hsSizes = map.getHighSpeedVideoSizes();
                if (hsSizes != null && hsSizes.length > 0) {
                    StringBuilder hs = new StringBuilder();
                    for (int i = 0; i < hsSizes.length; i++) {
                        if (i > 0) hs.append(',');
                        hs.append(hsSizes[i].getWidth()).append('x').append(hsSizes[i].getHeight());
                        Range<Integer>[] rs = map.getHighSpeedVideoFpsRangesFor(hsSizes[i]);
                        if (rs != null && rs.length > 0) {
                            hs.append('(').append(rs[0].getLower()).append('-').append(rs[rs.length - 1].getUpper()).append("fps)");
                        }
                    }
                    log("相机高速会话尺寸: " + hs);
                } else {
                    log("相机高速会话: 不支持");
                }
            } catch (Throwable ignore) {
                // 能力读取失败不影响采集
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
            boolean wantSurfaceH264 = !surfaceAttemptFailed && !"mjpeg".equalsIgnoreCase(req.format);
            // 普通会话帧率上限不足请求值时，先看能否用高速会话（如 1080p60 / 720p120）达到目标帧率
            Range<Integer> hsRange = (wantSurfaceH264 && !highSpeedFailed && req.fps > normalMaxFps)
                    ? pickHighSpeedRange(width, height, req.fps)
                    : null;
            // 先确定本机真实可用的帧率区间（如 2K/60fps 不支持时回退到 30fps），再据此启动编码器，
            // 确保编码器帧率、节流间隔与 STREAM_STATE 回传的都是相机实际输出帧率，不虚报 60fps。
            selectedFpsRange = hsRange != null ? hsRange : pickFpsRange(characteristics, req.fps);
            // camera2 的 AE 目标帧率区间单位是 fps（Camera1 才是 milli-fps），这里不能除以 1000
            actualFps = selectedFpsRange != null
                    ? Math.max(1, selectedFpsRange.getUpper())
                    : Math.max(1, req.fps);
            if (hsRange != null) {
                // 高速会话按请求帧率驱动，区间上限（如 240fps）不代表实际输出
                actualFps = Math.min(Math.max(1, req.fps), hsRange.getUpper());
                log("使用高速会话采集: " + width + "x" + height + "@" + actualFps + "fps（区间 "
                        + hsRange.getLower() + "-" + hsRange.getUpper() + "）");
            }
            frameIntervalNs = 1000000000L / actualFps;
            if (hsRange == null && actualFps != req.fps) {
                log("请求 " + req.fps + "fps 本机相机不支持，已自动回退到 " + actualFps + "fps"
                        + (selectedFpsRange != null ? "（区间 " + selectedFpsRange.getLower() + "-" + selectedFpsRange.getUpper() + "）" : ""));
            }
            final boolean useSurfaceSession;
            // 高速会话要求所有输出 Surface 尺寸都在 HAL 声明的高速尺寸列表内，
            // 手机本地预览的 SurfaceView 默认按控件尺寸出图（如 965x543）会被拒绝，这里固定成采集尺寸再由控件缩放显示。
            try {
                if (previewHolder != null) {
                    previewHolder.setFixedSize(hsRange != null ? width : 0, hsRange != null ? height : 0);
                }
            } catch (Throwable ignore) {
                // 个别机型不支持 setFixedSize，失败时高速会话会自动回退普通会话
            }
            List<Surface> targets = new ArrayList<Surface>();
            if (withPreview && previewSurface != null) {
                targets.add(previewSurface);
            }
            if (wantSurfaceH264) {
                H264Encoder old = h264;
                h264 = null;
                if (old != null) {
                    try { old.stop(); } catch (Throwable ignore) { }
                }
                final H264Encoder enc = new H264Encoder();
                boolean ok = enc.startWithSurface(width, height, actualFps > 0 ? actualFps : req.fps, 0, new H264Encoder.Listener() {
                    @Override
                    public void onEncoded(byte[] annexB, long timestampUs, boolean keyframe) {
                        CameraCallback c = cb;
                        if (!stopped && h264 == enc && c != null) c.onH264Frame(annexB, timestampUs, keyframe);
                    }

                    @Override
                    public void onError(String message) {
                        Log.w(TAG, "Surface H.264 编码异常，降级字节编码/MJPEG: " + message);
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (stopped || h264 != enc) return;
                                h264 = null;
                                try { enc.stop(); } catch (Throwable ignore) { }
                                h264SurfaceActive = false;
                                surfaceAttemptFailed = true;
                                recreateFallbackSession();
                            }
                        });
                    }
                });
                if (ok) {
                    h264 = enc;
                    h264SurfaceActive = true;
                    useSurfaceSession = true;
                    targets.add(enc.getInputSurface());
                } else {
                    try { enc.stop(); } catch (Throwable ignore) { }
                    h264SurfaceActive = false;
                    surfaceAttemptFailed = true;
                    useSurfaceSession = false;
                    targets.add(reader.getSurface());
                }
            } else {
                h264SurfaceActive = false;
                useSurfaceSession = false;
                targets.add(reader.getSurface());
            }
            final boolean useHighSpeed = useSurfaceSession && hsRange != null;
            log("创建相机会话 mode=" + (useSurfaceSession ? "H264-Surface零拷贝" : "ImageReader")
                    + (useHighSpeed ? "(高速会话)" : "") + " withPreview=" + withPreview);
            if (useHighSpeed) {
                highSpeedMode = true;
                highSpeedRange = hsRange;
                d.createConstrainedHighSpeedCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                    @Override
                    public void onConfigured(CameraCaptureSession s) {
                        if (stopped) {
                            try { s.close(); } catch (Throwable ignore) { }
                            return;
                        }
                        session = s;
                        previewIncluded = withPreview;
                        startPreview(s);
                    }

                    @Override
                    public void onConfigureFailed(CameraCaptureSession s) {
                        log("高速会话配置失败，回退普通会话（帧率自动降到本机上限）");
                        highSpeedFailed = true;
                        highSpeedMode = false;
                        try { s.close(); } catch (Throwable ignore) { }
                        H264Encoder h = h264;
                        h264 = null;
                        if (h != null) try { h.stop(); } catch (Throwable ignore) { }
                        h264SurfaceActive = false;
                        createSession(withPreview);
                    }
                }, handler);
                return;
            }
            highSpeedMode = false;
            d.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (stopped) {
                        try { s.close(); } catch (Throwable ignore) { }
                        return;
                    }
                    session = s;
                    previewIncluded = withPreview;
                    startPreview(s);
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (h264SurfaceActive && withPreview) {
                        // 先退回 scrcpy 同款“仅编码器单 target”Surface 会话（去掉手机本地预览画面 target），仍保留零拷贝 H.264
                        log("预览+编码 Surface 双 target 配置失败，退回单编码 Surface 会话");
                        h264SurfaceActive = false;
                        H264Encoder h = h264;
                        h264 = null;
                        if (h != null) try { h.stop(); } catch (Throwable ignore) { }
                        try { s.close(); } catch (Throwable ignore) { }
                        // 允许下一次 createSession(false) 重新尝试 Surface H.264 单 target
                        surfaceAttemptFailed = false;
                        createSession(false);
                    } else if (h264SurfaceActive) {
                        log("单编码 Surface 会话也配置失败，退回 ImageReader 会话（字节 H.264 / MJPEG）");
                        h264SurfaceActive = false;
                        surfaceAttemptFailed = true;
                        H264Encoder h = h264;
                        h264 = null;
                        if (h != null) try { h.stop(); } catch (Throwable ignore) { }
                        try { s.close(); } catch (Throwable ignore) { }
                        createSession(false);
                    } else if (withPreview) {
                        log("预览+编码组合失败，退回仅编码目标会话");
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

    /** Surface 编码器运行中异常时，在本 Handler 线程重建 ImageReader 会话走字节 H.264（再失败自动 MJPEG）。 */
    private void recreateFallbackSession() {
        try {
            CameraCaptureSession old = session;
            session = null;
            if (old != null) old.close();
        } catch (Throwable ignore) { }
        createSession(previewIncluded);
    }

    /** 选择能覆盖目标帧率的高速会话帧率区间；尺寸必须精确匹配 HAL 声明的高速尺寸。 */
    private Range<Integer> pickHighSpeedRange(int w, int h, int wantFps) {
        try {
            StreamConfigurationMap map = streamMap;
            if (map == null) {
                return null;
            }
            Size[] sizes = map.getHighSpeedVideoSizes();
            if (sizes == null || sizes.length == 0) {
                return null;
            }
            boolean matched = false;
            for (int i = 0; i < sizes.length; i++) {
                if (sizes[i].getWidth() == w && sizes[i].getHeight() == h) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return null;
            }
            Range<Integer>[] ranges = map.getHighSpeedVideoFpsRangesFor(new Size(w, h));
            if (ranges == null) {
                return null;
            }
            Range<Integer> best = null;
            for (int i = 0; i < ranges.length; i++) {
                Range<Integer> r = ranges[i];
                if (r == null || r.getUpper() < wantFps) continue;
                if (best == null || r.getUpper() < best.getUpper()) best = r;
            }
            return best;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private void startPreview(CameraCaptureSession s) {
        try {
            CameraDevice d = device;
            if (d == null) {
                fail("camera_failed", "CameraDevice 已关闭");
                return;
            }
            final boolean surfaceH264 = h264SurfaceActive && h264 != null && h264.isRunning() && h264.getInputSurface() != null;
            if (highSpeedMode && surfaceH264 && s instanceof CameraConstrainedHighSpeedCaptureSession) {
                // 高速会话：只能用 createHighSpeedRequestList 的请求列表做重复爆发，普通 setRepeatingRequest 会被拒绝
                CaptureRequest.Builder hb;
                try {
                    hb = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                } catch (Throwable t) {
                    hb = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                }
                hb.addTarget(h264.getInputSurface());
                if (previewIncluded && previewSurface != null) {
                    hb.addTarget(previewSurface);
                }
                hb.set(CaptureRequest.CONTROL_MODE, CameraCharacteristics.CONTROL_MODE_AUTO);
                hb.set(CaptureRequest.CONTROL_AE_MODE, CameraCharacteristics.CONTROL_AE_MODE_ON);
                hb.set(CaptureRequest.FLASH_MODE, CameraCharacteristics.FLASH_MODE_OFF);
                if (highSpeedRange != null) {
                    hb.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, highSpeedRange);
                }
                reqBuilder = hb;
                List<CaptureRequest> burst = ((CameraConstrainedHighSpeedCaptureSession) s)
                        .createHighSpeedRequestList(hb.build());
                s.setRepeatingBurst(burst, null, handler);
                nextFrameNs = 0;
                Messages.VideoConfig hsActual = new Messages.VideoConfig(width, height,
                        actualFps > 0 ? actualFps : req.fps, rotation, mirror);
                hsActual.format = "h264";
                lastActual = hsActual.copy();
                started = true;
                log("已开启 cameraId=" + cameraId + " " + hsActual + " preview=" + previewIncluded + " 高速会话=true");
                CameraCallback hc = cb;
                if (!stopped && hc != null) {
                    hc.onStarted(hsActual, ENGINE);
                }
                return;
            }
            CaptureRequest.Builder b;
            if (surfaceH264) {
                try {
                    b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                } catch (Throwable t) {
                    b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                }
                b.addTarget(h264.getInputSurface());
            } else {
                b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                b.addTarget(reader.getSurface());
            }
            if (previewIncluded && previewSurface != null) {
                b.addTarget(previewSurface);
            }
            b.set(CaptureRequest.CONTROL_MODE, CameraCharacteristics.CONTROL_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraCharacteristics.CONTROL_AE_MODE_ON);
            b.set(CaptureRequest.FLASH_MODE, CameraCharacteristics.FLASH_MODE_OFF);
            try {
                Range<Integer>[] ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                if (ranges != null && ranges.length > 0) {
                    Range<Integer> best = selectedFpsRange != null ? selectedFpsRange : pickFpsRange(characteristics, req.fps);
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
            int reportFps = actualFps > 0 ? actualFps : req.fps;
            Messages.VideoConfig actual = new Messages.VideoConfig(width, height, reportFps, rotation, mirror);
            if (surfaceH264) {
                actual.format = "h264";
            } else {
                startH264IfRequested(req, width, height);
                actual.format = (h264 != null && h264.isRunning()) ? "h264" : "mjpeg";
            }
            lastActual = actual.copy();
            started = true;
            log("已开启 cameraId=" + cameraId + " " + actual + " preview=" + previewIncluded + " surfaceH264=" + surfaceH264);
            CameraCallback c = cb;
            if (!stopped && c != null) {
                c.onStarted(actual, ENGINE);
            }
        } catch (Throwable t) {
            fail("camera_failed", String.valueOf(t.getMessage()));
        }
    }

    /** 选择最接近目标帧率的 AE 目标帧率区间：精确命中优先，其次上限最接近且区间最窄。 */
    private static Range<Integer> pickFpsRange(CameraCharacteristics ch, int wantFps) {
        try {
            Range<Integer>[] ranges = ch == null ? null : ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges == null || ranges.length == 0) {
                return null;
            }
            int want = Math.max(1, wantFps);
            Range<Integer> best = null;
            int bestUpper = Integer.MAX_VALUE;
            int bestSpan = Integer.MAX_VALUE;
            Range<Integer> fallback = null;
            int fallbackUpper = -1;
            for (int i = 0; i < ranges.length; i++) {
                Range<Integer> r = ranges[i];
                if (r == null) continue;
                int upper = r.getUpper();
                int lower = r.getLower();
                if (upper >= want) {
                    // 优先选能覆盖目标帧率且上限最贴近的区间，其次选范围最窄的（固定帧率区间优先）
                    int span = upper - lower;
                    if (upper < bestUpper || (upper == bestUpper && span < bestSpan)) {
                        bestUpper = upper;
                        bestSpan = span;
                        best = r;
                    }
                } else if (upper > fallbackUpper || (upper == fallbackUpper && (fallback == null || lower > fallback.getLower()))) {
                    // 本机最高帧率不足目标值：回退到上限最高的区间
                    fallbackUpper = upper;
                    fallback = r;
                }
            }
            return best != null ? best : fallback;
        } catch (Throwable ignore) {
            return null;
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
    /** 行级临时缓冲（ThreadLocal 复用，避免每帧分配大数组）。 */
    private static final ThreadLocal<byte[][]> ROW_SCRATCH = new ThreadLocal<byte[][]>();

    /**
     * YUV_420_888 → NV21。
     * 性能要点：所有 ByteBuffer 读取一律按“整行 bulk get”到临时 byte[]（每行最多 1 次 JNI 调用），
     * 随后在纯 Java byte[] 数组上交错拷贝，彻底杜绝逐字节 ByteBuffer.get(idx)（旧实现 720p 每帧约 46 万次 JNI 调用、耗时约 200ms）。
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
        ByteBuffer yB = yP.getBuffer().duplicate();
        ByteBuffer uB = uP.getBuffer().duplicate();
        ByteBuffer vB = vP.getBuffer().duplicate();
        int yRow = yP.getRowStride();
        int yPix = Math.max(1, yP.getPixelStride());
        int uRow = uP.getRowStride();
        int uPix = Math.max(1, uP.getPixelStride());
        int vRow = vP.getRowStride();
        int vPix = Math.max(1, vP.getPixelStride());
        int yLimit = Math.min(yB.limit(), yB.capacity());
        int uLimit = Math.min(uB.limit(), uB.capacity());
        int vLimit = Math.min(vB.limit(), vB.capacity());

        int ySpan = yPix == 1 ? width : (width - 1) * yPix + 1;
        int uSpan = (width / 2 - 1) * uPix + 1;
        int vSpan = (width / 2 - 1) * vPix + 1;
        int yBufLen = Math.max(ySpan, yRow);
        int uBufLen = Math.max(uSpan, uRow);
        int vBufLen = Math.max(vSpan, vRow);
        byte[][] scratch = ROW_SCRATCH.get();
        if (scratch == null || scratch[0].length < yBufLen || scratch[1].length < uBufLen || scratch[2].length < vBufLen) {
            scratch = new byte[][]{ new byte[yBufLen], new byte[uBufLen], new byte[vBufLen] };
            ROW_SCRATCH.set(scratch);
        }
        byte[] yLine = scratch[0];
        byte[] uLine = scratch[1];
        byte[] vLine = scratch[2];

        int pos = 0;
        // Y 平面
        if (yPix == 1 && yRow == width && yLimit >= ySize) {
            yB.position(0);
            yB.get(out, 0, ySize);
            pos = ySize;
        } else {
            for (int r = 0; r < height; r++) {
                int base = r * yRow;
                int readable = yLimit - base;
                int copyLen = readable >= ySpan ? width : Math.max(0, Math.min(width, readable));
                if (copyLen > 0) {
                    yB.position(base);
                    yB.get(yLine, 0, yPix == 1 ? copyLen : Math.min(yBufLen, Math.min(yRow, readable)));
                    if (yPix == 1) {
                        System.arraycopy(yLine, 0, out, pos, copyLen);
                    } else {
                        for (int c = 0; c < copyLen; c++) out[pos + c] = yLine[c * yPix];
                    }
                }
                for (int c = Math.max(0, copyLen); c < width; c++) out[pos + c] = 0;
                pos += width;
            }
        }

        // UV 平面 → NV21（V 在前 U 在后）
        int uvH = height / 2;
        int uvW = width / 2;
        for (int r = 0; r < uvH; r++) {
            int uBase = r * uRow;
            int vBase = r * vRow;
            int uReadable = Math.max(0, Math.min(uRow, uLimit - uBase));
            int vReadable = Math.max(0, Math.min(vRow, vLimit - vBase));
            int uBytes = Math.min(uBufLen, uReadable);
            int vBytes = Math.min(vBufLen, vReadable);
            if (uBytes > 0) {
                uB.position(uBase);
                uB.get(uLine, 0, uBytes);
            }
            if (vBytes > 0) {
                vB.position(vBase);
                vB.get(vLine, 0, vBytes);
            }
            for (int c = 0; c < uvW; c++) {
                int vi = c * vPix;
                int ui = c * uPix;
                out[pos++] = (vi < vBytes) ? vLine[vi] : (byte) 128;
                out[pos++] = (ui < uBytes) ? uLine[ui] : (byte) 128;
            }
        }
        return out;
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
        h264SurfaceActive = false;
        surfaceAttemptFailed = false;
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

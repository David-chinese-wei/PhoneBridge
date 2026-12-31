package com.dianxing.phonebridge.media;

import android.content.Context;
import android.hardware.Camera;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.view.SurfaceHolder;

import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.util.Log;

/**
 * 摄像头上层统一入口：
 * - 引擎选择：0 自动（非 LEGACY 用 Camera2，否则 Camera1）/ 1 强制 Camera1 / 2 强制 Camera2；
 * - 启动失败自动回退到另一引擎并记录日志；
 * - 管理切镜头、闪光灯、本地预览 SurfaceHolder；
 * - 异步回调 onStarted / onError / onFrame 通过 Listener 转发（用 generation 丢弃过期回调）。
 */
public class CameraController {
    public static final int ENGINE_AUTO = 0;
    public static final int ENGINE_CAMERA1 = 1;
    public static final int ENGINE_CAMERA2 = 2;

    public interface Listener {
        void onFrame(byte[] jpeg, long timestampUs);

        default void onH264Frame(byte[] h264, long timestampUs, boolean keyframe) {
        }

        /** 采集端丢弃了一帧（节流或编码积压），用于真实丢帧统计。 */
        void onFrameDropped();

        void onStarted(Messages.VideoConfig actual, String engineName);

        void onError(String code, String message);

        void onLog(String msg);
    }

    private static final String TAG = "CameraCtl";

    private final Context appCtx;
    private final Object lock = new Object();
    private final Object opsLock = new Object();

    private int enginePref = ENGINE_AUTO;
    private String facing = "back";
    private SurfaceHolder previewHolder;
    private int generation;
    private boolean running;
    private Listener listener;
    private Messages.VideoConfig lastReq;
    private volatile Camera1Streamer cam1;
    private volatile Camera2Streamer cam2;
    private String engineName = "";
    private Messages.VideoConfig actualConfig;

    public CameraController(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
    }

    public void setListener(Listener l) {
        synchronized (lock) {
            listener = l;
        }
    }

    public void setEnginePreference(int pref) {
        synchronized (lock) {
            enginePref = pref;
        }
    }

    public int getEnginePreference() {
        synchronized (lock) {
            return enginePref;
        }
    }

    public void setFacing(String facing) {
        synchronized (lock) {
            this.facing = "front".equals(facing) ? "front" : "back";
        }
    }

    public String getFacing() {
        synchronized (lock) {
            return facing;
        }
    }

    /** 更新本地预览 Surface；若正在运行则重启相机以应用新的预览目标。 */
    public void setPreviewSurface(SurfaceHolder holder) {
        boolean restart;
        Messages.VideoConfig req;
        synchronized (lock) {
            if (previewHolder == holder) {
                return;
            }
            previewHolder = holder;
            restart = running;
            req = lastReq;
        }
        if (restart && req != null) {
            start(req);
        }
    }

    /** 启动采集；若已在运行会先停止旧采集再按新配置启动（异步返回结果）。 */
    public void start(Messages.VideoConfig request) {
        synchronized (opsLock) {
            int gen;
            final Messages.VideoConfig req;
            synchronized (lock) {
                generation++;
                gen = generation;
                running = true;
                lastReq = request == null ? new Messages.VideoConfig() : request.copy();
                req = lastReq.copy();
                actualConfig = null;
            }
            stopCurrentStreamer();
            int pref;
            String f;
            SurfaceHolder holder;
            synchronized (lock) {
                if (listener == null) {
                    running = false;
                    return;
                }
                pref = enginePref;
                f = facing;
                holder = previewHolder;
            }
            doStart(gen, req, pref, f, holder, false);
        }
    }

    private void doStart(final int gen, final Messages.VideoConfig req, int pref, final String facing,
                         SurfaceHolder holder, boolean fallback) {
        String cam2Id = findCamera2Id(facing);
        int cam1Id = findCamera1Id(facing);
        if (cam2Id == null && cam1Id < 0) {
            reportError(gen, "camera_failed", "设备上没有可用摄像头");
            return;
        }
        boolean useC2;
        if (pref == ENGINE_CAMERA2) {
            useC2 = cam2Id != null;
        } else if (pref == ENGINE_CAMERA1) {
            useC2 = false;
        } else {
            useC2 = cam2Id != null && Camera2Streamer.isEnhancedSupported(appCtx, cam2Id);
        }
        if (useC2 && cam2Id == null) {
            useC2 = false;
        }
        if (!useC2 && cam1Id < 0) {
            useC2 = cam2Id != null;
        }
        final boolean useC2Final = useC2;
        final String cam2IdFinal = cam2Id;
        final int cam1IdFinal = cam1Id;

        CameraCallback cb = new CameraCallback() {
            @Override
            public void onFrame(byte[] jpeg, long timestampUs) {
                Listener l;
                synchronized (lock) {
                    if (gen != generation) {
                        return;
                    }
                    l = listener;
                }
                if (l != null) {
                    l.onFrame(jpeg, timestampUs);
                }
            }

            @Override
            public void onH264Frame(byte[] h264, long timestampUs, boolean keyframe) {
                Listener l;
                synchronized (lock) {
                    if (gen != generation) return;
                    l = listener;
                }
                if (l != null) l.onH264Frame(h264, timestampUs, keyframe);
            }

            @Override
            public void onFrameDropped() {
                Listener l;
                synchronized (lock) {
                    if (gen != generation) {
                        return;
                    }
                    l = listener;
                }
                if (l != null) {
                    l.onFrameDropped();
                }
            }

            @Override
            public void onStarted(Messages.VideoConfig actual, String engine) {
                Listener l;
                synchronized (lock) {
                    if (gen != generation) {
                        return;
                    }
                    actualConfig = actual == null ? null : actual.copy();
                    engineName = engine;
                    l = listener;
                }
                Log.i(TAG, "相机已启动: " + engine + " actual=" + actual);
                if (l != null) {
                    l.onStarted(actual, engine);
                }
            }

            @Override
            public void onError(String code, String message) {
                if (!fallback) {
                    // 启动失败：自动回退到另一引擎（同一代内只回退一次）
                    boolean retried = false;
                    synchronized (opsLock) {
                        synchronized (lock) {
                            if (gen != generation || !running) {
                                return;
                            }
                        }
                        if (useC2Final && cam1IdFinal >= 0) {
                            Log.w(TAG, "Camera2 启动失败(" + code + ": " + message + ")，回退到 Camera1");
                            stopCurrentStreamer();
                            doStart(gen, req, ENGINE_CAMERA1, facing, currentHolder(), true);
                            retried = true;
                        } else if (!useC2Final && cam2IdFinal != null) {
                            Log.w(TAG, "Camera1 启动失败(" + code + ": " + message + ")，回退到 Camera2");
                            stopCurrentStreamer();
                            doStart(gen, req, ENGINE_CAMERA2, facing, currentHolder(), true);
                            retried = true;
                        }
                    }
                    if (retried) {
                        return;
                    }
                }
                reportError(gen, code, message);
            }

            @Override
            public void onLog(String msg) {
                Listener l;
                synchronized (lock) {
                    l = listener;
                }
                if (l != null) {
                    l.onLog(msg);
                }
            }
        };

        try {
            if (useC2Final) {
                Camera2Streamer s = new Camera2Streamer();
                cam2 = s;
                synchronized (lock) {
                    engineName = Camera2Streamer.ENGINE;
                }
                Log.i(TAG, "启动 Camera2: id=" + cam2IdFinal + " req=" + req);
                s.start(appCtx, cam2IdFinal, req, holder, cb);
            } else {
                Camera1Streamer s = new Camera1Streamer();
                cam1 = s;
                synchronized (lock) {
                    engineName = Camera1Streamer.ENGINE;
                }
                Log.i(TAG, "启动 Camera1: id=" + cam1IdFinal + " req=" + req);
                s.start(appCtx, cam1IdFinal, req, holder, cb);
            }
        } catch (Throwable t) {
            reportError(gen, "camera_failed", String.valueOf(t.getMessage()));
        }
    }

    private SurfaceHolder currentHolder() {
        synchronized (lock) {
            return previewHolder;
        }
    }

    private void reportError(int gen, String code, String message) {
        Listener l;
        synchronized (lock) {
            if (gen != generation) {
                return;
            }
            actualConfig = null;
            l = listener;
        }
        Log.e(TAG, "相机错误: " + code + " " + message);
        if (l != null) {
            l.onError(code, message);
        }
    }

    private void stopCurrentStreamer() {
        Camera1Streamer s1 = cam1;
        Camera2Streamer s2 = cam2;
        cam1 = null;
        cam2 = null;
        if (s1 != null) {
            try {
                s1.stop();
            } catch (Throwable t) {
                Log.w(TAG, "停止 Camera1 异常: " + t);
            }
        }
        if (s2 != null) {
            try {
                s2.stop();
            } catch (Throwable t) {
                Log.w(TAG, "停止 Camera2 异常: " + t);
            }
        }
    }

    /** 停止采集并释放相机（阻塞直到释放完成）。 */
    public void stop() {
        synchronized (opsLock) {
            synchronized (lock) {
                generation++;
                running = false;
                actualConfig = null;
            }
            stopCurrentStreamer();
        }
    }

    public void requestKeyFrame() {
        Camera1Streamer s1 = cam1;
        Camera2Streamer s2 = cam2;
        if (s1 != null) s1.requestKeyFrame();
        if (s2 != null) s2.requestKeyFrame();
    }

    /** 运行时调整 H.264 目标码率（自适应码率）。 */
    public void setVideoBitrate(int bps) {
        Camera1Streamer s1 = cam1;
        Camera2Streamer s2 = cam2;
        if (s1 != null) s1.setVideoBitrate(bps);
        if (s2 != null) s2.setVideoBitrate(bps);
    }

    /** 切换前后摄像头；若正在运行则重启采集。返回切换后的朝向（front/back）。 */
    public String switchCamera() {
        Messages.VideoConfig req;
        boolean run;
        String f;
        synchronized (lock) {
            facing = "front".equals(facing) ? "back" : "front";
            f = facing;
            run = running;
            req = lastReq;
        }
        if (run && req != null) {
            start(req);
        }
        return f;
    }

    /** 开关闪光灯；返回是否支持并设置成功。 */
    public boolean setTorch(boolean on) {
        Camera1Streamer s1 = cam1;
        Camera2Streamer s2 = cam2;
        if (s2 != null) {
            return s2.setTorch(on);
        }
        if (s1 != null) {
            return s1.setTorch(on);
        }
        return false;
    }

    public boolean isRunning() {
        synchronized (lock) {
            return running;
        }
    }

    public String getEngineName() {
        synchronized (lock) {
            return engineName;
        }
    }

    public Messages.VideoConfig getActualConfig() {
        synchronized (lock) {
            return actualConfig == null ? null : actualConfig.copy();
        }
    }

    /** 查找指定朝向的 Camera2 摄像头 ID；找不到时退回第一个摄像头；无摄像头返回 null。 */
    private String findCamera2Id(String facing) {
        try {
            CameraManager cm = (CameraManager) appCtx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) {
                return null;
            }
            String[] ids = cm.getCameraIdList();
            if (ids == null || ids.length == 0) {
                return null;
            }
            int want = "front".equals(facing) ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            for (int i = 0; i < ids.length; i++) {
                try {
                    CameraCharacteristics ch = cm.getCameraCharacteristics(ids[i]);
                    Integer lf = ch.get(CameraCharacteristics.LENS_FACING);
                    if (lf != null && lf == want) {
                        return ids[i];
                    }
                } catch (Throwable ignore) {
                    // 忽略单个摄像头查询失败
                }
            }
            return ids[0];
        } catch (Throwable t) {
            return null;
        }
    }

    /** 查找指定朝向的 Camera1 摄像头索引；找不到时退回第一个摄像头；无摄像头返回 -1。 */
    @SuppressWarnings("deprecation")
    private int findCamera1Id(String facing) {
        try {
            int count = Camera.getNumberOfCameras();
            if (count <= 0) {
                return -1;
            }
            int want = "front".equals(facing) ? Camera.CameraInfo.CAMERA_FACING_FRONT : Camera.CameraInfo.CAMERA_FACING_BACK;
            for (int i = 0; i < count; i++) {
                Camera.CameraInfo info = new Camera.CameraInfo();
                Camera.getCameraInfo(i, info);
                if (info.facing == want) {
                    return i;
                }
            }
            return 0;
        } catch (Throwable t) {
            return -1;
        }
    }
}

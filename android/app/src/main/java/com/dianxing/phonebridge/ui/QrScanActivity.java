package com.dianxing.phonebridge.ui;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.Toast;

import com.dianxing.phonebridge.R;
import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.util.Log;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 扫码配对：Camera1 预览 + zxing MultiFormatReader 解码 QR_CODE。
 * 识别 phonebridge://pair?ip=..&port=..&pin=..&id=..&name=..[&bt=..&btn=..] 后通过 Intent 返回字段：
 * 同时支持 Wi-Fi 局域网（ip/port）与蓝牙（bt/btn）两种链路配对信息。
 */
@SuppressWarnings("deprecation")
public class QrScanActivity extends Activity implements SurfaceHolder.Callback {
    public static final String EXTRA_IP = "ip";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_PIN = "pin";
    public static final String EXTRA_ID = "id";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_BT = "bt";
    public static final String EXTRA_BT_NAME = "btName";

    private static final String TAG = "QrScan";
    private static final int REQ_CAMERA = 91;

    private SurfaceView svPreview;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private volatile Camera camera;
    private volatile int previewWidth;
    private volatile int previewHeight;
    private volatile boolean surfaceReady;
    private volatile boolean done;
    private long lastWarnMs;
    private MultiFormatReader reader;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_qr_scan);
        svPreview = (SurfaceView) findViewById(R.id.svQrPreview);
        svPreview.getHolder().addCallback(this);
        Button cancel = (Button) findViewById(R.id.btnQrCancel);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        reader = new MultiFormatReader();
        Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
        List<BarcodeFormat> formats = new ArrayList<BarcodeFormat>();
        formats.add(BarcodeFormat.QR_CODE);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, formats);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        reader.setHints(hints);
        cameraThread = new HandlerThread("qr-camera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA) {
            return;
        }
        boolean granted = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            if (surfaceReady) {
                openCamera();
            }
        } else {
            Toast.makeText(this, "未授予相机权限，无法扫码。请在系统设置中为 PhoneBridge 开启相机权限", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera();
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // 忽略
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        releaseCameraSync();
    }

    private void openCamera() {
        Handler h = cameraHandler;
        if (h == null || done) {
            return;
        }
        h.post(new Runnable() {
            @Override
            public void run() {
                openCameraInternal();
            }
        });
    }

    private void openCameraInternal() {
        if (done || camera != null || !surfaceReady) {
            return;
        }
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            int camId = 0;
            int count = Camera.getNumberOfCameras();
            if (count <= 0) {
                throw new IllegalStateException("设备没有可用摄像头");
            }
            for (int i = 0; i < count; i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                    camId = i;
                    break;
                }
            }
            Camera.getCameraInfo(camId, info);
            Camera c = Camera.open(camId);
            Camera.Parameters p = c.getParameters();
            if (p == null) {
                throw new IllegalStateException("无法读取相机参数");
            }
            Camera.Size size = chooseSize(p.getSupportedPreviewSizes());
            if (size == null) {
                throw new IllegalStateException("无可用预览尺寸");
            }
            previewWidth = size.width;
            previewHeight = size.height;
            p.setPreviewSize(previewWidth, previewHeight);
            p.setPreviewFormat(ImageFormat.NV21);
            try {
                List<String> focusModes = p.getSupportedFocusModes();
                if (focusModes != null && focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                } else if (focusModes != null && focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
                }
            } catch (Throwable ignore) {
                // 忽略
            }
            c.setParameters(p);
            c.setDisplayOrientation(calcDisplayOrientation(info));
            c.setPreviewDisplay(svPreview.getHolder());
            int bufSize = previewWidth * previewHeight * 3 / 2;
            c.addCallbackBuffer(new byte[bufSize]);
            c.setPreviewCallbackWithBuffer(previewCallback);
            c.startPreview();
            camera = c;
            Log.i(TAG, "扫码相机已开启 " + previewWidth + "x" + previewHeight);
        } catch (final Throwable t) {
            Log.e(TAG, "扫码相机打开失败: " + t);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (!done) {
                        Toast.makeText(QrScanActivity.this, "相机打开失败：" + t.getMessage(), Toast.LENGTH_SHORT).show();
                        finish();
                    }
                }
            });
        }
    }

    private int calcDisplayOrientation(Camera.CameraInfo info) {
        int degrees = 0;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm != null) {
                Display d = wm.getDefaultDisplay();
                int rot = d.getRotation();
                if (rot == Surface.ROTATION_90) {
                    degrees = 90;
                } else if (rot == Surface.ROTATION_180) {
                    degrees = 180;
                } else if (rot == Surface.ROTATION_270) {
                    degrees = 270;
                }
            }
        } catch (Throwable ignore) {
            // 忽略
        }
        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            int result = (info.orientation + degrees) % 360;
            return (360 - result) % 360;
        }
        return (info.orientation - degrees + 360) % 360;
    }

    /** 选一个适合扫码的预览尺寸：面积最接近 1280x720（不过大，保证速度）。 */
    private static Camera.Size chooseSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) {
            return null;
        }
        long target = 1280L * 720L;
        Camera.Size best = sizes.get(0);
        long bestDiff = Long.MAX_VALUE;
        for (int i = 0; i < sizes.size(); i++) {
            Camera.Size s = sizes.get(i);
            long area = (long) s.width * s.height;
            long diff = Math.abs(area - target);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    private final Camera.PreviewCallback previewCallback = new Camera.PreviewCallback() {
        @Override
        public void onPreviewFrame(byte[] data, Camera cam) {
            if (cam == null || data == null) {
                return;
            }
            if (done) {
                safeAddBuffer(cam, data);
                return;
            }
            int w = previewWidth;
            int h = previewHeight;
            try {
                if (w > 0 && h > 0 && data.length >= w * h * 3 / 2) {
                    PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false);
                    BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
                    Result result = reader.decodeWithState(bitmap);
                    if (result != null) {
                        handleResult(result.getText());
                    }
                }
            } catch (Throwable ignore) {
                // NotFoundException / ChecksumException / FormatException → 继续下一帧
            } finally {
                safeAddBuffer(cam, data);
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

    private void handleResult(final String text) {
        if (done) {
            return;
        }
        final Messages.PairUri uri = Messages.parsePairUri(text);
        if (uri == null) {
            long now = System.currentTimeMillis();
            if (now - lastWarnMs > 2000) {
                lastWarnMs = now;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!done) {
                            Toast.makeText(QrScanActivity.this, "不是 PhoneBridge 配对二维码", Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
            return;
        }
        done = true;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Log.i(TAG, "识别到配对信息: " + uri.name + " " + uri.ip + ":" + uri.port
                        + (uri.bt.length() > 0 ? " 蓝牙 " + uri.bt : "") + (uri.pin.length() > 0 ? "（含 PIN）" : ""));
                Intent data = new Intent();
                data.putExtra(EXTRA_IP, uri.ip);
                data.putExtra(EXTRA_PORT, uri.port);
                data.putExtra(EXTRA_PIN, uri.pin);
                data.putExtra(EXTRA_ID, uri.id);
                data.putExtra(EXTRA_NAME, uri.name);
                data.putExtra(EXTRA_BT, uri.bt);
                data.putExtra(EXTRA_BT_NAME, uri.btName);
                setResult(RESULT_OK, data);
                finish();
            }
        });
    }

    private void releaseInternal() {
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
            Log.i(TAG, "扫码相机已释放");
        }
    }

    private void releaseCameraSync() {
        Handler h = cameraHandler;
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
                    latch.await(1500, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignore) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (camera != null) {
            releaseInternal();
        }
    }

    @Override
    protected void onDestroy() {
        done = true;
        releaseCameraSync();
        HandlerThread t = cameraThread;
        cameraThread = null;
        cameraHandler = null;
        if (t != null) {
            t.quitSafely();
            try {
                t.join(800);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        }
        super.onDestroy();
    }
}

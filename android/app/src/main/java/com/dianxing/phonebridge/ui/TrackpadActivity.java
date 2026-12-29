package com.dianxing.phonebridge.ui;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.dianxing.phonebridge.R;
import com.dianxing.phonebridge.engine.BridgeEngine;
import com.dianxing.phonebridge.service.BridgeService;
import com.dianxing.phonebridge.trackpad.TrackpadPacket;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 独立功能模块：手机触控板。
 * 基于 Galaxy Trackpad（MIT）原生触点流思路，通过 PhoneBridge 已有主链路发送 0x61 触点帧，
 * 电脑端用 Windows 原生 PT_TOUCHPAD 合成指针注入（不装驱动、支持系统多指手势）。
 */
public class TrackpadActivity extends Activity {
    private static final String SP_NAME = "trackpad_prefs";
    private static final long MOVE_INTERVAL_MS = 14L; // 移动事件最多 ~70Hz，按下/抬起立即发

    private BridgeEngine engine;
    private boolean bound = false;
    private boolean resumed = false;

    private final Map<Integer, float[]> activePointers = new LinkedHashMap<Integer, float[]>();
    private boolean movePending = false;
    private long lastMoveSentMs = 0L;
    private PadView padView;

    private SeekBar sbCursor, sbScroll, sbPinch;
    private TextView tvCursorVal, tvScrollVal, tvPinchVal, tvTrackpadStatus;
    private float cursorSens = 1.5f, scrollSens = 1.0f, pinchSens = 1.0f;
    private boolean suppressSeek = false;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            engine = ((BridgeService.LocalBinder) service).getEngine();
            sendConfig();
            refreshStatus();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            engine = null;
            refreshStatus();
        }
    };

    private final Runnable statusTicker = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            handler.postDelayed(this, 1000L);
        }
    };

    private final Runnable moveFlusher = new Runnable() {
        @Override
        public void run() {
            movePending = false;
            lastMoveSentMs = SystemClock.uptimeMillis();
            sendContacts();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_trackpad);

        SharedPreferences sp = getSharedPreferences(SP_NAME, Context.MODE_PRIVATE);
        cursorSens = clampSens(sp.getFloat("cursor", 1.5f));
        scrollSens = clampSens(sp.getFloat("scroll", 1.0f));
        pinchSens = clampSens(sp.getFloat("pinch", 1.0f));

        tvCursorVal = (TextView) findViewById(R.id.tvCursorVal);
        tvScrollVal = (TextView) findViewById(R.id.tvScrollVal);
        tvPinchVal = (TextView) findViewById(R.id.tvPinchVal);
        tvTrackpadStatus = (TextView) findViewById(R.id.tvTrackpadStatus);
        sbCursor = (SeekBar) findViewById(R.id.sbCursor);
        sbScroll = (SeekBar) findViewById(R.id.sbScroll);
        sbPinch = (SeekBar) findViewById(R.id.sbPinch);

        syncSeekUi();

        SeekBar.OnSeekBarChangeListener seekListener = new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (suppressSeek || !fromUser) return;
                float val = Math.round((0.25f + progress / 10f) * 100f) / 100f;
                if (seekBar == sbCursor) cursorSens = val;
                else if (seekBar == sbScroll) scrollSens = val;
                else pinchSens = val;
                updateLabels();
                persistSens();
                sendConfig();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        };
        sbCursor.setOnSeekBarChangeListener(seekListener);
        sbScroll.setOnSeekBarChangeListener(seekListener);
        sbPinch.setOnSeekBarChangeListener(seekListener);

        findViewById(R.id.btnTrackpadBack).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                releaseTouchpad();
                finish();
            }
        });

        FrameLayout container = (FrameLayout) findViewById(R.id.tpPadContainer);
        padView = new PadView(this);
        container.addView(padView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        refreshStatus();
    }

    private void syncSeekUi() {
        suppressSeek = true;
        sbCursor.setProgress(Math.round((cursorSens - 0.25f) * 10f));
        sbScroll.setProgress(Math.round((scrollSens - 0.25f) * 10f));
        sbPinch.setProgress(Math.round((pinchSens - 0.25f) * 10f));
        suppressSeek = false;
        updateLabels();
    }

    private void updateLabels() {
        tvCursorVal.setText(String.format(Locale.US, "光标灵敏度 %.2fx", cursorSens).replace("0x", "x"));
        tvScrollVal.setText(String.format(Locale.US, "滚动灵敏度 %.2fx", scrollSens).replace("0x", "x"));
        tvPinchVal.setText(String.format(Locale.US, "缩放灵敏度 %.2fx", pinchSens).replace("0x", "x"));
    }

    private static float clampSens(float v) {
        return Math.max(0.25f, Math.min(4.0f, v));
    }

    private void persistSens() {
        getSharedPreferences(SP_NAME, Context.MODE_PRIVATE).edit()
                .putFloat("cursor", cursorSens)
                .putFloat("scroll", scrollSens)
                .putFloat("pinch", pinchSens)
                .apply();
    }

    private void sendConfig() {
        BridgeEngine e = engine;
        if (e != null) e.sendTouchpadConfig(true, cursorSens, scrollSens, pinchSens);
    }

    private void refreshStatus() {
        BridgeEngine e = engine;
        boolean ok = e != null && e.isConnected();
        tvTrackpadStatus.setText(ok ? "● 已连接 · 可滑动" : "● 未连接电脑");
        tvTrackpadStatus.setTextColor(ok ? 0xFFC9F36A : 0xFFF5C451);
    }

    private void sendContacts() {
        List<TrackpadPacket.Contact> list = new ArrayList<TrackpadPacket.Contact>(activePointers.size());
        for (Map.Entry<Integer, float[]> entry : activePointers.entrySet()) {
            float[] xy = entry.getValue();
            list.add(new TrackpadPacket.Contact(entry.getKey(), xy[0], xy[1]));
        }
        byte[] data = TrackpadPacket.encode(list);
        BridgeEngine e = engine;
        if (e != null) {
            boolean ok = e.sendTouchpadPacket(data);
            if (!ok && !activePointers.isEmpty()) {
                // 未连上电脑时只提示一次状态变化，不弹窗打断触控
                tvTrackpadStatus.setText("● 未连接电脑");
            }
        }
        padView.invalidate();
    }

    private void releaseTouchpad() {
        handler.removeCallbacks(moveFlusher);
        movePending = false;
        activePointers.clear();
        sendContacts();
        if (padView != null) padView.invalidate();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!bound) {
            Intent svc = new Intent(this, BridgeService.class);
            bound = bindService(svc, serviceConn, Context.BIND_AUTO_CREATE);
        }
        sendConfig();
        handler.removeCallbacks(statusTicker);
        handler.post(statusTicker);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
    }

    @Override
    protected void onPause() {
        resumed = false;
        releaseTouchpad(); // 防止退到后台后电脑端触点未抬起导致光标卡住
        super.onPause();
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(statusTicker);
        if (bound) {
            try { unbindService(serviceConn); } catch (Throwable ignore) { }
            bound = false;
            engine = null;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        releaseTouchpad();
        super.onDestroy();
    }

    /** 触控板触摸面：跟踪最多 5 个触点的归一化坐标并绘制触点波纹。 */
    private final class PadView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        PadView(Context ctx) {
            super(ctx);
            setLayerType(View.LAYER_TYPE_HARDWARE, null);
            bgPaint.setColor(0xFF141B16);
            linePaint.setColor(0xFF27322B);
            linePaint.setStrokeWidth(2f);
            dotPaint.setColor(0x80C9F36A);
            ringPaint.setColor(0xFFC9F36A);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(3f);
            textPaint.setColor(0x6698A69A);
            textPaint.setTextSize(34f);
            textPaint.setTextAlign(Paint.Align.CENTER);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            canvas.drawRect(0, 0, w, h, bgPaint);
            // 中轴线与提示文字，模拟触控板视觉
            canvas.drawLine(w / 2f, h * 0.08f, w / 2f, h * 0.92f, linePaint);
            canvas.drawText("TRACKPAD", w / 2f, h / 2f, textPaint);
            for (Map.Entry<Integer, float[]> e : activePointers.entrySet()) {
                float x = e.getValue()[0] * w;
                float y = e.getValue()[1] * h;
                canvas.drawCircle(x, y, 44f, dotPaint);
                canvas.drawCircle(x, y, 44f, ringPaint);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return true;

            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    activePointers.clear();
                    // fall through to update all current pointers
                case MotionEvent.ACTION_POINTER_DOWN: {
                    if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_POINTER_DOWN) break;
                    int idx = event.getActionIndex();
                    int pid = event.getPointerId(idx);
                    if (activePointers.size() < TrackpadPacket.MAX_CONTACTS || activePointers.containsKey(pid)) {
                        putPointer(event, idx, pid, w, h);
                    }
                    flushImmediately();
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    // 清理已经不在 MotionEvent 内的触点（部分机型边界补偿）
                    List<Integer> stale = new ArrayList<Integer>();
                    for (Integer id : activePointers.keySet()) {
                        boolean found = false;
                        for (int i = 0; i < event.getPointerCount(); i++) {
                            if (event.getPointerId(i) == id.intValue()) { found = true; break; }
                        }
                        if (!found) stale.add(id);
                    }
                    for (Integer id : stale) activePointers.remove(id);
                    for (int i = 0; i < event.getPointerCount(); i++) {
                        int pid = event.getPointerId(i);
                        if (activePointers.containsKey(pid)) putPointer(event, i, pid, w, h);
                    }
                    long now = SystemClock.uptimeMillis();
                    long dt = now - lastMoveSentMs;
                    if (dt >= MOVE_INTERVAL_MS) {
                        handler.removeCallbacks(moveFlusher);
                        movePending = false;
                        lastMoveSentMs = now;
                        sendContacts();
                    } else if (!movePending) {
                        movePending = true;
                        handler.postDelayed(moveFlusher, MOVE_INTERVAL_MS - dt);
                    }
                    padView.invalidate();
                    break;
                }
                case MotionEvent.ACTION_POINTER_UP: {
                    int pid = event.getPointerId(event.getActionIndex());
                    activePointers.remove(pid);
                    flushImmediately();
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    releaseTouchpad();
                    break;
                }
                default:
                    break;
            }
            return true;
        }

        private void putPointer(MotionEvent event, int index, int id, int w, int h) {
            float x = event.getX(index) / (float) w;
            float y = event.getY(index) / (float) h;
            x = Math.max(0f, Math.min(1f, x));
            y = Math.max(0f, Math.min(1f, y));
            activePointers.put(id, new float[]{x, y});
        }

        private void flushImmediately() {
            handler.removeCallbacks(moveFlusher);
            movePending = false;
            lastMoveSentMs = SystemClock.uptimeMillis();
            sendContacts();
        }
    }
}

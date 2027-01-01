package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * 风格 A 的细条音频波形（参考图 1 封面下方的白色柱状波）：
 * 大量细圆角竖条立在进度条上方，高度随电脑系统输出电平起伏；静音时只剩底部极短的圆点。
 */
public class VisualizerView extends View {
    private static final int BARS = 56;

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float[] levels = new float[BARS];

    private volatile float targetLevel = 0f;
    private int accentColor = 0xFFFFFFFF;
    private long lastFrameMs = 0;
    private long startMs = 0;
    private boolean attached = false;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.uptimeMillis();
            if (now - lastFrameMs >= 33) {
                lastFrameMs = now;
                invalidate();
            }
            if (attached) {
                postOnAnimation(this);
            }
        }
    };

    public VisualizerView(Context context) {
        super(context);
        init();
    }

    public VisualizerView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public VisualizerView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        barPaint.setStyle(Paint.Style.FILL);
        barPaint.setColor(accentColor);
    }

    /** 设置真实音频电平（0..1）。 */
    public void setLevel(float level) {
        if (level < 0f) {
            level = 0f;
        }
        if (level > 1f) {
            level = 1f;
        }
        targetLevel = level;
    }

    public void setAccentColor(int color) {
        accentColor = color;
        barPaint.setColor(accentColor);
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        startMs = SystemClock.uptimeMillis();
        removeCallbacks(tick);
        postOnAnimation(tick);
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float gap = w * 0.008f;
        float barW = Math.max(1f, (w - gap * (BARS - 1)) / BARS);
        float t = (SystemClock.uptimeMillis() - startMs) / 1000f;
        float level = targetLevel;

        for (int i = 0; i < BARS; i++) {
            // 中间高、两侧低的整体轮廓 + 平滑起伏的相位，随电平衰减
            float center = 1f - Math.abs((i - (BARS - 1) / 2f) / ((BARS - 1) / 2f));
            float wobble = (float) Math.abs(Math.sin(t * 2.6 + i * 0.47) * Math.cos(t * 1.05 + i * 0.19));
            float wave = 0.30f + 0.70f * wobble;
            float target = level * (0.22f + 0.78f * center) * wave;
            float cur = levels[i];
            cur += (target - cur) * 0.30f;
            if (cur < 0.004f) {
                cur = 0.004f;
            }
            levels[i] = cur;

            float minH = Math.max(2f, h * 0.06f);
            float bh = Math.min(h, minH + cur * h * 2.05f);
            float left = i * (barW + gap);
            rect.set(left, h - bh, left + barW, h);
            float radius = barW * 0.5f;
            canvas.drawRoundRect(rect, radius, radius, barPaint);
        }
    }
}

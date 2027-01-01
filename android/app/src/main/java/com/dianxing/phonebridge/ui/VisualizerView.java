package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * 音频可视化柱状条：输入为真实系统输出电平（RMS 0..1，来自电脑 WASAPI 回环），
 * 条高按确定性相位图案随电平起伏并平滑衰减。
 */
public class VisualizerView extends View {
    private static final int BARS = 30;

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float[] levels = new float[BARS];

    private volatile float targetLevel = 0f;
    private int accentColor = 0xFFC9F36A;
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
        barPaint.setShader(null);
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
        float gap = w * 0.012f;
        float barW = (w - gap * (BARS - 1)) / BARS;
        float t = (SystemClock.uptimeMillis() - startMs) / 1000f;
        float level = targetLevel;

        if (barPaint.getShader() == null) {
            int mid = Color.rgb(Color.red(accentColor) * 4 / 5,
                    Color.green(accentColor) * 4 / 5, Color.blue(accentColor) * 4 / 5);
            int bottom = CoverColors.withAlpha(accentColor, 0x66);
            barPaint.setShader(new LinearGradient(0, 0, 0, h,
                    new int[] { accentColor, mid, bottom }, new float[] { 0f, 0.55f, 1f }, Shader.TileMode.CLAMP));
        }

        for (int i = 0; i < BARS; i++) {
            // 中间高、两侧低的确定性形状 + 缓慢相位变化
            float center = 1f - Math.abs((i - (BARS - 1) / 2f) / ((BARS - 1) / 2f));
            float wobble = (float) Math.abs(Math.sin(t * 3.1 + i * 0.62) * Math.cos(t * 1.3 + i * 0.27));
            float wave = 0.42f + 0.58f * wobble;
            float target = level * (0.25f + 0.75f * center) * wave;
            float cur = levels[i];
            cur += (target - cur) * 0.32f;
            if (cur < 0.004f) {
                cur = 0.004f;
            }
            levels[i] = cur;

            float bh = Math.max(h * 0.05f, Math.min(h, cur * h * 1.9f));
            float left = i * (barW + gap);
            rect.set(left, h - bh, left + barW, h);
            float radius = barW * 0.35f;
            canvas.drawRoundRect(rect, radius, radius, barPaint);
        }
    }
}

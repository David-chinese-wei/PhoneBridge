package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/** 播放页的黑胶唱片动画视图（播放时旋转，静止时停住）。 */
public class DiscView extends View {
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint discPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private boolean playing = false;
    private float angle = 0f;
    private long lastTickMs = 0;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.uptimeMillis();
            if (lastTickMs > 0) {
                float dt = Math.min(0.1f, (now - lastTickMs) / 1000f);
                angle = (angle + 42f * dt) % 360f;
            }
            lastTickMs = now;
            invalidate();
            if (playing) {
                postOnAnimation(this);
            }
        }
    };

    public DiscView(Context context) {
        super(context);
        init();
    }

    public DiscView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public DiscView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        discPaint.setColor(0xFF131A15);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setColor(0x1FFFFFFF);
        markPaint.setColor(0xFFC9F36A);
        textPaint.setColor(0xFF10160D);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD));
    }

    public void setPlaying(boolean playing) {
        if (this.playing == playing) {
            return;
        }
        this.playing = playing;
        removeCallbacks(tick);
        if (playing) {
            lastTickMs = 0;
            postOnAnimation(tick);
        } else {
            invalidate();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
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
        float cx = w / 2f;
        float cy = h / 2f;
        float size = Math.min(w, h);
        float r = size * 0.46f;

        // 外发光
        glowPaint.setShader(new RadialGradient(cx, cy, r * 1.28f,
                new int[] { 0x44C9F36A, 0x14C9F36A, 0x00000000 }, new float[] { 0f, 0.62f, 1f }, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r * 1.28f, glowPaint);

        // 唱片主体
        canvas.drawCircle(cx, cy, r, discPaint);

        // 旋转纹路
        canvas.save();
        canvas.rotate(angle, cx, cy);
        ringPaint.setStrokeWidth(Math.max(1f, size * 0.006f));
        for (int i = 1; i <= 5; i++) {
            canvas.drawCircle(cx, cy, r * (0.34f + i * 0.105f), ringPaint);
        }
        // 唱片边缘高光标记
        markPaint.setAlpha(210);
        canvas.drawCircle(cx + r * 0.86f, cy, size * 0.022f, markPaint);
        canvas.drawCircle(cx - r * 0.62f, cy - r * 0.44f, size * 0.012f, markPaint);
        canvas.restore();
        markPaint.setAlpha(255);

        // 中心标签
        float lr = r * 0.34f;
        labelPaint.setShader(new LinearGradient(cx - lr, cy - lr, cx + lr, cy + lr,
                new int[] { 0xFFC9F36A, 0xFFA9D94E }, null, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, lr, labelPaint);
        labelPaint.setShader(null);

        float ts = size * 0.11f;
        textPaint.setTextSize(ts);
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        canvas.drawText("PB", cx, cy - (fm.ascent + fm.descent) / 2f, textPaint);
        textPaint.setTextSize(size * 0.045f);
        canvas.drawText(playing ? "PLAYING" : "PAUSED", cx, cy + lr * 0.58f, textPaint);

        // 中心孔
        Paint hole = new Paint(Paint.ANTI_ALIAS_FLAG);
        hole.setColor(0xFF0B100C);
        canvas.drawCircle(cx, cy, size * 0.022f, hole);
    }
}

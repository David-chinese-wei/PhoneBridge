package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * 翻页时钟视图（自研、零依赖、兼容 API 23）：
 * HH:MM:SS（6 张数字卡片），数字变化时用分瓣上下翻动动画模拟翻页钟效果。
 */
public class FlipClockView extends View {
    private static final long FLIP_DURATION_MS = 460;

    private final Paint cardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardTopPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint digitPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hingePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint colonPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int curH = 0, curM = 0, curS = 0;
    private final int[] curDigits = new int[] { 0, 0, 0, 0, 0, 0 };
    private final int[] prevDigits = new int[] { 0, 0, 0, 0, 0, 0 };
    private long animStartMs = -1;
    private boolean hasTime = false;

    private final RectF rect = new RectF();

    private final Runnable animTick = new Runnable() {
        @Override
        public void run() {
            if (animStartMs >= 0 && SystemClock.uptimeMillis() - animStartMs < FLIP_DURATION_MS) {
                invalidate();
                postOnAnimation(this);
            } else {
                animStartMs = -1;
                invalidate();
            }
        }
    };

    public FlipClockView(Context context) {
        super(context);
        init();
    }

    public FlipClockView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public FlipClockView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        cardPaint.setColor(0xFF1B231D);
        cardTopPaint.setColor(0xFF222C24);
        digitPaint.setColor(0xFFEDF3E9);
        digitPaint.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD));
        digitPaint.setTextAlign(Paint.Align.CENTER);
        hingePaint.setColor(0xFF0A0E0B);
        colonPaint.setColor(0xFFC9F36A);
    }

    /** 设置时间并触发翻页动画（仅在数字变化时）。 */
    public void setTime(int hour, int minute, int second) {
        hour = ((hour % 24) + 24) % 24;
        minute = ((minute % 60) + 60) % 60;
        second = ((second % 60) + 60) % 60;
        if (hasTime && hour == curH && minute == curM && second == curS) {
            return;
        }
        curH = hour;
        curM = minute;
        curS = second;
        int[] next = new int[] {
                hour / 10, hour % 10,
                minute / 10, minute % 10,
                second / 10, second % 10,
        };
        if (!hasTime) {
            System.arraycopy(next, 0, curDigits, 0, 6);
            System.arraycopy(next, 0, prevDigits, 0, 6);
            hasTime = true;
            invalidate();
            return;
        }
        System.arraycopy(curDigits, 0, prevDigits, 0, 6);
        System.arraycopy(next, 0, curDigits, 0, 6);
        animStartMs = SystemClock.uptimeMillis();
        invalidate();
        removeCallbacks(animTick);
        postOnAnimation(animTick);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }

        // 计算卡片尺寸：6 张卡片 + 5 个间隔 + 2 个冒号位
        float availW = width - dp(8);
        float availH = height - dp(8);
        float cardW = availH * 0.66f;
        float gap = cardW * 0.10f;
        float colonW = cardW * 0.26f;
        // 6 张卡片 + 5 个卡片间隙 + 2 个冒号间隙 + 2 个冒号后间隙 = 7 个 gap
        float total = 6 * cardW + 7 * gap + 2 * colonW;
        if (total > availW) {
            float f = availW / total;
            cardW *= f;
            gap *= f;
            colonW *= f;
        }
        float cardH = cardW / 0.66f;
        total = 6 * cardW + 7 * gap + 2 * colonW;
        float x = (width - total) / 2f;
        float top = (height - cardH) / 2f;

        float progress = 1f;
        if (animStartMs >= 0) {
            progress = (SystemClock.uptimeMillis() - animStartMs) / (float) FLIP_DURATION_MS;
            if (progress > 1f) {
                progress = 1f;
            }
        }

        digitPaint.setTextSize(cardH * 0.70f);
        Paint.FontMetrics fm = digitPaint.getFontMetrics();
        float baseline = top + cardH / 2f - (fm.ascent + fm.descent) / 2f;

        for (int i = 0; i < 6; i++) {
            float left = x;
            drawCard(canvas, left, top, cardW, cardH, curDigits[i], prevDigits[i], progress, baseline);
            x += cardW + gap;
            if (i == 1 || i == 3) {
                // 冒号
                float cx = x + colonW / 2f;
                float r = cardH * 0.045f;
                canvas.drawCircle(cx, top + cardH * 0.36f, r, colonPaint);
                canvas.drawCircle(cx, top + cardH * 0.64f, r, colonPaint);
                x += colonW + gap;
            }
        }
    }

    private void drawCard(Canvas canvas, float left, float top, float w, float h, int cur, int prev,
                          float progress, float baseline) {
        float radius = h * 0.12f;
        float hingeY = top + h / 2f;

        // 卡片底
        rect.set(left, top, left + w, top + h);
        canvas.drawRoundRect(rect, radius, radius, cardPaint);
        // 上半部微亮
        canvas.save();
        canvas.clipRect(left, top, left + w, hingeY);
        canvas.drawRoundRect(rect, radius, radius, cardTopPaint);
        canvas.restore();

        boolean flipping = cur != prev && progress < 1f;
        float cx = left + w / 2f;

        if (!flipping) {
            canvas.drawText(String.valueOf(cur), cx, baseline, digitPaint);
        } else {
            if (progress < 0.5f) {
                // 旧数字：下半部静止，上半部向下折叠
                canvas.save();
                canvas.clipRect(left, hingeY, left + w, top + h);
                canvas.drawText(String.valueOf(prev), cx, baseline, digitPaint);
                canvas.restore();

                float scaleY = 1f - progress * 2f;
                canvas.save();
                canvas.clipRect(left, top, left + w, hingeY);
                canvas.scale(1f, Math.max(0.01f, scaleY), cx, hingeY);
                canvas.drawText(String.valueOf(prev), cx, baseline, digitPaint);
                canvas.restore();
            } else {
                // 新数字：上半部已就位，下半部从折缝处展开
                canvas.save();
                canvas.clipRect(left, top, left + w, hingeY);
                canvas.drawText(String.valueOf(cur), cx, baseline, digitPaint);
                canvas.restore();

                float scaleY = progress * 2f - 1f;
                canvas.save();
                canvas.clipRect(left, hingeY, left + w, top + h);
                canvas.scale(1f, Math.max(0.01f, scaleY), cx, hingeY);
                canvas.drawText(String.valueOf(cur), cx, baseline, digitPaint);
                canvas.restore();
            }
        }

        // 中缝
        canvas.drawRect(left, hingeY - dp(1), left + w, hingeY + dp(1), hingePaint);
        // 左右小缺口
        canvas.drawCircle(left, hingeY, dp(2.2f), hingePaint);
        canvas.drawCircle(left + w, hingeY, dp(2.2f), hingePaint);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}

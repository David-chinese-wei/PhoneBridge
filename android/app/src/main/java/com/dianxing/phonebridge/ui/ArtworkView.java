package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/**
 * 磨砂渐变风格（参考图 1）左侧的圆角专辑封面：
 * 正方形自适应，圆角约为边长的 7.5%，不加暗角/描边；无封面时显示深色磨砂占位。
 */
public class ArtworkView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipPath = new Path();
    private final RectF dst = new RectF();
    private Bitmap artwork;

    public ArtworkView(Context context) {
        super(context);
        init();
    }

    public ArtworkView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public ArtworkView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        textPaint.setColor(0xF2FFFFFF);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD));
    }

    public void setArtwork(Bitmap bitmap) {
        artwork = bitmap;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int wMode = MeasureSpec.getMode(widthMeasureSpec);
        int hMode = MeasureSpec.getMode(heightMeasureSpec);
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        int size;
        if (wMode == MeasureSpec.UNSPECIFIED) {
            size = hMode == MeasureSpec.UNSPECIFIED ? 0 : h;
        } else if (hMode == MeasureSpec.UNSPECIFIED) {
            size = w;
        } else {
            size = Math.min(w, h);
        }
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float radius = Math.min(w, h) * 0.075f;

        clipPath.reset();
        clipPath.addRoundRect(0, 0, w, h, radius, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clipPath);

        Bitmap bmp = artwork;
        if (bmp != null && !bmp.isRecycled() && bmp.getWidth() > 0 && bmp.getHeight() > 0) {
            float scale = Math.max(w / (float) bmp.getWidth(), h / (float) bmp.getHeight());
            float dw = bmp.getWidth() * scale;
            float dh = bmp.getHeight() * scale;
            dst.set((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f);
            paint.setShader(null);
            paint.setAlpha(255);
            canvas.drawBitmap(bmp, null, dst, paint);
        } else {
            // 等待封面时的深色磨砂占位，不抢背景的主色渐变
            paint.setShader(new LinearGradient(0, 0, w, h,
                    new int[] { 0xB30C1626, 0x99071120 },
                    null, Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, w, h, paint);
            paint.setShader(null);
            textPaint.setTextSize(Math.min(w, h) * 0.26f);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            canvas.drawText("PB", w / 2f, h * 0.5f - (fm.ascent + fm.descent) / 2f, textPaint);
            textPaint.setTextSize(Math.min(w, h) * 0.062f);
            canvas.drawText("等待电脑专辑封面", w / 2f, h * 0.70f, textPaint);
        }
        canvas.restore();
    }
}

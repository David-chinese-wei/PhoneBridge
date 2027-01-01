package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/** 磨砂风格的大圆角专辑封面，空封面时显示品牌绿占位图。 */
public class ArtworkView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipPath = new Path();
    private final RectF dst = new RectF();
    private Bitmap artwork;
    private float radius;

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
        radius = 26f * getResources().getDisplayMetrics().density;
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1f, getResources().getDisplayMetrics().density));
        borderPaint.setColor(0x33FFFFFF);
        textPaint.setColor(0xFF10160D);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD));
    }

    public void setArtwork(Bitmap bitmap) {
        artwork = bitmap;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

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
            // 轻微压暗底部，保证叠加内容时白色文字有足够对比度
            paint.setShader(new LinearGradient(0, h * 0.55f, 0, h,
                    new int[] { 0x00000000, 0x66000000 }, null, Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, w, h, paint);
            paint.setShader(null);
        } else {
            paint.setShader(new LinearGradient(0, 0, w, h,
                    new int[] { 0xFFC9F36A, 0xFFA9D94E, 0xFF6E8D3B },
                    new float[] { 0f, 0.62f, 1f }, Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, w, h, paint);
            paint.setShader(null);
            textPaint.setTextSize(Math.min(w, h) * 0.28f);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            canvas.drawText("PB", w / 2f, h * 0.51f - (fm.ascent + fm.descent) / 2f, textPaint);
            textPaint.setTextSize(Math.min(w, h) * 0.07f);
            canvas.drawText("等待电脑专辑封面", w / 2f, h * 0.72f, textPaint);
        }
        canvas.restore();
        canvas.drawRoundRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, radius, radius, borderPaint);
    }
}

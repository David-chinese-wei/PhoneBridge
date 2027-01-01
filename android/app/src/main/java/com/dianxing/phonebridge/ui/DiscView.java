package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/** 播放页的黑胶唱片：封面嵌在唱片中心，播放时持续旋转，暂停时停住。 */
public class DiscView extends View {
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint discPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint holePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path artClip = new Path();
    private Bitmap artwork;
    private int accentColor = 0xFFC9F36A;

    private boolean playing = false;
    private float angle = 0f;
    private long lastTickMs = 0;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.uptimeMillis();
            if (lastTickMs > 0) {
                float dt = Math.min(0.1f, (now - lastTickMs) / 1000f);
                angle = (angle + 28f * dt) % 360f;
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
        discPaint.setColor(0xFF101211);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setColor(0x16FFFFFF);
        rimPaint.setStyle(Paint.Style.STROKE);
        rimPaint.setColor(0x3AFFFFFF);
        textPaint.setColor(0xFF10160D);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD));
        holePaint.setColor(0xFF050706);
    }

    public void setArtwork(Bitmap bitmap) {
        artwork = bitmap;
        invalidate();
    }

    public void setAccentColor(int color) {
        accentColor = color;
        invalidate();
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
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f;
        float cy = h / 2f;
        float size = Math.min(w, h);
        float r = size * 0.455f;

        // 外发光颜色跟随封面主色
        glowPaint.setShader(new RadialGradient(cx, cy, r * 1.3f,
                new int[] { CoverColors.withAlpha(accentColor, 66), CoverColors.withAlpha(accentColor, 18), 0x00000000 },
                new float[] { 0f, 0.62f, 1f }, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r * 1.3f, glowPaint);

        // 黑胶盘面：中心稍亮、边缘更黑
        discPaint.setShader(new RadialGradient(cx - r * 0.25f, cy - r * 0.3f, r * 1.5f,
                new int[] { 0xFF252A27, 0xFF141816, 0xFF080A09 },
                new float[] { 0f, 0.6f, 1f }, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r, discPaint);
        discPaint.setShader(null);

        canvas.save();
        canvas.rotate(angle, cx, cy);

        // 唱片纹路
        ringPaint.setStrokeWidth(Math.max(1f, size * 0.0045f));
        for (int i = 0; i < 7; i++) {
            canvas.drawCircle(cx, cy, r * (0.68f + i * 0.045f), ringPaint);
        }
        ringPaint.setStrokeWidth(Math.max(1f, size * 0.008f));
        ringPaint.setColor(0x22FFFFFF);
        canvas.drawCircle(cx, cy, r * 0.985f, ringPaint);
        ringPaint.setColor(0x16FFFFFF);

        // 中心专辑封面
        float artR = r * 0.49f;
        Bitmap bmp = artwork;
        if (bmp != null && !bmp.isRecycled() && bmp.getWidth() > 0 && bmp.getHeight() > 0) {
            BitmapShader shader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix matrix = new Matrix();
            int bw = bmp.getWidth();
            int bh = bmp.getHeight();
            float scale = Math.max((artR * 2f) / bw, (artR * 2f) / bh);
            matrix.setScale(scale, scale);
            matrix.postTranslate(cx - bw * scale / 2f, cy - bh * scale / 2f);
            shader.setLocalMatrix(matrix);
            artPaint.setShader(shader);
            artClip.reset();
            artClip.addCircle(cx, cy, artR, Path.Direction.CW);
            canvas.save();
            canvas.clipPath(artClip);
            canvas.drawPaint(artPaint);
            canvas.restore();
            artPaint.setShader(null);
        } else {
            labelPaint.setShader(new LinearGradient(cx - artR, cy - artR, cx + artR, cy + artR,
                    new int[] { accentColor, 0xFFA9D94E }, null, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, artR, labelPaint);
            labelPaint.setShader(null);
            textPaint.setTextSize(artR * 0.6f);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            canvas.drawText("PB", cx, cy - (fm.ascent + fm.descent) / 2f - artR * 0.06f, textPaint);
            textPaint.setTextSize(artR * 0.2f);
            canvas.drawText("NO ARTWORK", cx, cy + artR * 0.42f, textPaint);
        }

        rimPaint.setStrokeWidth(Math.max(1.5f, size * 0.006f));
        canvas.drawCircle(cx, cy, artR, rimPaint);
        canvas.restore();

        // 中心孔（不随唱片旋转）
        canvas.drawCircle(cx, cy, r * 0.045f, holePaint);
        Paint inner = new Paint(Paint.ANTI_ALIAS_FLAG);
        inner.setStyle(Paint.Style.STROKE);
        inner.setStrokeWidth(Math.max(1f, size * 0.004f));
        inner.setColor(0x66FFFFFF);
        canvas.drawCircle(cx, cy, r * 0.045f, inner);
    }
}

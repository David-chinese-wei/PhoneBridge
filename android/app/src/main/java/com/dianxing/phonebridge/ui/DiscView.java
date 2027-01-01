package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * 黑胶唱片（参考图 2）：外圈哑光托盘 + 黑色唱片 + 大尺寸圆形封面。
 * 播放时整张唱片（含封面）匀速旋转，暂停时停在当前角度。
 */
public class DiscView extends View {
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path artClip = new Path();

    private Bitmap artwork;
    private BitmapShader artShader;
    private int accentColor = 0xFF4FAEEF;
    private int platterColor = 0xFF5E5A46;

    private Shader platterShader;
    private Shader vinylShader;

    private float cx, cy, outerR, vinylR, artR;
    private int geometrySize = -1;

    private boolean playing = false;
    private float angle = 0f;
    private long lastTickMs = 0;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.uptimeMillis();
            if (lastTickMs > 0) {
                float dt = Math.min(0.1f, (now - lastTickMs) / 1000f);
                angle = (angle + 24f * dt) % 360f;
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
        textPaint.setColor(0xF2FFFFFF);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD));
    }

    public void setArtwork(Bitmap bitmap) {
        artwork = bitmap;
        artShader = null;
        invalidate();
    }

    public void setAccentColor(int color) {
        accentColor = color;
        invalidate();
    }

    public void setPlatterColor(int color) {
        if (platterColor == color) return;
        platterColor = color;
        platterShader = null;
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

    private void updateGeometry(int w, int h) {
        int size = Math.min(w, h);
        if (size <= 0 || size == geometrySize) return;
        geometrySize = size;
        cx = w / 2f;
        cy = h / 2f;
        outerR = size * 0.492f;
        vinylR = size * 0.447f;
        artR = vinylR * 0.665f;
        artShader = null;

        platterShader = new RadialGradient(cx - outerR * 0.25f, cy - outerR * 0.32f, outerR * 1.55f,
                new int[] { lighten(platterColor, 1.18f), platterColor, darken(platterColor, 0.72f) },
                new float[] { 0f, 0.62f, 1f }, Shader.TileMode.CLAMP);
        vinylShader = new RadialGradient(cx - vinylR * 0.22f, cy - vinylR * 0.28f, vinylR * 1.5f,
                new int[] { 0xFF262420, 0xFF141311, 0xFF070706 },
                new float[] { 0f, 0.60f, 1f }, Shader.TileMode.CLAMP);
    }

    private void ensureArtShader() {
        Bitmap bmp = artwork;
        if (bmp == null || bmp.isRecycled() || bmp.getWidth() <= 0 || bmp.getHeight() <= 0 || artR <= 0) {
            artShader = null;
            return;
        }
        if (artShader != null) {
            artPaint.setShader(artShader);
            return;
        }
        BitmapShader shader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        Matrix matrix = new Matrix();
        int bw = bmp.getWidth();
        int bh = bmp.getHeight();
        float scale = Math.max((artR * 2f) / bw, (artR * 2f) / bh);
        matrix.setScale(scale, scale);
        matrix.postTranslate(cx - bw * scale / 2f, cy - bh * scale / 2f);
        shader.setLocalMatrix(matrix);
        artShader = shader;
        artPaint.setShader(artShader);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        updateGeometry(w, h);

        // 外圈哑光托盘（静止），带轻微的左上高光与边缘压暗
        fillPaint.setShader(platterShader);
        canvas.drawCircle(cx, cy, outerR, fillPaint);
        fillPaint.setShader(null);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(Math.max(1f, w * 0.0022f));
        strokePaint.setColor(0x22FFFFFF);
        canvas.drawCircle(cx, cy, outerR - strokePaint.getStrokeWidth(), strokePaint);

        // 黑色唱片本体
        fillPaint.setShader(vinylShader);
        canvas.drawCircle(cx, cy, vinylR, fillPaint);
        fillPaint.setShader(null);

        canvas.save();
        canvas.rotate(angle, cx, cy);

        // 同心细纹，低对比度，避免像“靶盘”
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(Math.max(1f, w * 0.0016f));
        for (int i = 0; i < 13; i++) {
            float t = i / 12f;
            float r = artR * 1.045f + (vinylR * 0.985f - artR * 1.045f) * t;
            strokePaint.setColor((i % 2 == 0) ? 0x1FFFFFFF : 0x0DFFFFFF);
            canvas.drawCircle(cx, cy, r, strokePaint);
        }
        // 盘缘高光
        strokePaint.setStrokeWidth(Math.max(1f, w * 0.0045f));
        strokePaint.setColor(0x24FFFFFF);
        canvas.drawCircle(cx, cy, vinylR * 0.992f, strokePaint);

        // 中心圆形封面
        if (artwork != null && !artwork.isRecycled() && artwork.getWidth() > 0 && artwork.getHeight() > 0) {
            ensureArtShader();
            artClip.reset();
            artClip.addCircle(cx, cy, artR, Path.Direction.CW);
            canvas.save();
            canvas.clipPath(artClip);
            canvas.drawCircle(cx, cy, artR, artPaint);
            canvas.restore();
            artPaint.setShader(null);
        } else {
            RadialGradient ph = new RadialGradient(cx - artR * 0.25f, cy - artR * 0.3f, artR * 1.5f,
                    new int[] { lighten(accentColor, 1.25f), accentColor, darken(accentColor, 0.55f) },
                    new float[] { 0f, 0.55f, 1f }, Shader.TileMode.CLAMP);
            fillPaint.setShader(ph);
            canvas.drawCircle(cx, cy, artR, fillPaint);
            fillPaint.setShader(null);
            textPaint.setTextSize(artR * 0.62f);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            canvas.drawText("PB", cx, cy - (fm.ascent + fm.descent) / 2f, textPaint);
            textPaint.setTextSize(artR * 0.17f);
            canvas.drawText("等待专辑封面", cx, cy + artR * 0.46f, textPaint);
        }

        // 封面与唱片之间的细暗边（转折更像实体唱片）
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(Math.max(1.5f, w * 0.006f));
        strokePaint.setColor(0x66000000);
        canvas.drawCircle(cx, cy, artR, strokePaint);
        strokePaint.setStrokeWidth(Math.max(1f, w * 0.002f));
        strokePaint.setColor(0x33FFFFFF);
        canvas.drawCircle(cx, cy, artR - strokePaint.getStrokeWidth(), strokePaint);

        canvas.restore();
    }

    private static int lighten(int color, float f) {
        return scale(color, f);
    }

    private static int darken(int color, float f) {
        return scale(color, f);
    }

    private static int scale(int color, float f) {
        int r = Math.min(255, Math.round(((color >> 16) & 0xFF) * f));
        int g = Math.min(255, Math.round(((color >> 8) & 0xFF) * f));
        int b = Math.min(255, Math.round((color & 0xFF) * f));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }
}

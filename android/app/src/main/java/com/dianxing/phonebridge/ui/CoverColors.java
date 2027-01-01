package com.dianxing.phonebridge.ui;

import android.graphics.Bitmap;
import android.graphics.Color;

/**
 * 从专辑封面提取主色（轻量实现，不引入 Palette 依赖）：
 * 缩小到 48×48，按色相分桶、按饱和度/亮度加权，选最鲜明的一桶作为主色，
 * 再由主色生成深色渐变背景与高亮强调色；无封面时回退品牌绿。
 */
public final class CoverColors {
    public final int accent;
    public final int bgTop;
    public final int bgBottom;

    private CoverColors(int accent, int bgTop, int bgBottom) {
        this.accent = accent;
        this.bgTop = bgTop;
        this.bgBottom = bgBottom;
    }

    public static CoverColors brand() {
        return new CoverColors(0xFFC9F36A, 0xFF1D3022, 0xFF090E0B);
    }

    public static CoverColors from(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled() || bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0) {
            return brand();
        }
        Bitmap small;
        try {
            small = Bitmap.createScaledBitmap(bitmap, 48, 48, true);
        } catch (Throwable t) {
            return brand();
        }
        try {
            final int bins = 24;
            float[] binWeight = new float[bins];
            float[] binR = new float[bins];
            float[] binG = new float[bins];
            float[] binB = new float[bins];
            float[] hsv = new float[3];
            float totalR = 0, totalG = 0, totalB = 0, totalWeight = 0;
            for (int y = 0; y < small.getHeight(); y++) {
                for (int x = 0; x < small.getWidth(); x++) {
                    int pixel = small.getPixel(x, y);
                    if (Color.alpha(pixel) < 128) continue;
                    Color.colorToHSV(pixel, hsv);
                    float h = hsv[0], s = hsv[1], v = hsv[2];
                    if (v < 0.06f) continue;
                    // 跳过接近纯白/纯灰的像素，避免封面留白抢走主色
                    float w = s < 0.12f ? 0.08f * v : s * s * (0.35f + 0.65f * v);
                    int bin = Math.min(bins - 1, (int) (h / 360f * bins));
                    binWeight[bin] += w;
                    binR[bin] += Color.red(pixel) * w;
                    binG[bin] += Color.green(pixel) * w;
                    binB[bin] += Color.blue(pixel) * w;
                    totalR += Color.red(pixel) * w;
                    totalG += Color.green(pixel) * w;
                    totalB += Color.blue(pixel) * w;
                    totalWeight += w;
                }
            }
            if (totalWeight <= 0.0001f) {
                return brand();
            }
            int best = 0;
            for (int i = 1; i < bins; i++) {
                if (binWeight[i] > binWeight[best]) best = i;
            }
            float w = binWeight[best] > 0.0001f ? binWeight[best] : totalWeight;
            int r = (int) ((binWeight[best] > 0.0001f ? binR[best] : totalR) / w);
            int g = (int) ((binWeight[best] > 0.0001f ? binG[best] : totalG) / w);
            int b = (int) ((binWeight[best] > 0.0001f ? binB[best] : totalB) / w);
            Color.colorToHSV(Color.rgb(clamp(r), clamp(g), clamp(b)), hsv);
            float accentS = Math.max(0.58f, Math.min(0.92f, hsv[1] + 0.08f));
            float accentV = Math.max(0.80f, Math.min(0.96f, hsv[2] + 0.12f));
            int accent = Color.HSVToColor(new float[] { hsv[0], accentS, accentV });
            int top = Color.HSVToColor(new float[] { hsv[0], Math.min(0.82f, accentS * 0.85f), 0.27f });
            int bottom = Color.HSVToColor(new float[] { hsv[0], Math.min(0.78f, accentS * 0.72f), 0.075f });
            return new CoverColors(accent, top, bottom);
        } finally {
            if (small != bitmap) {
                small.recycle();
            }
        }
    }

    /** 黑胶风格用更深的底色。 */
    public int vinylTop() {
        return Color.HSVToColor(new float[] { hue(), saturation(), 0.14f });
    }

    public int vinylBottom() {
        return Color.HSVToColor(new float[] { hue(), saturation() * 0.8f, 0.035f });
    }

    private float hue() {
        float[] hsv = new float[3];
        Color.colorToHSV(accent, hsv);
        return hsv[0];
    }

    private float saturation() {
        float[] hsv = new float[3];
        Color.colorToHSV(accent, hsv);
        return hsv[1];
    }

    public static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }
}

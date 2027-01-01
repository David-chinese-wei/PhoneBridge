package com.dianxing.phonebridge.ui;

import android.graphics.Bitmap;
import android.graphics.Color;

/**
 * 从专辑封面提取播放器调色板：
 * - 磨砂渐变（风格 A）：取封面里最鲜明的两组色相，做成浅亮、柔和的蓝/玫红式网状渐变；
 * - 黑胶唱片（风格 B）：按封面综合色调压暗、去饱和，得到哑光深色背景与唱片托盘色；
 * - 高亮色（风格 A 的当前歌词）由主色相提亮得到。
 * 无封面或封面近似黑白时回退到参考图风格的品牌默认色（A：蓝+玫红；B：橄榄灰）。
 */
public final class CoverColors {
    public final int accent;
    public final int bgLeft;
    public final int bgRight;
    private final int vinylTopC;
    private final int vinylMidC;
    private final int vinylBottomC;
    private final int platterC;

    private CoverColors(int accent, int bgLeft, int bgRight,
                        int vinylTop, int vinylMid, int vinylBottom, int platter) {
        this.accent = accent;
        this.bgLeft = bgLeft;
        this.bgRight = bgRight;
        this.vinylTopC = vinylTop;
        this.vinylMidC = vinylMid;
        this.vinylBottomC = vinylBottom;
        this.platterC = platter;
    }

    public static CoverColors brand() {
        return new CoverColors(
                0xFF4FAEEF,
                0xFF3E7DA7,
                0xFFA84269,
                0xFF4E4C3B, 0xFF353426, 0xFF1F1F19, 0xFF5E5A46);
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
            float totalWeight = 0f;
            float avgR = 0f, avgG = 0f, avgB = 0f, avgWeight = 0f;

            for (int y = 0; y < small.getHeight(); y++) {
                for (int x = 0; x < small.getWidth(); x++) {
                    int pixel = small.getPixel(x, y);
                    if (Color.alpha(pixel) < 128) continue;
                    Color.colorToHSV(pixel, hsv);
                    float h = hsv[0], s = hsv[1], v = hsv[2];
                    if (v < 0.06f) continue;

                    // 色调分桶权重：高饱和、高亮度优先；接近白/灰的像素只给很小权重
                    float w = s < 0.12f ? 0.08f * v : s * s * (0.35f + 0.65f * v);
                    int bin = Math.min(bins - 1, (int) (h / 360f * bins));
                    binWeight[bin] += w;
                    binR[bin] += Color.red(pixel) * w;
                    binG[bin] += Color.green(pixel) * w;
                    binB[bin] += Color.blue(pixel) * w;
                    totalWeight += w;

                    // 综合色调（给彩色像素稍高权重），用于黑胶背景
                    float aw = 0.3f + s;
                    avgR += Color.red(pixel) * aw;
                    avgG += Color.green(pixel) * aw;
                    avgB += Color.blue(pixel) * aw;
                    avgWeight += aw;
                }
            }
            if (totalWeight <= 0.0001f || avgWeight <= 0.0001f) {
                return brand();
            }

            int best = 0;
            for (int i = 1; i < bins; i++) {
                if (binWeight[i] > binWeight[best]) best = i;
            }
            float primaryW = binWeight[best];
            if (primaryW <= 0.0001f || primaryW < totalWeight * 0.04f) {
                return brand();
            }
            int primaryColor = Color.rgb(
                    clamp(Math.round(binR[best] / primaryW)),
                    clamp(Math.round(binG[best] / primaryW)),
                    clamp(Math.round(binB[best] / primaryW)));
            Color.colorToHSV(primaryColor, hsv);
            float ph = hsv[0], ps = hsv[1], pv = hsv[2];
            if (ps < 0.12f) {
                return brand();
            }

            // 第二主色：色相与主色至少相隔 45°，否则按互补色相合成
            int second = -1;
            for (int i = 0; i < bins; i++) {
                if (i == best) continue;
                int dist = Math.abs(i - best);
                dist = Math.min(dist, bins - dist);
                if (dist < 3) continue;
                // 第二主色只要占到主色权重的 3% 就采用（封面里的一小块亮色往往就是参考图里
                // 另一端的取色来源）；阈值过高会误退化成 +120° 的合成色，把蓝色封面染成橄榄黄。
                if (binWeight[i] < primaryW * 0.03f) continue;
                if (second < 0 || binWeight[i] > binWeight[second]) second = i;
            }
            float sh, ss, sv;
            if (second >= 0) {
                float sw = binWeight[second];
                int secondaryColor = Color.rgb(
                        clamp(Math.round(binR[second] / sw)),
                        clamp(Math.round(binG[second] / sw)),
                        clamp(Math.round(binB[second] / sw)));
                Color.colorToHSV(secondaryColor, hsv);
                sh = hsv[0];
                ss = hsv[1];
                sv = hsv[2];
            } else {
                sh = (ph + 120f) % 360f;
                ss = ps;
                sv = pv;
            }

            // 磨砂渐变左右两端：保持封面色相，但提亮、柔化，形成参考图那种通透的彩色底
            int bgLeft = Color.HSVToColor(new float[] {
                    ph,
                    clampF(ps * 0.90f + 0.16f, 0.50f, 0.68f),
                    clampF(pv * 0.80f + 0.22f, 0.62f, 0.78f)
            });
            int bgRight = Color.HSVToColor(new float[] {
                    sh,
                    clampF(ss * 0.90f + 0.16f, 0.50f, 0.68f),
                    clampF(sv * 0.80f + 0.22f, 0.62f, 0.78f)
            });

            // 当前歌词高亮色：主色相提亮后的鲜亮色
            int accent = Color.HSVToColor(new float[] {
                    ph,
                    clampF(ps + 0.12f, 0.60f, 0.88f),
                    0.96f
            });

            // 黑胶背景：综合色调压暗、降饱和
            int avgColor = Color.rgb(
                    clamp(Math.round(avgR / avgWeight)),
                    clamp(Math.round(avgG / avgWeight)),
                    clamp(Math.round(avgB / avgWeight)));
            Color.colorToHSV(avgColor, hsv);
            float ah = hsv[0], as = hsv[1], av = hsv[2];
            float vs = clampF(as * 0.75f, 0.10f, 0.34f);
            float topV = clampF(av * 0.66f, 0.22f, 0.35f);
            int vinylTop = Color.HSVToColor(new float[] { ah, vs, topV });
            int vinylMid = Color.HSVToColor(new float[] { ah, vs * 0.92f, topV * 0.80f });
            int vinylBottom = Color.HSVToColor(new float[] { ah, vs * 0.82f, Math.max(0.10f, topV * 0.46f) });
            int platter = Color.HSVToColor(new float[] {
                    ah, Math.min(0.38f, vs * 1.25f), Math.min(0.46f, topV * 1.35f)
            });

            return new CoverColors(accent, bgLeft, bgRight, vinylTop, vinylMid, vinylBottom, platter);
        } finally {
            if (small != bitmap) {
                small.recycle();
            }
        }
    }

    public int bgMid() {
        return mix(bgLeft, bgRight, 0.5f);
    }

    public int vinylTop() {
        return vinylTopC;
    }

    public int vinylMid() {
        return vinylMidC;
    }

    public int vinylBottom() {
        return vinylBottomC;
    }

    public int platter() {
        return platterC;
    }

    public static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    private static int mix(int c1, int c2, float t) {
        return Color.rgb(
                Math.round(Color.red(c1) + (Color.red(c2) - Color.red(c1)) * t),
                Math.round(Color.green(c1) + (Color.green(c2) - Color.green(c1)) * t),
                Math.round(Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * t));
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    private static float clampF(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}

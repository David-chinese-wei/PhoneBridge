package com.dianxing.phonebridge.media;

/**
 * 纯 Java PCM16LE 重采样 / 声道转换（线性插值）。
 * 用于 AudioTrack/AudioRecord 实际硬件格式与对端协商格式不一致时的兜底，
 * 避免直接把 48kHz 数据喂给 44.1kHz 的 AudioTrack 导致音调错乱或无法播放。
 * 无 Android 依赖，可在 JVM 单元测试中直接验证。
 */
public final class PcmResampler {
    private PcmResampler() {
    }

    /**
     * 把交错 PCM16LE 数据从 srcRate/srcChannels 转换为 dstRate/dstChannels。
     * 输入长度不是完整帧的整数倍时，忽略尾部残字节。
     */
    public static byte[] convert(byte[] src, int srcRate, int srcChannels, int dstRate, int dstChannels) {
        if (src == null || src.length == 0 || srcRate <= 0 || dstRate <= 0 || srcChannels <= 0 || dstChannels <= 0) {
            return new byte[0];
        }
        if (srcRate == dstRate && srcChannels == dstChannels) {
            return src;
        }
        int srcFrames = src.length / (2 * srcChannels);
        if (srcFrames <= 0) {
            return new byte[0];
        }
        int dstFrames = (int) Math.round(srcFrames * (double) dstRate / srcRate);
        return resampleFrames(src, srcRate, srcChannels, dstRate, dstChannels, srcFrames, dstFrames);
    }

    /**
     * 精确输出 dstFrames 个采样帧的重采样（用于 Opus 固定 20ms = 960 帧要求，
     * 避免四舍五入差 1 帧导致 Opus 编码器拒绝整块数据）。
     */
    public static byte[] convertExactFrames(byte[] src, int srcRate, int srcChannels,
                                            int dstRate, int dstChannels, int dstFrames) {
        if (src == null || src.length == 0 || srcRate <= 0 || dstRate <= 0
                || srcChannels <= 0 || dstChannels <= 0 || dstFrames <= 0) {
            return new byte[0];
        }
        int srcFrames = src.length / (2 * srcChannels);
        if (srcFrames <= 0) {
            return new byte[0];
        }
        if (srcRate == dstRate && srcChannels == dstChannels && srcFrames == dstFrames) {
            return src;
        }
        return resampleFrames(src, srcRate, srcChannels, dstRate, dstChannels, srcFrames, dstFrames);
    }

    private static byte[] resampleFrames(byte[] src, int srcRate, int srcChannels, int dstRate, int dstChannels,
                                         int srcFrames, int dstFrames) {
        byte[] out = new byte[dstFrames * dstChannels * 2];
        for (int i = 0; i < dstFrames; i++) {
            double pos = i * (double) srcRate / dstRate;
            if (pos > srcFrames - 1) pos = srcFrames - 1;
            int i0 = (int) Math.floor(pos);
            if (i0 >= srcFrames - 1) i0 = srcFrames - 1;
            int i1 = i0 + 1 < srcFrames ? i0 + 1 : i0;
            double frac = i1 == i0 ? 0.0 : pos - i0;
            for (int ch = 0; ch < dstChannels; ch++) {
                int sCh0 = srcChannels == 1 ? 0 : Math.min(ch, srcChannels - 1);
                double v0;
                double v1;
                if (srcChannels == 2 && dstChannels == 1) {
                    v0 = (readSample(src, i0, 0, srcChannels) + readSample(src, i0, 1, srcChannels)) / 2.0;
                    v1 = (readSample(src, i1, 0, srcChannels) + readSample(src, i1, 1, srcChannels)) / 2.0;
                } else {
                    v0 = readSample(src, i0, sCh0, srcChannels);
                    v1 = readSample(src, i1, sCh0, srcChannels);
                }
                int sample = (int) Math.round(v0 + (v1 - v0) * frac);
                if (sample < Short.MIN_VALUE) sample = Short.MIN_VALUE;
                if (sample > Short.MAX_VALUE) sample = Short.MAX_VALUE;
                int off = (i * dstChannels + ch) * 2;
                out[off] = (byte) (sample & 0xFF);
                out[off + 1] = (byte) ((sample >> 8) & 0xFF);
            }
        }
        return out;
    }

    private static int readSample(byte[] pcm, int frame, int channel, int channels) {
        int off = (frame * channels + channel) * 2;
        // PCM16LE 是有符号数，必须做符号扩展；否则负采样值会被当成正数并削波
        return (short) ((pcm[off] & 0xFF) | ((pcm[off + 1] & 0xFF) << 8));
    }
}

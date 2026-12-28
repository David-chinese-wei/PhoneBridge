package com.dianxing.phonebridge.media;

import org.junit.Test;

import static org.junit.Assert.*;

/** 纯 JVM 单元测试：验证扬声器/麦克风格式回退时的 PCM 重采样正确性。 */
public class PcmResamplerTest {

    private static byte[] pcm(int[] samples) {
        byte[] out = new byte[samples.length * 2];
        for (int i = 0; i < samples.length; i++) {
            out[i * 2] = (byte) (samples[i] & 0xFF);
            out[i * 2 + 1] = (byte) ((samples[i] >> 8) & 0xFF);
        }
        return out;
    }

    private static int sample(byte[] pcm, int frame, int ch, int channels) {
        int off = (frame * channels + ch) * 2;
        return (short) ((pcm[off] & 0xFF) | ((pcm[off + 1] & 0xFF) << 8));
    }

    @Test
    public void identicalFormatReturnsSameArray() {
        byte[] src = pcm(new int[] {100, -200, 300});
        assertSame(src, PcmResampler.convert(src, 48000, 2, 48000, 2));
    }

    @Test
    public void emptyInputReturnsEmpty() {
        assertEquals(0, PcmResampler.convert(null, 48000, 2, 44100, 2).length);
        assertEquals(0, PcmResampler.convert(new byte[0], 48000, 2, 44100, 2).length);
    }

    @Test
    public void resample48kTo44k1ProducesExpectedFrameCount() {
        // 48000/50 = 960 帧（20ms）→ 44100/50 ≈ 882 帧
        byte[] src = new byte[960 * 2 * 2];
        for (int i = 0; i < 960; i++) {
            int v = (int) (10000 * Math.sin(i * 0.05));
            src[i * 4] = (byte) (v & 0xFF);
            src[i * 4 + 1] = (byte) ((v >> 8) & 0xFF);
            src[i * 4 + 2] = (byte) (v & 0xFF);
            src[i * 4 + 3] = (byte) ((v >> 8) & 0xFF);
        }
        byte[] out = PcmResampler.convert(src, 48000, 2, 44100, 2);
        assertEquals(882, out.length / 4);
        assertEquals(sample(src, 0, 0, 2), sample(out, 0, 0, 2), 2);
    }

    @Test
    public void monoToStereoDuplicatesChannel() {
        byte[] src = pcm(new int[] {1000, -1000, 500});
        byte[] out = PcmResampler.convert(src, 16000, 1, 16000, 2);
        assertEquals(3, out.length / 4);
        for (int i = 0; i < 3; i++) {
            assertEquals(sample(src, i, 0, 1), sample(out, i, 0, 2));
            assertEquals(sample(src, i, 0, 1), sample(out, i, 1, 2));
        }
    }

    @Test
    public void stereoToMonoAveragesChannels() {
        byte[] src = pcm(new int[] {1000, 3000, -2000, -4000});
        byte[] out = PcmResampler.convert(src, 48000, 2, 48000, 1);
        assertEquals(2, out.length / 2);
        assertEquals(2000, sample(out, 0, 0, 1));
        assertEquals(-3000, sample(out, 1, 0, 1));
    }

    @Test
    public void ignoresTrailingPartialFrame() {
        byte[] src = new byte[7]; // 3 帧单声道（6B）+ 1 残字节被忽略
        byte[] out = PcmResampler.convert(src, 48000, 1, 48000, 1);
        assertEquals(3, out.length / 2);
    }
}

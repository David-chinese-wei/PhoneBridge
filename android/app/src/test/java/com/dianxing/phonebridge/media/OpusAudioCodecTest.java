package com.dianxing.phonebridge.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OpusAudioCodecTest {
    private static byte[] makeSine(int rate, int channels, int ms) {
        int frames = rate * ms / 1000;
        byte[] pcm = new byte[frames * channels * 2];
        for (int i = 0; i < frames; i++) {
            short v = (short) (Math.sin(2 * Math.PI * 440 * i / rate) * 12000);
            for (int c = 0; c < channels; c++) {
                int off = (i * channels + c) * 2;
                pcm[off] = (byte) (v & 0xFF);
                pcm[off + 1] = (byte) ((v >> 8) & 0xFF);
            }
        }
        return pcm;
    }

    @Test
    public void convertExactFrames_producesExactFrameCountFor44kTo48k() {
        byte[] pcm44 = makeSine(44100, 1, 20); // 882 frames -> 1764B
        byte[] out = PcmResampler.convertExactFrames(pcm44, 44100, 1, 48000, 1, 960);
        assertEquals(960 * 2, out.length);
    }

    @Test
    public void opus_44100Stereo_encodesAndDecodesBackTo44100() {
        OpusAudioCodec codec = new OpusAudioCodec();
        byte[] pcm44 = makeSine(44100, 2, 20);
        byte[] packet = codec.encode(pcm44, 44100, 2, 2);
        assertNotNull("44.1kHz 输入应重采样后成功编码 Opus", packet);
        assertTrue(packet.length > 0 && packet.length < pcm44.length / 4);

        byte[] decoded = codec.decode(packet, 44100, 2, 2);
        assertNotNull(decoded);
        // 20ms 44.1kHz 双声道 = 882 帧 × 2 声道 × 2 字节 = 3528 字节
        assertEquals(3528, decoded.length);
    }

    @Test
    public void opus_mic44100Mono_fixedOneChannelOutput() {
        OpusAudioCodec codec = new OpusAudioCodec();
        byte[] pcm44 = makeSine(44100, 1, 20);
        byte[] packet = codec.encode(pcm44, 44100, 1, 1);
        assertNotNull(packet);
        byte[] decoded = codec.decode(packet, 48000, 1, 1);
        assertNotNull(decoded);
        assertEquals(1920, decoded.length);
    }
}

package com.dianxing.phonebridge.media;

import com.dianxing.phonebridge.util.Log;

import org.concentus.OpusApplication;
import org.concentus.OpusDecoder;
import org.concentus.OpusEncoder;

/**
 * 基于 Concentus（github.com/lostromb/concentus）的 PCM16LE ↔ Opus 编解码器。
 * 蓝牙 RFCOMM 参考带宽 1.2Mbps，裸 PCM 48k/2ch 需 1.536Mbps 必卡；
 * 线上统一 48kHz 编码（mic 固定 1ch，speaker 固定 2ch），发送前重采样到 48k，
 * 接收端固定按 48k 解码后再重采样到目标格式。
 * 这样彻底规避 Opus 不支持 44100Hz、以及编解码双方配置采样率/声道不一致导致的解码错帧问题。
 */
public class OpusAudioCodec {
    private static final String TAG = "OpusCodec";
    public static final int OPUS_RATE = 48000;
    private static final int FRAME_SAMPLES = OPUS_RATE / 50; // 960 samples = 20ms
    private static final int MAX_PACKET = 400;

    private OpusEncoder encoder;
    private OpusDecoder decoder;
    private int encChannels;
    private int decChannels;

    /** 固定 48k 编码声道数：mic=1，speaker=2。 */
    public static boolean isValidOpusChannels(int channels) {
        return channels == 1 || channels == 2;
    }

    /**
     * 编码一块 PCM（长度可为 20ms 任意输入采样率/声道），内部先精确转换为 48kHz/opusChannels 的 960 帧。
     * 失败返回 null（调用方可回退原始 PCM）。
     */
    public synchronized byte[] encode(byte[] pcm, int srcRate, int srcChannels, int opusChannels) {
        if (pcm == null || pcm.length == 0 || srcRate <= 0
                || (srcChannels != 1 && srcChannels != 2) || !isValidOpusChannels(opusChannels)) {
            return null;
        }
        try {
            byte[] input48k = PcmResampler.convertExactFrames(pcm, srcRate, srcChannels,
                    OPUS_RATE, opusChannels, FRAME_SAMPLES);
            if (input48k.length != FRAME_SAMPLES * opusChannels * 2) {
                return null;
            }
            if (encoder == null || encChannels != opusChannels) {
                encoder = new OpusEncoder(OPUS_RATE, opusChannels, OpusApplication.OPUS_APPLICATION_AUDIO);
                encoder.setBitrate(opusChannels == 1 ? 48000 : 96000);
                encoder.setComplexity(3);
                encChannels = opusChannels;
            }
            byte[] out = new byte[MAX_PACKET];
            int n = encoder.encode(input48k, 0, FRAME_SAMPLES, out, 0, out.length);
            if (n <= 0) return null;
            byte[] packet = new byte[n];
            System.arraycopy(out, 0, packet, 0, n);
            return packet;
        } catch (Exception e) {
            Log.w(TAG, "Opus 编码失败: " + e.getMessage());
            return null;
        }
    }

    /** 便捷重载：已知编码声道等于本地输入声道时。 */
    public byte[] encode(byte[] pcm, int srcRate, int srcChannels) {
        return encode(pcm, srcRate, srcChannels, srcChannels);
    }

    /**
     * 解码线上 Opus 包（固定 48kHz/opusChannels），返回重采样后的 outRate/outChannels PCM16LE（20ms）。
     */
    public synchronized byte[] decode(byte[] packet, int outRate, int outChannels, int opusChannels) {
        if (packet == null || packet.length == 0 || outRate <= 0
                || (outChannels != 1 && outChannels != 2) || !isValidOpusChannels(opusChannels)) {
            return null;
        }
        try {
            if (decoder == null || decChannels != opusChannels) {
                decoder = new OpusDecoder(OPUS_RATE, opusChannels);
                decChannels = opusChannels;
            }
            byte[] pcm48 = new byte[FRAME_SAMPLES * opusChannels * 2];
            int frames = decoder.decode(packet, 0, packet.length, pcm48, 0, FRAME_SAMPLES, false);
            if (frames <= 0) return null;
            byte[] decoded48 = pcm48;
            if (frames != FRAME_SAMPLES) {
                int used = frames * opusChannels * 2;
                byte[] tmp = new byte[used];
                System.arraycopy(pcm48, 0, tmp, 0, used);
                decoded48 = tmp;
            }
            return PcmResampler.convert(decoded48, OPUS_RATE, opusChannels, outRate, outChannels);
        } catch (Exception e) {
            Log.w(TAG, "Opus 解码失败: " + e.getMessage());
            return null;
        }
    }

    public synchronized void reset() {
        encoder = null;
        decoder = null;
        encChannels = 0;
        decChannels = 0;
    }
}

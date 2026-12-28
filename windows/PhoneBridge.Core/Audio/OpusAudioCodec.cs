using System.Runtime.InteropServices;
using Concentus;
using Concentus.Enums;

namespace PhoneBridge.Core.Audio;

/// <summary>
/// 基于 Concentus（github.com/lostromb/concentus，MIT/BSD）的 PCM16LE ↔ Opus 编解码器。
/// 线上统一 48kHz 编码/解码（mic 1ch / speaker 2ch），输入先重采样到 48k（Opus 不支持 44.1kHz），
/// 解码端固定 48k 解码后再重采样回目标采样率/声道，避免双方采样率配置不一致时解错帧。
/// 仅启用低复杂度（3），降低 CPU 占用与编码延迟。
/// </summary>
public sealed class OpusAudioCodec : IDisposable
{
    public const int OpusRate = 48000;
    public const int FrameSamples = OpusRate / 50; // 960 samples = 20ms
    private const int MaxPacket = 400;
    private readonly object _sync = new();

    private IOpusEncoder? _encoder;
    private IOpusDecoder? _decoder;
    private int _encChannels;
    private int _decChannels;

    public static bool IsValidChannels(int channels) => channels is 1 or 2;

    /// <summary>
    /// 编码一块 PCM（可为任意常见输入采样率/声道，通常 20ms），内部精确转换为 48kHz/opusChannels。
    /// 失败返回 null（调用方回退原始 PCM）。
    /// </summary>
    public byte[]? Encode(byte[] pcm, int srcRate, int srcChannels, int opusChannels)
    {
        if (pcm == null || pcm.Length == 0 || srcRate <= 0 ||
            (srcChannels != 1 && srcChannels != 2) || !IsValidChannels(opusChannels)) return null;

        byte[] input48k = ConvertExact(pcm, srcRate, srcChannels, OpusRate, opusChannels, FrameSamples);
        if (input48k.Length != FrameSamples * opusChannels * 2) return null;

        lock (_sync)
        {
            try
            {
                if (_encoder == null || _encChannels != opusChannels)
                {
                    _encoder = OpusCodecFactory.CreateEncoder(OpusRate, opusChannels, OpusApplication.OPUS_APPLICATION_AUDIO, null);
                    _encoder.Bitrate = opusChannels == 1 ? 48000 : 96000;
                    _encoder.Complexity = 3;
                    _encChannels = opusChannels;
                }
                var samples = MemoryMarshal.Cast<byte, short>(input48k);
                byte[] packet = new byte[MaxPacket];
                int written = _encoder.Encode(samples, FrameSamples, packet, MaxPacket);
                if (written <= 0) return null;
                return packet.AsSpan(0, written).ToArray();
            }
            catch
            {
                return null;
            }
        }
    }

    public byte[]? Encode(byte[] pcm, int srcRate, int srcChannels)
        => Encode(pcm, srcRate, srcChannels, srcChannels);

    /// <summary>
    /// 解码线上 Opus 包（固定 48kHz/opusChannels），返回 outRate/outChannels 的 PCM16LE（约 20ms）。
    /// </summary>
    public byte[]? Decode(byte[] packet, int outRate, int outChannels, int opusChannels)
    {
        if (packet == null || packet.Length == 0 || outRate <= 0 ||
            (outChannels != 1 && outChannels != 2) || !IsValidChannels(opusChannels)) return null;

        lock (_sync)
        {
            try
            {
                if (_decoder == null || _decChannels != opusChannels)
                {
                    _decoder = OpusCodecFactory.CreateDecoder(OpusRate, opusChannels, null);
                    _decChannels = opusChannels;
                }
                short[] pcmSamples = new short[FrameSamples * opusChannels];
                int frames = _decoder.Decode(packet, pcmSamples, FrameSamples, false);
                if (frames <= 0) return null;
                byte[] pcm48 = MemoryMarshal.AsBytes(pcmSamples.AsSpan(0, frames * opusChannels)).ToArray();
                return ConvertExact(pcm48, OpusRate, opusChannels, outRate, outChannels,
                    Math.Max(1, (int)Math.Round(frames * (double)outRate / OpusRate)));
            }
            catch
            {
                return null;
            }
        }
    }

    public byte[]? Decode(byte[] packet, int outRate, int outChannels)
        => Decode(packet, outRate, outChannels, outChannels);

    private static byte[] ConvertExact(byte[] src, int srcRate, int srcChannels, int dstRate, int dstChannels, int dstFrames)
    {
        int srcFrames = src.Length / (2 * srcChannels);
        if (srcFrames <= 0 || dstFrames <= 0) return Array.Empty<byte>();
        if (srcRate == dstRate && srcChannels == dstChannels && srcFrames == dstFrames) return src;

        byte[] dst = new byte[dstFrames * dstChannels * 2];
        for (int i = 0; i < dstFrames; i++)
        {
            double pos = Math.Min(srcFrames - 1, i * (double)srcRate / dstRate);
            int i0 = Math.Min(srcFrames - 1, (int)pos);
            int i1 = Math.Min(srcFrames - 1, i0 + 1);
            double frac = i1 == i0 ? 0.0 : pos - i0;
            for (int ch = 0; ch < dstChannels; ch++)
            {
                double v0, v1;
                if (srcChannels == 2 && dstChannels == 1)
                {
                    v0 = (ReadSample(src, i0, 0) + ReadSample(src, i0, 1)) / 2.0;
                    v1 = (ReadSample(src, i1, 0) + ReadSample(src, i1, 1)) / 2.0;
                }
                else
                {
                    int sc = srcChannels == 1 ? 0 : Math.Min(ch, srcChannels - 1);
                    v0 = ReadSample(src, i0, sc);
                    v1 = ReadSample(src, i1, sc);
                }
                int val = (int)Math.Clamp(Math.Round(v0 + (v1 - v0) * frac), short.MinValue, short.MaxValue);
                int off = (i * dstChannels + ch) * 2;
                dst[off] = (byte)(val & 0xFF);
                dst[off + 1] = (byte)((val >> 8) & 0xFF);
            }
        }
        return dst;

        short ReadSample(byte[] data, int frame, int ch) =>
            (short)(data[frame * srcChannels * 2 + ch * 2] | (data[frame * srcChannels * 2 + ch * 2 + 1] << 8));
    }

    public void Dispose()
    {
        lock (_sync)
        {
            _encoder = null;
            _decoder = null;
            _encChannels = 0;
            _decChannels = 0;
        }
    }
}

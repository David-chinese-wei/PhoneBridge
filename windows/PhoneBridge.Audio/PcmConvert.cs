using System.Buffers.Binary;

namespace PhoneBridge.Audio;

/// <summary>PCM 采样编码（均为小端字节序）。</summary>
public enum PcmSampleFormat
{
    Int16,
    Int24,
    Int32,
    Float32,
}

/// <summary>
/// 纯 C# PCM 转换工具：float32 / int16 / int24 / int32 → PCM16LE，
/// 声道转换（单声道 ↔ 双声道），线性插值重采样到任意目标采样率/声道（含削波保护）。
/// 所有采样数据均为小端序交错格式。
/// </summary>
public static class PcmConvert
{
    private const float Pcm16Scale = 32767f;

    public static short FloatToPcm16Sample(float value)
    {
        if (float.IsNaN(value)) return 0;
        float clamped = value > 1f ? 1f : (value < -1f ? -1f : value);
        int v = (int)MathF.Round(clamped * Pcm16Scale);
        if (v > short.MaxValue) v = short.MaxValue;
        if (v < short.MinValue) v = short.MinValue;
        return (short)v;
    }

    /// <summary>float（-1..1）→ PCM16 采样，超出范围削波到 [-32767, 32767]。</summary>
    public static short[] FloatToPcm16(ReadOnlySpan<float> samples)
    {
        var result = new short[samples.Length];
        for (int i = 0; i < samples.Length; i++)
        {
            result[i] = FloatToPcm16Sample(samples[i]);
        }

        return result;
    }

    public static byte[] FloatToPcm16Bytes(ReadOnlySpan<float> samples)
    {
        var bytes = new byte[samples.Length * 2];
        for (int i = 0; i < samples.Length; i++)
        {
            BinaryPrimitives.WriteInt16LittleEndian(bytes.AsSpan(i * 2, 2), FloatToPcm16Sample(samples[i]));
        }

        return bytes;
    }

    public static short[] BytesToPcm16(ReadOnlySpan<byte> pcmBytes)
    {
        int count = pcmBytes.Length / 2;
        var samples = new short[count];
        for (int i = 0; i < count; i++)
        {
            samples[i] = BinaryPrimitives.ReadInt16LittleEndian(pcmBytes.Slice(i * 2, 2));
        }

        return samples;
    }

    public static byte[] Pcm16ToBytes(ReadOnlySpan<short> samples)
    {
        var bytes = new byte[samples.Length * 2];
        for (int i = 0; i < samples.Length; i++)
        {
            BinaryPrimitives.WriteInt16LittleEndian(bytes.AsSpan(i * 2, 2), samples[i]);
        }

        return bytes;
    }

    public static float[] Pcm16ToFloat(ReadOnlySpan<short> samples)
    {
        var result = new float[samples.Length];
        for (int i = 0; i < samples.Length; i++)
        {
            result[i] = samples[i] / 32768f;
        }

        return result;
    }

    /// <summary>把任意支持的采样格式解码为交错 float（-1..1）。尾部不足一个采样的字节忽略。</summary>
    public static float[] DecodeToFloat(ReadOnlySpan<byte> data, PcmSampleFormat format)
    {
        switch (format)
        {
            case PcmSampleFormat.Int16:
                {
                    int count = data.Length / 2;
                    var result = new float[count];
                    for (int i = 0; i < count; i++)
                    {
                        result[i] = BinaryPrimitives.ReadInt16LittleEndian(data.Slice(i * 2, 2)) / 32768f;
                    }

                    return result;
                }
            case PcmSampleFormat.Int24:
                {
                    int count = data.Length / 3;
                    var result = new float[count];
                    for (int i = 0; i < count; i++)
                    {
                        int offset = i * 3;
                        int value = data[offset] | (data[offset + 1] << 8) | (data[offset + 2] << 16);
                        if ((value & 0x800000) != 0)
                        {
                            value |= unchecked((int)0xFF000000);
                        }

                        result[i] = (float)(value / 8388608.0);
                    }

                    return result;
                }
            case PcmSampleFormat.Int32:
                {
                    int count = data.Length / 4;
                    var result = new float[count];
                    for (int i = 0; i < count; i++)
                    {
                        int value = BinaryPrimitives.ReadInt32LittleEndian(data.Slice(i * 4, 4));
                        result[i] = (float)(value / 2147483648.0);
                    }

                    return result;
                }
            case PcmSampleFormat.Float32:
                {
                    int count = data.Length / 4;
                    var result = new float[count];
                    for (int i = 0; i < count; i++)
                    {
                        result[i] = BinaryPrimitives.ReadSingleLittleEndian(data.Slice(i * 4, 4));
                    }

                    return result;
                }
            default:
                throw new ArgumentOutOfRangeException(nameof(format), format, "不支持的采样格式");
        }
    }

    /// <summary>把交错 float 编码为目标采样格式（小端）。</summary>
    public static byte[] EncodeFromFloat(ReadOnlySpan<float> samples, PcmSampleFormat format)
    {
        switch (format)
        {
            case PcmSampleFormat.Int16:
                return FloatToPcm16Bytes(samples);
            case PcmSampleFormat.Int24:
                {
                    var bytes = new byte[samples.Length * 3];
                    for (int i = 0; i < samples.Length; i++)
                    {
                        float v = float.IsNaN(samples[i]) ? 0f : Math.Clamp(samples[i], -1f, 1f);
                        int value = (int)MathF.Round(v * 8388607f);
                        int offset = i * 3;
                        bytes[offset] = (byte)(value & 0xFF);
                        bytes[offset + 1] = (byte)((value >> 8) & 0xFF);
                        bytes[offset + 2] = (byte)((value >> 16) & 0xFF);
                    }

                    return bytes;
                }
            case PcmSampleFormat.Int32:
                {
                    var bytes = new byte[samples.Length * 4];
                    for (int i = 0; i < samples.Length; i++)
                    {
                        float v = float.IsNaN(samples[i]) ? 0f : Math.Clamp(samples[i], -1f, 1f);
                        int value = (int)Math.Round(v * 2147483647.0);
                        BinaryPrimitives.WriteInt32LittleEndian(bytes.AsSpan(i * 4, 4), value);
                    }

                    return bytes;
                }
            case PcmSampleFormat.Float32:
                {
                    var bytes = new byte[samples.Length * 4];
                    for (int i = 0; i < samples.Length; i++)
                    {
                        BinaryPrimitives.WriteSingleLittleEndian(bytes.AsSpan(i * 4, 4), float.IsNaN(samples[i]) ? 0f : Math.Clamp(samples[i], -1f, 1f));
                    }

                    return bytes;
                }
            default:
                throw new ArgumentOutOfRangeException(nameof(format), format, "不支持的采样格式");
        }
    }

    /// <summary>交错 float 声道转换。支持 1↔2 以及通用 N→M（多声道→单声道取平均，单声道→多声道复制）。</summary>
    public static float[] ConvertChannels(ReadOnlySpan<float> input, int sourceChannels, int targetChannels)
    {
        if (sourceChannels <= 0) throw new ArgumentOutOfRangeException(nameof(sourceChannels));
        if (targetChannels <= 0) throw new ArgumentOutOfRangeException(nameof(targetChannels));
        int frames = input.Length / sourceChannels;
        var output = new float[frames * targetChannels];
        if (frames == 0 || sourceChannels == targetChannels)
        {
            input.Slice(0, frames * sourceChannels).CopyTo(output);
            return output;
        }

        if (sourceChannels == 1)
        {
            // 单声道 → 多声道：复制到每个声道
            for (int f = 0; f < frames; f++)
            {
                float s = input[f];
                int baseOut = f * targetChannels;
                for (int c = 0; c < targetChannels; c++)
                {
                    output[baseOut + c] = s;
                }
            }

            return output;
        }

        if (targetChannels == 1)
        {
            // 多声道 → 单声道：平均
            float inv = 1f / sourceChannels;
            for (int f = 0; f < frames; f++)
            {
                float sum = 0f;
                int baseIn = f * sourceChannels;
                for (int c = 0; c < sourceChannels; c++)
                {
                    sum += input[baseIn + c];
                }

                output[f] = sum * inv;
            }

            return output;
        }

        // 通用 N → M
        for (int f = 0; f < frames; f++)
        {
            int baseIn = f * sourceChannels;
            int baseOut = f * targetChannels;
            for (int c = 0; c < targetChannels; c++)
            {
                int src = c < sourceChannels ? c : c % sourceChannels;
                output[baseOut + c] = input[baseIn + src];
            }
        }

        return output;
    }

    /// <summary>
    /// 交错 float 线性插值重采样。输出帧数 = round(输入帧数 × 目标采样率 / 源采样率)。
    /// </summary>
    public static float[] ResampleLinear(ReadOnlySpan<float> input, int sourceRate, int targetRate, int channels)
    {
        if (sourceRate <= 0) throw new ArgumentOutOfRangeException(nameof(sourceRate));
        if (targetRate <= 0) throw new ArgumentOutOfRangeException(nameof(targetRate));
        if (channels <= 0) throw new ArgumentOutOfRangeException(nameof(channels));

        int frames = input.Length / channels;
        if (frames == 0)
        {
            return Array.Empty<float>();
        }

        if (sourceRate == targetRate)
        {
            var copy = new float[frames * channels];
            input.Slice(0, copy.Length).CopyTo(copy);
            return copy;
        }

        int outFrames = (int)Math.Round(frames * (double)targetRate / sourceRate, MidpointRounding.AwayFromZero);
        if (outFrames < 1)
        {
            outFrames = 1;
        }

        var output = new float[outFrames * channels];
        double step = sourceRate / (double)targetRate;

        for (int i = 0; i < outFrames; i++)
        {
            double pos = i * step;
            int i0 = (int)pos;
            if (i0 >= frames)
            {
                i0 = frames - 1;
            }

            int i1 = i0 + 1 < frames ? i0 + 1 : frames - 1;
            float frac = (float)(pos - i0);
            if (i0 == frames - 1)
            {
                frac = 0f;
            }

            int baseIn0 = i0 * channels;
            int baseIn1 = i1 * channels;
            int baseOut = i * channels;
            for (int c = 0; c < channels; c++)
            {
                float a = input[baseIn0 + c];
                float b = input[baseIn1 + c];
                output[baseOut + c] = a + (b - a) * frac;
            }
        }

        return output;
    }

    /// <summary>PCM16 交错采样重采样 + 声道转换（线性插值），返回 PCM16 采样。</summary>
    public static short[] ResamplePcm16(ReadOnlySpan<short> input, int sourceRate, int sourceChannels, int targetRate, int targetChannels)
    {
        if (input.Length == 0) return Array.Empty<short>();
        float[] floats = Pcm16ToFloat(input);
        float[] converted = ConvertChannels(floats, sourceChannels, targetChannels);
        float[] resampled = ResampleLinear(converted, sourceRate, targetRate, targetChannels);
        return FloatToPcm16(resampled);
    }

    /// <summary>PCM16LE 字节 → 重采样/转声道后的 PCM16LE 字节。</summary>
    public static byte[] ResamplePcm16Bytes(ReadOnlySpan<byte> input, int sourceRate, int sourceChannels, int targetRate, int targetChannels)
    {
        short[] samples = BytesToPcm16(input);
        if (samples.Length == 0) return Array.Empty<byte>();
        short[] resampled = ResamplePcm16(samples, sourceRate, sourceChannels, targetRate, targetChannels);
        return Pcm16ToBytes(resampled);
    }

    /// <summary>任意采样格式/采样率/声道 → PCM16LE 字节。</summary>
    public static byte[] ConvertToPcm16Bytes(ReadOnlySpan<byte> input, PcmSampleFormat sourceFormat, int sourceRate, int sourceChannels, int targetRate, int targetChannels)
    {
        if (input.Length == 0) return Array.Empty<byte>();
        float[] decoded = DecodeToFloat(input, sourceFormat);
        if (decoded.Length == 0) return Array.Empty<byte>();
        float[] converted = ConvertChannels(decoded, sourceChannels, targetChannels);
        float[] resampled = ResampleLinear(converted, sourceRate, targetRate, targetChannels);
        return FloatToPcm16Bytes(resampled);
    }

    /// <summary>计算 PCM16 采样的 RMS 电平（0..1）。</summary>
    public static double ComputeRms(ReadOnlySpan<short> samples)
    {
        if (samples.Length == 0) return 0;
        double sum = 0;
        for (int i = 0; i < samples.Length; i++)
        {
            double v = samples[i] / 32768.0;
            sum += v * v;
        }

        return Math.Clamp(Math.Sqrt(sum / samples.Length), 0, 1);
    }

    /// <summary>计算 PCM16LE 字节的 RMS 电平（0..1）。</summary>
    public static double ComputeRms(ReadOnlySpan<byte> pcm16LeBytes)
    {
        int count = pcm16LeBytes.Length / 2;
        if (count == 0) return 0;
        double sum = 0;
        for (int i = 0; i < count; i++)
        {
            double v = BinaryPrimitives.ReadInt16LittleEndian(pcm16LeBytes.Slice(i * 2, 2)) / 32768.0;
            sum += v * v;
        }

        return Math.Clamp(Math.Sqrt(sum / count), 0, 1);
    }

    public static double ComputeRms(ReadOnlySpan<float> samples)
    {
        if (samples.Length == 0) return 0;
        double sum = 0;
        for (int i = 0; i < samples.Length; i++)
        {
            double v = float.IsNaN(samples[i]) ? 0 : samples[i];
            sum += v * v;
        }

        return Math.Clamp(Math.Sqrt(sum / samples.Length), 0, 1);
    }
}

/// <summary>
/// 把连续的 PCM16LE 字节流按固定块大小（默认 20ms）切块，未满一块的尾字节留到下次拼接。
/// </summary>
public sealed class PcmChunker
{
    private readonly int _bytesPerFrame;
    private readonly int _framesPerChunk;
    private byte[] _pending = Array.Empty<byte>();
    private int _pendingCount;

    public PcmChunker(int sampleRate, int channels, int blockMs = 20)
    {
        if (sampleRate <= 0) throw new ArgumentOutOfRangeException(nameof(sampleRate));
        if (channels <= 0) throw new ArgumentOutOfRangeException(nameof(channels));
        if (blockMs <= 0) throw new ArgumentOutOfRangeException(nameof(blockMs));
        SampleRate = sampleRate;
        Channels = channels;
        BlockMs = blockMs;
        _bytesPerFrame = channels * 2;
        _framesPerChunk = Math.Max(1, sampleRate * blockMs / 1000);
        ChunkBytes = _framesPerChunk * _bytesPerFrame;
    }

    public int SampleRate { get; }
    public int Channels { get; }
    public int BlockMs { get; }
    public int ChunkBytes { get; }
    public int ChunkFrames => _framesPerChunk;

    /// <summary>当前未凑满一块的残留字节数。</summary>
    public int PendingBytes => _pendingCount;

    public int PendingFrames => _pendingCount / _bytesPerFrame;

    /// <summary>追加数据并返回本次凑满的所有 20ms 块（每块 ChunkBytes 字节）。</summary>
    public List<byte[]> Append(ReadOnlySpan<byte> data)
    {
        var chunks = new List<byte[]>();
        if (data.Length == 0)
        {
            return chunks;
        }

        int total = _pendingCount + data.Length;
        var combined = new byte[total];
        if (_pendingCount > 0)
        {
            Buffer.BlockCopy(_pending, 0, combined, 0, _pendingCount);
        }

        data.CopyTo(combined.AsSpan(_pendingCount));
        int offset = 0;
        while (total - offset >= ChunkBytes)
        {
            var chunk = new byte[ChunkBytes];
            Buffer.BlockCopy(combined, offset, chunk, 0, ChunkBytes);
            chunks.Add(chunk);
            offset += ChunkBytes;
        }

        _pendingCount = total - offset;
        if (_pendingCount > 0)
        {
            var remainder = new byte[_pendingCount];
            Buffer.BlockCopy(combined, offset, remainder, 0, _pendingCount);
            _pending = remainder;
        }
        else
        {
            _pending = Array.Empty<byte>();
        }

        return chunks;
    }

    /// <summary>取出残留数据（不足一块，不补零）并清空。</summary>
    public byte[] Flush()
    {
        if (_pendingCount == 0)
        {
            return Array.Empty<byte>();
        }

        var result = new byte[_pendingCount];
        Buffer.BlockCopy(_pending, 0, result, 0, _pendingCount);
        _pending = Array.Empty<byte>();
        _pendingCount = 0;
        return result;
    }

    public void Reset()
    {
        _pending = Array.Empty<byte>();
        _pendingCount = 0;
    }
}

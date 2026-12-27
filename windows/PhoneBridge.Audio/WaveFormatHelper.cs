using NAudio.Wave;

namespace PhoneBridge.Audio;

/// <summary>NAudio WaveFormat 与 PcmSampleFormat 的映射辅助。</summary>
internal static class WaveFormatHelper
{
    private static readonly Guid SubtypePcm = new("00000001-0000-0010-8000-00aa00389b71");
    private static readonly Guid SubtypeIeeeFloat = new("00000003-0000-0010-8000-00aa00389b71");

    public static PcmSampleFormat Resolve(WaveFormat format)
    {
        if (format is WaveFormatExtensible ext)
        {
            if (ext.SubFormat == SubtypeIeeeFloat)
            {
                if (ext.BitsPerSample == 32) return PcmSampleFormat.Float32;
                throw new NotSupportedException($"不支持的浮点位宽: {ext.BitsPerSample}bit");
            }

            if (ext.SubFormat == SubtypePcm)
            {
                return ResolvePcmBits(format.BitsPerSample);
            }
        }

        if (format.Encoding == WaveFormatEncoding.IeeeFloat)
        {
            if (format.BitsPerSample == 32) return PcmSampleFormat.Float32;
            throw new NotSupportedException($"不支持的浮点位宽: {format.BitsPerSample}bit");
        }

        if (format.Encoding == WaveFormatEncoding.Pcm)
        {
            return ResolvePcmBits(format.BitsPerSample);
        }

        throw new NotSupportedException($"不支持的音频编码: {format.Encoding} / {format.BitsPerSample}bit");
    }

    private static PcmSampleFormat ResolvePcmBits(int bits) => bits switch
    {
        16 => PcmSampleFormat.Int16,
        24 => PcmSampleFormat.Int24,
        32 => PcmSampleFormat.Int32,
        _ => throw new NotSupportedException($"不支持的 PCM 位宽: {bits}bit"),
    };

    public static string Describe(WaveFormat format)
    {
        string encoding = format.Encoding switch
        {
            WaveFormatEncoding.IeeeFloat => "float",
            WaveFormatEncoding.Pcm => "pcm",
            WaveFormatEncoding.Extensible => "extensible",
            _ => format.Encoding.ToString().ToLowerInvariant(),
        };
        return $"{format.SampleRate}Hz/{format.Channels}ch/{format.BitsPerSample}bit/{encoding}";
    }
}

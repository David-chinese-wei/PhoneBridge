using System.Buffers.Binary;
using PhoneBridge.Audio;
using Xunit;

namespace PhoneBridge.Tests;

public class PcmConvertTests
{
    [Fact]
    public void FloatToPcm16_ClipsOutOfRangeAndRounds()
    {
        float[] input = { 0f, 1f, -1f, 1.5f, -1.5f, 0.5f, -0.5f, float.NaN, float.PositiveInfinity, float.NegativeInfinity };
        short[] output = PcmConvert.FloatToPcm16(input);

        Assert.Equal(0, output[0]);
        Assert.Equal(32767, output[1]);
        Assert.Equal(-32767, output[2]);
        Assert.Equal(32767, output[3]);   // 削波保护
        Assert.Equal(-32767, output[4]);
        Assert.Equal(16384, output[5]);   // 0.5 * 32767 = 16383.5 → round → 16384
        Assert.Equal(-16384, output[6]);
        Assert.Equal(0, output[7]);       // NaN → 0
        Assert.Equal(32767, output[8]);
        Assert.Equal(-32767, output[9]);
    }

    [Fact]
    public void FloatToPcm16Bytes_IsLittleEndian()
    {
        byte[] bytes = PcmConvert.FloatToPcm16Bytes(new[] { 1f, -1f, 0f });
        Assert.Equal(6, bytes.Length);
        Assert.Equal((short)32767, BinaryPrimitives.ReadInt16LittleEndian(bytes.AsSpan(0, 2)));
        Assert.Equal((short)-32767, BinaryPrimitives.ReadInt16LittleEndian(bytes.AsSpan(2, 2)));
        Assert.Equal((short)0, BinaryPrimitives.ReadInt16LittleEndian(bytes.AsSpan(4, 2)));
    }

    [Fact]
    public void RoundTrip_Pcm16_Bytes_And_Float_PreservesValues()
    {
        short[] samples = { 0, 1000, -1000, 32767, -32768, 12345 };
        byte[] bytes = PcmConvert.Pcm16ToBytes(samples);
        Assert.Equal(samples, PcmConvert.BytesToPcm16(bytes));

        float[] floats = PcmConvert.Pcm16ToFloat(samples);
        short[] back = PcmConvert.FloatToPcm16(floats);
        Assert.Equal(samples.Length, back.Length);
        for (int i = 0; i < samples.Length; i++)
        {
            Assert.InRange(Math.Abs(samples[i] - back[i]), 0, 2);
        }
    }

    [Fact]
    public void DecodeToFloat_HandlesInt16_Int24_Int32_Float32()
    {
        // Int16
        byte[] i16 = new byte[4];
        BinaryPrimitives.WriteInt16LittleEndian(i16.AsSpan(0, 2), 16384);
        BinaryPrimitives.WriteInt16LittleEndian(i16.AsSpan(2, 2), -16384);
        float[] f16 = PcmConvert.DecodeToFloat(i16, PcmSampleFormat.Int16);
        Assert.Equal(0.5f, f16[0], 4);
        Assert.Equal(-0.5f, f16[1], 4);

        // Int32
        byte[] i32 = new byte[8];
        BinaryPrimitives.WriteInt32LittleEndian(i32.AsSpan(0, 4), int.MaxValue);
        BinaryPrimitives.WriteInt32LittleEndian(i32.AsSpan(4, 4), int.MinValue);
        float[] f32 = PcmConvert.DecodeToFloat(i32, PcmSampleFormat.Int32);
        Assert.Equal(1f, f32[0], 3);
        Assert.Equal(-1f, f32[1], 3);

        // Float32
        byte[] flt = new byte[8];
        BinaryPrimitives.WriteSingleLittleEndian(flt.AsSpan(0, 4), 0.25f);
        BinaryPrimitives.WriteSingleLittleEndian(flt.AsSpan(4, 4), -0.75f);
        float[] ff = PcmConvert.DecodeToFloat(flt, PcmSampleFormat.Float32);
        Assert.Equal(0.25f, ff[0]);
        Assert.Equal(-0.75f, ff[1]);

        // Int24: 0x7FFFFF ≈ +1，0x800000 = -1
        byte[] i24 = { 0xFF, 0xFF, 0x7F, 0x00, 0x00, 0x80 };
        float[] f24 = PcmConvert.DecodeToFloat(i24, PcmSampleFormat.Int24);
        Assert.Equal(1f, f24[0], 3);
        Assert.Equal(-1f, f24[1], 3);
    }

    [Fact]
    public void ConvertToPcm16Bytes_Float32StereoToPcm16Mono_ResamplesAndClips()
    {
        // 48kHz float32 立体声，1 帧 [1.0, 1.0] 幅度 > 0.5 → 转 24kHz 单声道
        int srcFrames = 480;
        var floats = new float[srcFrames * 2];
        for (int i = 0; i < srcFrames; i++)
        {
            floats[i * 2] = 0.75f;
            floats[i * 2 + 1] = 0.75f;
        }

        byte[] src = new byte[floats.Length * 4];
        for (int i = 0; i < floats.Length; i++)
        {
            BinaryPrimitives.WriteSingleLittleEndian(src.AsSpan(i * 4, 4), floats[i]);
        }

        byte[] pcm = PcmConvert.ConvertToPcm16Bytes(src, PcmSampleFormat.Float32, 48000, 2, 24000, 1);
        Assert.Equal(240 * 2, pcm.Length);
        short[] samples = PcmConvert.BytesToPcm16(pcm);
        Assert.All(samples, s => Assert.InRange(s, (short)24570, (short)24577)); // 0.75*32767 ≈ 24575
    }

    [Fact]
    public void Resample_Lengths_MatchRateRatio()
    {
        // 1 秒 44.1k 单声道 → 48k：48000 帧
        float[] oneSecond44 = new float[44100];
        float[] up = PcmConvert.ResampleLinear(oneSecond44, 44100, 48000, 1);
        Assert.Equal(48000, up.Length);

        // 1 秒 48k → 44.1k：44100 帧
        float[] oneSecond48 = new float[48000];
        float[] down = PcmConvert.ResampleLinear(oneSecond48, 48000, 44100, 1);
        Assert.Equal(44100, down.Length);

        // 16k → 48k：3 倍
        float[] small = new float[320];
        float[] tripled = PcmConvert.ResampleLinear(small, 16000, 48000, 1);
        Assert.Equal(960, tripled.Length);

        // 44.1k → 48k 立体声：帧数 × 声道数
        float[] stereo = new float[882 * 2];
        float[] stereoUp = PcmConvert.ResampleLinear(stereo, 44100, 48000, 2);
        Assert.Equal(960 * 2, stereoUp.Length);

        // 相同采样率：原样复制
        float[] same = { 0.1f, 0.2f, 0.3f, 0.4f };
        float[] copied = PcmConvert.ResampleLinear(same, 44100, 44100, 2);
        Assert.Equal(same, copied);
    }

    [Fact]
    public void Resample_ConstantSignal_StaysConstant_AndLinearRampInterpolates()
    {
        float[] constant = Enumerable.Repeat(0.25f, 100).ToArray();
        float[] resampled = PcmConvert.ResampleLinear(constant, 48000, 44100, 1);
        Assert.All(resampled, v => Assert.Equal(0.25f, v, 4));

        // 斜坡 0,1,2,3 (48k → 24k)：输出帧 0,2 附近
        float[] ramp = { 0f, 1f, 2f, 3f };
        float[] half = PcmConvert.ResampleLinear(ramp, 48000, 24000, 1);
        Assert.Equal(2, half.Length);
        Assert.Equal(0f, half[0], 4);
        Assert.Equal(2f, half[1], 4);

        // 2 倍上采样：线性插值落在中点
        float[] up = PcmConvert.ResampleLinear(ramp, 24000, 48000, 1);
        Assert.Equal(8, up.Length);
        Assert.Equal(0f, up[0], 4);
        Assert.Equal(0.5f, up[1], 4);
        Assert.Equal(1f, up[2], 4);
        Assert.Equal(1.5f, up[3], 4);
    }

    [Fact]
    public void ConvertChannels_MonoToStereo_Duplicates_StereoToMono_Averages()
    {
        float[] mono = { 0.2f, -0.4f, 0.6f };
        float[] stereo = PcmConvert.ConvertChannels(mono, 1, 2);
        Assert.Equal(new[] { 0.2f, 0.2f, -0.4f, -0.4f, 0.6f, 0.6f }, stereo);

        float[] back = PcmConvert.ConvertChannels(stereo, 2, 1);
        Assert.Equal(mono.Length, back.Length);
        for (int i = 0; i < mono.Length; i++)
        {
            Assert.Equal(mono[i], back[i], 4);
        }

        float[] stereoDifferent = { 1f, 0f, 0f, 1f };
        float[] averaged = PcmConvert.ConvertChannels(stereoDifferent, 2, 1);
        Assert.Equal(new[] { 0.5f, 0.5f }, averaged);
    }

    [Fact]
    public void ResamplePcm16_Mono44100_20ms_To_Stereo48000_20ms()
    {
        // 20ms @44.1k mono = 882 采样；20ms @48k stereo = 960 帧 × 2 = 1920 采样
        short[] input = Enumerable.Repeat((short)10000, 882).ToArray();
        short[] output = PcmConvert.ResamplePcm16(input, 44100, 1, 48000, 2);
        Assert.Equal(1920, output.Length);
        Assert.All(output, s => Assert.InRange(s, (short)9998, (short)10002));
    }

    [Fact]
    public void ResamplePcm16Bytes_PreservesStereoOrdering()
    {
        // 2 帧立体声 48k → 44.1k，检查左声道保持原值、右声道保持原值
        short[] input =
        {
            1000, -1000,
            2000, -2000,
            3000, -3000,
            4000, -4000,
        };
        byte[] bytes = PcmConvert.Pcm16ToBytes(input);
        byte[] resampled = PcmConvert.ResamplePcm16Bytes(bytes, 48000, 2, 48000, 2);
        Assert.Equal(bytes, resampled);

        byte[] up = PcmConvert.ResamplePcm16Bytes(bytes, 24000, 2, 48000, 2);
        short[] upSamples = PcmConvert.BytesToPcm16(up);
        Assert.Equal(16, upSamples.Length); // 4 帧 → 8 帧 × 2 声道
        Assert.Equal(1000, upSamples[0]);
        Assert.Equal(-1000, upSamples[1]);
        Assert.Equal(1500, upSamples[2]);   // 插值中点
        Assert.Equal(-1500, upSamples[3]);
    }

    [Fact]
    public void PcmChunker_SplitsInto20msBlocks_AndCarriesRemainder()
    {
        var chunker = new PcmChunker(48000, 2, 20);
        Assert.Equal(960, chunker.ChunkFrames);
        Assert.Equal(3840, chunker.ChunkBytes);

        // 先喂 1000 字节，再喂 3000 字节：合计 4000 → 1 块（3840） + 残留 160
        var chunks1 = chunker.Append(new byte[1000]);
        Assert.Empty(chunks1);
        Assert.Equal(1000, chunker.PendingBytes);

        var chunks2 = chunker.Append(new byte[3000]);
        Assert.Single(chunks2);
        Assert.Equal(3840, chunks2[0].Length);
        Assert.Equal(160, chunker.PendingBytes);

        // 再喂 3680 → 正好凑 1 块
        var chunks3 = chunker.Append(new byte[3680]);
        Assert.Single(chunks3);
        Assert.Equal(0, chunker.PendingBytes);

        // Flush 残留
        var leftover = chunker.Append(new byte[100]);
        Assert.Empty(leftover);
        byte[] flushed = chunker.Flush();
        Assert.Equal(100, flushed.Length);
        Assert.Equal(0, chunker.PendingBytes);
    }

    [Fact]
    public void PcmChunker_44100Mono_ChunkIs1764Bytes_And48000Mono_Is1920Bytes()
    {
        Assert.Equal(1764, new PcmChunker(44100, 1, 20).ChunkBytes);
        Assert.Equal(1920, new PcmChunker(48000, 1, 20).ChunkBytes);
        Assert.Equal(640, new PcmChunker(16000, 1, 20).ChunkBytes);
        Assert.Equal(882, new PcmChunker(44100, 2, 20).ChunkFrames);
        Assert.Equal(3528, new PcmChunker(44100, 2, 20).ChunkBytes);
    }

    [Fact]
    public void ComputeRms_MatchesKnownLevels()
    {
        Assert.Equal(0, PcmConvert.ComputeRms(new short[100]));
        Assert.Equal(0.5, PcmConvert.ComputeRms(Enumerable.Repeat((short)16384, 100).ToArray()), 3);

        byte[] bytes = PcmConvert.Pcm16ToBytes(Enumerable.Repeat((short)(-16384), 50).ToArray());
        Assert.Equal(0.5, PcmConvert.ComputeRms(bytes), 3);

        float[] floats = { 1f, -1f, 1f, -1f };
        Assert.Equal(1.0, PcmConvert.ComputeRms(floats), 4);
    }
}

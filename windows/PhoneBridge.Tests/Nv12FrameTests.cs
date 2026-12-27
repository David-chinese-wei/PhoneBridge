using System.Buffers.Binary;
using PhoneBridge.Video;
using Xunit;

namespace PhoneBridge.Tests;

public class Nv12FrameTests
{
    [Fact]
    public void Protocol_Header_IsLittleEndianPbf1()
    {
        byte[] nv12 = new byte[Nv12FrameProtocol.FrameBytes];
        byte[] packet = Nv12FrameProtocol.BuildPacket(nv12);

        Assert.Equal(Nv12FrameProtocol.HeaderSize + Nv12FrameProtocol.FrameBytes, packet.Length);
        Assert.Equal((byte)'P', packet[0]);
        Assert.Equal((byte)'B', packet[1]);
        Assert.Equal((byte)'F', packet[2]);
        Assert.Equal((byte)'1', packet[3]);
        Assert.Equal(1280u, BinaryPrimitives.ReadUInt32LittleEndian(packet.AsSpan(4)));
        Assert.Equal(720u, BinaryPrimitives.ReadUInt32LittleEndian(packet.AsSpan(8)));
        Assert.Equal((uint)(1280 * 720 * 3 / 2), BinaryPrimitives.ReadUInt32LittleEndian(packet.AsSpan(12)));
    }

    [Fact]
    public void Protocol_RejectsShortNv12()
    {
        Assert.Throws<ArgumentException>(() => Nv12FrameProtocol.BuildPacket(new byte[10]));
    }

    [Fact]
    public void Converter_RejectsShortSourceAndDestination()
    {
        Assert.Throws<ArgumentException>(() => Nv12FrameConverter.FitBgra32(new byte[100], 10, 10, new byte[Nv12FrameConverter.FrameBytes]));
        Assert.Throws<ArgumentException>(() => Nv12FrameConverter.FitBgra32(new byte[400], 10, 10, new byte[100]));
        Assert.Throws<ArgumentOutOfRangeException>(() => Nv12FrameConverter.FitBgra32(new byte[0], 0, 10, new byte[Nv12FrameConverter.FrameBytes]));
    }

    [Fact]
    public void Converter_ExactFrame_RedBgra_MapsToExpectedYuv()
    {
        const int w = 1280, h = 720;
        byte[] bgra = new byte[w * h * 4];
        for (int i = 0; i < bgra.Length; i += 4)
        {
            bgra[i] = 0;        // B
            bgra[i + 1] = 0;    // G
            bgra[i + 2] = 255;  // R
            bgra[i + 3] = 0;    // A 必须被忽略
        }

        byte[] dst = Nv12FrameConverter.FitBgra32(bgra, w, h);

        Assert.Equal(Nv12FrameConverter.FrameBytes, dst.Length);
        // Y = ((66*255 + 128) >> 8) + 16 = 82；U = ((-38*255 + 128) >> 8) + 128 = 90；V = ((112*255 + 128) >> 8) + 128 = 240
        Assert.Equal(82, dst[0]);
        Assert.Equal(82, dst[w * h - 1]);
        Assert.Equal(90, dst[w * h]);
        Assert.Equal(240, dst[w * h + 1]);
        Assert.Equal(90, dst[Nv12FrameConverter.FrameBytes - 2]);
        Assert.Equal(240, dst[Nv12FrameConverter.FrameBytes - 1]);
    }

    [Fact]
    public void Converter_4by3_LetterboxesWithBlackBars()
    {
        const int w = 640, h = 480;
        byte[] bgra = new byte[w * h * 4];
        for (int i = 0; i < bgra.Length; i += 4)
        {
            bgra[i] = 255;      // B
            bgra[i + 1] = 0;
            bgra[i + 2] = 0;
            bgra[i + 3] = 255;
        }

        byte[] dst = Nv12FrameConverter.FitBgra32(bgra, w, h);
        int yPlane = Nv12FrameConverter.Width * Nv12FrameConverter.Height;

        // 640x480 → 960x720，左右各 160 像素黑边（Y=16 / UV=128）
        Assert.Equal(16, dst[0]);
        Assert.Equal(16, dst[159]);
        Assert.NotEqual(16, dst[160]);
        Assert.Equal(16, dst[Nv12FrameConverter.Width - 1]);
        Assert.Equal(16, dst[Nv12FrameConverter.Width + 159]);
        Assert.NotEqual(16, dst[Nv12FrameConverter.Width + 160]);
        Assert.NotEqual(16, dst[Nv12FrameConverter.Width + 160 + 960 - 1]);
        Assert.Equal(16, dst[Nv12FrameConverter.Width + 160 + 960]);

        // 黑边处为中性色度
        Assert.Equal(128, dst[yPlane]);
        Assert.Equal(128, dst[yPlane + 159]);
        Assert.NotEqual(128, dst[yPlane + 160]); // U 通道（蓝色源）
        Assert.NotEqual(128, dst[yPlane + 161]); // V 通道
    }

    [Fact]
    public void Converter_Portrait_IsCenteredAndFitsWithinFrame()
    {
        const int w = 720, h = 1280;
        byte[] bgra = new byte[w * h * 4];
        for (int i = 0; i < bgra.Length; i += 4)
        {
            bgra[i] = 0;
            bgra[i + 1] = 255; // G
            bgra[i + 2] = 0;
            bgra[i + 3] = 255;
        }

        byte[] dst = Nv12FrameConverter.FitBgra32(bgra, w, h);
        int yPlane = Nv12FrameConverter.Width * Nv12FrameConverter.Height;

        // 竖屏 → 高 720、宽约 404，左右居中（ox=438），上下无黑边
        Assert.Equal(16, dst[438 - 1]);
        Assert.NotEqual(16, dst[438]);
        Assert.NotEqual(16, dst[438 + 403]);
        Assert.Equal(16, dst[438 + 404]);
        Assert.NotEqual(16, dst[1 * Nv12FrameConverter.Width + 438]);
        Assert.Equal(128, dst[yPlane + 437]);
    }

    [Fact]
    public void Converter_ChromaMap_SamplesTheSameLocationAsLuma()
    {
        // 左半灰、右半红：色度必须从右半（对应亮度的位置）采样；若色度采样偏移，右半会变成中性灰。
        const int w = 1280, h = 720;
        byte[] bgra = new byte[w * h * 4];
        for (int y = 0; y < h; y++)
        {
            for (int x = 0; x < w; x++)
            {
                int i = (y * w + x) * 4;
                if (x < 640)
                {
                    bgra[i] = bgra[i + 1] = bgra[i + 2] = 128;
                }
                else
                {
                    bgra[i] = 0;
                    bgra[i + 1] = 0;
                    bgra[i + 2] = 255;
                }

                bgra[i + 3] = 255;
            }
        }

        byte[] dst = Nv12FrameConverter.FitBgra32(bgra, w, h);
        int uv = w * h;
        int firstRightBlock = 640 / 2; // 目标块 320 覆盖 x=640,641

        Assert.Equal(128, dst[uv + (firstRightBlock - 1) * 2]);  // 左半灰 → 中性
        Assert.Equal(90, dst[uv + firstRightBlock * 2]);         // 右半红 → U=90
        Assert.Equal(240, dst[uv + firstRightBlock * 2 + 1]);    // V=240
        Assert.Equal(240, dst[uv + (w / 2 - 1) * 2 + 1]);
    }

    [Fact]
    public void Converter_NullLikeAllZero_IsBlackNotCrash()
    {
        byte[] dst = Nv12FrameConverter.FitBgra32(new byte[32 * 24 * 4], 32, 24);
        Assert.Equal(16, dst[0]);
        Assert.Equal(128, dst[Nv12FrameConverter.Width * Nv12FrameConverter.Height]);
    }
}

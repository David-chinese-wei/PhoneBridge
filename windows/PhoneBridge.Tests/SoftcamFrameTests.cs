using PhoneBridge.Video;
using Xunit;

namespace PhoneBridge.Tests;

public class SoftcamFrameTests
{
    [Theory]
    [InlineData(0, 0)]
    [InlineData(1, 4)]
    [InlineData(3, 4)]
    [InlineData(4, 4)]
    [InlineData(5, 8)]
    [InlineData(640, 640)]
    [InlineData(641, 644)]
    [InlineData(1280, 1280)]
    [InlineData(1920, 1920)]
    public void AlignTo4_RoundsUpToMultipleOfFour(int value, int expected)
    {
        Assert.Equal(expected, SoftcamFramePacker.AlignTo4(value));
        Assert.Equal(0, SoftcamFramePacker.PaddedWidth(expected) % 4);
        Assert.Equal(0, SoftcamFramePacker.PaddedHeight(expected) % 4);
    }

    [Theory]
    [InlineData(1280, 3840)]
    [InlineData(1920, 5760)]
    [InlineData(640, 1920)]
    [InlineData(1279, 3840)] // 对齐到 1280
    [InlineData(641, 1932)]  // 对齐到 644 → 644*3=1932
    [InlineData(1, 12)]      // 对齐到 4 → 4*3=12
    [InlineData(2, 12)]
    [InlineData(5, 24)]      // 对齐到 8 → 8*3=24
    public void StrideForWidth_MatchesProtocolFormula(int width, int expectedStride)
    {
        int stride = SoftcamFramePacker.StrideForWidth(width);
        Assert.Equal(expectedStride, stride);
        Assert.Equal(0, stride % 4);
        int padded = SoftcamFramePacker.PaddedWidth(width);
        Assert.Equal((padded * 3 + 3) & ~3, stride);
    }

    [Fact]
    public void BufferSize_IsStrideTimesPaddedHeight()
    {
        Assert.Equal(3840 * 720, SoftcamFramePacker.BufferSize(1280, 720));
        // 宽 2 高 2 → 对齐为 4×4，stride 12 → 48 字节
        Assert.Equal(48, SoftcamFramePacker.BufferSize(2, 2));
        // 高非 4 倍数：高 5 → 对齐为 8
        Assert.Equal(3840 * 8, SoftcamFramePacker.BufferSize(1280, 5));
    }

    [Fact]
    public void PackFromBgra32_ConvertsToBgr_AndBlackPadsRightAndBottom()
    {
        // 2×2 源，BGRA 像素：p(x,y) = (B=10*x+y, G=20+x, R=30+y, A=255)
        int w = 2, h = 2;
        var bgra = new byte[w * h * 4];
        for (int y = 0; y < h; y++)
        {
            for (int x = 0; x < w; x++)
            {
                int i = (y * w + x) * 4;
                bgra[i] = (byte)(10 * x + y);   // B
                bgra[i + 1] = (byte)(20 + x);   // G
                bgra[i + 2] = (byte)(30 + y);   // R
                bgra[i + 3] = 255;              // A
            }
        }

        byte[] packed = SoftcamFramePacker.PackFromBgra32(bgra, w, h);

        // 输出 4×4 对齐，stride = 12，总长 48
        Assert.Equal(48, packed.Length);

        // (0,0) = BGR(0,20,30)
        Assert.Equal(0, packed[0]);
        Assert.Equal(20, packed[1]);
        Assert.Equal(30, packed[2]);
        // (1,0) = BGR(10,21,30)
        Assert.Equal(10, packed[3]);
        Assert.Equal(21, packed[4]);
        Assert.Equal(30, packed[5]);
        // 第 2 行第 1 列 (0,1)：stride 12 偏移，BGR(1,20,31)
        Assert.Equal(1, packed[12]);
        Assert.Equal(20, packed[13]);
        Assert.Equal(31, packed[14]);
        // (1,1) = BGR(11,21,31)
        Assert.Equal(11, packed[15]);
        Assert.Equal(21, packed[16]);
        Assert.Equal(31, packed[17]);

        // 右侧填充（x=2,3）保持黑色 0
        for (int y = 0; y < h; y++)
        {
            for (int x = w; x < 4; x++)
            {
                int d = y * 12 + x * 3;
                Assert.Equal(0, packed[d]);
                Assert.Equal(0, packed[d + 1]);
                Assert.Equal(0, packed[d + 2]);
            }
        }

        // 底部填充（y=2,3）整行使 stride 全为 0
        for (int i = 2 * 12; i < 48; i++)
        {
            Assert.Equal(0, packed[i]);
        }
    }

    [Fact]
    public void PackFromBgra32_ClearsPreExistingGarbageInPadding()
    {
        var bgra = new byte[4];
        bgra[0] = 1; bgra[1] = 2; bgra[2] = 3; bgra[3] = 255;

        var dest = Enumerable.Repeat((byte)0xEE, 48).ToArray();
        SoftcamFramePacker.PackFromBgra32(bgra, 1, 1, dest);

        Assert.Equal(1, dest[0]);
        Assert.Equal(2, dest[1]);
        Assert.Equal(3, dest[2]);
        for (int i = 3; i < 48; i++)
        {
            Assert.Equal(0, dest[i]);
        }
    }

    [Fact]
    public void PackFromBgr24_HandlesPaddingAndSourceStride()
    {
        // 源 2×2 BGR24，源 stride 加 2 字节垃圾尾部（8）
        int srcStride = 8;
        var src = new byte[srcStride * 2];
        Array.Fill(src, (byte)0xEE);
        // (0,0) BGR(1,2,3)，(1,0) BGR(4,5,6)，(0,1) BGR(7,8,9)，(1,1) BGR(10,11,12)
        byte[] pixels = { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12 };
        Buffer.BlockCopy(pixels, 0, src, 0, 6);
        Buffer.BlockCopy(pixels, 6, src, srcStride, 6);

        byte[] dest = new byte[48];
        SoftcamFramePacker.PackFromBgr24(src, 2, 2, dest, srcStride);

        Assert.Equal(new byte[] { 1, 2, 3, 4, 5, 6 }, dest[0..6]);
        Assert.Equal(new byte[] { 7, 8, 9, 10, 11, 12 }, dest[12..18]);
        for (int i = 6; i < 12; i++) Assert.Equal(0, dest[i]);
        for (int i = 18; i < 24; i++) Assert.Equal(0, dest[i]);
        for (int i = 24; i < 48; i++) Assert.Equal(0, dest[i]);
    }

    [Fact]
    public void Pack_ThrowsWhenBuffersTooSmall()
    {
        var bgra = new byte[2 * 2 * 4];
        var tooSmall = new byte[47];
        Assert.Throws<ArgumentException>(() => SoftcamFramePacker.PackFromBgra32(bgra, 2, 2, tooSmall));

        var bgr = new byte[2 * 2 * 3];
        Assert.Throws<ArgumentException>(() => SoftcamFramePacker.PackFromBgr24(bgr, 2, 2, new byte[47]));

        Assert.Throws<ArgumentException>(() => SoftcamFramePacker.PackFromBgra32(new byte[4], 2, 2, new byte[48]));
    }

    [Fact]
    public void PackFromBgra32_Full720p_SizeMatchesStrideTimesHeight()
    {
        int w = 1280, h = 720;
        var bgra = new byte[w * h * 4];
        byte[] packed = SoftcamFramePacker.PackFromBgra32(bgra, w, h);
        Assert.Equal(3840 * 720, packed.Length);
        Assert.Equal(0, packed.Length % 4);
    }

    /// <summary>构造 2×3 源图，每像素用唯一 R 值标记位置：R = y*10 + x。</summary>
    private static byte[] MakeLabeledBgra(int w, int h)
    {
        var bgra = new byte[w * h * 4];
        for (int y = 0; y < h; y++)
        {
            for (int x = 0; x < w; x++)
            {
                int i = (y * w + x) * 4;
                bgra[i] = 0;
                bgra[i + 1] = 0;
                bgra[i + 2] = (byte)(y * 10 + x); // R 作为标签
                bgra[i + 3] = 255;
            }
        }

        return bgra;
    }

    private static int LabelAt(byte[] bgra, int w, int x, int y) => bgra[(y * w + x) * 4 + 2];

    [Fact]
    public void TransformBgra32_Rotation90Clockwise_MapsCornersCorrectly()
    {
        // 源 2 宽 × 3 高：   (0,0)=0  (1,0)=1
        //                   (0,1)=10 (1,1)=11
        //                   (0,2)=20 (1,2)=21
        // 顺时针 90 → 输出 3 宽 × 2 高：
        //  (0,0)=20 (1,0)=10 (2,0)=0
        //  (0,1)=21 (1,1)=11 (2,1)=1
        int w = 2, h = 3;
        byte[] src = MakeLabeledBgra(w, h);
        byte[] dst = JpegFrameDecoder.TransformBgra32(src, w, h, 90, false, out int outW, out int outH);

        Assert.Equal(3, outW);
        Assert.Equal(2, outH);
        Assert.Equal(20, LabelAt(dst, outW, 0, 0));
        Assert.Equal(10, LabelAt(dst, outW, 1, 0));
        Assert.Equal(0, LabelAt(dst, outW, 2, 0));
        Assert.Equal(21, LabelAt(dst, outW, 0, 1));
        Assert.Equal(11, LabelAt(dst, outW, 1, 1));
        Assert.Equal(1, LabelAt(dst, outW, 2, 1));
    }

    [Fact]
    public void TransformBgra32_Rotation180_And270_MapsCornersCorrectly()
    {
        int w = 2, h = 3;
        byte[] src = MakeLabeledBgra(w, h);

        byte[] rot180 = JpegFrameDecoder.TransformBgra32(src, w, h, 180, false, out int w180, out int h180);
        Assert.Equal(2, w180);
        Assert.Equal(3, h180);
        Assert.Equal(21, LabelAt(rot180, w180, 0, 0));
        Assert.Equal(20, LabelAt(rot180, w180, 1, 0));
        Assert.Equal(0, LabelAt(rot180, w180, 1, 2));
        Assert.Equal(1, LabelAt(rot180, w180, 0, 2));

        byte[] rot270 = JpegFrameDecoder.TransformBgra32(src, w, h, 270, false, out int w270, out int h270);
        Assert.Equal(3, w270);
        Assert.Equal(2, h270);
        // 270 顺时针（= 90 逆时针）：
        //  (0,0)=1  (1,0)=11 (2,0)=21
        //  (0,1)=0  (1,1)=10 (2,1)=20
        Assert.Equal(1, LabelAt(rot270, w270, 0, 0));
        Assert.Equal(11, LabelAt(rot270, w270, 1, 0));
        Assert.Equal(21, LabelAt(rot270, w270, 2, 0));
        Assert.Equal(0, LabelAt(rot270, w270, 0, 1));
        Assert.Equal(10, LabelAt(rot270, w270, 1, 1));
        Assert.Equal(20, LabelAt(rot270, w270, 2, 1));
    }

    [Fact]
    public void TransformBgra32_MirrorAndCombinedRotation_MapsCornersCorrectly()
    {
        int w = 2, h = 2;
        byte[] src = MakeLabeledBgra(w, h); // (0,0)=0 (1,0)=1 (0,1)=10 (1,1)=11

        // 仅镜像：水平翻转
        byte[] mirrored = JpegFrameDecoder.TransformBgra32(src, w, h, 0, true, out int mw, out int mh);
        Assert.Equal(2, mw);
        Assert.Equal(2, mh);
        Assert.Equal(1, LabelAt(mirrored, mw, 0, 0));
        Assert.Equal(0, LabelAt(mirrored, mw, 1, 0));
        Assert.Equal(11, LabelAt(mirrored, mw, 0, 1));
        Assert.Equal(10, LabelAt(mirrored, mw, 1, 1));

        // 顺时针 90 后镜像（显示方向上的水平翻转）：
        // 90 后: (0,0)=10 (1,0)=0 / (0,1)=11 (1,1)=1
        // 镜像:  (0,0)=0  (1,0)=10 / (0,1)=1  (1,1)=11
        byte[] rotMirror = JpegFrameDecoder.TransformBgra32(src, w, h, 90, true, out int rw, out int rh);
        Assert.Equal(2, rw);
        Assert.Equal(2, rh);
        Assert.Equal(0, LabelAt(rotMirror, rw, 0, 0));
        Assert.Equal(10, LabelAt(rotMirror, rw, 1, 0));
        Assert.Equal(1, LabelAt(rotMirror, rw, 0, 1));
        Assert.Equal(11, LabelAt(rotMirror, rw, 1, 1));

        // rotation 0 + 无镜像：原样复制
        byte[] same = JpegFrameDecoder.TransformBgra32(src, w, h, 0, false, out _, out _);
        Assert.Equal(src, same);
    }

    [Fact]
    public void TransformBgra32_RotationTwice90_Equals180_And280NormalizesTo270()
    {
        int w = 3, h = 2;
        byte[] src = MakeLabeledBgra(w, h);
        byte[] once = JpegFrameDecoder.TransformBgra32(src, w, h, 90, false, out int w1, out int h1);
        byte[] twice = JpegFrameDecoder.TransformBgra32(once, w1, h1, 90, false, out int w2, out int h2);
        byte[] direct180 = JpegFrameDecoder.TransformBgra32(src, w, h, 180, false, out int w3, out int h3);
        Assert.Equal(w3, w2);
        Assert.Equal(h3, h2);
        Assert.Equal(direct180, twice);

        Assert.Equal(270, JpegFrameDecoder.NormalizeRotation(-90));
        Assert.Equal(0, JpegFrameDecoder.NormalizeRotation(360));
        Assert.Equal(0, JpegFrameDecoder.NormalizeRotation(45));
    }
}

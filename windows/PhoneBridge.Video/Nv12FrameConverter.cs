using System.Buffers.Binary;

namespace PhoneBridge.Video;

/// <summary>
/// PhoneBridge 虚拟摄像头帧格式（PBF1）：供 Windows 11 媒体源 DLL 与 Windows 端帧服务共用。
/// 16 字节头："PBF1" + uint32 LE width + uint32 LE height + uint32 LE payloadBytes，随后是 NV12 数据。
/// 注意字段为小端序（DLL 用 memcpy 直接读取本机字节序）。
/// </summary>
public static class Nv12FrameProtocol
{
    public const int Port = 47812;
    public const int Width = 1280;
    public const int Height = 720;
    public const int HeaderSize = 16;
    public const int FrameBytes = Width * Height * 3 / 2;

    public static void WriteHeader(Span<byte> header, int width = Width, int height = Height)
    {
        if (header.Length < HeaderSize)
        {
            throw new ArgumentException("header 至少 16 字节", nameof(header));
        }

        header[0] = (byte)'P';
        header[1] = (byte)'B';
        header[2] = (byte)'F';
        header[3] = (byte)'1';
        BinaryPrimitives.WriteUInt32LittleEndian(header.Slice(4, 4), (uint)width);
        BinaryPrimitives.WriteUInt32LittleEndian(header.Slice(8, 4), (uint)height);
        BinaryPrimitives.WriteUInt32LittleEndian(header.Slice(12, 4), (uint)(width * height * 3 / 2));
    }

    public static byte[] BuildPacket(ReadOnlySpan<byte> nv12, int width = Width, int height = Height)
    {
        int payload = width * height * 3 / 2;
        if (nv12.Length < payload)
        {
            throw new ArgumentException($"NV12 数据不足：{nv12.Length} < {payload}", nameof(nv12));
        }

        byte[] packet = new byte[HeaderSize + payload];
        WriteHeader(packet.AsSpan(0, HeaderSize), width, height);
        nv12.Slice(0, payload).CopyTo(packet.AsSpan(HeaderSize));
        return packet;
    }
}

/// <summary>
/// 把解码后的 BGRA32 帧等比缩放并居中补黑边，输出 1280x720 NV12（BT.601 limited range），
/// 供 Windows 11 Media Foundation 虚拟摄像头媒体源消费。
/// </summary>
public static class Nv12FrameConverter
{
    public const int Width = Nv12FrameProtocol.Width;
    public const int Height = Nv12FrameProtocol.Height;
    public const int FrameBytes = Nv12FrameProtocol.FrameBytes;

    /// <summary>返回新分配的 1280x720 NV12 帧（长度 1,382,400）。</summary>
    public static byte[] FitBgra32(ReadOnlySpan<byte> bgra, int width, int height)
    {
        byte[] dst = new byte[FrameBytes];
        FitBgra32(bgra, width, height, dst);
        return dst;
    }

    /// <summary>写入调用方的 1280x720 NV12 缓冲区（长度至少 FrameBytes）。</summary>
    public static void FitBgra32(ReadOnlySpan<byte> bgra, int width, int height, Span<byte> dst)
    {
        if (width <= 0 || height <= 0)
        {
            throw new ArgumentOutOfRangeException(nameof(width), "源帧尺寸必须大于 0");
        }

        if (bgra.Length < checked(width * height * 4))
        {
            throw new ArgumentException($"BGRA32 数据不足：{bgra.Length} < {width * height * 4}", nameof(bgra));
        }

        if (dst.Length < FrameBytes)
        {
            throw new ArgumentException($"目标缓冲区不足：{dst.Length} < {FrameBytes}", nameof(dst));
        }

        int yPlaneSize = Width * Height;
        dst.Slice(0, yPlaneSize).Fill(16);          // 黑边：Y=16（limited range 黑）
        dst.Slice(yPlaneSize, FrameBytes - yPlaneSize).Fill(128); // 黑边：U=V=128

        // 常见路径：手机默认 1280x720，无需缩放。用直接拷贝/2x2 平均的快速路径，
        // 避免 30fps 时每帧几十 ms 的双线性缩放把 4 核 CPU 吃满（曾导致 RTT 飙升/视频 0fps）。
        if (width == Width && height == Height)
        {
            ConvertExact1280x720(bgra, dst);
            return;
        }

        double scale = Math.Min((double)Width / width, (double)Height / height);
        int outW = Math.Max(2, Math.Min(Width, (int)Math.Round(width * scale)));
        int outH = Math.Max(2, Math.Min(Height, (int)Math.Round(height * scale)));
        outW &= ~1;
        outH &= ~1;
        int ox = ((Width - outW) / 2) & ~1;
        int oy = ((Height - outH) / 2) & ~1;

        // 亮度采样映射（像素中心，256 为权重单位）
        var lx0 = new int[outW];
        var lx1 = new int[outW];
        var lwx = new int[outW];
        BuildLumaMap(width, outW, lx0, lx1, lwx);

        var cx0 = new int[(outW + 1) / 2];
        var cx1 = new int[(outW + 1) / 2];
        var cwx = new int[(outW + 1) / 2];
        BuildChromaMap(width, outW, cx0, cx1, cwx);

        for (int y = 0; y < outH; y++)
        {
            int fy = (int)(((long)(2 * y + 1) * height * 256 / (2 * outH)) - 128);
            if (fy < 0) fy = 0;
            int maxFy = (height - 1) * 256;
            if (fy > maxFy) fy = maxFy;
            int y0 = fy >> 8;
            int wy = fy & 255;
            int y1 = Math.Min(y0 + 1, height - 1);

            int row0 = y0 * width * 4;
            int row1 = y1 * width * 4;
            int dstRow = (oy + y) * Width + ox;

            for (int x = 0; x < outW; x++)
            {
                int xa = lx0[x] * 4;
                int xb = lx1[x] * 4;
                int wx = lwx[x];

                int a = row0 + xa, b = row0 + xb, c = row1 + xa, d = row1 + xb;

                int b0 = bgra[a] * (256 - wx) + bgra[b] * wx;
                int g0 = bgra[a + 1] * (256 - wx) + bgra[b + 1] * wx;
                int r0 = bgra[a + 2] * (256 - wx) + bgra[b + 2] * wx;
                int b1 = bgra[c] * (256 - wx) + bgra[d] * wx;
                int g1 = bgra[c + 1] * (256 - wx) + bgra[d + 1] * wx;
                int r1 = bgra[c + 2] * (256 - wx) + bgra[d + 2] * wx;

                int bb = (b0 * (256 - wy) + b1 * wy + 32768) >> 16;
                int gg = (g0 * (256 - wy) + g1 * wy + 32768) >> 16;
                int rr = (r0 * (256 - wy) + r1 * wy + 32768) >> 16;

                int yy = ((66 * rr + 129 * gg + 25 * bb + 128) >> 8) + 16;
                dst[dstRow + x] = (byte)(yy < 0 ? 0 : yy > 255 ? 255 : yy);
            }

            if ((y & 1) == 0)
            {
                // 色度：在 2x2 目标块中心取一个双线性样本。
                int cfy = (int)(((long)(y + 1) * height * 256 / outH) - 128);
                if (cfy < 0) cfy = 0;
                if (cfy > maxFy) cfy = maxFy;
                int cy0 = cfy >> 8;
                int cwy = cfy & 255;
                int cy1 = Math.Min(cy0 + 1, height - 1);
                int crow0 = cy0 * width * 4;
                int crow1 = cy1 * width * 4;
                int uvRow = yPlaneSize + ((oy + y) >> 1) * Width + ox;

                for (int x = 0; x < outW; x += 2)
                {
                    int ci = x >> 1;
                    int xa = cx0[ci] * 4;
                    int xb = cx1[ci] * 4;
                    int wcx = cwx[ci];

                    int a = crow0 + xa, b = crow0 + xb, c = crow1 + xa, d = crow1 + xb;

                    int b0 = bgra[a] * (256 - wcx) + bgra[b] * wcx;
                    int g0 = bgra[a + 1] * (256 - wcx) + bgra[b + 1] * wcx;
                    int r0 = bgra[a + 2] * (256 - wcx) + bgra[b + 2] * wcx;
                    int b1 = bgra[c] * (256 - wcx) + bgra[d] * wcx;
                    int g1 = bgra[c + 1] * (256 - wcx) + bgra[d + 1] * wcx;
                    int r1 = bgra[c + 2] * (256 - wcx) + bgra[d + 2] * wcx;

                    int bb = (b0 * (256 - cwy) + b1 * cwy + 32768) >> 16;
                    int gg = (g0 * (256 - cwy) + g1 * cwy + 32768) >> 16;
                    int rr = (r0 * (256 - cwy) + r1 * cwy + 32768) >> 16;

                    int uu = ((-38 * rr - 74 * gg + 112 * bb + 128) >> 8) + 128;
                    int vv = ((112 * rr - 94 * gg - 18 * bb + 128) >> 8) + 128;
                    dst[uvRow + x] = (byte)(uu < 0 ? 0 : uu > 255 ? 255 : uu);
                    dst[uvRow + x + 1] = (byte)(vv < 0 ? 0 : vv > 255 ? 255 : vv);
                }
            }
        }
    }

    private static void BuildLumaMap(int srcW, int outW, int[] x0, int[] x1, int[] wx)
    {
        int max = (srcW - 1) * 256;
        for (int x = 0; x < outW; x++)
        {
            int f = (int)((long)(2 * x + 1) * srcW * 256 / (2 * outW)) - 128;
            if (f < 0) f = 0;
            if (f > max) f = max;
            int i0 = f >> 8;
            x0[x] = i0;
            x1[x] = Math.Min(i0 + 1, srcW - 1);
            wx[x] = f & 255;
        }
    }

    private static void BuildChromaMap(int srcW, int outW, int[] x0, int[] x1, int[] wx)
    {
        int max = (srcW - 1) * 256;
        int n = (outW + 1) / 2;
        for (int i = 0; i < n; i++)
        {
            // i 是 2x2 目标块索引，块中心在目标像素坐标 2i+0.5（像素中心坐标系）。
            // 之前误用 (i+1) 作像素下标，导致色度从图像左半边采样（画面被“去饱和”成黑白）。
            int f = (int)((long)(2 * i + 1) * srcW * 256 / outW) - 128;
            if (f < 0) f = 0;
            if (f > max) f = max;
            int i0 = f >> 8;
            x0[i] = i0;
            x1[i] = Math.Min(i0 + 1, srcW - 1);
            wx[i] = f & 255;
        }
    }

    /// <summary>1280x720 源的无缩放快速转换：逐像素 Y + 2x2 平均色度。</summary>
    private static void ConvertExact1280x720(ReadOnlySpan<byte> bgra, Span<byte> dst)
    {
        const int w = Width;
        const int h = Height;
        int yPlaneSize = w * h;
        Span<byte> yPlane = dst.Slice(0, yPlaneSize);
        Span<byte> uvPlane = dst.Slice(yPlaneSize, yPlaneSize / 2);

        for (int y = 0; y < h; y++)
        {
            int srcRow = y * w * 4;
            int yRow = y * w;
            for (int x = 0; x < w; x++)
            {
                int i = srcRow + (x << 2);
                int b = bgra[i];
                int g = bgra[i + 1];
                int r = bgra[i + 2];
                yPlane[yRow + x] = (byte)(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
            }
        }

        for (int y = 0; y < h; y += 2)
        {
            int uvRow = (y >> 1) * w;
            int row0 = y * w * 4;
            int row1 = row0 + w * 4;
            for (int x = 0; x < w; x += 2)
            {
                int i00 = row0 + (x << 2);
                int i01 = i00 + 4;
                int i10 = row1 + (x << 2);
                int i11 = i10 + 4;
                int b = (bgra[i00] + bgra[i01] + bgra[i10] + bgra[i11] + 2) >> 2;
                int g = (bgra[i00 + 1] + bgra[i01 + 1] + bgra[i10 + 1] + bgra[i11 + 1] + 2) >> 2;
                int r = (bgra[i00 + 2] + bgra[i01 + 2] + bgra[i10 + 2] + bgra[i11 + 2] + 2) >> 2;
                uvPlane[uvRow + x] = (byte)(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                uvPlane[uvRow + x + 1] = (byte)(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
            }
        }
    }
}

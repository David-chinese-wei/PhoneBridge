namespace PhoneBridge.Video;

/// <summary>
/// softcam 虚拟摄像头帧布局工具（纯 C#，可单元测试）。
/// softcam 要求帧为 BGR24、top-down，行步长 stride = ((width*3 + 3) &amp; ~3)，宽高必须是 4 的倍数。
/// 若输入尺寸不是 4 的倍数，则输出尺寸向上对齐到 4 的倍数，右侧/底部用黑色（0）填充，图像保持在左上角。
/// </summary>
public static class SoftcamFramePacker
{
    public static int AlignTo4(int value) => (value + 3) & ~3;

    public static int PaddedWidth(int width) => AlignTo4(width);

    public static int PaddedHeight(int height) => AlignTo4(height);

    /// <summary>BGR24 行步长：((width*3 + 3) &amp; ~3)，width 为对齐后宽度。</summary>
    public static int StrideForWidth(int width)
    {
        int padded = AlignTo4(width);
        return (padded * 3 + 3) & ~3;
    }

    /// <summary>对齐后缓冲字节数：stride × paddedHeight。</summary>
    public static int BufferSize(int width, int height) => StrideForWidth(width) * PaddedHeight(height);

    /// <summary>
    /// 把 BGRA32（top-down，stride = width*4）转换并打包为 softcam 所需的 BGR24 top-down 对齐缓冲。
    /// destination 必须至少为 BufferSize(width, height)；填充区域会被清零（黑色）。
    /// </summary>
    public static void PackFromBgra32(ReadOnlySpan<byte> sourceBgra32, int width, int height, Span<byte> destination)
    {
        if (width <= 0) throw new ArgumentOutOfRangeException(nameof(width));
        if (height <= 0) throw new ArgumentOutOfRangeException(nameof(height));
        int paddedW = PaddedWidth(width);
        int paddedH = PaddedHeight(height);
        int stride = StrideForWidth(width);
        int required = stride * paddedH;
        if (destination.Length < required)
        {
            throw new ArgumentException($"目标缓冲不足：需要 {required} 字节，实际 {destination.Length} 字节", nameof(destination));
        }

        if (sourceBgra32.Length < width * height * 4)
        {
            throw new ArgumentException($"源 BGRA32 缓冲不足：需要 {width * height * 4} 字节，实际 {sourceBgra32.Length} 字节", nameof(sourceBgra32));
        }

        Span<byte> dst = destination.Slice(0, required);
        dst.Clear();

        int copyWidth = Math.Min(width, paddedW);
        for (int y = 0; y < height && y < paddedH; y++)
        {
            int srcRow = y * width * 4;
            int dstRow = y * stride;
            for (int x = 0; x < copyWidth; x++)
            {
                int s = srcRow + x * 4;
                int d = dstRow + x * 3;
                dst[d] = sourceBgra32[s];
                dst[d + 1] = sourceBgra32[s + 1];
                dst[d + 2] = sourceBgra32[s + 2];
            }
        }
    }

    /// <summary>
    /// 把 BGR24（top-down，源行步长 sourceStride，默认 width*3）打包为 softcam 对齐缓冲。
    /// </summary>
    public static void PackFromBgr24(ReadOnlySpan<byte> sourceBgr24, int width, int height, Span<byte> destination, int sourceStride = -1)
    {
        if (width <= 0) throw new ArgumentOutOfRangeException(nameof(width));
        if (height <= 0) throw new ArgumentOutOfRangeException(nameof(height));
        int srcStride = sourceStride > 0 ? sourceStride : width * 3;
        int paddedW = PaddedWidth(width);
        int paddedH = PaddedHeight(height);
        int stride = StrideForWidth(width);
        int required = stride * paddedH;
        if (destination.Length < required)
        {
            throw new ArgumentException($"目标缓冲不足：需要 {required} 字节，实际 {destination.Length} 字节", nameof(destination));
        }

        if (sourceBgr24.Length < srcStride * height)
        {
            throw new ArgumentException($"源 BGR24 缓冲不足：需要 {srcStride * height} 字节，实际 {sourceBgr24.Length} 字节", nameof(sourceBgr24));
        }

        Span<byte> dst = destination.Slice(0, required);
        dst.Clear();

        int copyWidth = Math.Min(width, paddedW);
        int copyBytes = copyWidth * 3;
        for (int y = 0; y < height && y < paddedH; y++)
        {
            sourceBgr24.Slice(y * srcStride, copyBytes).CopyTo(dst.Slice(y * stride, copyBytes));
        }
    }

    /// <summary>把 BGRA32 转换并打包为新的对齐 BGR24 缓冲（返回字节数组，便于测试与 TestHost 使用）。</summary>
    public static byte[] PackFromBgra32(ReadOnlySpan<byte> sourceBgra32, int width, int height)
    {
        var buffer = new byte[BufferSize(width, height)];
        PackFromBgra32(sourceBgra32, width, height, buffer);
        return buffer;
    }
}

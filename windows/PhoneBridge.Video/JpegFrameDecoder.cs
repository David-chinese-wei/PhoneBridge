using System.IO;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace PhoneBridge.Video;

/// <summary>解码/变换后的 BGRA32 帧（top-down，stride = Width*4）。</summary>
public sealed class DecodedFrame
{
    public int Width { get; init; }
    public int Height { get; init; }
    public byte[] Bgra32 { get; init; } = Array.Empty<byte>();
}

/// <summary>
/// MJPEG 帧解码与几何变换：
/// WPF JpegBitmapDecoder → FormatConvertedBitmap(Bgra32) → 像素复制；
/// 支持 rotation（0/90/180/270，顺时针）与 mirror（显示方向上的水平镜像）；
/// 提供预览用 BGRA32 缓冲与 softcam 用 BGR24(stride 4 对齐) 转换。
/// </summary>
public static class JpegFrameDecoder
{
    /// <summary>把 JPEG 字节解码为 BGRA32 原始帧（不旋转/不镜像）。</summary>
    public static bool TryDecode(byte[] jpegBytes, out DecodedFrame frame, out string? error)
    {
        frame = null!;
        error = null;
        if (jpegBytes == null || jpegBytes.Length < 4)
        {
            error = "JPEG 数据为空或过短";
            return false;
        }

        try
        {
            using var stream = new MemoryStream(jpegBytes, writable: false);
            var decoder = new JpegBitmapDecoder(stream, BitmapCreateOptions.PreservePixelFormat | BitmapCreateOptions.IgnoreColorProfile, BitmapCacheOption.OnLoad);
            if (decoder.Frames.Count == 0)
            {
                error = "JPEG 文件中没有图像帧";
                return false;
            }

            BitmapSource source = decoder.Frames[0];
            BitmapSource bgraSource = source.Format == PixelFormats.Bgra32
                ? source
                : new FormatConvertedBitmap(source, PixelFormats.Bgra32, null, 0);
            int width = bgraSource.PixelWidth;
            int height = bgraSource.PixelHeight;
            var pixels = new byte[width * height * 4];
            bgraSource.CopyPixels(pixels, width * 4, 0);
            frame = new DecodedFrame
            {
                Width = width,
                Height = height,
                Bgra32 = pixels,
            };
            return true;
        }
        catch (Exception ex)
        {
            error = ex.Message;
            return false;
        }
    }

    /// <summary>解码并按 STREAM_STATE 的 rotation（顺时针）/mirror 生成可直接显示与送虚拟摄像头的 BGRA32 帧。</summary>
    public static bool TryDecodeToDisplay(byte[] jpegBytes, int rotation, bool mirror, out DecodedFrame frame, out string? error)
    {
        if (!TryDecode(jpegBytes, out DecodedFrame raw, out error))
        {
            frame = null!;
            return false;
        }

        int normalizedRotation = NormalizeRotation(rotation);
        if (normalizedRotation == 0 && !mirror)
        {
            frame = raw;
            return true;
        }

        byte[] transformed = TransformBgra32(raw.Bgra32, raw.Width, raw.Height, normalizedRotation, mirror, out int outWidth, out int outHeight);
        frame = new DecodedFrame
        {
            Width = outWidth,
            Height = outHeight,
            Bgra32 = transformed,
        };
        return true;
    }

    public static int NormalizeRotation(int rotation)
    {
        int r = ((rotation % 360) + 360) % 360;
        return r is 90 or 180 or 270 ? r : 0;
    }

    /// <summary>
    /// BGRA32 变换：先顺时针旋转 rotation（0/90/180/270），再按显示方向做水平镜像（mirror）。
    /// </summary>
    public static byte[] TransformBgra32(byte[] source, int width, int height, int rotation, bool mirror, out int outWidth, out int outHeight)
    {
        int rot = NormalizeRotation(rotation);
        bool swap = rot == 90 || rot == 270;
        int ow = swap ? height : width;
        int oh = swap ? width : height;
        outWidth = ow;
        outHeight = oh;
        byte[] dst = new byte[ow * oh * 4];
        if (rot == 0 && !mirror)
        {
            Buffer.BlockCopy(source, 0, dst, 0, dst.Length);
            return dst;
        }
        return TransformCore(source, dst, width, height, rot, mirror, ow, oh);
    }

    public static byte[] TransformBgra32(ReadOnlySpan<byte> source, int width, int height, int rotation, bool mirror, out int outWidth, out int outHeight)
    {
        if (width <= 0) throw new ArgumentOutOfRangeException(nameof(width));
        if (height <= 0) throw new ArgumentOutOfRangeException(nameof(height));
        if (source.Length < width * height * 4)
        {
            throw new ArgumentException("源 BGRA32 缓冲不足", nameof(source));
        }

        int rot = NormalizeRotation(rotation);
        bool swap = rot == 90 || rot == 270;
        outWidth = swap ? height : width;
        outHeight = swap ? width : height;

        var dst = new byte[outWidth * outHeight * 4];
        if (rot == 0 && !mirror)
        {
            source.Slice(0, dst.Length).CopyTo(dst);
            return dst;
        }

        byte[] srcBytes = source.ToArray();
        return TransformCore(srcBytes, dst, width, height, rot, mirror, outWidth, outHeight);
    }

    private static byte[] TransformCore(byte[] srcBytes, byte[] dst, int width, int height, int rot, bool mirror, int outWidth, int outHeight)
    {
        int ow = outWidth, oh = outHeight;
        int srcStride = width * 4;
        // 预计算源像素行/列偏移并做行级并行：1080p 旋转/镜像由 ~25ms 降到 ~2ms，消除解码后二次瓶颈
        var colByte = new int[outWidth];
        for (int dx = 0; dx < outWidth; dx++)
        {
            int sdx = mirror ? outWidth - 1 - dx : dx;
            colByte[dx] = rot switch
            {
                180 => (width - 1 - sdx) * 4,
                _ => sdx * 4,
            };
        }

        if (rot == 90 || rot == 270)
        {
            // 旋转 90/270：源坐标 sx = dy 或 height-1-dy 与目标 dx 无关，按目标行并行拷贝
            Parallel.For(0, oh, dy =>
            {
                int srcX = rot == 90 ? dy : width - 1 - dy;
                int dstRow = dy * ow * 4;
                for (int dx = 0; dx < ow; dx++)
                {
                    int sdx = mirror ? ow - 1 - dx : dx;
                    int srcY = rot == 90 ? height - 1 - sdx : sdx;
                    int s = srcY * srcStride + srcX * 4;
                    int d = dstRow + dx * 4;
                    dst[d] = srcBytes[s];
                    dst[d + 1] = srcBytes[s + 1];
                    dst[d + 2] = srcBytes[s + 2];
                    dst[d + 3] = srcBytes[s + 3];
                }
            });
        }
        else
        {
            Parallel.For(0, oh, dy =>
            {
                int srcRow = (rot == 180 ? height - 1 - dy : dy) * srcStride;
                int dstRow = dy * ow * 4;
                // 只有「不旋转只镜像以外」的原始方向才能整行原样拷贝。
                // 180° 即使不镜像也需要水平翻转（以前误走 BlockCopy → 只翻转了行序，像素左右没翻）。
                if (!mirror && rot == 0)
                {
                    Buffer.BlockCopy(srcBytes, srcRow, dst, dstRow, ow * 4);
                    return;
                }
                for (int dx = 0; dx < ow; dx++)
                {
                    int s = srcRow + colByte[dx];
                    int d = dstRow + dx * 4;
                    dst[d] = srcBytes[s];
                    dst[d + 1] = srcBytes[s + 1];
                    dst[d + 2] = srcBytes[s + 2];
                    dst[d + 3] = srcBytes[s + 3];
                }
            });
        }

        return dst;
    }

    /// <summary>把 BGRA32 帧转换为 softcam 所需的 BGR24（top-down、4 的倍数填充、stride 对齐）写入目标缓冲。</summary>
    public static void CopyToSoftcamBuffer(ReadOnlySpan<byte> bgra32, int width, int height, Span<byte> destination)
        => SoftcamFramePacker.PackFromBgra32(bgra32, width, height, destination);
}

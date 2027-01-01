using System.IO;
using System.Runtime.InteropServices;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace PhoneBridge.Desktop.Services;

/// <summary>
/// 电脑屏幕截图：GDI BitBlt 抓取主屏像素 → WPF JpegBitmapEncoder 编码为 JPEG。
/// 供手机端「电脑截屏」功能回传并保存到手机相册；全部为真实抓屏，无模拟数据。
/// </summary>
public static class ScreenCapture
{
    private const int SM_CXSCREEN = 0;
    private const int SM_CYSCREEN = 1;
    private const uint SRCCOPY = 0x00CC0020;
    private const uint CAPTUREBLT = 0x40000000;
    private const uint DIB_RGB_COLORS = 0;
    private const int MAX_WIDTH = 2560;

    [DllImport("user32.dll")]
    private static extern IntPtr GetDC(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern int ReleaseDC(IntPtr hWnd, IntPtr hDC);

    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int nIndex);

    [DllImport("gdi32.dll")]
    private static extern IntPtr CreateCompatibleDC(IntPtr hdc);

    [DllImport("gdi32.dll")]
    private static extern IntPtr CreateCompatibleBitmap(IntPtr hdc, int nWidth, int nHeight);

    [DllImport("gdi32.dll")]
    private static extern IntPtr SelectObject(IntPtr hdc, IntPtr hgdiobj);

    [DllImport("gdi32.dll", SetLastError = true)]
    private static extern bool BitBlt(IntPtr hdcDest, int xDest, int yDest, int w, int h, IntPtr hdcSrc, int xSrc, int ySrc, uint rop);

    [DllImport("gdi32.dll")]
    private static extern bool DeleteObject(IntPtr hObject);

    [DllImport("gdi32.dll")]
    private static extern bool DeleteDC(IntPtr hdc);

    [DllImport("gdi32.dll")]
    private static extern int GetDIBits(IntPtr hdc, IntPtr hbm, uint start, uint lines, [Out] byte[] bits, ref BITMAPINFO bmi, uint usage);

    [StructLayout(LayoutKind.Sequential)]
    private struct BITMAPINFOHEADER
    {
        public uint biSize;
        public int biWidth;
        public int biHeight;
        public ushort biPlanes;
        public ushort biBitCount;
        public uint biCompression;
        public uint biSizeImage;
        public int biXPelsPerMeter;
        public int biYPelsPerMeter;
        public uint biClrUsed;
        public uint biClrImportant;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct BITMAPINFO
    {
        public BITMAPINFOHEADER bmiHeader;
        public uint bmiColors;
    }

    /// <summary>截取主屏并编码为 JPEG；失败返回 null 并通过 error 返回原因。</summary>
    public static byte[]? CaptureJpeg(int quality, out int width, out int height, out string error)
    {
        width = 0;
        height = 0;
        error = string.Empty;
        IntPtr screenDc = IntPtr.Zero;
        IntPtr memDc = IntPtr.Zero;
        IntPtr hBitmap = IntPtr.Zero;
        IntPtr oldObj = IntPtr.Zero;
        try
        {
            int w = GetSystemMetrics(SM_CXSCREEN);
            int h = GetSystemMetrics(SM_CYSCREEN);
            if (w <= 0 || h <= 0)
            {
                error = "无法获取屏幕尺寸";
                return null;
            }

            screenDc = GetDC(IntPtr.Zero);
            if (screenDc == IntPtr.Zero)
            {
                error = "无法获取屏幕设备上下文";
                return null;
            }

            memDc = CreateCompatibleDC(screenDc);
            if (memDc == IntPtr.Zero)
            {
                error = "创建内存 DC 失败";
                return null;
            }

            hBitmap = CreateCompatibleBitmap(screenDc, w, h);
            if (hBitmap == IntPtr.Zero)
            {
                error = "创建位图失败";
                return null;
            }

            oldObj = SelectObject(memDc, hBitmap);
            bool ok = BitBlt(memDc, 0, 0, w, h, screenDc, 0, 0, SRCCOPY | CAPTUREBLT);
            if (!ok)
            {
                error = "BitBlt 抓屏失败: " + Marshal.GetLastWin32Error();
                return null;
            }

            // GetDIBits 要求位图未被选入 DC，先恢复旧对象
            SelectObject(memDc, oldObj);
            oldObj = IntPtr.Zero;

            var bmi = new BITMAPINFO();
            bmi.bmiHeader.biSize = (uint)Marshal.SizeOf(typeof(BITMAPINFOHEADER));
            bmi.bmiHeader.biWidth = w;
            bmi.bmiHeader.biHeight = -h; // 负高度 = 自上而下存储
            bmi.bmiHeader.biPlanes = 1;
            bmi.bmiHeader.biBitCount = 32;
            bmi.bmiHeader.biCompression = 0; // BI_RGB
            int stride = w * 4;
            byte[] pixels = new byte[stride * h];
            int lines = GetDIBits(memDc, hBitmap, 0, (uint)h, pixels, ref bmi, DIB_RGB_COLORS);
            if (lines == 0)
            {
                error = "GetDIBits 读取像素失败";
                return null;
            }

            BitmapSource source = BitmapSource.Create(w, h, 96, 96, PixelFormats.Bgra32, null, pixels, stride);
            // 超宽屏限制最大宽度，避免单帧 base64 过大超出协议负载上限
            if (w > MAX_WIDTH)
            {
                double scale = (double)MAX_WIDTH / w;
                int th = Math.Max(1, (int)Math.Round(h * scale));
                var transformed = new TransformedBitmap(source, new ScaleTransform(scale, scale));
                transformed.Freeze();
                source = transformed;
                w = MAX_WIDTH;
                h = th;
            }

            var encoder = new JpegBitmapEncoder { QualityLevel = quality };
            encoder.Frames.Add(BitmapFrame.Create(source));
            using var ms = new MemoryStream();
            encoder.Save(ms);
            byte[] jpeg = ms.ToArray();
            if (jpeg.Length == 0)
            {
                error = "JPEG 编码结果为空";
                return null;
            }

            width = w;
            height = h;
            return jpeg;
        }
        catch (Exception ex)
        {
            error = ex.Message;
            return null;
        }
        finally
        {
            if (oldObj != IntPtr.Zero && memDc != IntPtr.Zero)
            {
                SelectObject(memDc, oldObj);
            }

            if (hBitmap != IntPtr.Zero)
            {
                DeleteObject(hBitmap);
            }

            if (memDc != IntPtr.Zero)
            {
                DeleteDC(memDc);
            }

            if (screenDc != IntPtr.Zero)
            {
                ReleaseDC(IntPtr.Zero, screenDc);
            }
        }
    }
}

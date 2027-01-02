using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace PhoneBridge.Desktop.Services;

/// <summary>
/// 电脑画面实时投屏采集器：GDI BitBlt 抓取主屏像素 → 缩放到 maxWidth → JpegBitmapEncoder 编码。
/// 独立后台线程按目标 fps 循环出帧，帧间隔用 Stopwatch 控制；抓屏/编码与回调同线程串行执行，
/// 因此同一时刻最多只有一帧在处理（上一帧没发出去就不会再抓新帧），绝不堆积。
/// 全部为真实抓屏：抓屏或编码失败立即停止并如实回调错误字符串，不做任何模拟帧或假帧率。
/// </summary>
public sealed class ScreenStreamer
{
    private const int SM_CXSCREEN = 0;
    private const int SM_CYSCREEN = 1;
    private const uint SRCCOPY = 0x00CC0020;
    private const uint CAPTUREBLT = 0x40000000;
    private const uint DIB_RGB_COLORS = 0;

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

    private readonly object _gate = new();
    private readonly ManualResetEventSlim _stopEvent = new(false);
    private Thread? _thread;
    private volatile bool _running;
    private int _quality = 70;
    private int _fps = 15;
    private int _maxWidth = 1280;
    private Action<byte[]>? _onJpeg;
    private Action<string>? _onError;

    private long _framesSent;
    private long _bytesSent;
    private long _fpsX100;
    private int _outWidth;
    private int _outHeight;
    private string _lastError = string.Empty;

    public bool IsRunning => _running;
    /// <summary>当前输出帧宽度（真实抓屏并缩放后的宽度）。</summary>
    public int OutputWidth => Volatile.Read(ref _outWidth);
    /// <summary>当前输出帧高度。</summary>
    public int OutputHeight => Volatile.Read(ref _outHeight);
    /// <summary>本次投屏已真实发出的帧数。</summary>
    public long FramesSent => Interlocked.Read(ref _framesSent);
    /// <summary>本次投屏已真实发出的 JPEG 总字节数。</summary>
    public long BytesSent => Interlocked.Read(ref _bytesSent);
    /// <summary>最近一秒实测出帧率（按真实出帧数统计）。</summary>
    public double MeasuredFps => Interlocked.Read(ref _fpsX100) / 100.0;
    public double AverageFrameBytes
    {
        get
        {
            long frames = Interlocked.Read(ref _framesSent);
            return frames <= 0 ? 0 : (double)Interlocked.Read(ref _bytesSent) / frames;
        }
    }

    public string LastError => Volatile.Read(ref _lastError);
    public int Quality => _quality;
    public int TargetFps => _fps;
    public int MaxWidth => _maxWidth;

    /// <summary>启动投屏；已在运行时返回 false。抓屏/编码失败会停止并通过 onError 回调原因。</summary>
    public bool Start(int quality, int fps, int maxWidth, Action<byte[]> onJpeg, Action<string>? onError = null)
    {
        ArgumentNullException.ThrowIfNull(onJpeg);
        lock (_gate)
        {
            if (_running) return false;
            _quality = Math.Clamp(quality, 30, 90);
            _fps = fps <= 0 ? 15 : Math.Clamp(fps, 1, 30);
            _maxWidth = Math.Clamp(maxWidth, 320, 3840);
            _onJpeg = onJpeg;
            _onError = onError;
            Interlocked.Exchange(ref _framesSent, 0);
            Interlocked.Exchange(ref _bytesSent, 0);
            Interlocked.Exchange(ref _fpsX100, 0);
            Volatile.Write(ref _lastError, string.Empty);
            ComputeOutputSize(out int w, out int h);
            Volatile.Write(ref _outWidth, w);
            Volatile.Write(ref _outHeight, h);
            _stopEvent.Reset();
            _running = true;
            var thread = new Thread(Loop)
            {
                IsBackground = true,
                Name = "pb-screen-streamer",
            };
            _thread = thread;
            thread.Start();
            return true;
        }
    }

    /// <summary>停止投屏并等待采集线程退出（最多 2 秒）。可从采集线程自身回调中调用。</summary>
    public void Stop()
    {
        Thread? thread;
        lock (_gate)
        {
            if (!_running && _thread == null) return;
            _running = false;
            thread = _thread;
            _thread = null;
            _onJpeg = null;
            _onError = null;
        }

        _stopEvent.Set();
        if (thread != null && thread != Thread.CurrentThread)
        {
            try
            {
                thread.Join(2000);
            }
            catch
            {
                // 线程已退出
            }
        }
    }

    private void Loop()
    {
        double intervalMs = 1000.0 / Math.Max(1, _fps);
        var clock = Stopwatch.StartNew();
        long windowStartMs = 0;
        long windowFrames = 0;
        try
        {
            while (_running)
            {
                long frameStartTicks = Stopwatch.GetTimestamp();
                byte[]? jpeg = CaptureJpeg(_quality, _maxWidth, out int w, out int h, out string error);
                if (jpeg == null)
                {
                    Fail(string.IsNullOrEmpty(error) ? "抓屏失败" : error);
                    return;
                }

                Volatile.Write(ref _outWidth, w);
                Volatile.Write(ref _outHeight, h);

                Action<byte[]>? onJpeg = _onJpeg;
                if (onJpeg == null) return;
                try
                {
                    onJpeg(jpeg);
                }
                catch (Exception ex)
                {
                    Fail("投屏帧回调异常: " + ex.Message);
                    return;
                }

                Interlocked.Increment(ref _framesSent);
                Interlocked.Add(ref _bytesSent, jpeg.Length);
                windowFrames++;

                long nowMs = clock.ElapsedMilliseconds;
                if (windowStartMs == 0)
                {
                    windowStartMs = nowMs;
                }
                else if (nowMs - windowStartMs >= 1000)
                {
                    long span = nowMs - windowStartMs;
                    Interlocked.Exchange(ref _fpsX100, span <= 0 ? 0 : (long)Math.Round(windowFrames * 100000.0 / span));
                    windowFrames = 0;
                    windowStartMs = nowMs;
                }

                // 帧间隔控制：本帧（抓屏+编码+入队）耗时不足间隔就等到下一拍；
                // 超过间隔说明本机跑不到目标 fps，直接进入下一帧，实测 fps 如实反映真实能力。
                double workMs = (Stopwatch.GetTimestamp() - frameStartTicks) * 1000.0 / Stopwatch.Frequency;
                int sleepMs = (int)Math.Round(intervalMs - workMs);
                if (sleepMs > 0 && _running)
                {
                    _stopEvent.Wait(sleepMs);
                }
            }
        }
        catch (Exception ex)
        {
            Fail("投屏线程异常: " + ex.Message);
        }
        finally
        {
            _running = false;
        }
    }

    private void Fail(string error)
    {
        _running = false;
        Volatile.Write(ref _lastError, error);
        Action<string>? onError = _onError;
        if (onError != null)
        {
            try
            {
                onError(error);
            }
            catch
            {
                // 宿主回调异常不影响线程退出
            }
        }
    }

    private void ComputeOutputSize(out int width, out int height)
    {
        width = 0;
        height = 0;
        int sw = GetSystemMetrics(SM_CXSCREEN);
        int sh = GetSystemMetrics(SM_CYSCREEN);
        if (sw <= 0 || sh <= 0) return;
        if (sw > _maxWidth)
        {
            double scale = (double)_maxWidth / sw;
            width = _maxWidth;
            height = Math.Max(1, (int)Math.Round(sh * scale));
        }
        else
        {
            width = sw;
            height = sh;
        }
    }

    /// <summary>抓取主屏并缩放编码为单帧 JPEG；失败返回 null 并通过 error 返回真实原因。</summary>
    private static byte[]? CaptureJpeg(int quality, int maxWidth, out int width, out int height, out string error)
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
            if (!BitBlt(memDc, 0, 0, w, h, screenDc, 0, 0, SRCCOPY | CAPTUREBLT))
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
            if (GetDIBits(memDc, hBitmap, 0, (uint)h, pixels, ref bmi, DIB_RGB_COLORS) == 0)
            {
                error = "GetDIBits 读取像素失败";
                return null;
            }

            BitmapSource source = BitmapSource.Create(w, h, 96, 96, PixelFormats.Bgra32, null, pixels, stride);
            if (w > maxWidth)
            {
                double scale = (double)maxWidth / w;
                int th = Math.Max(1, (int)Math.Round(h * scale));
                var transformed = new TransformedBitmap(source, new ScaleTransform(scale, scale));
                // 跨线程使用前必须 Freeze（WPF Freezable 规则）
                transformed.Freeze();
                source = transformed;
                w = maxWidth;
                h = th;
            }
            else
            {
                source.Freeze();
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

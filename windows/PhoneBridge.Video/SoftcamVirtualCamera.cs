using System.Runtime.InteropServices;
using System.Text;

namespace PhoneBridge.Video;

/// <summary>
/// softcam（tshino/softcam，MIT）原生 API 绑定。
/// 关于 OBS Virtual Camera 的研究结论：
///   OBS Virtual Camera 由 OBS 进程独占供帧（其 DirectShow 滤镜把帧写入共享内存，只有 OBS 自己写入），
///   第三方应用无法直接向 OBS Virtual Camera 注入帧；若想复用通常只能走 OBS WebSocket/虚拟输出等重型方案。
///   PhoneBridge 因此采用 MIT 协议的 softcam DirectShow 虚拟摄像头滤镜：注册后设备名 "DirectShow Softcam"，
///   在任何支持 DirectShow/Media Foundation 的应用（OBS“视频捕获设备”、Zoom、Teams、浏览器等）中可见，
///   本进程通过 scCreateCamera/scSendFrame 直接推送 BGR24 帧。帧必须为 BGR24 top-down、stride 4 字节对齐、
///   宽高为 4 的倍数；framerate 传 0 表示实时源（不节流）。
/// </summary>
internal static class SoftcamNative
{
    private const string Dll = "softcam";

    [DllImport(Dll, CallingConvention = CallingConvention.Cdecl)]
    internal static extern IntPtr scCreateCamera(int width, int height, float framerate);

    [DllImport(Dll, CallingConvention = CallingConvention.Cdecl)]
    internal static extern void scSendFrame(IntPtr camera, IntPtr imageBits);

    [DllImport(Dll, CallingConvention = CallingConvention.Cdecl)]
    internal static extern void scDeleteCamera(IntPtr camera);

    [DllImport(Dll, CallingConvention = CallingConvention.Cdecl)]
    [return: MarshalAs(UnmanagedType.I1)]
    internal static extern bool scIsConnected(IntPtr camera);

    [DllImport(Dll, CallingConvention = CallingConvention.Cdecl)]
    internal static extern void scWaitForConnection(IntPtr camera);
}

/// <summary>
/// softcam 虚拟摄像头封装。所有原生调用在内部锁内串行，绝不阻塞 UI 线程（调用方在后台工作线程调用 SendFrame）。
/// 内部维护对齐后的 BGR24 缓冲（GCHandle 固定），每帧把 BGRA32 转换/填充后 scSendFrame。
/// </summary>
public sealed class SoftcamVirtualCamera : IDisposable
{
    private readonly object _sync = new();
    private IntPtr _camera;
    private byte[]? _frameBuffer;
    private GCHandle _pin;
    private IntPtr _bufferPtr;
    private bool _disposed;

    public int SourceWidth { get; private set; }
    public int SourceHeight { get; private set; }
    public int OutputWidth { get; private set; }
    public int OutputHeight { get; private set; }
    public int Stride { get; private set; }
    public long FramesSent { get; private set; }
    public string LastError { get; private set; } = string.Empty;

    public bool IsOpen
    {
        get
        {
            lock (_sync)
            {
                return _camera != IntPtr.Zero;
            }
        }
    }

    public event Action? StatusChanged;

    public bool IsConnected
    {
        get
        {
            lock (_sync)
            {
                if (_camera == IntPtr.Zero) return false;
                try
                {
                    return SoftcamNative.scIsConnected(_camera);
                }
                catch
                {
                    return false;
                }
            }
        }
    }

    public string OutputDescription
    {
        get
        {
            lock (_sync)
            {
                if (_camera == IntPtr.Zero) return "未开启";
                return $"已输出 {OutputWidth}×{OutputHeight}" + (OutputWidth != SourceWidth || OutputHeight != SourceHeight ? $"（源 {SourceWidth}×{SourceHeight} 黑边填充）" : string.Empty);
            }
        }
    }

    /// <summary>打开（或复用）虚拟摄像头。width/height 为源帧尺寸；输出尺寸自动对齐到 4 的倍数。</summary>
    public bool Open(int width, int height)
    {
        bool changed = false;
        bool result;
        lock (_sync)
        {
            if (_disposed) return false;
            if (_camera != IntPtr.Zero)
            {
                if (SourceWidth == width && SourceHeight == height)
                {
                    return true;
                }

                CloseLocked();
            }

            result = OpenLocked(width, height);
            changed = true;
        }

        if (changed)
        {
            RaiseStatusChanged();
        }

        return result;
    }

    private bool OpenLocked(int width, int height)
    {
        if (width <= 0 || height <= 0)
        {
            LastError = $"非法帧尺寸 {width}×{height}";
            return false;
        }

        try
        {
            int paddedW = SoftcamFramePacker.PaddedWidth(width);
            int paddedH = SoftcamFramePacker.PaddedHeight(height);
            int stride = SoftcamFramePacker.StrideForWidth(width);
            var buffer = new byte[stride * paddedH];
            GCHandle pin = GCHandle.Alloc(buffer, GCHandleType.Pinned);
            IntPtr cam;
            try
            {
                cam = SoftcamNative.scCreateCamera(paddedW, paddedH, 0f);
            }
            catch
            {
                pin.Free();
                throw;
            }

            if (cam == IntPtr.Zero)
            {
                pin.Free();
                LastError = "scCreateCamera 返回空句柄（softcam 驱动可能未注册）";
                return false;
            }

            _frameBuffer = buffer;
            _pin = pin;
            _bufferPtr = pin.AddrOfPinnedObject();
            _camera = cam;
            SourceWidth = width;
            SourceHeight = height;
            OutputWidth = paddedW;
            OutputHeight = paddedH;
            Stride = stride;
            FramesSent = 0;
            LastError = string.Empty;
            return true;
        }
        catch (Exception ex) when (ex is DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
        {
            LastError = $"无法加载 softcam.dll：{ex.Message}";
            CloseLocked();
            return false;
        }
        catch (Exception ex)
        {
            LastError = $"打开虚拟摄像头失败：{ex.Message}";
            CloseLocked();
            return false;
        }
    }

    /// <summary>送入一帧 BGRA32（top-down，stride = width*4）。必须在后台线程调用，调用方保证串行。</summary>
    public bool SendFrame(ReadOnlySpan<byte> bgra32, int width, int height)
    {
        bool failed = false;
        bool ok = false;
        lock (_sync)
        {
            if (_camera == IntPtr.Zero || _frameBuffer == null || _bufferPtr == IntPtr.Zero)
            {
                return false;
            }

            if (width != SourceWidth || height != SourceHeight)
            {
                return false;
            }

            try
            {
                SoftcamFramePacker.PackFromBgra32(bgra32, width, height, _frameBuffer);
                SoftcamNative.scSendFrame(_camera, _bufferPtr);
                FramesSent++;
                ok = true;
            }
            catch (Exception ex) when (ex is DllNotFoundException or EntryPointNotFoundException or BadImageFormatException)
            {
                LastError = $"softcam 原生调用失败：{ex.Message}";
                CloseLocked();
                failed = true;
            }
            catch (Exception ex)
            {
                LastError = $"送帧失败：{ex.Message}";
                failed = true;
            }
        }

        if (failed)
        {
            RaiseStatusChanged();
        }

        return ok;
    }

    /// <summary>送入一帧 BGR24（top-down）。roundtrip 供测试/特殊源使用。</summary>
    public bool SendBgr24(ReadOnlySpan<byte> bgr24, int width, int height, int sourceStride = -1)
    {
        lock (_sync)
        {
            if (_camera == IntPtr.Zero || _frameBuffer == null || _bufferPtr == IntPtr.Zero)
            {
                return false;
            }

            if (width != SourceWidth || height != SourceHeight)
            {
                return false;
            }

            try
            {
                SoftcamFramePacker.PackFromBgr24(bgr24, width, height, _frameBuffer, sourceStride);
                SoftcamNative.scSendFrame(_camera, _bufferPtr);
                FramesSent++;
                return true;
            }
            catch (Exception ex)
            {
                LastError = $"送帧失败：{ex.Message}";
                return false;
            }
        }
    }

    /// <summary>仅在调用方已确认会立刻出现连接时的阻塞等待（softcam scWaitForConnection）。一般用 IsConnected 轮询。</summary>
    public void WaitForConnection()
    {
        lock (_sync)
        {
            if (_camera == IntPtr.Zero) return;
            try
            {
                SoftcamNative.scWaitForConnection(_camera);
            }
            catch
            {
                // ignore
            }
        }
    }

    public void Close()
    {
        bool changed;
        lock (_sync)
        {
            changed = _camera != IntPtr.Zero;
            CloseLocked();
        }

        if (changed)
        {
            RaiseStatusChanged();
        }
    }

    private void CloseLocked()
    {
        if (_camera != IntPtr.Zero)
        {
            try
            {
                SoftcamNative.scDeleteCamera(_camera);
            }
            catch
            {
                // ignore
            }

            _camera = IntPtr.Zero;
        }

        if (_pin.IsAllocated)
        {
            try
            {
                _pin.Free();
            }
            catch
            {
                // ignore
            }
        }

        _frameBuffer = null;
        _bufferPtr = IntPtr.Zero;
        FramesSent = 0;
    }

    private void RaiseStatusChanged()
    {
        try
        {
            StatusChanged?.Invoke();
        }
        catch
        {
            // ignore
        }
    }

    public void Dispose()
    {
        lock (_sync)
        {
            if (_disposed) return;
            _disposed = true;
            CloseLocked();
        }
    }
}

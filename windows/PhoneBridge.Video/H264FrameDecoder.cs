using System.IO;
using System.Runtime.InteropServices;
using System.Threading;

namespace PhoneBridge.Video;

/// <summary>
/// H.264 Annex-B 解码器：通过原生桥 pbh264.dll 调用 FFmpeg avcodec（硬件编码的 H.264 由 CPU 高速解码），
/// 直接输出 BGRA32，旋转/镜像由 JpegFrameDecoder.TransformBgra32 并行完成。
/// DLL 不存在时 IsAvailable=false，上层自动回退 MJPEG，不会抛异常崩溃。
/// </summary>
public static class H264FrameDecoder
{
    private const string Lib = "pbh264.dll";
    private static readonly object Sync = new();
    private static bool _initialized;
    // 轮换缓冲池：避免 720p/1080p 每帧分配 4~8MB 大对象造成 LOH GC 停顿
    private static readonly byte[][] _ring = new byte[4][];
    private static int _ringIdx;
    private static int _missCount;
    private static bool _available = true;

    static H264FrameDecoder()
    {
        // 显式按程序根目录预加载原生依赖，避免默认 P/Invoke 搜索不到 avcodec-63.dll
        if (!OperatingSystem.IsWindows()) return;
        string dir = AppContext.BaseDirectory;
        foreach (string name in new[] { "avutil-61.dll", "swresample-7.dll", "swscale-10.dll", "avcodec-63.dll", "pbh264.dll" })
        {
            try
            {
                string full = Path.Combine(dir, name);
                if (File.Exists(full)) NativeLibrary.Load(full);
            }
            catch
            {
                // 单个依赖预加载失败不致命，后续 DllImport 仍按系统规则尝试
            }
        }
    }

    public static bool IsAvailable
    {
        get
        {
            if (!_available) return false;
            string path = Path.Combine(AppContext.BaseDirectory, Lib);
            return File.Exists(path);
        }
    }

    [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
    private static extern int pb_h264_init(int threads);

    [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
    private static extern int pb_h264_decode(byte[] data, int size);

    [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
    private static extern int pb_h264_get_info(out int w, out int h);

    [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
    private static extern int pb_h264_copy_bgra(byte[] dst, int dstBytes);

    [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
    private static extern void pb_h264_flush();

    [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
    private static extern void pb_h264_close();

    public static bool TryDecodeToDisplay(byte[] annexB, int rotation, bool mirror, out DecodedFrame frame, out string? error)
        => TryDecodeToDisplay(annexB, rotation, mirror, out frame, out error, out _);

    /// <param name="bufferedOnly">true 表示解码器已收下该包但尚未输出完整帧（正常缓冲延迟，非错误，绝不应触发重求关键帧或 flush）。</param>
    public static bool TryDecodeToDisplay(byte[] annexB, int rotation, bool mirror, out DecodedFrame frame, out string? error, out bool bufferedOnly)
    {
        frame = null!;
        error = null;
        bufferedOnly = false;
        if (annexB == null || annexB.Length < 4)
        {
            error = "H.264 数据为空";
            return false;
        }

        lock (Sync)
        {
            if (!_available) return false;
            try
            {
                if (!_initialized)
                {
                    int rc = pb_h264_init(2);
                    if (rc != 0)
                    {
                        error = $"H.264 解码器初始化失败 ({rc})";
                        return false;
                    }
                    _initialized = true;
                }

                int dec = pb_h264_decode(annexB, annexB.Length);
                if (dec < 0)
                {
                    _missCount++;
                    if (_missCount >= 5)
                    {
                        pb_h264_flush();
                        _missCount = 0;
                    }
                    error = $"H.264 解码返回 {dec}";
                    return false;
                }

                if (dec != 1 || pb_h264_get_info(out int w, out int h) != 1 || w <= 0 || h <= 0)
                {
                    bufferedOnly = true;
                    error = "H.264 帧缓冲中（等待完整参考帧）";
                    return false;
                }

                _missCount = 0;
                int bytes = w * h * 4;
                int idx = _ringIdx;
                _ringIdx = (_ringIdx + 1) % _ring.Length;
                byte[] bgra = _ring[idx] != null && _ring[idx].Length == bytes
                    ? _ring[idx]
                    : (_ring[idx] = new byte[bytes]);

                if (pb_h264_copy_bgra(bgra, bgra.Length) <= 0)
                {
                    error = "H.264 像素拷贝失败";
                    return false;
                }

                int rot = JpegFrameDecoder.NormalizeRotation(rotation);
                if (rot == 0 && !mirror)
                {
                    frame = new DecodedFrame { Width = w, Height = h, Bgra32 = bgra };
                    return true;
                }

                byte[] transformed = JpegFrameDecoder.TransformBgra32(bgra, w, h, rot, mirror, out int ow, out int oh);
                frame = new DecodedFrame { Width = ow, Height = oh, Bgra32 = transformed };
                return true;
            }
            catch (DllNotFoundException)
            {
                _available = false;
                error = "未找到 pbh264.dll（H.264 解码组件缺失）";
                return false;
            }
            catch (EntryPointNotFoundException)
            {
                _available = false;
                error = "pbh264.dll 导出函数不匹配";
                return false;
            }
            catch (Exception ex)
            {
                error = "H.264 解码异常: " + ex.Message;
                return false;
            }
        }
    }

    public static void Reset()
    {
        lock (Sync)
        {
            if (_initialized)
            {
                try { pb_h264_flush(); } catch { }
            }
        }
    }

    public static void Shutdown()
    {
        lock (Sync)
        {
            if (_initialized)
            {
                try { pb_h264_close(); } catch { }
                _initialized = false;
            }
        }
    }
}

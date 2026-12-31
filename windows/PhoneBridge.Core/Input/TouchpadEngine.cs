using System.Buffers.Binary;
using System.Collections.Generic;
using System.Diagnostics;
using System.Runtime.InteropServices;

namespace PhoneBridge.Core.Input;

/// <summary>一个触控板触点：稳定的触点 ID（0..255）与归一化坐标（0..1）。</summary>
public readonly record struct TouchContact(int Id, float X, float Y);

/// <summary>
/// 触控板线协议编解码（版本 1，小端）：
/// byte0=1(版本), byte1=kind(1=触点帧), byte2=count(0..5)，随后每个触点 int32 id + uint16 x + uint16 y，总长 3 + 8*count。
/// 帧头 type = MessageTypes.Touchpad (0x61)、channel = Channels.Control (0)。
/// </summary>
public static class TouchpadWire
{
    public const byte Version = 1;
    public const byte KindContacts = 1;
    public const byte KindButton = 2;
    public const int MaxContacts = 5;
    public const int HeaderSize = 3;
    public const int ContactSize = 8;

    public static byte[] Encode(IReadOnlyList<TouchContact> contacts)
    {
        int n = Math.Min(contacts.Count, MaxContacts);
        byte[] data = new byte[HeaderSize + n * ContactSize];
        data[0] = Version;
        data[1] = KindContacts;
        data[2] = (byte)n;
        for (int i = 0; i < n; i++)
        {
            int off = HeaderSize + i * ContactSize;
            BinaryPrimitives.WriteInt32LittleEndian(data.AsSpan(off, 4), contacts[i].Id);
            ushort x = (ushort)Math.Clamp(Math.Round(contacts[i].X * 65535f, MidpointRounding.AwayFromZero), 0, 65535);
            ushort y = (ushort)Math.Clamp(Math.Round(contacts[i].Y * 65535f, MidpointRounding.AwayFromZero), 0, 65535);
            BinaryPrimitives.WriteUInt16LittleEndian(data.AsSpan(off + 4, 2), x);
            BinaryPrimitives.WriteUInt16LittleEndian(data.AsSpan(off + 6, 2), y);
        }
        return data;
    }

    public static bool TryDecode(ReadOnlySpan<byte> data, out List<TouchContact> contacts)
    {
        contacts = new List<TouchContact>();
        if (data.Length < HeaderSize || data[0] != Version || data[1] != KindContacts) return false;
        int n = data[2];
        if (n > MaxContacts || data.Length < HeaderSize + n * ContactSize) return false;
        for (int i = 0; i < n; i++)
        {
            int off = HeaderSize + i * ContactSize;
            int id = BinaryPrimitives.ReadInt32LittleEndian(data.Slice(off, 4));
            float x = BinaryPrimitives.ReadUInt16LittleEndian(data.Slice(off + 4, 2)) / 65535f;
            float y = BinaryPrimitives.ReadUInt16LittleEndian(data.Slice(off + 6, 2)) / 65535f;
            contacts.Add(new TouchContact(id, x, y));
        }
        return true;
    }

    /// <summary>专用鼠标按键包：data[2] 0=左键 1=右键，光标不动。</summary>
    public static bool TryDecodeButton(ReadOnlySpan<byte> data, out bool right)
    {
        right = false;
        if (data.Length < 3 || data[0] != Version || data[1] != KindButton) return false;
        if (data[2] > 1) return false;
        right = data[2] == 1;
        return true;
    }
}

/// <summary>
/// 触控灵敏度虚拟坐标缩放（移植自 MIT 许可项目 Galaxy Trackpad 的 sensitivity.py 算法，见 third-party/LICENSES/MIT-galaxy-trackpad.txt）。
/// 单指按光标倍率放大位移，双指分别缩放质心位移（滚动）与相对质心距离（缩放），三指及以上保持原生手势位移。
/// </summary>
internal sealed class GestureScaler
{
    private const double W = 10000.0;
    private const double H = 6000.0;
    public double CursorSensitivity = 1.5;
    public double ScrollSensitivity = 1.0;
    public double PinchSensitivity = 1.0;

    private Dictionary<int, (double X, double Y)> _prev = new();
    private Dictionary<int, (double X, double Y)> _out = new();

    public List<TouchContact> Convert(List<TouchContact> contacts)
    {
        var current = new Dictionary<int, (double X, double Y)>();
        foreach (var c in contacts)
        {
            if (c.Id < 0 || current.ContainsKey(c.Id) || current.Count >= TouchpadWire.MaxContacts) continue;
            current[c.Id] = (Clamp(c.X, 0f, 1f) * W, Clamp(c.Y, 0f, 1f) * H);
        }

        if (current.Count == 0)
        {
            _prev.Clear();
            _out.Clear();
            return new List<TouchContact>();
        }

        (double dx, double dy) offset = (0, 0);
        foreach (var id in current.Keys)
        {
            if (_prev.ContainsKey(id))
            {
                offset = (_out[id].X - _prev[id].X, _out[id].Y - _prev[id].Y);
                break;
            }
        }

        if (current.Count == 2)
        {
            var ids = new List<int>(current.Keys);
            int a = ids[0], b = ids[1];
            if (_prev.ContainsKey(a) && _prev.ContainsKey(b))
                return ConvertTwoFinger(contacts, current, a, b);

            (double dx, double dy) centroidDelta = (
                (current[a].X - _prev.GetValueOrDefault(a, current[a]).X + current[b].X - _prev.GetValueOrDefault(b, current[b]).X) / 2.0,
                (current[a].Y - _prev.GetValueOrDefault(a, current[a]).Y + current[b].Y - _prev.GetValueOrDefault(b, current[b]).Y) / 2.0);
            return FinishGeneral(contacts, current, centroidDelta);
        }

        return FinishGeneral(contacts, current, (0, 0), offset);
    }

    private List<TouchContact> FinishGeneral(
        List<TouchContact> contacts,
        Dictionary<int, (double X, double Y)> current,
        (double dx, double dy) centroidDelta,
        (double dx, double dy) offset = default)
    {
        var result = new List<TouchContact>();
        var newVirtual = new Dictionary<int, (double X, double Y)>();
        foreach (var c in contacts)
        {
            if (!current.TryGetValue(c.Id, out var raw) || newVirtual.ContainsKey(c.Id)) continue;
            (double x, double y) pos;
            if (_prev.TryGetValue(c.Id, out var prevPos))
            {
                double dx = raw.X - prevPos.X;
                double dy = raw.Y - prevPos.Y;
                if (current.Count == 1)
                {
                    dx *= CursorSensitivity;
                    dy *= CursorSensitivity;
                }
                else if (current.Count == 2)
                {
                    double extra = ScrollSensitivity - 1.0;
                    dx += centroidDelta.dx * extra;
                    dy += centroidDelta.dy * extra;
                }
                pos = (_out[c.Id].X + dx, _out[c.Id].Y + dy);
            }
            else
            {
                pos = (raw.X + offset.dx, raw.Y + offset.dy);
            }
            pos.x = Clamp(pos.x, 0, W);
            pos.y = Clamp(pos.y, 0, H);
            newVirtual[c.Id] = pos;
            result.Add(new TouchContact(c.Id, (float)(pos.x / W), (float)(pos.y / H)));
        }
        _prev = current;
        _out = newVirtual;
        return result;
    }

    private List<TouchContact> ConvertTwoFinger(
        List<TouchContact> contacts,
        Dictionary<int, (double X, double Y)> current,
        int a,
        int b)
    {
        (double X, double Y) cCur = ((current[a].X + current[b].X) / 2.0, (current[a].Y + current[b].Y) / 2.0);
        (double X, double Y) cPrev = ((_prev[a].X + _prev[b].X) / 2.0, (_prev[a].Y + _prev[b].Y) / 2.0);
        (double X, double Y) vcOld = ((_out[a].X + _out[b].X) / 2.0, (_out[a].Y + _out[b].Y) / 2.0);
        (double X, double Y) vc = (vcOld.X + (cCur.X - cPrev.X) * ScrollSensitivity, vcOld.Y + (cCur.Y - cPrev.Y) * ScrollSensitivity);

        var result = new List<TouchContact>();
        var newVirtual = new Dictionary<int, (double X, double Y)>();
        foreach (var c in contacts)
        {
            if (!current.TryGetValue(c.Id, out var raw) || newVirtual.ContainsKey(c.Id)) continue;
            double relX = raw.X - cCur.X;
            double relY = raw.Y - cCur.Y;
            double px = Clamp(vc.X + PinchSensitivity * relX, 0, W);
            double py = Clamp(vc.Y + PinchSensitivity * relY, 0, H);
            newVirtual[c.Id] = (px, py);
            result.Add(new TouchContact(c.Id, (float)(px / W), (float)(py / H)));
        }
        _prev = current;
        _out = newVirtual;
        return result;
    }

    private static double Clamp(double v, double min, double max) => v < min ? min : (v > max ? max : v);
    private static float Clamp(float v, float min, float max) => v < min ? min : (v > max ? max : v);
}

/// <summary>
/// 手机触控板电脑端引擎（自动识别系统与已安装驱动，自动切换与降级）：
/// 1. Windows 10/11（Build ≥ 19041）：优先使用 PhoneBridge 虚拟精确式触控板驱动（PhoneBridgeTP.dll + 系统 VHF，支持五指手势/捏合缩放/轻点点击）；
/// 2. 驱动未安装且为 Windows 11（Build ≥ 22000）→ 系统原生 CreateSyntheticPointerDevice2(PT_TOUCHPAD) 注入（Win10 不支持该 API，已严格规避）；
/// 3. Windows 10/11 兼容回退 → Win32 SendInput 鼠标移动、滚轮、左/右键点击模拟；
/// 4. Linux → 优先 /dev/uinput 虚拟鼠标（Wayland/X11 通用），无权限时降级 X11 XTest；
/// 5. macOS → 本期明确不支持（Mode = ModeUnsupported），安全忽略所有输入，不报错不闪退。
/// 所有公共方法内部串行加锁，保证触点帧顺序与线程安全。
/// </summary>
public sealed class TouchpadEngine : IDisposable
{
    public const string ModeDriver = "driver-ptp";
    public const string ModeNativeTouchpad = "touchpad-native";
    public const string ModeSendInput = "sendinput-mouse";
    public const string ModeLinuxUinput = "linux-uinput";
    public const string ModeLinuxXTest = "linux-xtest";
    public const string ModeUnsupported = "unsupported";

    private readonly object _sync = new();
    private readonly GestureScaler _scaler = new();
    private IntPtr _device = IntPtr.Zero;
    private TouchpadDriverClient? _driver;
    private LinuxInputBackend? _linux;
    private string _mode = ModeSendInput;
    private string _lastError = "";
    private bool _disposed;

    // 触点槽位与原生注入位置（用于合成释放帧）
    private readonly Dictionary<int, int> _slots = new();                 // 源触点 id -> 槽位 0..4
    private readonly Dictionary<int, (int X, int Y)> _positions = new();  // 源触点 id -> 上次位置
    private readonly Dictionary<int, int> _driverSlots = new();           // 驱动 PTP 模式下稳定的槽位分配

    // SendInput / Linux 鼠标回退状态
    private readonly Dictionary<int, (float X, float Y)> _lastRawNorm = new();
    private int _fallbackDownCount;
    private long _fallbackDownTickMs;
    private float _fallbackDownX, _fallbackDownY;
    private bool _fallbackMoved;
    private int _twoFingerMaxCount;
    private bool _twoFingerGesture;
    private double _wheelAccum;
    // 相对移动平滑（参考 One Euro Filter 的低通思路）：小抖动被衰减，快速移动时跟随；
    // 用浮点残差累计，避免每帧四舍五入丢步造成“慢速拖不动”。
    private double _smoothDx, _smoothDy;
    private double _fracDx, _fracDy;

    public TouchpadEngine(bool enabled = true, double cursorSensitivity = 1.5, double scrollSensitivity = 1.0, double pinchSensitivity = 1.0)
    {
        Enabled = enabled;
        CursorSensitivity = cursorSensitivity;
        ScrollSensitivity = scrollSensitivity;
        PinchSensitivity = pinchSensitivity;
        _mode = SelectModeLocked();
    }

    public bool Enabled { get; private set; }
    public string Mode { get { lock (_sync) return _mode; } }
    public string LastError { get { lock (_sync) return _lastError; } }

    public string ModeDisplayName
    {
        get
        {
            lock (_sync)
            {
                return _mode switch
                {
                    ModeDriver => "驱动模式：虚拟精确式触控板（多指手势原生支持）",
                    ModeNativeTouchpad => "原生模式：Windows 11 系统触控注入（无需驱动）",
                    ModeSendInput => "兼容模式：SendInput 鼠标模拟（支持光标/点击/滚轮）",
                    ModeLinuxUinput => "Linux uinput 鼠标模拟（Wayland / X11 通用）",
                    ModeLinuxXTest => "Linux X11 XTest 鼠标模拟（无 uinput 权限降级）",
                    _ => OperatingSystem.IsMacOS() || OperatingSystem.IsMacCatalyst()
                        ? "不支持 macOS（未做签名与系统适配）"
                        : "触控板不可用：" + _lastError,
                };
            }
        }
    }

    /// <summary>驱动安装完成后或手动刷新时重新探测可用输入后端，无需重启主程序。</summary>
    public string Reinitialize()
    {
        lock (_sync)
        {
            if (_disposed) return _mode;
            CleanupBackendsLocked();
            _mode = SelectModeLocked();
            LogMessage("触控板重新探测模式：" + ModeDisplayName);
            return _mode;
        }
    }

    private string SelectModeLocked()
    {
        _lastError = "";
        if (OperatingSystem.IsMacOS() || OperatingSystem.IsMacCatalyst())
        {
            _lastError = "macOS 本期不支持";
            return ModeUnsupported;
        }

        if (OperatingSystem.IsWindows())
        {
            int build = GetWindowsBuildNumber();
            // 1. 优先尝试虚拟精确式触控板驱动（Win10 19041+ 与 Win11）
            var drv = new TouchpadDriverClient();
            if (drv.OpenAndAttach(out string drvErr))
            {
                _driver = drv;
                return ModeDriver;
            }
            _driver = null;
            LogMessage("未启用虚拟触控板驱动，尝试下一级模式：" + drvErr);

            // 2. 仅 Windows 11（Build ≥ 22000）支持 CreateSyntheticPointerDevice2(PT_TOUCHPAD)
            string nativeErr = "";
            if (build >= 22000 && TryCreateNativeDevice(out IntPtr h, out nativeErr))
            {
                _device = h; // 修复旧版未给 _device 赋值导致原生模式从未生效的 bug
                return ModeNativeTouchpad;
            }
            if (build < 22000)
                LogMessage($"当前 Windows Build={build}（Windows 10 不支持 PT_TOUCHPAD 原生注入），使用鼠标模拟回退。");
            else
                LogMessage("Win11 原生触控板创建失败，回退鼠标模拟：" + nativeErr);

            return ModeSendInput;
        }

        if (OperatingSystem.IsLinux())
        {
            _linux = LinuxInputBackend.CreateAndInitialize(out string backend, out string err);
            if (_linux != null)
            {
                _lastError = err;
                return backend == LinuxInputBackend.BackendUinput ? ModeLinuxUinput : ModeLinuxXTest;
            }
            _lastError = err;
            return ModeUnsupported;
        }

        _lastError = "未识别的操作系统";
        return ModeUnsupported;
    }

    private void CleanupBackendsLocked()
    {
        ReleaseInternal();
        _slots.Clear();
        _positions.Clear();
        _driverSlots.Clear();
        if (_driver != null)
        {
            try { _driver.DetachAndClose(); } catch { }
            _driver.Dispose();
            _driver = null;
        }
        SafeDestroyDevice();
        if (_linux != null)
        {
            try { _linux.Dispose(); } catch { }
            _linux = null;
        }
    }

    public double CursorSensitivity
    {
        get { lock (_sync) return _scaler.CursorSensitivity; }
        set { lock (_sync) _scaler.CursorSensitivity = ClampSensitivity(value); }
    }
    public double ScrollSensitivity
    {
        get { lock (_sync) return _scaler.ScrollSensitivity; }
        set { lock (_sync) _scaler.ScrollSensitivity = ClampSensitivity(value); }
    }
    public double PinchSensitivity
    {
        get { lock (_sync) return _scaler.PinchSensitivity; }
        set { lock (_sync) _scaler.PinchSensitivity = ClampSensitivity(value); }
    }

    public void UpdateSettings(bool enabled, double? cursor = null, double? scroll = null, double? pinch = null)
    {
        lock (_sync)
        {
            Enabled = enabled;
            if (cursor.HasValue) _scaler.CursorSensitivity = ClampSensitivity(cursor.Value);
            if (scroll.HasValue) _scaler.ScrollSensitivity = ClampSensitivity(scroll.Value);
            if (pinch.HasValue) _scaler.PinchSensitivity = ClampSensitivity(pinch.Value);
            if (!Enabled) ReleaseInternal();
        }
    }

    private static double ClampSensitivity(double v) => double.IsNaN(v) || double.IsInfinity(v) ? 1.0 : Math.Clamp(v, 0.25, 8.0);

    public void HandleWirePacket(byte[] payload)
    {
        if (payload == null) return;
        if (TouchpadWire.TryDecodeButton(payload, out bool right))
        {
            lock (_sync)
            {
                if (!Enabled || _disposed || _mode == ModeUnsupported)
                {
                    ReleaseInternal();
                    return;
                }
                // 标准短点击：SendInput 的 DOWN|UP 同时发出，禁用长按拖拽，光标位置不变。
                MouseButtonEvent(0, right, clickTap: true);
            }
            return;
        }
        if (!TouchpadWire.TryDecode(payload, out List<TouchContact> contacts)) return;
        lock (_sync)
        {
            if (!Enabled || _disposed || _mode == ModeUnsupported)
            {
                ReleaseInternal();
                return;
            }
            ApplyContactsLocked(contacts);
        }
    }

    public void ReleaseAll()
    {
        lock (_sync) ReleaseInternal();
    }

    private void ApplyContactsLocked(List<TouchContact> contacts)
    {
        switch (_mode)
        {
            case ModeDriver:
                try
                {
                    ApplyDriver(contacts);
                    return;
                }
                catch (Exception ex)
                {
                    TryLogSafe("触控板驱动提交失败，自动降级：" + ex.Message);
                    FallbackToNextAfterDriverFailure();
                    ApplyContactsLocked(contacts);
                    return;
                }

            case ModeNativeTouchpad:
                try
                {
                    var scaled = _scaler.Convert(contacts);
                    ApplyNative(scaled);
                    return;
                }
                catch (Exception ex)
                {
                    TryLogSafe("Win11 原生触控注入失败，切换鼠标模拟: " + ex.Message);
                    SafeDestroyDevice();
                    _mode = OperatingSystem.IsWindows() ? ModeSendInput : ModeUnsupported;
                    ReleaseFallbackState();
                    ApplyFallback(contacts);
                    return;
                }

            case ModeSendInput:
            case ModeLinuxUinput:
            case ModeLinuxXTest:
                ApplyFallback(contacts);
                return;
        }
    }

    private void FallbackToNextAfterDriverFailure()
    {
        if (_driver != null)
        {
            try { _driver.DetachAndClose(); } catch { }
            _driver.Dispose();
            _driver = null;
        }
        _driverSlots.Clear();
        int build = OperatingSystem.IsWindows() ? GetWindowsBuildNumber() : 0;
        if (build >= 22000 && TryCreateNativeDevice(out IntPtr h, out _))
        {
            _device = h;
            _mode = ModeNativeTouchpad;
        }
        else if (OperatingSystem.IsWindows())
        {
            _mode = ModeSendInput;
        }
        else
        {
            _mode = ModeUnsupported;
        }
    }

    // ---------------- 虚拟触控板驱动模式（PTP 报告 ID 1，原始归一化坐标 0..1 交给系统手势栈） ----------------

    private void ApplyDriver(List<TouchContact> raw)
    {
        if (_driver == null || !_driver.IsAttached)
            throw new InvalidOperationException("驱动句柄未挂载");

        var activeIds = new HashSet<int>();
        foreach (var c in raw)
        {
            if (c.Id < 0 || activeIds.Count >= TouchpadDriverClient.MaxContacts) continue;
            activeIds.Add(c.Id);
        }

        foreach (int gone in _driverSlots.Keys.Where(id => !activeIds.Contains(id)).ToList())
        {
            _driverSlots.Remove(gone);
        }

        foreach (int id in activeIds)
        {
            if (!_driverSlots.ContainsKey(id))
            {
                for (int s = 0; s < TouchpadDriverClient.MaxContacts; s++)
                {
                    if (!_driverSlots.ContainsValue(s))
                    {
                        _driverSlots[id] = s;
                        break;
                    }
                }
            }
        }

        var frame = new List<(int Slot, float X, float Y)>();
        var emitted = new HashSet<int>();
        foreach (var c in raw)
        {
            if (emitted.Add(c.Id) && _driverSlots.TryGetValue(c.Id, out int slot) && frame.Count < TouchpadDriverClient.MaxContacts)
                frame.Add((slot, Math.Clamp(c.X, 0f, 1f), Math.Clamp(c.Y, 0f, 1f)));
        }

        if (!_driver.SubmitContacts(frame))
            throw new InvalidOperationException("IOCTL_PBTP_SUBMIT 失败，Win32=" + Marshal.GetLastWin32Error());
    }

    private void ReleaseDriver()
    {
        if (_driver != null && _driver.IsOpen)
        {
            try { _driver.ReleaseContacts(); } catch { }
        }
        _driverSlots.Clear();
    }

    // ---------------- 鼠标回退（Windows SendInput 与 Linux uinput/XTest 共用同一套手势状态机） ----------------

    private void ReleaseInternal()
    {
        try
        {
            if (_mode == ModeDriver) ReleaseDriver();
            else if (_mode == ModeNativeTouchpad && _device != IntPtr.Zero)
            {
                ApplyNative(new List<TouchContact>());
                _slots.Clear();
                _positions.Clear();
            }
            ReleaseFallbackAll();
        }
        catch (Exception ex)
        {
            TryLogSafe("触控板释放异常: " + ex.Message);
        }
        ReleaseFallbackState();
    }

    private void ReleaseFallbackState()
    {
        _lastRawNorm.Clear();
        _fallbackDownCount = 0;
        _wheelAccum = 0;
        _twoFingerMaxCount = 0;
        _twoFingerGesture = false;
        _smoothDx = _smoothDy = 0;
        _fracDx = _fracDy = 0;
    }

    private void TryLogSafe(string msg)
    {
        try { LogMessage(msg); } catch { }
    }

    private void ApplyFallback(List<TouchContact> raw)
    {
        if (_mode == ModeSendInput && !OperatingSystem.IsWindows()) return;

        int count = raw.Count;
        if (count == 0)
        {
            if (_fallbackDownCount > 0 && Environment.TickCount64 - _fallbackDownTickMs < 220 && !_fallbackMoved)
            {
                if (_twoFingerGesture || _twoFingerMaxCount >= 2)
                    MouseButtonEvent(0, right: true, clickTap: true);
                else
                    MouseButtonEvent(0, right: false, clickTap: true);
            }
            ReleaseFallbackAll();
            // 必须清掉上个手势的 _lastRawNorm/_fallbackDownCount：否则下一次手指落在任何位置时，
            // 第一帧会拿旧位置做差 → 光标先被拽走一大段（“以电脑鼠标为基准跳动”的根因）。
            ReleaseFallbackState();
            return;
        }

        _twoFingerMaxCount = Math.Max(_twoFingerMaxCount, count);
        if (count >= 2) _twoFingerGesture = true;

        double sx = 0, sy = 0;
        foreach (var c in raw)
        {
            if (_lastRawNorm.TryGetValue(c.Id, out var prev))
            {
                double dxUnits = (c.X - prev.X) * 10000.0;
                double dyUnits = (c.Y - prev.Y) * 6000.0;
                sx += dxUnits;
                sy += dyUnits;
            }
            _lastRawNorm[c.Id] = (c.X, c.Y);
        }

        if (_fallbackDownCount == 0)
        {
            _fallbackDownTickMs = Environment.TickCount64;
            _fallbackDownX = raw[0].X;
            _fallbackDownY = raw[0].Y;
            _fallbackMoved = false;
        }
        else
        {
            double moveDist = Math.Sqrt(Math.Pow((raw[0].X - _fallbackDownX) * 10000.0, 2) + Math.Pow((raw[0].Y - _fallbackDownY) * 6000.0, 2));
            if (moveDist > 40 || Math.Abs(sx) > 30 || Math.Abs(sy) > 30) _fallbackMoved = true;
        }

        if (count == 1)
        {
            double cursorGain = _scaler.CursorSensitivity;
            int screenW = OperatingSystem.IsWindows() ? GetSystemMetrics(0) : 1920;
            if (screenW <= 0) screenW = 1920;
            double pixelFactor = screenW / 7000.0 * cursorGain;
            double rawDx = sx / count * pixelFactor;
            double rawDy = sy / count * pixelFactor;
            // 平滑系数：慢速小幅抖动衰减，大幅快速移动仍跟随；不引入固定延迟队列。
            double speed = Math.Sqrt(rawDx * rawDx + rawDy * rawDy);
            double alpha = Math.Min(1.0, 0.45 + speed / 90.0);
            _smoothDx += (rawDx - _smoothDx) * alpha;
            _smoothDy += (rawDy - _smoothDy) * alpha;
            double accX = _smoothDx + _fracDx;
            double accY = _smoothDy + _fracDy;
            int mx = (int)Math.Round(accX, MidpointRounding.AwayFromZero);
            int my = (int)Math.Round(accY, MidpointRounding.AwayFromZero);
            _fracDx = accX - mx;
            _fracDy = accY - my;
            if (mx != 0 || my != 0) SendMouseMove(mx, my);
        }
        else if (count == 2)
        {
            _wheelAccum += sy / count * _scaler.ScrollSensitivity;
            while (_wheelAccum >= 140)
            {
                MouseWheel(120);
                _wheelAccum -= 140;
            }
            while (_wheelAccum <= -140)
            {
                MouseWheel(-120);
                _wheelAccum += 140;
            }
        }
        _fallbackDownCount = count;
    }

    private void ReleaseFallbackAll()
    {
        if (_fallbackDownCount > 0)
        {
            if (OperatingSystem.IsWindows() && _mode == ModeSendInput)
            {
                // 左右键分别发送抬起事件
                var inputs = new[]
                {
                    new WIN_INPUT { type = 0, mi = new MOUSEINPUT { dwFlags = MOUSEEVENTF_LEFTUP } },
                    new WIN_INPUT { type = 0, mi = new MOUSEINPUT { dwFlags = MOUSEEVENTF_RIGHTUP } },
                };
                SendInput(2, inputs, Marshal.SizeOf<WIN_INPUT>());
            }
            else if (_linux != null)
            {
                _linux.ReleaseAllMouse();
            }
        }
    }

    // ---------------- Win32 原生接口声明 ----------------

    private const uint PT_TOUCHPAD = 5;
    private const uint FLAG_ACTIVE = 0x00004006;  // INRANGE(0x2) | INCONTACT(0x4) | CONFIDENCE(0x4000)
    private const uint FLAG_RELEASE = 0x00004000; // CONFIDENCE（清除 INRANGE/INCONTACT 表示抬起）

    private const uint MOUSEEVENTF_MOVE = 0x0001;
    private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    private const uint MOUSEEVENTF_LEFTUP = 0x0004;
    private const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
    private const uint MOUSEEVENTF_RIGHTUP = 0x0010;
    private const uint MOUSEEVENTF_WHEEL = 0x0800;

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X; public int Y; }

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT { public int Left, Top, Right, Bottom; }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINTER_INFO
    {
        public uint pointerType;
        public uint pointerId;
        public uint frameId;
        public uint pointerFlags;
        public IntPtr sourceDevice;
        public IntPtr hwndTarget;
        public POINT ptPixelLocation;
        public POINT ptHimetricLocation;
        public POINT ptPixelLocationRaw;
        public POINT ptHimetricLocationRaw;
        public uint dwTime;
        public uint historyCount;
        public int InputData;
        public uint dwKeyStates;
        public ulong PerformanceCount;
        public uint ButtonChangeType;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct TOUCH_INFO
    {
        public POINTER_INFO pointerInfo;
        public uint touchFlags;
        public uint touchMask;
        public RECT rcContact;
        public RECT rcContactRaw;
        public uint orientation;
        public uint pressure;
    }

    [StructLayout(LayoutKind.Sequential, Size = 152)]
    private struct SYNTH_INPUT
    {
        public uint Type;
        public TOUCH_INFO Data;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PARAMS
    {
        public uint pointerType;
        public uint maxCount;
        public uint feedbackMode;
        public IntPtr hMonitor;
        public uint deviceWidth;
        public uint deviceHeight;
        public uint options;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public UIntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct WIN_INPUT
    {
        public uint type;
        public MOUSEINPUT mi;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct RTL_OSVERSIONINFOEX
    {
        public uint dwOSVersionInfoSize;
        public uint dwMajorVersion;
        public uint dwMinorVersion;
        public uint dwBuildNumber;
        public uint dwPlatformId;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
        public string szCSDVersion;
    }

    [DllImport("ntdll.dll", CharSet = CharSet.Unicode)]
    private static extern int RtlGetVersion(ref RTL_OSVERSIONINFOEX lpVersionInformation);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr CreateSyntheticPointerDevice2(ref PARAMS pParams);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern int InjectSyntheticPointerInput(IntPtr hDevice, [In] SYNTH_INPUT[] pInputs, uint count);

    [DllImport("user32.dll")]
    private static extern void DestroySyntheticPointerDevice(IntPtr hDevice);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint SendInput(uint nInputs, [In] WIN_INPUT[] pInputs, int cbSize);

    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int nIndex);

    public static int GetWindowsBuildNumber()
    {
        if (!OperatingSystem.IsWindows()) return 0;
        try
        {
            var info = new RTL_OSVERSIONINFOEX { dwOSVersionInfoSize = (uint)Marshal.SizeOf<RTL_OSVERSIONINFOEX>(), szCSDVersion = "" };
            if (RtlGetVersion(ref info) == 0) return (int)info.dwBuildNumber;
        }
        catch { }
        return Environment.OSVersion.Version.Build;
    }

    private bool TryCreateNativeDevice(out IntPtr handle, out string error)
    {
        handle = IntPtr.Zero;
        error = "";
        if (!OperatingSystem.IsWindows() || !Environment.Is64BitProcess)
        {
            error = "非 Windows 或非 x64 进程";
            return false;
        }
        if (Marshal.SizeOf<POINTER_INFO>() != 96 || Marshal.SizeOf<TOUCH_INFO>() != 144 || Marshal.SizeOf<SYNTH_INPUT>() != 152)
        {
            error = "POINTER_INFO 结构体布局尺寸不匹配";
            return false;
        }
        try
        {
            var p = new PARAMS
            {
                pointerType = PT_TOUCHPAD,
                maxCount = TouchpadWire.MaxContacts,
                feedbackMode = 3,
                hMonitor = IntPtr.Zero,
                deviceWidth = 10000,
                deviceHeight = 6000,
                options = 1,
            };
            IntPtr h = CreateSyntheticPointerDevice2(ref p);
            if (h != IntPtr.Zero)
            {
                handle = h;
                return true;
            }
            error = "CreateSyntheticPointerDevice2 返回空句柄，Win32=" + Marshal.GetLastWin32Error();
            return false;
        }
        catch (Exception ex)
        {
            error = ex.Message;
            return false;
        }
    }

    private void ApplyNative(List<TouchContact> incomingScaled)
    {
        var incoming = new Dictionary<int, (int X, int Y)>();
        foreach (var c in incomingScaled)
        {
            if (!incoming.ContainsKey(c.Id) && incoming.Count < TouchpadWire.MaxContacts)
                incoming[c.Id] = (Round(c.X * 10000.0), Round(c.Y * 6000.0));
        }

        var oldIds = new HashSet<int>(_slots.Keys);
        var gone = oldIds.Where(id => !incoming.ContainsKey(id)).ToList();

        if (gone.Count > 0)
        {
            var releaseFrame = new List<(int Slot, (int X, int Y) Pos, bool Down)>();
            foreach (int src in _slots.Keys)
                if (incoming.TryGetValue(src, out var pos))
                    releaseFrame.Add((_slots[src], pos, true));
            foreach (int src in gone)
                if (_positions.TryGetValue(src, out var lastPos))
                    releaseFrame.Add((_slots[src], lastPos, false));
            SendNativeFrame(releaseFrame);
            foreach (int src in gone)
            {
                _slots.Remove(src);
                _positions.Remove(src);
            }
        }

        foreach (var kv in incoming)
        {
            int src = kv.Key;
            if (!_slots.ContainsKey(src))
            {
                int slot = Enumerable.Range(0, TouchpadWire.MaxContacts).First(s => !_slots.ContainsValue(s));
                _slots[src] = slot;
                _positions[src] = kv.Value;
            }
        }

        if (incoming.Count > 0)
        {
            var frame = _slots
                .Where(kv => incoming.ContainsKey(kv.Key))
                .Select(kv => (kv.Value, incoming[kv.Key], true))
                .ToList();
            SendNativeFrame(frame);
            foreach (var kv in incoming) _positions[kv.Key] = kv.Value;
        }
    }

    private void SendNativeFrame(List<(int Slot, (int X, int Y) Pos, bool Down)> entries)
    {
        if (entries.Count == 0) return;
        if (_device == IntPtr.Zero) throw new InvalidOperationException("原生触控设备句柄为空");

        uint stamp = (uint)(Environment.TickCount + _timeOffset);
        _timeOffset += 2; // 保证同毫秒内多帧时间戳严格递增
        var arr = new SYNTH_INPUT[entries.Count];
        for (int i = 0; i < entries.Count; i++)
        {
            var (slot, pos, down) = entries[i];
            arr[i] = new SYNTH_INPUT
            {
                Type = PT_TOUCHPAD,
                Data = new TOUCH_INFO
                {
                    pointerInfo = new POINTER_INFO
                    {
                        pointerType = PT_TOUCHPAD,
                        pointerId = (uint)(slot + 1),
                        pointerFlags = down ? FLAG_ACTIVE : FLAG_RELEASE,
                        ptHimetricLocation = new POINT { X = pos.X, Y = pos.Y },
                        dwTime = stamp,
                    },
                },
            };
        }
        int ok = InjectSyntheticPointerInput(_device, arr, (uint)arr.Length);
        if (ok == 0) throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
    }

    private int _timeOffset;
    private static int Round(double v) => (int)Math.Round(v);

    private void SafeDestroyDevice()
    {
        if (_device != IntPtr.Zero)
        {
            try { DestroySyntheticPointerDevice(_device); } catch { }
            _device = IntPtr.Zero;
        }
    }

    private void SendMouseMove(int dx, int dy)
    {
        if (_mode == ModeLinuxUinput || _mode == ModeLinuxXTest)
        {
            _linux?.MouseMoveRelative(dx, dy);
            return;
        }
        if (!OperatingSystem.IsWindows()) return;
        var input = new WIN_INPUT { type = 0, mi = new MOUSEINPUT { dx = dx, dy = dy, dwFlags = MOUSEEVENTF_MOVE } };
        SendInput(1, new[] { input }, Marshal.SizeOf<WIN_INPUT>());
    }

    private void MouseButtonEvent(uint winFlags, bool right, bool clickTap)
    {
        if (_mode == ModeLinuxUinput || _mode == ModeLinuxXTest)
        {
            if (_linux == null) return;
            if (clickTap) { _linux.MouseButton(right ? 3 : 1, true); _linux.MouseButton(right ? 3 : 1, false); }
            else if (!right && (winFlags & MOUSEEVENTF_LEFTDOWN) != 0) _linux.MouseButton(1, true);
            else if (!right && (winFlags & MOUSEEVENTF_LEFTUP) != 0) _linux.MouseButton(1, false);
            else if (right && (winFlags & MOUSEEVENTF_RIGHTDOWN) != 0) _linux.MouseButton(3, true);
            return;
        }
        if (!OperatingSystem.IsWindows()) return;
        uint flag = clickTap ? (right ? (MOUSEEVENTF_RIGHTDOWN | MOUSEEVENTF_RIGHTUP) : (MOUSEEVENTF_LEFTDOWN | MOUSEEVENTF_LEFTUP)) : winFlags;
        var input = new WIN_INPUT { type = 0, mi = new MOUSEINPUT { dwFlags = flag } };
        SendInput(1, new[] { input }, Marshal.SizeOf<WIN_INPUT>());
    }

    private void MouseWheel(int data)
    {
        if (_mode == ModeLinuxUinput || _mode == ModeLinuxXTest)
        {
            _linux?.MouseWheel(data / 120);
            return;
        }
        if (!OperatingSystem.IsWindows()) return;
        var input = new WIN_INPUT { type = 0, mi = new MOUSEINPUT { mouseData = unchecked((uint)data), dwFlags = MOUSEEVENTF_WHEEL } };
        SendInput(1, new[] { input }, Marshal.SizeOf<WIN_INPUT>());
    }

    private static Action<string>? _logSink;
    /// <summary>可选日志回调（由上层注入 AppLog），Core 自身不依赖桌面日志器。</summary>
    public static void SetLogger(Action<string> sink) => _logSink = sink;
    internal static void LogMessage(string msg) => _logSink?.Invoke(msg);
    private static void TryLog(string msg) => LogMessage(msg);

    public void Dispose()
    {
        lock (_sync)
        {
            if (_disposed) return;
            try { ReleaseInternal(); } catch { }
            CleanupBackendsLocked();
            _disposed = true;
        }
    }
}

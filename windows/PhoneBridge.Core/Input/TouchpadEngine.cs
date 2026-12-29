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
/// Windows 触控板输入注入器：
/// 1) Windows 10/11 优先使用 user32 CreateSyntheticPointerDevice2 + InjectSyntheticPointerInput（PT_TOUCHPAD 原生系统手势，无需安装任何驱动）；
/// 2) 不可用时自动回退 Win32 SendInput 相对鼠标移动/左右键点击/滚轮（兼容旧系统）。
/// 所有公共方法内部串行加锁，保证触点帧顺序与线程安全。
/// </summary>
public sealed class TouchpadEngine : IDisposable
{
    public const string ModeNativeTouchpad = "touchpad-native";
    public const string ModeSendInput = "sendinput-mouse";

    private readonly object _sync = new();
    private readonly GestureScaler _scaler = new();
    private IntPtr _device = IntPtr.Zero;
    private string _mode = ModeSendInput;
    private bool _disposed;

    // 触点槽位与原生注入位置（用于合成释放帧）
    private readonly Dictionary<int, int> _slots = new();          // 源触点 id -> 槽位 0..4
    private readonly Dictionary<int, (int X, int Y)> _positions = new(); // 源触点 id -> 上次位置
    private long _lastClockMs = Stopwatch.GetTimestamp();

    // SendInput 回退状态
    private readonly Dictionary<int, (float X, float Y)> _lastRawNorm = new();
    private int _fallbackDownCount;
    private long _fallbackDownTickMs;
    private float _fallbackDownX, _fallbackDownY;
    private bool _fallbackMoved;
    private int _twoFingerMaxCount;
    private bool _twoFingerGesture;
    private double _wheelAccum;

    public TouchpadEngine(bool enabled = true, double cursorSensitivity = 1.5, double scrollSensitivity = 1.0, double pinchSensitivity = 1.0)
    {
        Enabled = enabled;
        CursorSensitivity = cursorSensitivity;
        ScrollSensitivity = scrollSensitivity;
        PinchSensitivity = pinchSensitivity;
        _mode = TryCreateNativeDevice();
        if (_mode == ModeSendInput && RuntimeInformation.IsOSPlatform(OSPlatform.Windows))
        {
            TryLog("CreateSyntheticPointerDevice2 不可用，触控板回退到 SendInput 鼠标模式");
        }
    }

    public bool Enabled { get; private set; }
    public string Mode => _mode;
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
        List<TouchContact> contacts;
        if (!TouchpadWire.TryDecode(payload, out contacts)) return;
        lock (_sync)
        {
            if (!Enabled || _disposed)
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
        var scaled = _scaler.Convert(contacts);
        if (_mode == ModeNativeTouchpad)
        {
            try { ApplyNative(scaled); }
            catch (Exception ex)
            {
                TryLog($"原生触控注入失败，切换 SendInput 回退: {ex.Message}");
                SafeDestroyDevice();
                _mode = ModeSendInput;
                ApplyFallback(contacts);
            }
        }
        else
        {
            ApplyFallback(contacts);
        }
    }

    private void ReleaseInternal()
    {
        try
        {
            if (_mode == ModeNativeTouchpad) ApplyNative(new List<TouchContact>());
            else ReleaseFallbackAll();
        }
        catch (Exception ex)
        {
            TryLog($"触控板释放异常: {ex.Message}");
        }
        _lastRawNorm.Clear();
        _fallbackDownCount = 0;
        _wheelAccum = 0;
        _twoFingerMaxCount = 0;
        _twoFingerGesture = false;
    }

    private int NextTimeStampMs()
    {
        long now = Stopwatch.GetTimestamp();
        long elapsedMs = (now - _lastClockMs) * 1000L / Stopwatch.Frequency;
        _lastClockMs = now;
        return (int)Math.Max(1, Math.Min(elapsedMs, 10000));
    }

    private void ApplyNative(List<TouchContact> incomingScaled)
    {
        // 源触点 id -> 缩放后归一化位置
        var incoming = new Dictionary<int, (int X, int Y)>();
        foreach (var c in incomingScaled)
        {
            if (!incoming.ContainsKey(c.Id) && incoming.Count < TouchpadWire.MaxContacts)
                incoming[c.Id] = (Round(c.X * 10000.0), Round(c.Y * 6000.0));
        }

        var oldIds = new HashSet<int>(_slots.Keys);
        var newIds = new HashSet<int>(incoming.Keys);
        var gone = oldIds.Where(id => !newIds.Contains(id)).ToList();
        var added = newIds.Where(id => !_slots.ContainsKey(id)).ToList();
        int before = oldIds.Count;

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
            foreach (var kv in incoming)
                if (_slots.ContainsKey(kv.Key))
                    _positions[kv.Key] = kv.Value;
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

        if (added.Count > 0 || (gone.Count == 0 && incoming.Count > 0))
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
                        pointerId = (uint)slot,
                        pointerFlags = down ? FLAG_ACTIVE : FLAG_RELEASE,
                        ptHimetricLocation = new POINT { X = pos.X, Y = pos.Y },
                        dwTime = (uint)(Environment.TickCount),
                    },
                },
            };
        }
        // 使用单调递增时间戳（同帧所有触点共享同一时间戳，逐帧保证递增）
        uint stamp = (uint)(Environment.TickCount + (int)_timeOffset);
        _timeOffset += 2; // 同毫秒内多帧也不会时间戳回退
        for (int i = 0; i < arr.Length; i++) arr[i].Data.pointerInfo.dwTime = stamp;
        int ok = InjectSyntheticPointerInput(_device, arr, (uint)arr.Length);
        if (ok == 0) throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
    }

    private int _timeOffset;
    private static int Round(double v) => (int)Math.Round(v);

    // ---------------- SendInput 回退 ----------------

    private void ApplyFallback(List<TouchContact> raw)
    {
        if (!RuntimeInformation.IsOSPlatform(OSPlatform.Windows)) return;
        int count = raw.Count;
        if (count == 0)
        {
            if (_fallbackDownCount > 0 && Environment.TickCount64 - _fallbackDownTickMs < 220 && !_fallbackMoved)
            {
                if (_twoFingerGesture || _twoFingerMaxCount >= 2)
                    MouseEvent(MOUSEEVENTF_RIGHTDOWN | MOUSEEVENTF_RIGHTUP, 0, 0, 0);
                else
                    MouseEvent(MOUSEEVENTF_LEFTDOWN | MOUSEEVENTF_LEFTUP, 0, 0, 0);
            }
            _lastRawNorm.Clear();
            _fallbackDownCount = 0;
            _wheelAccum = 0;
            _twoFingerMaxCount = 0;
            _twoFingerGesture = false;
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
            int screenW = GetSystemMetrics(0);
            if (screenW <= 0) screenW = 1920;
            double pixelFactor = screenW / 7000.0 * cursorGain;
            int mx = (int)Math.Round(sx / count * pixelFactor);
            int my = (int)Math.Round(sy / count * pixelFactor);
            if (mx != 0 || my != 0) SendMouseMove(mx, my);
        }
        else if (count == 2)
        {
            _wheelAccum += sy / count * _scaler.ScrollSensitivity;
            while (_wheelAccum >= 140)
            {
                MouseEvent(MOUSEEVENTF_WHEEL, 0, 0, 120);
                _wheelAccum -= 140;
            }
            while (_wheelAccum <= -140)
            {
                MouseEvent(MOUSEEVENTF_WHEEL, 0, 0, -120);
                _wheelAccum += 140;
            }
        }
        _fallbackDownCount = count;
    }

    private void ReleaseFallbackAll()
    {
        if (_fallbackDownCount > 0) MouseEvent(MOUSEEVENTF_LEFTUP | MOUSEEVENTF_RIGHTUP, 0, 0, 0);
        _fallbackDownCount = 0;
    }

    // ---------------- Win32 原生接口声明 ----------------

    private const uint PT_TOUCHPAD = 5;
    private const uint FLAG_ACTIVE = 0x00004006;  // CONFIDENCE | INRANGE | INCONTACT
    private const uint FLAG_RELEASE = 0x00004000; // CONFIDENCE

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

    private string TryCreateNativeDevice()
    {
        if (!RuntimeInformation.IsOSPlatform(OSPlatform.Windows) || !Environment.Is64BitProcess) return ModeSendInput;
        // 验证结构体尺寸与 x64 原生布局完全一致（96/144/152）
        if (Marshal.SizeOf<POINTER_INFO>() != 96 || Marshal.SizeOf<TOUCH_INFO>() != 144 || Marshal.SizeOf<SYNTH_INPUT>() != 152)
            return ModeSendInput;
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
            return h != IntPtr.Zero ? ModeNativeTouchpad : ModeSendInput;
        }
        catch (Exception)
        {
            return ModeSendInput;
        }
    }

    private void SafeDestroyDevice()
    {
        if (_device != IntPtr.Zero)
        {
            try { DestroySyntheticPointerDevice(_device); } catch { }
            _device = IntPtr.Zero;
        }
    }

    private static void SendMouseMove(int dx, int dy)
    {
        if (!RuntimeInformation.IsOSPlatform(OSPlatform.Windows)) return;
        var input = new WIN_INPUT { type = 0, mi = new MOUSEINPUT { dx = dx, dy = dy, dwFlags = MOUSEEVENTF_MOVE } };
        SendInput(1, new[] { input }, Marshal.SizeOf<WIN_INPUT>());
    }

    private static void MouseEvent(uint flags, int dx, int dy, int data)
    {
        if (!RuntimeInformation.IsOSPlatform(OSPlatform.Windows)) return;
        var input = new WIN_INPUT { type = 0, mi = new MOUSEINPUT { dx = dx, dy = dy, dwFlags = flags, mouseData = (uint)data } };
        SendInput(1, new[] { input }, Marshal.SizeOf<WIN_INPUT>());
    }

    private static Action<string>? _logSink;
    /// <summary>可选日志回调（由上层注入 AppLog），Core 自身不依赖桌面日志器。</summary>
    public static void SetLogger(Action<string> sink) => _logSink = sink;
    private static void TryLog(string msg) => _logSink?.Invoke(msg);

    public void Dispose()
    {
        lock (_sync)
        {
            if (_disposed) return;
            _disposed = true;
            try { ReleaseInternal(); } catch { }
            SafeDestroyDevice();
        }
    }
}

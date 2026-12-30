using System.Runtime.InteropServices;
using System.Text;

namespace PhoneBridge.Core.Input;

/// <summary>
/// Linux 跨发行版输入注入后端（非 Windows 专用，内部封装原生调用）：
/// 优先级 1：/dev/uinput 虚拟键鼠设备（Wayland / X11 / 无桌面环境通用，需当前用户有 /dev/uinput 读写权限）。
/// 优先级 2：X11 XTest 扩展（无 uinput 权限时自动降级；仅 X11/Xwayland 会话可用）。
/// 中文/Unicode 文本在 X11 下通过临时空闲 keycode 重映射 keysym 实现无损输入；纯 uinput 环境使用 IBus/GTK 标准 Ctrl+Shift+U 序列。
/// 所有失败均安全降级返回 false，不抛平台异常。
/// </summary>
internal sealed class LinuxInputBackend : IDisposable
{
    public const string BackendUinput = "linux-uinput";
    public const string BackendXTest = "linux-xtest";
    public const string BackendNone = "linux-none";

    private int _uinputFd = -1;
    private IntPtr _display = IntPtr.Zero;
    private ushort _spareKeycode;
    private int _origKeysPerKeycode = 1;
    private bool _disposed;

    public string ActiveBackend { get; private set; } = BackendNone;
    public string LastError { get; private set; } = "";

    private LinuxInputBackend() { }

    public static LinuxInputBackend? CreateAndInitialize(out string backend, out string error)
    {
        backend = BackendNone;
        error = "";
        if (!OperatingSystem.IsLinux()) return null;

        var inst = new LinuxInputBackend();
        if (inst.TryInitUinput())
        {
            backend = BackendUinput;
            error = inst.LastError;
            return inst;
        }

        if (inst.TryInitX11())
        {
            backend = BackendXTest;
            error = "uinput 不可用，已降级 X11 XTest（" + inst.LastError + "）";
            return inst;
        }

        inst.Dispose();
        error = inst.LastError + "；且 X11 XTest 不可用";
        return null;
    }

    // ==================== uinput ====================

    private bool TryInitUinput()
    {
        try
        {
            const int O_WRONLY_NONBLOCK = 0x0001 | 0x0800;
            _uinputFd = open("/dev/uinput", O_WRONLY_NONBLOCK);
            if (_uinputFd < 0)
            {
                LastError = $"无法打开 /dev/uinput（errno={Marshal.GetLastWin32Error()}，请检查 uinput 权限/udev 规则）";
                return false;
            }

            IoctlInt(UI_SET_EVBIT, EV_KEY);
            IoctlInt(UI_SET_EVBIT, EV_REL);
            IoctlInt(UI_SET_RELBIT, REL_X);
            IoctlInt(UI_SET_RELBIT, REL_Y);
            IoctlInt(UI_SET_RELBIT, REL_WHEEL);
            for (ushort k = 1; k <= 248; k++)
            {
                IoctlInt(UI_SET_KEYBIT, k);
            }

            IntPtr setup = Marshal.AllocHGlobal(92);
            try
            {
                for (int i = 0; i < 92; i++) Marshal.WriteByte(setup, i, 0);
                ushort bus = 0x03; // BUS_VIRTUAL
                Marshal.WriteByte(setup, 0, (byte)(bus & 0xFF));
                Marshal.WriteByte(setup, 1, (byte)(bus >> 8));
                WriteU16(setup, 2, 0x5042);
                WriteU16(setup, 4, 0x5450);
                WriteU16(setup, 6, 1);
                byte[] name = Encoding.ASCII.GetBytes("PhoneBridge Virtual Touchpad/Keyboard");
                for (int i = 0; i < name.Length && i < 79; i++) Marshal.WriteByte(setup, 8 + i, name[i]);

                if (ioctl(_uinputFd, UI_DEV_SETUP, setup) < 0)
                {
                    LastError = $"UI_DEV_SETUP 失败（errno={Marshal.GetLastWin32Error()}）";
                    CloseUinput();
                    return false;
                }
            }
            finally
            {
                Marshal.FreeHGlobal(setup);
            }

            if (ioctl(_uinputFd, UI_DEV_CREATE, IntPtr.Zero) < 0)
            {
                LastError = $"UI_DEV_CREATE 失败（errno={Marshal.GetLastWin32Error()}）";
                CloseUinput();
                return false;
            }

            Thread.Sleep(150); // 等待 udev/libinput 识别设备
            return true;
        }
        catch (Exception ex)
        {
            LastError = "uinput 初始化异常：" + ex.Message;
            CloseUinput();
            return false;
        }
    }

    private void IoctlInt(ulong request, int value)
    {
        IntPtr p = Marshal.AllocHGlobal(4);
        try
        {
            Marshal.WriteInt32(p, value);
            ioctl(_uinputFd, request, p);
        }
        finally
        {
            Marshal.FreeHGlobal(p);
        }
    }

    private void WriteU16(IntPtr p, int offset, ushort v)
    {
        Marshal.WriteByte(p, offset, (byte)(v & 0xFF));
        Marshal.WriteByte(p, offset + 1, (byte)(v >> 8));
    }

    private void EmitUinput(ushort type, ushort code, int value)
    {
        if (_uinputFd < 0) return;
        int size = IntPtr.Size == 8 ? 24 : 16;
        byte[] ev = new byte[size];
        int off = IntPtr.Size == 8 ? 16 : 8;
        ev[off] = (byte)(type & 0xFF);
        ev[off + 1] = (byte)(type >> 8);
        ev[off + 2] = (byte)(code & 0xFF);
        ev[off + 3] = (byte)(code >> 8);
        byte[] val = BitConverter.GetBytes(value);
        Array.Copy(val, 0, ev, off + 4, 4);

        IntPtr buf = Marshal.AllocHGlobal(size);
        try
        {
            Marshal.Copy(ev, 0, buf, size);
            write(_uinputFd, buf, (UIntPtr)size);
        }
        finally
        {
            Marshal.FreeHGlobal(buf);
        }
    }

    private void SynUinput() => EmitUinput(EV_SYN, SYN_REPORT, 0);

    private void CloseUinput()
    {
        if (_uinputFd >= 0)
        {
            try { ioctl(_uinputFd, UI_DEV_DESTROY, IntPtr.Zero); } catch { }
            try { close(_uinputFd); } catch { }
            _uinputFd = -1;
        }
    }

    // ==================== X11 / XTest ====================

    private bool TryInitX11()
    {
        try
        {
            string? dispEnv = Environment.GetEnvironmentVariable("DISPLAY");
            _display = XOpenDisplay(IntPtr.Zero);
            if (_display == IntPtr.Zero)
            {
                LastError = string.IsNullOrEmpty(dispEnv) ? "DISPLAY 未设置（Wayland 纯会话需 uinput 权限）" : $"无法连接 X Server {dispEnv}";
                return false;
            }

            // 找一个当前未映射任何 keysym 的空闲 keycode，用于注入 Unicode 字符
            XDisplayKeycodes(_display, out int minKeycode, out int maxKeycode);
            int keysPer = 1;
            IntPtr map = XGetKeyboardMapping(_display, minKeycode, maxKeycode - minKeycode + 1, out keysPer);
            _origKeysPerKeycode = Math.Max(1, keysPer);
            try
            {
                if (map != IntPtr.Zero)
                {
                    for (int kc = maxKeycode; kc >= Math.Max(minKeycode, 8); kc--)
                    {
                        bool allZero = true;
                        for (int j = 0; j < keysPer; j++)
                        {
                            IntPtr symPtr = IntPtr.Add(map, ((kc - minKeycode) * keysPer + j) * sizeof(ulong));
                            if (Marshal.ReadInt64(symPtr) != 0) { allZero = false; break; }
                        }
                        if (allZero && kc >= 8)
                        {
                            _spareKeycode = (ushort)kc;
                            break;
                        }
                    }
                }
            }
            finally
            {
                if (map != IntPtr.Zero) XFree(map);
            }

            return true;
        }
        catch (DllNotFoundException)
        {
            LastError = "系统缺少 libX11 / libXtst";
            _display = IntPtr.Zero;
            return false;
        }
        catch (Exception ex)
        {
            LastError = "X11 初始化失败：" + ex.Message;
            return false;
        }
    }

    // ==================== 公共输入方法 ====================

    public void MouseMoveRelative(int dx, int dy)
    {
        if (dx == 0 && dy == 0) return;
        if (_uinputFd >= 0)
        {
            EmitUinput(EV_REL, REL_X, dx);
            EmitUinput(EV_REL, REL_Y, dy);
            SynUinput();
        }
        else if (_display != IntPtr.Zero)
        {
            XTestFakeRelativeMotionEvent(_display, dx, dy, 0);
            XFlush(_display);
        }
    }

    public void MouseButton(int button, bool down)
    {
        if (_uinputFd >= 0)
        {
            EmitUinput(EV_KEY, button == 3 ? (ushort)BTN_RIGHT : (ushort)BTN_LEFT, down ? 1 : 0);
            SynUinput();
        }
        else if (_display != IntPtr.Zero)
        {
            XTestFakeButtonEvent(_display, (uint)button, down ? 1 : 0, 0);
            XFlush(_display);
        }
    }

    public void MouseWheel(int clicks120)
    {
        if (clicks120 == 0) return;
        if (_uinputFd >= 0)
        {
            EmitUinput(EV_REL, REL_WHEEL, clicks120 > 0 ? 1 : -1);
            SynUinput();
        }
        else if (_display != IntPtr.Zero)
        {
            uint btn = clicks120 > 0 ? 4u : 5u;
            for (int i = 0; i < Math.Abs(clicks120); i++)
            {
                XTestFakeButtonEvent(_display, btn, 1, 0);
                XTestFakeButtonEvent(_display, btn, 0, 0);
            }
            XFlush(_display);
        }
    }

    public void ReleaseAllMouse()
    {
        MouseButton(1, false);
        MouseButton(3, false);
    }

    public void SendLinuxKey(ushort linuxKey, bool down)
    {
        if (linuxKey == 0) return;
        if (_uinputFd >= 0)
        {
            EmitUinput(EV_KEY, linuxKey, down ? 1 : 0);
            SynUinput();
            return;
        }
        uint keysym = LinuxKeycodeToXKeysym(linuxKey);
        if (keysym != 0) SendXKeySym(keysym, down);
    }

    public void TapLinuxKey(ushort linuxKey)
    {
        SendLinuxKey(linuxKey, true);
        SendLinuxKey(linuxKey, false);
    }

    public void SendXKeySym(uint keysym, bool down)
    {
        if (_display == IntPtr.Zero || keysym == 0) return;
        ushort kc = XKeysymToKeycode(_display, keysym);
        if (kc != 0)
        {
            XTestFakeKeyEvent(_display, kc, down ? 1 : 0, 0);
            XFlush(_display);
        }
    }

    /// <summary>注入 Unicode 字符串（支持中文与 emoji，按 Unicode 码点逐个发送）。</summary>
    public void SendUnicodeText(string text)
    {
        if (string.IsNullOrEmpty(text)) return;

        if (_display != IntPtr.Zero)
        {
            if (_spareKeycode == 0)
            {
                // 找不到空闲 keycode 时退化为临时占用 255 并恢复原映射
                XDisplayKeycodes(_display, out _, out int maxKc);
                _spareKeycode = (ushort)Math.Max(8, maxKc);
            }

            int len = _origKeysPerKeycode * 4;
            uint[] restore = new uint[len];
            for (int i = 0; i < len; i++) restore[i] = (uint)(0xFFFFFF); // NoSymbol

            foreach (var rune in text.EnumerateRunes())
            {
                uint cp = (uint)rune.Value;
                uint keysym = cp switch
                {
                    >= 0x20 and <= 0x7E => cp,
                    >= 0xA0 and <= 0xFF => cp,
                    _ => 0x01000000u | cp,
                };

                uint[] mapping = new uint[_origKeysPerKeycode];
                mapping[0] = keysym;
                if (mapping.Length > 1) mapping[1] = keysym;
                for (int i = 2; i < mapping.Length; i++) mapping[i] = 0xFFFFFF; // NoSymbol

                SetSpareKeycodeMapping(mapping);
                XTestFakeKeyEvent(_display, _spareKeycode, 1, 0);
                XTestFakeKeyEvent(_display, _spareKeycode, 0, 0);
                XFlush(_display);
            }

            // 恢复空闲 keycode 为全 NoSymbol
            for (int i = 0; i < _origKeysPerKeycode; i++) restore[i] = 0xFFFFFF;
            SetSpareKeycodeMapping(restore);
        }
        else if (_uinputFd >= 0)
        {
            // 纯 uinput（无 X11）：使用 IBus / GTK 标准 Ctrl+Shift+U hex Enter 输入法序列
            foreach (var rune in text.EnumerateRunes())
            {
                string hex = rune.Value.ToString("x");
                SendLinuxKey(29, true);  // KEY_LEFTCTRL
                SendLinuxKey(42, true);  // KEY_LEFTSHIFT
                SendLinuxKey(22, true); SendLinuxKey(22, false); // 'u' = KEY_U(22)
                SendLinuxKey(42, false);
                SendLinuxKey(29, false);
                foreach (char c in hex)
                {
                    if (TryMapVkToLinux(c >= 'a' && c <= 'f' ? (c - 'a' + 'A') : c, out ushort lk, out _))
                        SendLinuxKey(lk, true);
                    if (TryMapVkToLinux(c >= 'a' && c <= 'f' ? (c - 'a' + 'A') : c, out lk, out _))
                        SendLinuxKey(lk, false);
                }
                SendLinuxKey(28, true); SendLinuxKey(28, false); // Enter
            }
        }
    }

    private void SetSpareKeycodeMapping(uint[] syms)
    {
        int count = syms.Length;
        IntPtr arr = Marshal.AllocHGlobal(count * sizeof(ulong));
        try
        {
            for (int i = 0; i < count; i++) Marshal.WriteInt64(arr, i * sizeof(ulong), syms[i]);
            XChangeKeyboardMapping(_display, _spareKeycode, _origKeysPerKeycode, arr, count / _origKeysPerKeycode);
            XSync(_display, 0);
        }
        finally
        {
            Marshal.FreeHGlobal(arr);
        }
    }

    private static uint LinuxKeycodeToXKeysym(ushort lk) => lk switch
    {
        1 => 0xFF1B,     // Esc
        14 => 0xFF08,    // BackSpace
        15 => 0xFF09,    // Tab
        28 => 0xFF0D,    // Return
        57 => 0x20,      // Space
        103 => 0xFF52,   // Up
        105 => 0xFF51,   // Left
        106 => 0xFF53,   // Right
        108 => 0xFF54,   // Down
        102 => 0xFF50,   // Home
        107 => 0xFF57,   // End
        104 => 0xFF55,   // PageUp
        109 => 0xFF56,   // PageDown
        110 => 0xFF63,   // Insert
        111 => 0xFFFF,   // Delete
        29 => 0xFFE3,    // LeftCtrl
        42 => 0xFFE1,    // LeftShift
        56 => 0xFFE9,    // LeftAlt
        125 => 0xFFEB,   // LeftMeta
        >= 59 and <= 68 => 0xFFBEu + (uint)(lk - 59), // F1..F10
        87 => 0xFFC7,    // F11
        88 => 0xFFC8,    // F12
        >= 30 and <= 55 => (uint)(lk switch
        {
            30 => 'a', 48 => 'b', 46 => 'c', 32 => 'd', 18 => 'e', 33 => 'f', 34 => 'g', 35 => 'h',
            23 => 'i', 36 => 'j', 37 => 'k', 38 => 'l', 50 => 'm', 49 => 'n', 24 => 'o', 25 => 'p',
            16 => 'q', 19 => 'r', 31 => 's', 20 => 't', 22 => 'u', 47 => 'v', 45 => 'w', 17 => 'x',
            21 => 'y', 44 => 'z', _ => 0
        }),
        _ => 0,
    };

    /// <summary>
    /// 将 Windows 虚拟键码 VK（跨平台线协议统一使用 VK 码）映射到 Linux input-event-codes.h 的 KEY_* 与 X11 keysym。
    /// </summary>
    public static bool TryMapVkToLinux(int vk, out ushort linuxKey, out uint xKeysym)
    {
        linuxKey = 0;
        xKeysym = 0;
        if (vk is >= 'A' and <= 'Z')
        {
            int letter = vk - 'A';
            // 键盘物理字母顺序 keycode：A=30... 按 QWERTY 布局非连续，使用显式表
            int[] keyMap = { 30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50, 49, 24, 25, 16, 19, 31, 20, 22, 47, 45, 17, 21, 44 };
            linuxKey = (ushort)keyMap[letter];
            xKeysym = (uint)('a' + letter);
            return true;
        }
        if (vk is >= '0' and <= '9')
        {
            int[] digitMap = { 11, 2, 3, 4, 5, 6, 7, 8, 9, 10 };
            linuxKey = (ushort)digitMap[vk - '0'];
            xKeysym = (uint)vk;
            return true;
        }

        switch (vk)
        {
            case 0x08: linuxKey = 14; xKeysym = 0xFF08; return true;  // Backspace
            case 0x09: linuxKey = 15; xKeysym = 0xFF09; return true;  // Tab
            case 0x0D: linuxKey = 28; xKeysym = 0xFF0D; return true;  // Enter
            case 0x10: case 0xA0: linuxKey = 42; xKeysym = 0xFFE1; return true; // Shift
            case 0x11: case 0xA2: linuxKey = 29; xKeysym = 0xFFE3; return true; // Ctrl
            case 0x12: case 0xA4: linuxKey = 56; xKeysym = 0xFFE9; return true; // Alt
            case 0x1B: linuxKey = 1; xKeysym = 0xFF1B; return true;   // Esc
            case 0x20: linuxKey = 57; xKeysym = 0x20; return true;    // Space
            case 0x21: linuxKey = 104; xKeysym = 0xFF55; return true; // PageUp
            case 0x22: linuxKey = 109; xKeysym = 0xFF56; return true; // PageDown
            case 0x23: linuxKey = 107; xKeysym = 0xFF57; return true; // End
            case 0x24: linuxKey = 102; xKeysym = 0xFF50; return true; // Home
            case 0x25: linuxKey = 105; xKeysym = 0xFF51; return true; // Left
            case 0x26: linuxKey = 103; xKeysym = 0xFF52; return true; // Up
            case 0x27: linuxKey = 106; xKeysym = 0xFF53; return true; // Right
            case 0x28: linuxKey = 108; xKeysym = 0xFF54; return true; // Down
            case 0x2D: linuxKey = 110; xKeysym = 0xFF63; return true; // Insert
            case 0x2E: linuxKey = 111; xKeysym = 0xFFFF; return true; // Delete
            case 0x5B: case 0x5C: linuxKey = 125; xKeysym = 0xFFEB; return true; // Win/Meta
            case 0xBA: linuxKey = 39; xKeysym = ';'; return true;     // ;:
            case 0xBB: linuxKey = 13; xKeysym = '='; return true;     // =+
            case 0xBC: linuxKey = 51; xKeysym = ','; return true;     // ,<
            case 0xBD: linuxKey = 12; xKeysym = '-'; return true;     // -_
            case 0xBE: linuxKey = 52; xKeysym = '.'; return true;     // .>
            case 0xBF: linuxKey = 53; xKeysym = '/'; return true;     // /?
            case 0xC0: linuxKey = 41; xKeysym = '`'; return true;     // `~
            case 0xDB: linuxKey = 26; xKeysym = '['; return true;     // [{
            case 0xDC: linuxKey = 43; xKeysym = '\\'; return true;    // \|
            case 0xDD: linuxKey = 27; xKeysym = ']'; return true;     // ]}
            case 0xDE: linuxKey = 40; xKeysym = '\''; return true;    // '"
            default:
                if (vk is >= 0x70 and <= 0x7B) // F1..F12
                {
                    int f = vk - 0x70;
                    linuxKey = (ushort)(f < 10 ? 59 + f : f == 10 ? 87 : 88);
                    xKeysym = 0xFFBEu + (uint)f;
                    return true;
                }
                return false;
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        ReleaseAllMouse();
        CloseUinput();
        if (_display != IntPtr.Zero)
        {
            try { XCloseDisplay(_display); } catch { }
            _display = IntPtr.Zero;
        }
    }

    // ==================== Linux 常量与 P/Invoke ====================

    private const ushort EV_SYN = 0x00;
    private const ushort EV_KEY = 0x01;
    private const ushort EV_REL = 0x02;
    private const ushort SYN_REPORT = 0;
    private const ushort REL_X = 0x00;
    private const ushort REL_Y = 0x01;
    private const ushort REL_WHEEL = 0x08;
    private const ushort BTN_LEFT = 0x110;  // 272
    private const ushort BTN_RIGHT = 0x111; // 273

    // _IOC(dir=_IOC_WRITE(1), type='U'(0x55), nr, size)
    private const ulong UI_SET_EVBIT = 0x40045564UL;   // _IOW('U', 100, int)
    private const ulong UI_SET_KEYBIT = 0x40045565UL;  // _IOW('U', 101, int)
    private const ulong UI_SET_RELBIT = 0x40045566UL;  // _IOW('U', 102, int)
    private const ulong UI_DEV_SETUP = 0x405C5503UL;   // _IOW('U', 3, struct uinput_setup[92])
    private const ulong UI_DEV_CREATE = 0x5501UL;      // _IO('U', 1)
    private const ulong UI_DEV_DESTROY = 0x5502UL;     // _IO('U', 2)

    [DllImport("libc", SetLastError = true)] private static extern int open(string pathname, int flags);
    [DllImport("libc", SetLastError = true)] private static extern int close(int fd);
    [DllImport("libc", SetLastError = true)] private static extern long write(int fd, IntPtr buf, UIntPtr count);
    [DllImport("libc", SetLastError = true)] private static extern int ioctl(int fd, ulong request, IntPtr argp);

    [DllImport("libX11.so.6")] private static extern IntPtr XOpenDisplay(IntPtr displayName);
    [DllImport("libX11.so.6")] private static extern int XCloseDisplay(IntPtr display);
    [DllImport("libX11.so.6")] private static extern int XFlush(IntPtr display);
    [DllImport("libX11.so.6")] private static extern int XSync(IntPtr display, int discard);
    [DllImport("libX11.so.6")] private static extern ushort XKeysymToKeycode(IntPtr display, uint keysym);
    [DllImport("libX11.so.6")] private static extern int XDisplayKeycodes(IntPtr display, out int minKeycodes, out int maxKeycodes);
    [DllImport("libX11.so.6")] private static extern IntPtr XGetKeyboardMapping(IntPtr display, int firstKeycode, int requestCount, out int keysPerKeycodeReturn);
    [DllImport("libX11.so.6")] private static extern int XChangeKeyboardMapping(IntPtr display, int firstKeycode, int keysymsPerKeycode, IntPtr keysyms, int numKeycodes);
    [DllImport("libX11.so.6")] private static extern IntPtr XFree(IntPtr data);

    [DllImport("libXtst.so.6")] private static extern int XTestFakeKeyEvent(IntPtr display, uint keycode, int isPress, ulong delay);
    [DllImport("libXtst.so.6")] private static extern int XTestFakeButtonEvent(IntPtr display, uint button, int isPress, ulong delay);
    [DllImport("libXtst.so.6")] private static extern int XTestFakeRelativeMotionEvent(IntPtr display, int x, int y, ulong delay);
}

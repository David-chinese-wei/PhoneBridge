using System.Runtime.InteropServices;

namespace PhoneBridge.Core.Input;

/// <summary>
/// 电脑键盘输入注入器（自动识别系统并切换/降级）：
/// - Windows（全版本 Win10/Win11）：SendInput（KEYEVENTF_UNICODE 直接注入中文/任意 Unicode 文本 + 虚拟键码组合快捷键），无需任何驱动。
/// - Linux：优先 /dev/uinput（Wayland/X11 通用）→ 无权限时降级 X11 XTest；中文文本用临时 keycode keysym 映射或 IBus Ctrl+Shift+U。
/// - macOS：本期不支持（无签名/辅助功能权限成本），Mode=ModeUnsupported，安全忽略所有输入、不报错不闪退。
/// 线程安全，所有状态由内部锁串行化；断开连接时必须调用 ReleaseAll() 防止修饰键卡键。
/// </summary>
public sealed class KeyboardEngine : IDisposable
{
    public const string ModeWindowsSendInput = "win-sendinput";
    public const string ModeLinuxUinput = "linux-uinput";
    public const string ModeLinuxXTest = "linux-xtest";
    public const string ModeUnsupported = "unsupported";

    private readonly object _sync = new();
    private readonly HashSet<int> _heldVk = new();           // Windows 已按下的 VK（含显式 Ctrl/Shift 等）
    private readonly HashSet<ushort> _heldLinux = new();    // Linux uinput 已按下的 KEY_* 码
    private readonly HashSet<uint> _heldXSyms = new();      // Linux XTest 已按下的 XKeysym
    private LinuxInputBackend? _linux;
    private bool _enabled;
    private bool _disposed;
    private string _mode;
    private string _lastError = "";

    public static void SetLogger(Action<string> sink) => TouchpadEngine.SetLogger(sink);

    public KeyboardEngine(bool enabled = true)
    {
        _enabled = enabled;
        _mode = InitializeBackend(out _lastError);
    }

    public bool Enabled => _enabled;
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
                    ModeWindowsSendInput => "SendInput 键盘注入（支持中文与快捷键）",
                    ModeLinuxUinput => "Linux uinput 虚拟键盘（Wayland / X11 通用）",
                    ModeLinuxXTest => "Linux X11 XTest 键盘（无 uinput 权限降级）",
                    _ => OperatingSystem.IsMacOS() || OperatingSystem.IsMacCatalyst()
                        ? "不支持 macOS（未适配签名与辅助功能授权）"
                        : "键盘注入不可用（" + _lastError + "）",
                };
            }
        }
    }

    private string InitializeBackend(out string error)
    {
        error = "";
        if (OperatingSystem.IsWindows()) return ModeWindowsSendInput;

        if (OperatingSystem.IsLinux())
        {
            _linux = LinuxInputBackend.CreateAndInitialize(out string backend, out error);
            if (_linux != null) return backend;
            return ModeUnsupported;
        }

        error = OperatingSystem.IsMacOS() || OperatingSystem.IsMacCatalyst()
            ? "macOS 本期不支持"
            : "未识别的操作系统";
        return ModeUnsupported;
    }

    public void UpdateSettings(bool enabled)
    {
        lock (_sync)
        {
            _enabled = enabled;
            if (!enabled) ReleaseAllLocked();
        }
    }

    public void HandleWirePacket(byte[] payload)
    {
        if (payload == null) return;
        if (!KeyboardWire.TryDecode(payload, out KeyboardEvent evt)) return;

        lock (_sync)
        {
            if (!_enabled || _disposed || _mode == ModeUnsupported)
            {
                return;
            }

            try
            {
                ApplyEventLocked(evt);
            }
            catch (Exception ex)
            {
                _lastError = ex.Message;
                TryLog("键盘注入异常：" + ex.Message);
            }
        }
    }

    public void ReleaseAll()
    {
        lock (_sync) ReleaseAllLocked();
    }

    private void ApplyEventLocked(KeyboardEvent evt)
    {
        switch (evt.Action)
        {
            case KeyboardAction.Text:
                SendUnicodeTextLocked(evt.Text);
                break;

            case KeyboardAction.KeyDown:
                ApplyKeyDownLocked(evt.VkCode);
                if (evt.Mods != 0) ApplyModifiersLocked(evt.Mods, true);
                break;

            case KeyboardAction.KeyUp:
                if (evt.Mods != 0) ApplyModifiersLocked(evt.Mods, false);
                ApplyKeyUpLocked(evt.VkCode);
                break;

            case KeyboardAction.KeyTap:
                ApplyModifiersLocked(evt.Mods, true);
                ApplyKeyDownLocked(evt.VkCode);
                ApplyKeyUpLocked(evt.VkCode);
                ApplyModifiersLocked(evt.Mods, false);
                break;
        }
    }

    private void ApplyModifiersLocked(byte mods, bool down)
    {
        if ((mods & KeyboardWire.ModCtrl) != 0) ApplySingleKeyLocked(KeyboardWire.VkControl, down);
        if ((mods & KeyboardWire.ModShift) != 0) ApplySingleKeyLocked(KeyboardWire.VkShift, down);
        if ((mods & KeyboardWire.ModAlt) != 0) ApplySingleKeyLocked(KeyboardWire.VkMenu, down);
        if ((mods & KeyboardWire.ModWin) != 0) ApplySingleKeyLocked(KeyboardWire.VkLWin, down);
    }

    private void ApplyKeyDownLocked(int vk) => ApplySingleKeyLocked(vk, true);
    private void ApplyKeyUpLocked(int vk) => ApplySingleKeyLocked(vk, false);

    private void ApplySingleKeyLocked(int vk, bool down)
    {
        if (_mode == ModeWindowsSendInput)
        {
            SendKeyboardVk((ushort)vk, down);
            if (down) _heldVk.Add(vk);
            else _heldVk.Remove(vk);
        }
        else if (_linux != null)
        {
            if (LinuxInputBackend.TryMapVkToLinux(vk, out ushort lk, out uint xsym))
            {
                if (_linux.ActiveBackend == LinuxInputBackend.BackendUinput)
                {
                    _linux.SendLinuxKey(lk, down);
                    if (down) _heldLinux.Add(lk);
                    else _heldLinux.Remove(lk);
                }
                else
                {
                    _linux.SendXKeySym(xsym, down);
                    if (down) _heldXSyms.Add(xsym);
                    else _heldXSyms.Remove(xsym);
                }
            }
        }
    }

    private void SendUnicodeTextLocked(string text)
    {
        if (string.IsNullOrEmpty(text)) return;

        if (_mode == ModeWindowsSendInput)
        {
            // 把换行符转成标准 VK_RETURN 按键，其他字符按 UTF-16 code unit 用 KEYEVENTF_UNICODE 发送
            // 借鉴开源远程输入方案：临时解绑前台窗口的输入法上下文（ImmAssociateContext），
            // 防止 Windows 中文输入法在中文模式时拦截/改写 KEYEVENTF_UNICODE 注入的中文，结束后原样恢复。
            IntPtr hImeCtx = IntPtr.Zero;
            IntPtr hwndFg = IntPtr.Zero;
            try
            {
                hwndFg = GetForegroundWindow();
                if (hwndFg != IntPtr.Zero) hImeCtx = ImmAssociateContext(hwndFg, IntPtr.Zero);
            }
            catch { }
            try
            {
            var batch = new List<WIN_INPUT>();
            foreach (char c in text)
            {
                if (c == '\r' || c == '\n')
                {
                    FlushWinInputs(batch);
                    ApplySingleKeyLocked(KeyboardWire.VkReturn, true);
                    ApplySingleKeyLocked(KeyboardWire.VkReturn, false);
                    continue;
                }

                // emoji 等代理对（surrogate pair）的两个 UTF-16 code unit 依序发送，SendInput 会合成正确字符
                batch.Add(new WIN_INPUT { type = INPUT_KEYBOARD, ki = new KEYBDINPUT { wVk = 0, wScan = c, dwFlags = KEYEVENTF_UNICODE } });
                batch.Add(new WIN_INPUT { type = INPUT_KEYBOARD, ki = new KEYBDINPUT { wVk = 0, wScan = c, dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP } });
                if (batch.Count >= 64)
                {
                    FlushWinInputs(batch);
                    batch.Clear();
                }
            }
            FlushWinInputs(batch);
            }
            finally
            {
                try { if (hwndFg != IntPtr.Zero && hImeCtx != IntPtr.Zero) ImmAssociateContext(hwndFg, hImeCtx); } catch { }
            }
        }
        else if (_linux != null)
        {
            _linux.SendUnicodeText(text);
        }
    }

    private static void FlushWinInputs(List<WIN_INPUT> batch)
    {
        if (batch.Count == 0) return;
        WIN_INPUT[] arr = batch.ToArray();
        uint sent = SendInput((uint)arr.Length, arr, Marshal.SizeOf<WIN_INPUT>());
        if (sent != arr.Length)
        {
            // 首次部分失败时隔 5ms 补发未送达部分（部分目标进程 UI 线程短暂阻塞导致）
            int remain = arr.Length - (int)sent;
            Thread.Sleep(5);
            var tail = new WIN_INPUT[remain];
            Array.Copy(arr, (int)sent, tail, 0, remain);
            uint sent2 = SendInput((uint)tail.Length, tail, Marshal.SizeOf<WIN_INPUT>());
            if (sent2 != tail.Length)
            {
                TryLog($"SendInput 部分失败：{sent + sent2}/{arr.Length}，Win32={Marshal.GetLastWin32Error()}");
            }
        }
    }

    private static void SendKeyboardVk(ushort vk, bool down)
    {
        uint flags = down ? 0u : KEYEVENTF_KEYUP;
        var input = new WIN_INPUT
        {
            type = INPUT_KEYBOARD,
            ki = new KEYBDINPUT { wVk = vk, wScan = 0, dwFlags = flags, time = 0, dwExtraInfo = UIntPtr.Zero }
        };
        SendInput(1, new[] { input }, Marshal.SizeOf<WIN_INPUT>());
    }

    private void ReleaseAllLocked()
    {
        if (_mode == ModeWindowsSendInput)
        {
            foreach (int vk in _heldVk.ToList())
            {
                try { SendKeyboardVk((ushort)vk, false); } catch { }
            }
        }
        else if (_linux != null)
        {
            foreach (ushort lk in _heldLinux.ToList())
            {
                try { _linux.SendLinuxKey(lk, false); } catch { }
            }
            foreach (uint xs in _heldXSyms.ToList())
            {
                try { _linux.SendXKeySym(xs, false); } catch { }
            }
        }
        _heldVk.Clear();
        _heldLinux.Clear();
        _heldXSyms.Clear();
    }

    private static void TryLog(string msg) => TouchpadEngine.LogMessage(msg);

    public void Dispose()
    {
        lock (_sync)
        {
            if (_disposed) return;
            ReleaseAllLocked();
            _linux?.Dispose();
            _linux = null;
            _disposed = true;
        }
    }

    // ---------------- Win32 SendInput ----------------

    private const uint INPUT_KEYBOARD = 1;
    private const uint KEYEVENTF_KEYUP = 0x0002;
    private const uint KEYEVENTF_UNICODE = 0x0004;

    [StructLayout(LayoutKind.Sequential)]
    private struct KEYBDINPUT
    {
        public ushort wVk;
        public ushort wScan;
        public uint dwFlags;
        public uint time;
        public UIntPtr dwExtraInfo;
    }

    // x64 下 INPUT 大小固定 40 字节（type 4 + padding 4 + union 32）
    [StructLayout(LayoutKind.Explicit, Size = 40)]
    private struct WIN_INPUT
    {
        [FieldOffset(0)] public uint type;
        [FieldOffset(8)] public KEYBDINPUT ki;
    }

    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint SendInput(uint nInputs, [In] WIN_INPUT[] pInputs, int cbSize);

    [DllImport("user32.dll")]
    private static extern IntPtr GetForegroundWindow();

    [DllImport("imm32.dll")]
    private static extern IntPtr ImmAssociateContext(IntPtr hWnd, IntPtr hImc);
}

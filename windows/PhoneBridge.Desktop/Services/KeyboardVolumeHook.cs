using System.Runtime.InteropServices;

namespace PhoneBridge.Desktop.Services;

/// <summary>
/// 全局键盘音量键映射：监听系统音量加减/静音键（0xAF / 0xAE / 0xAD），
/// 以及自定义组合键 Ctrl+Shift+↑ / Ctrl+Shift+↓ / Ctrl+Shift+M。
/// 按键事件交给 BridgeEngine 调整系统音量，PollVolumeSync 随即同步手机，保持两侧一致。
/// </summary>
public sealed class KeyboardVolumeHook : IDisposable
{
    private const int WH_KEYBOARD_LL = 13;
    private const int WM_KEYDOWN = 0x0100;
    private const int WM_SYSKEYDOWN = 0x0104;
    private const int VK_CONTROL = 0x11;
    private const int VK_SHIFT = 0x10;
    private const int VK_UP = 0x26;
    private const int VK_DOWN = 0x28;
    private const int VK_M = 0x4D;
    private const int VK_VOLUME_MUTE = 0xAD;
    private const int VK_VOLUME_DOWN = 0xAE;
    private const int VK_VOLUME_UP = 0xAF;

    [StructLayout(LayoutKind.Sequential)]
    private struct KBDLLHOOKSTRUCT
    {
        public uint vkCode;
        public uint scanCode;
        public uint flags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    private delegate IntPtr LowLevelKeyboardProc(int nCode, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr SetWindowsHookEx(int idHook, LowLevelKeyboardProc lpfn, IntPtr hMod, uint dwThreadId);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool UnhookWindowsHookEx(IntPtr hhk);

    [DllImport("user32.dll")]
    private static extern IntPtr CallNextHookEx(IntPtr hhk, int nCode, IntPtr wParam, IntPtr lParam);

    [DllImport("kernel32.dll", CharSet = CharSet.Auto)]
    private static extern IntPtr GetModuleHandle(string? lpModuleName);

    [DllImport("user32.dll")]
    private static extern short GetAsyncKeyState(int vKey);

    private readonly LowLevelKeyboardProc _proc;
    private IntPtr _hook;
    private bool _disposed;

    /// <summary>参数为 up / down / mute；bool 表示是否应吞掉原始按键（自定义组合键）。</summary>
    public event Action<string, bool>? VolumeKeyPressed;

    public KeyboardVolumeHook()
    {
        _proc = OnKeyEvent;
    }

    public bool Start()
    {
        if (_hook != IntPtr.Zero) return true;
        try
        {
            _hook = SetWindowsHookEx(WH_KEYBOARD_LL, _proc, GetModuleHandle(null), 0);
            if (_hook == IntPtr.Zero) return false;
            PhoneBridge.Core.Diagnostics.AppLog.Info("键盘音量键映射已启用（系统音量键 + Ctrl+Shift+↑/↓/M）");
            return true;
        }
        catch (Exception ex)
        {
            PhoneBridge.Core.Diagnostics.AppLog.Warn($"键盘音量键映射启用失败: {ex.Message}");
            return false;
        }
    }

    private IntPtr OnKeyEvent(int nCode, IntPtr wParam, IntPtr lParam)
    {
        if (nCode >= 0 && (wParam == (IntPtr)WM_KEYDOWN || wParam == (IntPtr)WM_SYSKEYDOWN))
        {
            try
            {
                KBDLLHOOKSTRUCT info = Marshal.PtrToStructure<KBDLLHOOKSTRUCT>(lParam);
                uint vk = info.vkCode;
                bool swallow = false;
                string? key = null;
                if (vk == VK_VOLUME_UP) key = "up";
                else if (vk == VK_VOLUME_DOWN) key = "down";
                else if (vk == VK_VOLUME_MUTE) key = "mute";
                else if ((GetAsyncKeyState(VK_CONTROL) & 0x8000) != 0 && (GetAsyncKeyState(VK_SHIFT) & 0x8000) != 0)
                {
                    if (vk == VK_UP) { key = "up"; swallow = true; }
                    else if (vk == VK_DOWN) { key = "down"; swallow = true; }
                    else if (vk == VK_M) { key = "mute"; swallow = true; }
                }

                if (key != null)
                {
                    try
                    {
                        VolumeKeyPressed?.Invoke(key, swallow);
                    }
                    catch
                    {
                        // 绝不能让异常冒泡进系统钩子
                    }

                    if (swallow) return new IntPtr(1);
                }
            }
            catch
            {
                // ignore
            }
        }

        return CallNextHookEx(_hook, nCode, wParam, lParam);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        if (_hook != IntPtr.Zero)
        {
            try { UnhookWindowsHookEx(_hook); } catch { }
            _hook = IntPtr.Zero;
        }
    }
}

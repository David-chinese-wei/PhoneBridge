using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;
using PhoneBridge.Core.Diagnostics;

namespace PhoneBridge.Desktop.Services;

/// <summary>
/// 手机反控电脑的本地执行器：
/// - set_pc_volume：设置 Windows 默认播放设备的主音量；
/// - media_key：向系统发送媒体键（播放/暂停、上一首、下一首、停止、静音）；
/// - pc_action：锁定 / 显示桌面 / 任务管理器 / 睡眠 / 关机 / 重启 / 截图 / 资源管理器 / 设置 / 切换窗口 / 运行 / 启动应用。
/// 全部为真实系统调用（keybd_event、LockWorkStation、CoreAudio、SetSuspendState、shutdown.exe、Process.Start）。
/// </summary>
public static class WindowsMediaController
{
    private const byte VK_MEDIA_NEXT_TRACK = 0xB0;
    private const byte VK_MEDIA_PREV_TRACK = 0xB1;
    private const byte VK_MEDIA_STOP = 0xB2;
    private const byte VK_MEDIA_PLAY_PAUSE = 0xB3;
    private const byte VK_VOLUME_MUTE = 0xAD;
    private const byte VK_LWIN = 0x5B;
    private const byte VK_D = 0x44;
    private const byte VK_E = 0x45;
    private const byte VK_I = 0x49;
    private const byte VK_R = 0x52;
    private const byte VK_S = 0x53;
    private const byte VK_TAB = 0x09;
    private const byte VK_MENU = 0x12;
    private const byte VK_CONTROL = 0x11;
    private const byte VK_SHIFT = 0x10;
    private const byte VK_ESCAPE = 0x1B;
    private const uint KEYEVENTF_KEYUP = 0x0002;

    [DllImport("user32.dll")]
    private static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool LockWorkStation();

    [DllImport("powrprof.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetSuspendState(bool hibernate, bool forceCritical, bool disableWakeEvent);

    /// <summary>设置 Windows 默认播放设备主音量（0.0~1.0）。</summary>
    public static bool SetMasterVolume(double volume)
    {
        try
        {
            double v = Math.Clamp(volume, 0.0, 1.0);
            using var enumerator = new MMDeviceEnumerator();
            using MMDevice device = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
            device.AudioEndpointVolume.MasterVolumeLevelScalar = (float)v;
            return true;
        }
        catch (Exception ex)
        {
            AppLog.Warn($"设置电脑音量失败: {ex.Message}");
            return false;
        }
    }

    /// <summary>发送媒体键。</summary>
    public static bool SendMediaKey(string key)
    {
        byte vk;
        switch ((key ?? string.Empty).Trim().ToLowerInvariant())
        {
            case "play_pause":
                vk = VK_MEDIA_PLAY_PAUSE;
                break;
            case "next":
                vk = VK_MEDIA_NEXT_TRACK;
                break;
            case "prev":
                vk = VK_MEDIA_PREV_TRACK;
                break;
            case "stop":
                vk = VK_MEDIA_STOP;
                break;
            case "mute":
                vk = VK_VOLUME_MUTE;
                break;
            default:
                AppLog.Warn($"未知媒体键: {key}");
                return false;
        }

        try
        {
            Tap(vk);
            return true;
        }
        catch (Exception ex)
        {
            AppLog.Warn($"发送媒体键失败: {ex.Message}");
            return false;
        }
    }

    /// <summary>执行快捷操作。target 仅在 action=launch 时使用（browser/vscode/blender/terminal/explorer/settings）。</summary>
    public static bool RunAction(string action, string? target = null)
    {
        try
        {
            switch ((action ?? string.Empty).Trim().ToLowerInvariant())
            {
                case "lock":
                    return LockWorkStation();
                case "show_desktop":
                    TapCombo(VK_LWIN, VK_D);
                    return true;
                case "task_manager":
                    TapCombo(VK_CONTROL, VK_SHIFT, VK_ESCAPE);
                    return true;
                case "sleep":
                    return SetSuspendState(false, true, false);
                case "shutdown":
                    return StartProcess("shutdown.exe", "/s /t 0");
                case "restart":
                    return StartProcess("shutdown.exe", "/r /t 0");
                case "screenshot":
                    TapCombo(VK_LWIN, VK_SHIFT, VK_S);
                    return true;
                case "explorer":
                    return StartProcess("explorer.exe", null);
                case "settings":
                    return StartProcess("explorer.exe", "ms-settings:");
                case "alt_tab":
                    return SendAltTab();
                case "run":
                    TapCombo(VK_LWIN, VK_R);
                    return true;
                case "launch":
                    return LaunchApp(target);
                default:
                    AppLog.Warn($"未知快捷操作: {action}");
                    return false;
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"执行快捷操作失败: {ex.Message}");
            return false;
        }
    }

    /// <summary>在电脑上启动应用。未安装时记录失败日志并返回 false（不伪造成功）。</summary>
    public static bool LaunchApp(string? target)
    {
        string t = (target ?? string.Empty).Trim().ToLowerInvariant();
        switch (t)
        {
            case "browser":
                // 优先 Edge，再 Chrome，最后默认浏览器打开主页
                if (StartProcess("msedge.exe", null))
                {
                    return true;
                }

                if (StartProcess("chrome.exe", null))
                {
                    return true;
                }

                return StartShell("https://www.bing.com");
            case "vscode":
                if (StartProcess("code.cmd", null) || StartProcess("code", null))
                {
                    return true;
                }

                return TryStartExisting(Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                    @"Programs\Microsoft VS Code\Code.exe"));
            case "blender":
                if (StartProcess("blender.exe", null))
                {
                    return true;
                }

                foreach (string dir in new[]
                         {
                             Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Blender Foundation"),
                             Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86), "Blender Foundation"),
                         })
                {
                    if (!Directory.Exists(dir))
                    {
                        continue;
                    }

                    foreach (string exe in Directory.GetFiles(dir, "blender.exe", SearchOption.AllDirectories))
                    {
                        if (TryStartExisting(exe))
                        {
                            return true;
                        }
                    }
                }

                AppLog.Warn("启动应用失败：未找到 Blender（blender.exe）");
                return false;
            case "terminal":
                return StartProcess("wt.exe", null) || StartProcess("cmd.exe", null);
            case "explorer":
                return StartProcess("explorer.exe", null);
            case "settings":
                return StartProcess("explorer.exe", "ms-settings:");
            default:
                AppLog.Warn($"未知应用启动目标: {target}");
                return false;
        }
    }

    private static bool SendAltTab()
    {
        keybd_event(VK_MENU, 0, 0, UIntPtr.Zero);
        keybd_event(VK_TAB, 0, 0, UIntPtr.Zero);
        keybd_event(VK_TAB, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
        keybd_event(VK_MENU, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
        return true;
    }

    private static bool StartProcess(string fileName, string? arguments)
    {
        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = fileName,
                Arguments = arguments ?? string.Empty,
                UseShellExecute = true,
            };
            Process.Start(psi);
            return true;
        }
        catch
        {
            return false;
        }
    }

    private static bool TryStartExisting(string exePath)
    {
        if (!File.Exists(exePath))
        {
            return false;
        }

        return StartProcess(exePath, null);
    }

    private static bool StartShell(string what)
    {
        try
        {
            using Process? p = Process.Start(new ProcessStartInfo { FileName = what, UseShellExecute = true });
            return p != null;
        }
        catch
        {
            return false;
        }
    }

    private static void Tap(byte vk)
    {
        keybd_event(vk, 0, 0, UIntPtr.Zero);
        keybd_event(vk, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
    }

    private static void TapCombo(params byte[] keys)
    {
        foreach (byte k in keys)
        {
            keybd_event(k, 0, 0, UIntPtr.Zero);
        }

        for (int i = keys.Length - 1; i >= 0; i--)
        {
            keybd_event(keys[i], 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
        }
    }
}

using System.Diagnostics;
using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Threading;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Settings;
using PhoneBridge.Desktop.Services;
using PhoneBridge.Video;

namespace PhoneBridge.Desktop.Pages;

public partial class SettingsPage : UserControl
{
    private const string AutoDeviceLabel = "自动匹配 CABLE Input";

    private static readonly (int W, int H)[] ResolutionValues = { (640, 480), (1280, 720), (1920, 1080) };
    private static readonly int[] FpsValues = { 15, 24, 30, 60 };
    private static readonly int[] MicRates = { 16000, 44100, 48000 };
    private static readonly int[] SpeakerRates = { 48000, 44100 };

    private readonly BridgeEngine _engine;
    private bool _loading;
    private bool _softcamOpRunning;
    private bool _mfVcamOpRunning;
    private readonly DispatcherTimer _statusTimer;

    public SettingsPage(BridgeEngine engine)
    {
        InitializeComponent();
        AboutVersionText.Text = "PhoneBridge " + PhoneBridge.Core.Protocol.ProtocolConstants.AppVersion + " · 点星科技";
        _engine = engine;
        ResolutionCombo.ItemsSource = new[] { "640 × 480", "1280 × 720", "1920 × 1080" };
        FpsCombo.ItemsSource = new[] { "15 fps", "24 fps", "30 fps", "60 fps" };
        MicRateCombo.ItemsSource = new[] { "16 kHz", "44.1 kHz", "48 kHz" };
        SpeakerRateCombo.ItemsSource = new[] { "48 kHz", "44.1 kHz" };
        _statusTimer = new DispatcherTimer(DispatcherPriority.Background) { Interval = TimeSpan.FromSeconds(1) };
        _statusTimer.Tick += (_, _) => RefreshVirtualStatus();
        Loaded += (_, _) =>
        {
            LoadFromSettings();
            _statusTimer.Start();
        };
        Unloaded += (_, _) => _statusTimer.Stop();
    }

    public void OnNavigatedTo()
    {
        LoadFromSettings();
    }

    // ------------------------------------------------------------------
    // 加载/刷新
    // ------------------------------------------------------------------

    private void LoadFromSettings()
    {
        _loading = true;
        try
        {
            AppSettings s = _engine.Settings;
            PortBox.Text = s.Port.ToString(CultureInfo.InvariantCulture);
            PinBox.Text = s.Pin;
            NameBox.Text = s.ServerName;

            int resIndex = Array.FindIndex(ResolutionValues, r => r.W == s.VideoWidth && r.H == s.VideoHeight);
            ResolutionCombo.SelectedIndex = resIndex >= 0 ? resIndex : 1;
            int fpsIndex = Array.IndexOf(FpsValues, s.VideoFps);
            FpsCombo.SelectedIndex = fpsIndex >= 0 ? fpsIndex : 2;
            int micIndex = Array.IndexOf(MicRates, s.MicSampleRate);
            MicRateCombo.SelectedIndex = micIndex >= 0 ? micIndex : 1;
            int spkIndex = Array.IndexOf(SpeakerRates, s.SpeakerSampleRate);
            SpeakerRateCombo.SelectedIndex = spkIndex >= 0 ? spkIndex : 0;

            VcamEnabledToggle.IsChecked = s.VirtualCameraEnabled;
            AdbPathBox.Text = s.AdbPath;
            MinimizeToTrayCheck.IsChecked = s.MinimizeToTrayOnClose;
            TouchpadEnabledCheck.IsChecked = s.TouchpadEnabled;
            KeyboardEnabledCheck.IsChecked = s.KeyboardEnabled;
            RefreshInputModeTexts();
            StartWithWindowsCheck.IsChecked = StartupManager.IsEnabled();
            DataDirText.Text = $"数据目录：{AppPaths.DataDirectory} · 日志：{AppPaths.LogsDirectory}";
            RefreshVmicDeviceCombo(s.VirtualMicDevice);
            RefreshVirtualStatus();
        }
        catch (Exception ex)
        {
            AppLog.Warn($"加载设置页异常: {ex.Message}");
        }
        finally
        {
            _loading = false;
        }
    }

    private void RefreshVmicDeviceCombo(string configuredDevice)
    {
        bool previousLoading = _loading;
        _loading = true;
        try
        {
            var devices = _engine.GetRenderDevices().Select(d => d.FriendlyName).Where(n => !string.IsNullOrWhiteSpace(n)).ToList();
            var items = new List<string> { AutoDeviceLabel };
            foreach (string name in devices)
            {
                if (!items.Contains(name))
                {
                    items.Add(name);
                }
            }

            string target;
            if (string.IsNullOrWhiteSpace(configuredDevice))
            {
                target = AutoDeviceLabel;
            }
            else
            {
                string? match = items.FirstOrDefault(i => i != AutoDeviceLabel &&
                    (string.Equals(i, configuredDevice, StringComparison.OrdinalIgnoreCase) || i.Contains(configuredDevice, StringComparison.OrdinalIgnoreCase)));
                if (!string.IsNullOrEmpty(configuredDevice) && !string.IsNullOrWhiteSpace(configuredDevice) && !items.Contains(configuredDevice))
                {
                    items.Add(configuredDevice); // 保留已保存但当前未在线的设备名
                }

                target = match ?? configuredDevice;
            }

            VmicDeviceCombo.ItemsSource = items;
            VmicDeviceCombo.SelectedItem = target;
        }
        finally
        {
            _loading = previousLoading;
        }
    }

    private void RefreshVirtualStatus()
    {
        VcamDriveStatusText.Text = $"驱动状态：{_engine.VcamDriverStatusText} · 输出状态：{_engine.VcamOutputStatusText}";
        VcamDriveStatusText.Foreground = _engine.VcamLibLoaded
            ? (Brush)FindResource("TextSecondaryBrush")
            : (Brush)FindResource("WarningBrush");
        VcamDriveStatusText.ToolTip = _engine.VcamLibLoaded ? null : _engine.VcamLibError;

        MfVcamStatusText.Text = $"状态：{_engine.MfVcamStatusText}";
        MfVcamStatusText.Foreground = !_engine.MfVcamSupported
            ? (Brush)FindResource("WarningBrush")
            : !_engine.MfVcamRegistered
                ? (Brush)FindResource("WarningBrush")
                : _engine.MfVcamRunning
                    ? (Brush)FindResource("SuccessBrush")
                    : _engine.Settings.VirtualCameraEnabled && !string.IsNullOrEmpty(_engine.MfVcamLastError)
                        ? (Brush)FindResource("ErrorBrush")
                        : (Brush)FindResource("TextSecondaryBrush");
        MfVcamStatusText.ToolTip = _engine.MfVcamSupported
            ? $"媒体源 DLL：{MfVirtualCameraRegistration.DllPath}\n注册信息：{_engine.MfVcamRegistrationDetail}"
            : "MFCreateVirtualCamera 仅在 Windows 11 build 22000+ 可用";
        RegisterMfVcamButton.IsEnabled = _engine.MfVcamSupported && !_mfVcamOpRunning && !_engine.MfVcamRegistered;
        UnregisterMfVcamButton.IsEnabled = _engine.MfVcamSupported && !_mfVcamOpRunning && _engine.MfVcamRegistered;

        bool detected = _engine.VmicDeviceDetected;
        VmicDeviceStatusText.Text = detected
            ? $"已检测到输出设备：{_engine.VmicDetectedDeviceName}"
            : "未检测到 VB-CABLE（CABLE Input / VB-Audio Virtual Cable，未安装）";
        VmicDeviceStatusText.Foreground = detected ? (Brush)FindResource("SuccessBrush") : (Brush)FindResource("WarningBrush");
    }

    private static string FormatRate(int rate) => rate switch
    {
        16000 => "16 kHz",
        44100 => "44.1 kHz",
        48000 => "48 kHz",
        _ => $"{rate} Hz",
    };

    private static void SetStatus(TextBlock block, string text, bool error)
    {
        block.Text = text;
        block.Foreground = (Brush)Application.Current.FindResource(error ? "ErrorBrush" : "TextSecondaryBrush");
    }

    private bool IsSuccess(TextBlock block) => ReferenceEquals(block.Foreground, Application.Current.FindResource("SuccessBrush"));

    // ------------------------------------------------------------------
    // 网络
    // ------------------------------------------------------------------

    private async void ApplyNetworkButton_Click(object sender, RoutedEventArgs e)
    {
        if (!int.TryParse((PortBox.Text ?? string.Empty).Trim(), out int port) || port < 1 || port > 65535)
        {
            SetStatus(NetworkStatusText, "端口需在 1-65535 之间", error: true);
            return;
        }

        string pin = (PinBox.Text ?? string.Empty).Trim();
        if (pin.Length > 16)
        {
            SetStatus(NetworkStatusText, "PIN 最多 16 个字符", error: true);
            return;
        }

        string name = (NameBox.Text ?? string.Empty).Trim();
        ApplyNetworkButton.IsEnabled = false;
        try
        {
            (bool ok, string message) = await _engine.ApplyNetworkSettingsAsync(port, pin, name);
            SetStatus(NetworkStatusText, ok ? $"{message}（端口 {_engine.Settings.Port} · PIN {(pin.Length > 0 ? "已启用" : "未设置")} · 名称 {name}）" : message, error: !ok);
            if (ok)
            {
                LoadFromSettings();
            }
        }
        catch (Exception ex)
        {
            SetStatus(NetworkStatusText, $"应用失败：{ex.Message}", error: true);
        }
        finally
        {
            ApplyNetworkButton.IsEnabled = true;
        }
    }

    // ------------------------------------------------------------------
    // 视频 / 音频
    // ------------------------------------------------------------------

    private void ApplyVideoButton_Click(object sender, RoutedEventArgs e)
    {
        int resIndex = Math.Clamp(ResolutionCombo.SelectedIndex < 0 ? 1 : ResolutionCombo.SelectedIndex, 0, ResolutionValues.Length - 1);
        int fpsIndex = Math.Clamp(FpsCombo.SelectedIndex < 0 ? 2 : FpsCombo.SelectedIndex, 0, FpsValues.Length - 1);
        (int W, int H) res = ResolutionValues[resIndex];
        int fps = FpsValues[fpsIndex];

        _engine.Settings.VideoWidth = res.W;
        _engine.Settings.VideoHeight = res.H;
        _engine.Settings.VideoFps = fps;
        _engine.ApplyVideoSettings();
        SetStatus(VideoStatusText,
            _engine.IsConnected
                ? $"已保存：{res.W}×{res.H}@{fps}，并已向手机发送 set_video_config"
                : $"已保存：{res.W}×{res.H}@{fps}（连接后生效）",
            error: false);
        RefreshVirtualStatus();
    }

    private void MicRateCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_loading || MicRateCombo.SelectedIndex < 0)
        {
            return;
        }

        int rate = MicRates[Math.Clamp(MicRateCombo.SelectedIndex, 0, MicRates.Length - 1)];
        if (_engine.Settings.MicSampleRate == rate)
        {
            SetStatus(MicStatusText, $"当前麦克风采样率：{FormatRate(rate)}", error: false);
            return;
        }

        _engine.Settings.MicSampleRate = rate;
        _engine.ApplyMicSettings();
        SetStatus(MicStatusText,
            _engine.IsConnected
                ? $"已保存：{FormatRate(rate)}，并已向手机发送 set_mic_config"
                : $"已保存：{FormatRate(rate)}（连接后生效）",
            error: false);
    }

    private void SpeakerRateCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_loading || SpeakerRateCombo.SelectedIndex < 0)
        {
            return;
        }

        int rate = SpeakerRates[Math.Clamp(SpeakerRateCombo.SelectedIndex, 0, SpeakerRates.Length - 1)];
        if (_engine.Settings.SpeakerSampleRate == rate)
        {
            SetStatus(SpeakerStatusText, $"当前扬声器回传采样率：{FormatRate(rate)}", error: false);
            return;
        }

        _engine.Settings.SpeakerSampleRate = rate;
        _engine.ApplySpeakerSettings();
        SetStatus(SpeakerStatusText,
            _engine.IsConnected
                ? $"已保存：{FormatRate(rate)}，已应用到会话并回发 STREAM_STATE"
                : $"已保存：{FormatRate(rate)}（连接后生效）",
            error: false);
    }

    // ------------------------------------------------------------------
    // 虚拟设备
    // ------------------------------------------------------------------

    private void VcamEnabledToggle_Changed(object sender, RoutedEventArgs e)
    {
        if (_loading)
        {
            return;
        }

        bool enabled = VcamEnabledToggle.IsChecked == true;
        if (_engine.Settings.VirtualCameraEnabled == enabled)
        {
            return;
        }

        _engine.SetVirtualCameraEnabled(enabled);
        RefreshVirtualStatus();
        SetStatus(VcamOpStatusText, enabled
            ? "虚拟摄像头输出已开启：手机视频帧会送往 Windows 11 虚拟摄像头（PhoneBridge Camera）与 DirectShow softcam"
            : "虚拟摄像头输出已关闭", error: false);
    }

    private async void RegisterMfVcamButton_Click(object sender, RoutedEventArgs e)
    {
        await RunMfVcamOperationAsync(register: true);
    }

    private async void UnregisterMfVcamButton_Click(object sender, RoutedEventArgs e)
    {
        await RunMfVcamOperationAsync(register: false);
    }

    private async Task RunMfVcamOperationAsync(bool register)
    {
        if (_mfVcamOpRunning)
        {
            return;
        }

        _mfVcamOpRunning = true;
        RegisterMfVcamButton.IsEnabled = false;
        UnregisterMfVcamButton.IsEnabled = false;
        SetStatus(MfVcamOpStatusText, "正在请求管理员权限（UAC）…", error: false);
        try
        {
            SoftcamOperationResult result = register ? await _engine.RegisterMfVcamAsync() : await _engine.UnregisterMfVcamAsync();
            SetStatus(MfVcamOpStatusText, result.Message, error: !result.Success);
        }
        catch (Exception ex)
        {
            SetStatus(MfVcamOpStatusText, $"操作失败：{ex.Message}", error: true);
        }
        finally
        {
            _mfVcamOpRunning = false;
            RefreshVirtualStatus();
        }
    }

    private async void RegisterVcamButton_Click(object sender, RoutedEventArgs e)
    {
        await RunSoftcamOperationAsync(register: true);
    }

    private async void UnregisterVcamButton_Click(object sender, RoutedEventArgs e)
    {
        await RunSoftcamOperationAsync(register: false);
    }

    private async Task RunSoftcamOperationAsync(bool register)
    {
        if (_softcamOpRunning)
        {
            return;
        }

        _softcamOpRunning = true;
        RegisterVcamButton.IsEnabled = false;
        UnregisterVcamButton.IsEnabled = false;
        SetStatus(VcamOpStatusText, "正在请求管理员权限（UAC）…", error: false);
        try
        {
            SoftcamOperationResult result = register ? await _engine.RegisterSoftcamAsync() : await _engine.UnregisterSoftcamAsync();
            SetStatus(VcamOpStatusText, result.Message, error: !result.Success);
        }
        catch (Exception ex)
        {
            SetStatus(VcamOpStatusText, $"操作失败：{ex.Message}", error: true);
        }
        finally
        {
            _softcamOpRunning = false;
            RegisterVcamButton.IsEnabled = true;
            UnregisterVcamButton.IsEnabled = true;
            RefreshVirtualStatus();
        }
    }

    private void RefreshVmicButton_Click(object sender, RoutedEventArgs e)
    {
        _engine.RefreshAudioDevices(log: true);
        RefreshVmicDeviceCombo(_engine.Settings.VirtualMicDevice);
        RefreshVirtualStatus();
        SetStatus(VcamOpStatusText, $"已刷新音频输出设备：共 {_engine.GetRenderDevices().Count} 个", error: false);
    }

    private void VmicDeviceCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_loading || VmicDeviceCombo.SelectedItem is not string selected)
        {
            return;
        }

        string target = selected == AutoDeviceLabel ? string.Empty : selected;
        if (_engine.Settings.VirtualMicDevice == target)
        {
            RefreshVirtualStatus();
            return;
        }

        _engine.RefreshVirtualMicDevice(target);
        RefreshVirtualStatus();
        if (_engine.VmicDeviceDetected)
        {
            VmicDeviceStatusText.Text += " · 已保存";
        }
        else
        {
            VmicDeviceStatusText.Text += " · 已保存（未输出）";
        }
    }

    // ------------------------------------------------------------------
    // 系统
    // ------------------------------------------------------------------

    private void SaveAdbButton_Click(object sender, RoutedEventArgs e)
    {
        _engine.Settings.AdbPath = (AdbPathBox.Text ?? string.Empty).Trim();
        _engine.SaveSettings();
        string? resolved = AdbService.ResolveAdbPath(_engine.Settings.AdbPath);
        if (resolved != null)
        {
            SetStatus(SystemStatusText, $"adb 路径已保存：{resolved}", error: false);
            AppLog.Info($"adb 路径已保存: {resolved}");
        }
        else
        {
            SetStatus(SystemStatusText, "adb 路径已保存；当前未找到可用的 adb（设备页每 2s 会按新路径重试）", error: true);
        }
    }

    private void TouchpadCheck_Changed(object sender, RoutedEventArgs e)
    {
        if (_loading) return;
        bool value = TouchpadEnabledCheck.IsChecked == true;
        if (_engine.Settings.TouchpadEnabled == value) return;
        _engine.Settings.TouchpadEnabled = value;
        _engine.Touchpad.UpdateSettings(value);
        try { _engine.SettingsStore.Save(_engine.Settings); } catch { }
        RefreshInputModeTexts();
    }

    private void KeyboardCheck_Changed(object sender, RoutedEventArgs e)
    {
        if (_loading) return;
        bool value = KeyboardEnabledCheck.IsChecked == true;
        if (_engine.Settings.KeyboardEnabled == value) return;
        _engine.Settings.KeyboardEnabled = value;
        _engine.Keyboard.UpdateSettings(value);
        try { _engine.SettingsStore.Save(_engine.Settings); } catch { }
        RefreshInputModeTexts();
    }

    private void RefreshInputModeTexts()
    {
        if (TouchpadModeText == null || KeyboardModeText == null) return;
        TouchpadModeText.Text = "触控板当前模式：" + _engine.Touchpad.ModeDisplayName;
        KeyboardModeText.Text = "键盘当前模式：" + _engine.Keyboard.ModeDisplayName;
    }

    private string? FindDriverToolPath()
    {
        var candidates = new[]
        {
            System.IO.Path.Combine(AppContext.BaseDirectory, "PhoneBridge.TouchpadDriver.exe"),
            System.IO.Path.GetFullPath(System.IO.Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "..", "PhoneBridge.TouchpadDriver", "bin", "Release", "net8.0-windows10.0.19041.0", "win-x64", "PhoneBridge.TouchpadDriver.exe")),
        };
        foreach (var p in candidates)
        {
            try { if (System.IO.File.Exists(p)) return p; } catch { }
        }
        return null;
    }

    private async Task RunDriverToolAsync(string flag, string label)
    {
        if (!OperatingSystem.IsWindows())
        {
            MessageBox.Show( "虚拟触控板驱动仅适用于 Windows 10 19041+ / Windows 11。", "触控板驱动", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }

        string? exe = FindDriverToolPath();
        if (exe == null)
        {
            MessageBox.Show( "未找到驱动安装工具 PhoneBridge.TouchpadDriver.exe。请确认安装包/便携包文件完整。", "触控板驱动", MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }

        SetStatus(SystemStatusText, $"正在{label}触控板驱动（请在弹出 UAC 权限提示时允许）…", error: false);
        int exitCode = await Task.Run(() =>
        {
            try
            {
                using var p = Process.Start(new ProcessStartInfo(exe, flag) { UseShellExecute = true, WorkingDirectory = System.IO.Path.GetDirectoryName(exe)! });
                if (p == null) return -1;
                p.WaitForExit(120000);
                return p.ExitCode;
            }
            catch (System.ComponentModel.Win32Exception)
            {
                return 1223; // 用户取消 UAC
            }
            catch
            {
                return -2;
            }
        });

        // 安装/卸载后重连输入后端，无需重启软件
        await Task.Run(() => _engine.Touchpad.Reinitialize());
        RefreshInputModeTexts();

        if (exitCode == 0)
        {
            SetStatus(SystemStatusText, $"触控板驱动{label}完成。当前模式：{_engine.Touchpad.ModeDisplayName}", error: false);
            MessageBox.Show( $"触控板驱动{label}完成！\n\n当前工作模式：{_engine.Touchpad.ModeDisplayName}", "PhoneBridge 触控板驱动", MessageBoxButton.OK, MessageBoxImage.Information);
        }
        else if (exitCode == 1223)
        {
            SetStatus(SystemStatusText, $"已取消{label}（未授予管理员权限）。", error: true);
        }
        else
        {
            SetStatus(SystemStatusText, $"驱动{label}未完成（退出码 {exitCode}），日志见 %ProgramData%\\PhoneBridge\\Logs\\", error: true);
            MessageBox.Show( $"驱动{label}未完成（退出码 {exitCode}）。\n详细日志：%ProgramData%\\PhoneBridge\\Logs\\touchpad-driver-*.log\n您也可以手动运行开始菜单中的「触控板驱动管理」查看状态并修复。", "PhoneBridge 触控板驱动", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private void InstallTouchpadDriverButton_Click(object sender, RoutedEventArgs e) => _ = RunDriverToolAsync("--install", "安装");

    private void UninstallTouchpadDriverButton_Click(object sender, RoutedEventArgs e) => _ = RunDriverToolAsync("--uninstall", "卸载");

    private async void RefreshTouchpadModeButton_Click(object sender, RoutedEventArgs e)
    {
        SetStatus(SystemStatusText, "正在重新探测触控板模式…", error: false);
        string mode = await Task.Run(() => _engine.Touchpad.Reinitialize());
        RefreshInputModeTexts();
        SetStatus(SystemStatusText, "当前触控板模式：" + mode, error: false);
    }

    private void MinimizeCheck_Changed(object sender, RoutedEventArgs e)
    {
        if (_loading)
        {
            return;
        }

        bool value = MinimizeToTrayCheck.IsChecked == true;
        if (_engine.Settings.MinimizeToTrayOnClose == value)
        {
            return;
        }

        _engine.Settings.MinimizeToTrayOnClose = value;
        _engine.SaveSettings();
        SetStatus(SystemStatusText, value ? "已开启：关闭窗口时最小化到托盘" : "已关闭：关闭窗口将直接退出应用", error: false);
        AppLog.Info(value ? "已开启关闭最小化到托盘" : "已关闭关闭最小化到托盘");
    }

    private void StartupCheck_Changed(object sender, RoutedEventArgs e)
    {
        if (_loading)
        {
            return;
        }

        bool want = StartWithWindowsCheck.IsChecked == true;
        try
        {
            StartupManager.SetEnabled(want);
            _engine.Settings.StartWithWindows = want;
            _engine.SaveSettings();
            SetStatus(SystemStatusText,
                want ? $"已开启开机自启动：{StartupManager.ExecutablePath}" : "已关闭开机自启动（已移除 HKCU\\...\\Run\\PhoneBridge）",
                error: false);
            AppLog.Info(want
                ? $"已写入开机自启动: HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run\\PhoneBridge = {StartupManager.ExecutablePath}"
                : "已移除开机自启动注册表项 HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run\\PhoneBridge");
        }
        catch (Exception ex)
        {
            _loading = true;
            StartWithWindowsCheck.IsChecked = StartupManager.IsEnabled();
            _loading = false;
            SetStatus(SystemStatusText, $"写注册表失败：{ex.Message}", error: true);
            AppLog.Warn($"设置开机自启动失败: {ex.Message}");
        }
    }

    private void OpenDataButton_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            AppPaths.EnsureDataDirectory();
            Process.Start(new ProcessStartInfo("explorer.exe", $"\"{AppPaths.DataDirectory}\"") { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            AppLog.Warn($"打开数据目录失败: {ex.Message}");
        }
    }
}

using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Net.Http;
using System.Text;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Settings;
using PhoneBridge.Core.Updates;
using PhoneBridge.Desktop.Services;
using PhoneBridge.Video;

namespace PhoneBridge.Desktop.Pages;

public partial class SettingsPage : UserControl
{
    private const string AutoDeviceLabel = "自动匹配 CABLE Input";

    private static readonly (int W, int H)[] ResolutionValues = { (640, 480), (1280, 720), (1920, 1080), (2560, 1440) };
    private static readonly int[] FpsValues = { 15, 24, 30, 60 };
    private static readonly int[] MicRates = { 16000, 44100, 48000 };
    private static readonly int[] SpeakerRates = { 48000, 44100 };

    private readonly BridgeEngine _engine;
    private bool _loading;
    private bool _softcamOpRunning;
    private bool _mfVcamOpRunning;
    private readonly DispatcherTimer _statusTimer;
    /// <summary>米家扫码登录：开始登录后每 2 秒轮询一次扫码结果。</summary>
    private readonly DispatcherTimer _mijiaPollTimer;
    private bool _mijiaBusy;
    /// <summary>扫码轮询发现二维码过期时，等当前轮询结束后自动申请新二维码。</summary>
    private bool _mijiaRefreshQrAfterBusy;
    private DateTime _mijiaLastAutoRefreshUtc = DateTime.MinValue;

    public SettingsPage(BridgeEngine engine)
    {
        InitializeComponent();
        AboutVersionText.Text = "PhoneBridge " + PhoneBridge.Core.Protocol.ProtocolConstants.AppVersion + " · 点星科技";
        _engine = engine;
        ResolutionCombo.ItemsSource = new[] { "640 × 480", "1280 × 720", "1920 × 1080", "2560 × 1440（2K）" };
        FpsCombo.ItemsSource = new[] { "15 fps", "24 fps", "30 fps", "60 fps" };
        ResolutionCombo.SelectionChanged += (_, _) => UpdateVideoQualityHint();
        FpsCombo.SelectionChanged += (_, _) => UpdateVideoQualityHint();
        MicRateCombo.ItemsSource = new[] { "16 kHz", "44.1 kHz", "48 kHz" };
        SpeakerRateCombo.ItemsSource = new[] { "48 kHz", "44.1 kHz" };
        _statusTimer = new DispatcherTimer(DispatcherPriority.Background) { Interval = TimeSpan.FromSeconds(1) };
        _statusTimer.Tick += (_, _) => RefreshVirtualStatus();
        _mijiaPollTimer = new DispatcherTimer(DispatcherPriority.Background) { Interval = TimeSpan.FromSeconds(2) };
        _mijiaPollTimer.Tick += MijiaPollTimer_Tick;
        Loaded += (_, _) =>
        {
            LoadFromSettings();
            _statusTimer.Start();
        };
        Unloaded += (_, _) =>
        {
            _statusTimer.Stop();
            _mijiaPollTimer.Stop();
        };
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
            UpdateVideoQualityHint();
            RefreshMijiaStatus();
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

    /// <summary>画质档位提示：2K（2560×1440）与 60fps 为高负载档，2K 60fps 明确标注不稳定，不支持时由手机端自动回退。</summary>
    private void UpdateVideoQualityHint()
    {
        if (VideoQualityHint == null)
        {
            return;
        }
        int resIndex = Math.Clamp(ResolutionCombo.SelectedIndex < 0 ? 1 : ResolutionCombo.SelectedIndex, 0, ResolutionValues.Length - 1);
        int fpsIndex = Math.Clamp(FpsCombo.SelectedIndex < 0 ? 2 : FpsCombo.SelectedIndex, 0, FpsValues.Length - 1);
        (int W, int H) res = ResolutionValues[resIndex];
        int fps = FpsValues[fpsIndex];
        bool is2k = res.W > 1920;
        bool highFps = fps >= 50;
        string text;
        if (is2k && highFps)
        {
            text = "当前 2K（2560×1440）· 60fps：不稳定档位，多数手机会发热、掉帧或被相机自动回退；"
                + "建议 1080p 60fps 或 2K 30fps。实际生效值以手机预览页芯片与 STREAM_STATE 回发为准。";
        }
        else if (is2k)
        {
            text = $"当前 2K（2560×1440）· {fps}fps：实验档位，需要手机相机支持 2560×1440；"
                + "不支持时自动回退到最近可用分辨率。2K 60fps 不稳定，建议保持 30fps。";
        }
        else if (highFps)
        {
            text = $"当前 {res.W}×{res.H} · {fps}fps：需要手机相机支持 60fps 预览，否则自动回退到最近帧率。"
                + "最高支持 2K · 60fps，其中 2K 60fps 不稳定。";
        }
        else
        {
            text = "最高支持 2K（2560×1440）· 60fps；2K 60fps 为不稳定档位，推荐 1080p 30/60fps。";
        }
        VideoQualityHint.Text = text;
        VideoQualityHint.Foreground = new SolidColorBrush(is2k && highFps ? Color.FromRgb(0xFF, 0xB3, 0x47)
            : is2k || highFps ? Color.FromRgb(0xFF, 0xD9, 0x8A)
            : Color.FromRgb(0x9A, 0xA8, 0xA0));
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

    // 米家智能家居：扫码登录（卡片内显示二维码）/ 设备数量 / 退出登录
    // ------------------------------------------------------------------

    private void RefreshMijiaStatus()
    {
        try
        {
            MiJiaLoginStatus st = _engine.MiJia.Status();
            if (st.LoggedIn)
            {
                string expire = st.ExpireMs > 0
                    ? DateTimeOffset.FromUnixTimeMilliseconds(st.ExpireMs).ToLocalTime().ToString("yyyy-MM-dd HH:mm")
                    : "未知";
                MijiaStatusText.Text = $"登录状态：已登录（本地凭证有效至 {expire}，过期后需重新扫码）";
                MijiaLoginButton.IsEnabled = false;
                MijiaLogoutButton.IsEnabled = true;
            }
            else
            {
                MijiaStatusText.Text = string.IsNullOrEmpty(st.Error)
                    ? "登录状态：未登录（点「登录（显示二维码）」，用米家 App 扫码授权）"
                    : "登录状态：" + st.Error;
                MijiaLoginButton.IsEnabled = true;
                MijiaLogoutButton.IsEnabled = st.ExpireMs > 0;
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"刷新米家状态失败: {ex.Message}");
            MijiaStatusText.Text = "登录状态：读取失败 — " + ex.Message;
        }
    }

    private void MijiaLoginButton_Click(object sender, RoutedEventArgs e) => _ = StartMijiaLoginAsync();

    private async Task StartMijiaLoginAsync()
    {
        if (_mijiaBusy)
        {
            return;
        }

        _mijiaBusy = true;
        _mijiaLastAutoRefreshUtc = DateTime.UtcNow;
        MijiaLoginButton.IsEnabled = false;
        MijiaErrorText.Text = "正在向小米账号服务申请登录二维码…";
        try
        {
            MiJiaLoginStart start = await _engine.MiJia.BeginLoginAsync();
            if (!start.Ok)
            {
                _mijiaPollTimer.Stop();
                MijiaQrBox.Visibility = Visibility.Collapsed;
                MijiaErrorText.Text = "获取二维码失败：" + (string.IsNullOrEmpty(start.Error) ? "未知错误" : start.Error);
                AppLog.Warn($"米家：设置页获取二维码失败 — {start.Error}");
                return;
            }

            if (start.AlreadyLoggedIn)
            {
                _mijiaPollTimer.Stop();
                MijiaQrBox.Visibility = Visibility.Collapsed;
                MijiaErrorText.Text = "米家已登录，无需重复扫码";
                RefreshMijiaStatus();
                await RefreshMijiaDevicesAsync();
                return;
            }

            BitmapImage? bitmap = MijiaQrBitmap(start.QrPng);
            if (bitmap == null)
            {
                MijiaQrBox.Visibility = Visibility.Collapsed;
                MijiaErrorText.Text = "二维码图片生成失败，请重试";
                return;
            }

            MijiaQrImage.Source = bitmap;
            MijiaQrBox.Visibility = Visibility.Visible;
            MijiaErrorText.Text = "已获取二维码，请用米家 App 扫码（约 2 分钟有效，过期自动更新）";
            _mijiaPollTimer.Start();
        }
        catch (Exception ex)
        {
            _mijiaPollTimer.Stop();
            MijiaQrBox.Visibility = Visibility.Collapsed;
            MijiaErrorText.Text = "获取二维码异常：" + ex.Message;
            AppLog.Warn($"米家：设置页获取二维码异常: {ex.Message}");
        }
        finally
        {
            _mijiaBusy = false;
            RefreshMijiaStatus();
        }
    }

    private async void MijiaPollTimer_Tick(object? sender, EventArgs e)
    {
        if (_mijiaBusy)
        {
            return;
        }

        _mijiaBusy = true;
        try
        {
            MiJiaPollResult r = await _engine.MiJia.PollScanAsync();
            if (string.Equals(r.Status, "ok", StringComparison.Ordinal))
            {
                _mijiaPollTimer.Stop();
                MijiaQrBox.Visibility = Visibility.Collapsed;
                MijiaQrImage.Source = null;
                MijiaErrorText.Text = "扫码成功，已登录米家";
                RefreshMijiaStatus();
                await RefreshMijiaDevicesAsync();
            }
            else if (string.Equals(r.Status, "expired", StringComparison.Ordinal))
            {
                // 二维码过期不打断扫码流程：自动申请新二维码并原地替换
                AppLog.Info("米家：二维码已过期，自动申请新二维码");
                MijiaErrorText.Text = "二维码已过期，正在自动更新…";
                _mijiaRefreshQrAfterBusy = true;
            }
            else if (string.Equals(r.Status, "error", StringComparison.Ordinal))
            {
                // 网络抖动不终止轮询，继续重试；连续失败由 MiJiaService 触发自动换新
                MijiaErrorText.Text = (string.IsNullOrEmpty(r.Error) ? "扫码轮询异常" : r.Error) + "，自动重试中";
            }
            else if (!string.IsNullOrEmpty(r.Error))
            {
                MijiaErrorText.Text = r.Error;
            }
        }
        catch (Exception ex)
        {
            MijiaErrorText.Text = "扫码轮询异常：" + ex.Message + "，自动重试中";
            AppLog.Warn($"米家：设置页扫码轮询异常: {ex.Message}");
        }
        finally
        {
            _mijiaBusy = false;
            if (_mijiaRefreshQrAfterBusy)
            {
                _mijiaRefreshQrAfterBusy = false;
                // 网络异常时避免每 2 秒高频申请，至少间隔 5 秒
                if ((DateTime.UtcNow - _mijiaLastAutoRefreshUtc).TotalSeconds >= 5)
                {
                    _ = StartMijiaLoginAsync();
                }
            }
        }
    }

    private void MijiaRefreshButton_Click(object sender, RoutedEventArgs e) => _ = RefreshMijiaDevicesAsync();

    private async Task RefreshMijiaDevicesAsync()
    {
        if (_mijiaBusy)
        {
            return;
        }

        _mijiaBusy = true;
        MijiaErrorText.Text = "正在读取米家设备列表…";
        try
        {
            (List<PhoneBridge.Core.Protocol.MiJiaDeviceEntry> devices, string? error) = await _engine.MiJia.ListDevicesAsync();
            MijiaDevicesText.Text = $"已发现设备：{devices.Count} 台" + (devices.Count > 0 ? $"（在线 {devices.Count(d => d.Online)} 台）" : string.Empty);
            if (error != null)
            {
                MijiaErrorText.Text = "读取设备失败：" + error;
            }
            else
            {
                MijiaErrorText.Text = devices.Count == 0 ? "该米家账号下没有可读取的云端设备" : string.Empty;
            }
        }
        catch (Exception ex)
        {
            MijiaErrorText.Text = "读取设备异常：" + ex.Message;
            AppLog.Warn($"米家：设置页读取设备异常: {ex.Message}");
        }
        finally
        {
            _mijiaBusy = false;
        }
    }

    private void MijiaLogoutButton_Click(object sender, RoutedEventArgs e)
    {
        _mijiaPollTimer.Stop();
        _mijiaRefreshQrAfterBusy = false;
        MijiaQrBox.Visibility = Visibility.Collapsed;
        MijiaQrImage.Source = null;
        try
        {
            _engine.MiJia.Logout();
            MijiaDevicesText.Text = "已发现设备：—";
            MijiaErrorText.Text = "已退出米家登录（本地凭证已清除）";
        }
        catch (Exception ex)
        {
            MijiaErrorText.Text = "退出登录失败：" + ex.Message;
        }

        RefreshMijiaStatus();
    }

    private static BitmapImage? MijiaQrBitmap(byte[]? png)
    {
        if (png == null || png.Length == 0)
        {
            return null;
        }

        try
        {
            var bitmap = new BitmapImage();
            using var ms = new MemoryStream(png);
            bitmap.BeginInit();
            bitmap.CacheOption = BitmapCacheOption.OnLoad;
            bitmap.StreamSource = ms;
            bitmap.EndInit();
            bitmap.Freeze();
            return bitmap;
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：二维码 PNG 解码失败: {ex.Message}");
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 关于：电脑端更新检查（与手机端 APK 的「关于 → 检查更新」一致）+ 开发者团队
    // ------------------------------------------------------------------

    private ReleaseInfo? _latestRelease;
    private bool _updateBusy;

    private async void CheckUpdateButton_Click(object sender, RoutedEventArgs e)
    {
        if (_updateBusy) return;
        _updateBusy = true;
        CheckUpdateButton.IsEnabled = false;
        DownloadUpdateButton.Visibility = Visibility.Collapsed;
        AboutUpdateNotesBox.Visibility = Visibility.Collapsed;
        AboutUpdateStatusText.Text = "正在检查更新…";
        try
        {
            string current = PhoneBridge.Core.Protocol.ProtocolConstants.AppVersion;
            ReleaseInfo info = await UpdateChecker.CheckAsync(current);
            _latestRelease = info;
            if (info.HasUpdate)
            {
                string sizeText = info.Installer != null ? " · 安装包 " + ReleaseInfo.SizeText(info.Installer.SizeBytes) : string.Empty;
                AboutUpdateStatusText.Text = info.FromFallback
                    ? $"发现新版本 {info.DisplayVersion()}（当前 v{current}），网络受限未取到附件直链，请点「打开发布页」下载"
                    : $"发现新版本 {info.DisplayVersion()}（当前 v{current}）{sizeText}";
                AboutUpdateNotesText.Text = info.Notes.Length > 0 ? info.Notes : "该版本未提供更新说明。";
                AboutUpdateNotesBox.Visibility = Visibility.Visible;
                DownloadUpdateButton.Visibility = info.Installer != null ? Visibility.Visible : Visibility.Collapsed;
                AppLog.Info($"检查更新：发现新版本 {info.DisplayVersion()}（当前 v{current}）");
            }
            else
            {
                AboutUpdateStatusText.Text = $"已是最新版本（v{current}，最新发布 {info.DisplayVersion()}）";
                AboutUpdateNotesBox.Visibility = Visibility.Collapsed;
                AppLog.Info($"检查更新：已是最新版本 v{current}（最新发布 {info.DisplayVersion()}）");
            }
        }
        catch (Exception ex)
        {
            AboutUpdateStatusText.Text = $"检查更新失败：{ex.Message}（可点「打开发布页」手动查看）";
            AppLog.Warn($"检查更新失败: {ex.Message}");
        }
        finally
        {
            _updateBusy = false;
            CheckUpdateButton.IsEnabled = true;
        }
    }

    private async void DownloadUpdateButton_Click(object sender, RoutedEventArgs e)
    {
        ReleaseInfo? info = _latestRelease;
        if (info?.Installer == null || _updateBusy) return;
        _updateBusy = true;
        DownloadUpdateButton.IsEnabled = false;
        CheckUpdateButton.IsEnabled = false;
        try
        {
            string dir = Path.Combine(Path.GetTempPath(), "PhoneBridge-Update");
            Directory.CreateDirectory(dir);
            string safeName = string.Join("_", info.Installer.Name.Split(Path.GetInvalidFileNameChars()));
            string path = Path.Combine(dir, safeName);
            AboutUpdateStatusText.Text = $"正在下载 {safeName}（{ReleaseInfo.SizeText(info.Installer.SizeBytes)}）…";
            using var http = new HttpClient { Timeout = TimeSpan.FromMinutes(10) };
            http.DefaultRequestHeaders.TryAddWithoutValidation("User-Agent", "PhoneBridge-Windows-Updater");
            using (HttpResponseMessage resp = await http.GetAsync(info.Installer.DownloadUrl, HttpCompletionOption.ResponseHeadersRead))
            {
                resp.EnsureSuccessStatusCode();
                long total = resp.Content.Headers.ContentLength ?? info.Installer.SizeBytes;
                await using Stream src = await resp.Content.ReadAsStreamAsync();
                await using FileStream dst = new(path, FileMode.Create, FileAccess.Write, FileShare.None);
                byte[] buf = new byte[81920];
                long done = 0;
                int lastPct = -1;
                int n;
                while ((n = await src.ReadAsync(buf.AsMemory(0, buf.Length))) > 0)
                {
                    await dst.WriteAsync(buf.AsMemory(0, n));
                    done += n;
                    if (total > 0)
                    {
                        int pct = (int)Math.Min(100, done * 100 / total);
                        if (pct != lastPct)
                        {
                            lastPct = pct;
                            AboutUpdateStatusText.Text = $"正在下载 {safeName}：{pct}%（{ReleaseInfo.SizeText(done)} / {ReleaseInfo.SizeText(total)}）";
                        }
                    }
                }
            }
            AboutUpdateStatusText.Text = $"下载完成：{path}，正在启动安装程序…";
            AppLog.Info($"更新包已下载: {path}");
            Process.Start(new ProcessStartInfo(path) { UseShellExecute = true });
            AboutUpdateStatusText.Text = $"已启动安装程序：{safeName}（安装完成后请重新打开 PhoneBridge）";
        }
        catch (Exception ex)
        {
            AboutUpdateStatusText.Text = $"下载更新失败：{ex.Message}（可点「打开发布页」手动下载）";
            AppLog.Warn($"下载更新失败: {ex.Message}");
        }
        finally
        {
            _updateBusy = false;
            DownloadUpdateButton.IsEnabled = true;
            CheckUpdateButton.IsEnabled = true;
        }
    }

    private void OpenReleaseButton_Click(object sender, RoutedEventArgs e)
    {
        string url = _latestRelease != null && !string.IsNullOrEmpty(_latestRelease.HtmlUrl)
            ? _latestRelease.HtmlUrl : UpdateChecker.ReleasesPageUrl;
        try
        {
            Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            AppLog.Warn($"打开发布页失败: {ex.Message}");
        }
    }

    private void EmailLink_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            Process.Start(new ProcessStartInfo("mailto:xwei88390@gmail.com") { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            AppLog.Warn($"打开邮箱失败: {ex.Message}");
        }
    }

    private void RepoLink_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            Process.Start(new ProcessStartInfo("https://github.com/David-chinese-wei/PhoneBridge") { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            AppLog.Warn($"打开仓库失败: {ex.Message}");
        }
    }
}

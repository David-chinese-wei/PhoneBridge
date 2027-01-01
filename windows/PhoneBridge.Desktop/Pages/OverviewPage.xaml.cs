using System.Diagnostics;
using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Navigation;
using System.Windows.Threading;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Session;
using PhoneBridge.Desktop.Services;
using PhoneBridge.Video;

namespace PhoneBridge.Desktop.Pages;

public partial class OverviewPage : UserControl
{
    private sealed class RecentDeviceItem
    {
        public string Name { get; init; } = string.Empty;
        public string Detail { get; init; } = string.Empty;
        public string TimeText { get; init; } = string.Empty;
    }

    private readonly BridgeEngine _engine;
    private readonly DispatcherTimer _stateTimer;
    private readonly DispatcherTimer _previewTimer;
    private readonly DispatcherTimer _perfTimer;
    private WriteableBitmap? _bitmap;
    private long _previewVersion = -1;
    private long _lastPreviewTickMs;
    private bool _lastPreviewShown;
    private int _tick;
    private bool _vcamConnectedCache;
    private bool _vcamOpRunning;

    public OverviewPage(BridgeEngine engine)
    {
        InitializeComponent();
        _engine = engine;
        _engine.StateChanged += OnEngineStateChanged;
        _engine.DevicesChanged += OnEngineDevicesChanged;

        _stateTimer = new DispatcherTimer(DispatcherPriority.Background) { Interval = TimeSpan.FromMilliseconds(250) };
        _stateTimer.Tick += (_, _) => RefreshState();
        _previewTimer = new DispatcherTimer(DispatcherPriority.Render) { Interval = TimeSpan.FromMilliseconds(33) };
        _previewTimer.Tick += (_, _) => RefreshPreview();
        _perfTimer = new DispatcherTimer(DispatcherPriority.Background) { Interval = TimeSpan.FromMilliseconds(500) };
        _perfTimer.Tick += (_, _) => RefreshPerformance();

        Loaded += (_, _) =>
        {
            RefreshState();
            RefreshPerformance();
            RefreshRecentDevices();
            _engine.SampleProcessPerformance(); // CPU 采样基线
        };
        Unloaded += (_, _) =>
        {
            _stateTimer.Stop();
            _previewTimer.Stop();
            _perfTimer.Stop();
        };
        _stateTimer.Start();
        _previewTimer.Start();
        _perfTimer.Start();
    }

    public void OnNavigatedTo()
    {
        RefreshState();
        RefreshPerformance();
        RefreshRecentDevices();
    }

    private void OnEngineStateChanged()
    {
        Dispatcher.BeginInvoke(new Action(() =>
        {
            RefreshState();
        }));
    }

    private void OnEngineDevicesChanged()
    {
        Dispatcher.BeginInvoke(new Action(RefreshRecentDevices));
    }

    // ------------------------------------------------------------------
    // 预览
    // ------------------------------------------------------------------

    private void PreviewCard_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        double width = e.NewSize.Width;
        if (width > 10)
        {
            PreviewCard.Height = Math.Round(width * 9.0 / 16.0);
        }
    }

    private void RefreshPreview()
    {
        try
        {
            // 窗口不可见（最小化/已离开概览页）时完全跳过预览刷新；
            // 窗口不活跃（被 Windows 相机等盖住）时降到约 10fps，避免抢占相机与解码所需 CPU，
            // 一旦重新激活立即恢复 30fps。
            Window? window = Window.GetWindow(this);
            if (window != null && (!window.IsVisible || window.WindowState == WindowState.Minimized))
            {
                return;
            }
            long nowMs = Environment.TickCount64;
            if (window != null && !window.IsActive && nowMs - _lastPreviewTickMs < 100)
            {
                return;
            }
            _lastPreviewTickMs = nowMs;

            if (_engine.TryGetPreview(out PreviewFrame frame, _previewVersion))
            {
                if (_bitmap == null || _bitmap.PixelWidth != frame.Width || _bitmap.PixelHeight != frame.Height)
                {
                    _bitmap = new WriteableBitmap(frame.Width, frame.Height, 96, 96, PixelFormats.Bgra32, null);
                    PreviewImage.Source = _bitmap;
                }

                _bitmap.WritePixels(new Int32Rect(0, 0, frame.Width, frame.Height), frame.Bgra32, frame.Width * 4, 0);
                _previewVersion = frame.Version;
            }

            bool has = _engine.HasPreview;
            PreviewImage.Visibility = has ? Visibility.Visible : Visibility.Collapsed;
            PreviewPlaceholder.Visibility = has ? Visibility.Collapsed : Visibility.Visible;
            if (!has && PreviewImage.Source != null)
            {
                PreviewImage.Source = null;
                _bitmap = null;
            }

            if (has != _lastPreviewShown)
            {
                _lastPreviewShown = has;
                if (has)
                {
                    PreviewLiveDot.Fill = (Brush)FindResource("SuccessBrush");
                    PreviewLiveText.Foreground = (Brush)FindResource("SuccessBrush");
                    PreviewLiveText.Text = "实时";
                }
                else
                {
                    PreviewLiveDot.Fill = (Brush)FindResource("TextMutedBrush");
                    PreviewLiveText.Foreground = (Brush)FindResource("TextSecondaryBrush");
                    PreviewLiveText.Text = "无信号";
                }
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"预览刷新异常: {ex.Message}");
        }
    }

    // ------------------------------------------------------------------
    // 状态刷新（250ms）
    // ------------------------------------------------------------------

    private void RefreshState()
    {
        try
        {
            _tick++;
            if (_tick % 4 == 1)
            {
                _vcamConnectedCache = _engine.VcamConnected; // 消费者连接状态约每 1s 轮询一次（scIsConnected）
            }

            AppSettingsView settings = new(_engine.Settings);
            bool connected = _engine.IsConnected;
            bool listening = _engine.ServerListening;

            // 顶部状态胶囊
            if (connected)
            {
                StatusText.Text = "已连接";
                StatusText.Foreground = (Brush)FindResource("PillConnectedFgBrush");
                StatusDot.Fill = (Brush)FindResource("PillConnectedFgBrush");
                StatusPill.Background = (Brush)FindResource("PillConnectedBgBrush");
                StatusPill.BorderBrush = new SolidColorBrush(Color.FromRgb(0x1E, 0x4A, 0x40));
            }
            else if (listening)
            {
                StatusText.Text = "监听中";
                StatusText.Foreground = (Brush)FindResource("PillListeningFgBrush");
                StatusDot.Fill = (Brush)FindResource("PillListeningFgBrush");
                StatusPill.Background = (Brush)FindResource("PillListeningBgBrush");
                StatusPill.BorderBrush = (Brush)FindResource("BorderBrush");
            }
            else
            {
                StatusText.Text = "未连接";
                StatusText.Foreground = (Brush)FindResource("PillIdleFgBrush");
                StatusDot.Fill = (Brush)FindResource("PillIdleFgBrush");
                StatusPill.Background = (Brush)FindResource("PillIdleBgBrush");
                StatusPill.BorderBrush = (Brush)FindResource("BorderBrush");
            }

            TopDeviceName.Text = connected
                ? _engine.RemoteDeviceName
                : (string.IsNullOrEmpty(_engine.ServerErrorText) ? "等待手机连接" : "监听失败");
            ModeChip.Visibility = connected ? Visibility.Visible : Visibility.Collapsed;
            TopModeText.Text = connected ? _engine.ConnectionMode : string.Empty;
            TopEndpointText.Text = _engine.LocalEndpointText;
            TopPinText.Text = settings.Pin.Length > 0 ? settings.Pin : "未设置";
            TopPinText.Foreground = settings.Pin.Length > 0 ? (Brush)FindResource("AccentCyanBrush") : (Brush)FindResource("TextSecondaryBrush");

            // 模块开关
            bool videoOn = _engine.VideoOn;
            bool micOn = _engine.MicrophoneOn;
            bool speakerOn = _engine.SpeakerOn;
            SetToggle(VideoToggle, videoOn, connected);
            SetToggle(MicToggle, micOn, connected);
            SetToggle(SpeakerToggle, speakerOn, connected);

            SessionMetrics? metrics = _engine.GetMetrics();
            ChannelState? videoState = _engine.GetChannelState(StreamChannel.Video);
            ChannelState? micState = _engine.GetChannelState(StreamChannel.Microphone);
            ChannelState? speakerState = _engine.GetChannelState(StreamChannel.Speaker);

            // ---------- 摄像头模块 ----------
            VideoFpsValue.Text = connected ? $"{metrics?.RxFps ?? 0:0.0} fps" : "0.0 fps";
            VideoBitrateValue.Text = connected ? FormatKbps(metrics?.RxVideoKbps ?? 0) : "0 kbps";
            string resText = videoState?.Video != null ? $"{videoState.Video.Width}×{videoState.Video.Height}" : "—";
            PreviewChipsText.Text = connected && videoOn
                ? $"{resText} · {metrics?.RxFps ?? 0:0.0} FPS · {FormatKbps(metrics?.RxVideoKbps ?? 0)}"
                : "— · — FPS · — kbps";
            int metaRotation = videoState?.Video?.Rotation ?? 0;
            int manualRotation = _engine.VideoRotationOffset;
            PreviewRotationText.Text = manualRotation == 0
                ? $"旋转：自动（{metaRotation}°）"
                : $"旋转：{metaRotation}° + 手动 {manualRotation}° = {(metaRotation + manualRotation) % 360}°";
            PreviewRotationText.ToolTip = "手机上报角度 + 手动附加角度 = 实际顺时针旋转角度（点击右侧按钮每次 +90°）";
            PreviewHint.Text = connected
                ? (videoOn ? "正在等待手机摄像头画面…" : "在上方开启「摄像头」模块以接收画面")
                : "连接手机后，在下方开启「摄像头」模块";

            string vcamStatus;
            Brush vcamBrush = (Brush)FindResource("TextSecondaryBrush");
            if (!settings.VirtualCameraEnabled)
            {
                vcamStatus = "虚拟摄像头：输出已关闭（可在设置页开启）";
            }
            else if (_engine.MfVcamSupported)
            {
                if (!_engine.MfVcamRegistered)
                {
                    vcamStatus = $"Windows 相机虚拟摄像头：未注册（{Truncate(_engine.MfVcamRegistrationDetail, 42)}）";
                    vcamBrush = (Brush)FindResource("WarningBrush");
                }
                else if (!_engine.MfVcamRunning)
                {
                    vcamStatus = $"Windows 相机虚拟摄像头：{_engine.MfVcamStatusText}";
                    vcamBrush = (Brush)FindResource("ErrorBrush");
                }
                else if (_engine.FrameServerClients > 0)
                {
                    vcamStatus = $"Windows 相机虚拟摄像头：相机已连接 · 已发送 {_engine.MfFramesSent} 帧";
                    vcamBrush = (Brush)FindResource("SuccessBrush");
                }
                else
                {
                    vcamStatus = "Windows 相机虚拟摄像头：运行中 · 在「Windows 相机」选择 PhoneBridge Camera";
                    vcamBrush = (Brush)FindResource("SuccessBrush");
                }
            }
            else if (!_engine.VcamLibLoaded)
            {
                vcamStatus = $"虚拟摄像头：驱动未加载（{Truncate(_engine.VcamLibError, 42)}）";
                vcamBrush = (Brush)FindResource("WarningBrush");
            }
            else if (!connected || !videoOn)
            {
                vcamStatus = "虚拟摄像头：等待摄像头通道开启";
            }
            else if (_engine.VcamOpen)
            {
                vcamStatus = $"虚拟摄像头：{_engine.VcamOutputStatusText} · 已送帧 {_engine.VcamFramesSent} · {(_vcamConnectedCache ? "消费者已连接" : "等待消费者")}";
                vcamBrush = (Brush)FindResource("SuccessBrush");
            }
            else
            {
                vcamStatus = $"虚拟摄像头：{_engine.VcamOutputStatusText}";
                if (_engine.VcamOutputStatusText.StartsWith("失败", StringComparison.Ordinal))
                {
                    vcamBrush = (Brush)FindResource("ErrorBrush");
                }
            }

            VcamStatusText.Text = vcamStatus;
            VcamStatusText.Foreground = vcamBrush;
            VcamStatusText.ToolTip = _engine.MfVcamSupported
                ? $"Windows 11 虚拟摄像头：{_engine.MfVcamStatusText}\n媒体源：{MfVirtualCameraRegistration.DllPath}\nDirectShow softcam：{_engine.VcamOutputStatusText}"
                : $"驱动：{_engine.VcamDriverStatusText}";
            RegisterVcamButton.IsEnabled = !_vcamOpRunning;
            RegisterVcamButton.Content = _engine.MfVcamSupported ? "注册 Windows 相机摄像头" : "立即注册";

            // ---------- 麦克风模块 ----------
            MicRateValue.Text = micState?.Audio != null ? FormatSampleRate(micState.Audio.SampleRate) : FormatSampleRate(settings.MicSampleRate);
            MicBitrateValue.Text = connected ? FormatKbps(metrics?.RxAudioKbps ?? 0) : "0 kbps";
            MicLevelBar.Value = connected && micOn ? Math.Min(100, _engine.MicLevel * 250.0) : 0;

            string vmicStatus;
            Brush vmicBrush = (Brush)FindResource("TextSecondaryBrush");
            if (!connected)
            {
                vmicStatus = "虚拟麦克风：未连接";
            }
            else if (!micOn)
            {
                vmicStatus = "虚拟麦克风：未开启";
            }
            else if (_engine.VmicActive)
            {
                vmicStatus = $"虚拟麦克风：输出到 {_engine.VmicDeviceName}";
                vmicBrush = (Brush)FindResource("SuccessBrush");
            }
            else
            {
                vmicStatus = $"虚拟麦克风：{_engine.VmicStatusText}";
                vmicBrush = (Brush)FindResource("WarningBrush");
            }

            VmicStatusText.Text = vmicStatus;
            VmicStatusText.Foreground = vmicBrush;
            MicStatusHint.Text = connected && micOn && !_engine.VmicActive
                ? "未输出：手机音频仍会接收并统计电平"
                : "手机麦克风 → 电脑虚拟麦克风（CABLE Input）";

            // ---------- 扬声器模块 ----------
            SpeakerFormatValue.Text = speakerState?.Audio != null
                ? $"{FormatSampleRate(speakerState.Audio.SampleRate)} · {(speakerState.Audio.Channels == 1 ? "单声道" : "双声道")}"
                : $"{FormatSampleRate(settings.SpeakerSampleRate)} · 双声道";
            SpeakerBitrateValue.Text = connected ? FormatKbps(metrics?.TxAudioKbps ?? 0) : "0 kbps";
            SpeakerLevelBar.Value = connected && speakerOn ? Math.Min(100, _engine.LoopbackLevel * 250.0) : 0;

            string spkStatus;
            Brush spkBrush = (Brush)FindResource("TextSecondaryBrush");
            if (!connected)
            {
                spkStatus = "WASAPI 捕获：未连接";
            }
            else if (!speakerOn)
            {
                spkStatus = "WASAPI 捕获：未开启";
            }
            else if (_engine.LoopbackActive)
            {
                spkStatus = $"WASAPI 捕获中（源 {_engine.LoopbackSourceFormat}）";
                spkBrush = (Brush)FindResource("SuccessBrush");
            }
            else
            {
                spkStatus = $"WASAPI 捕获：{_engine.LoopbackStatusText}";
                spkBrush = (Brush)FindResource("WarningBrush");
            }

            SpeakerStatusText.Text = spkStatus;
            SpeakerStatusText.Foreground = spkBrush;

            // ---------- 设备与连接卡片 ----------
            if (connected)
            {
                ConnDeviceValue.Text = _engine.RemoteDeviceName;
                ConnDeviceValue.ToolTip = _engine.RemoteDeviceName;
                ConnSessionValue.Text = _engine.SessionShortId;
                ConnModeValue.Text = _engine.ConnectionMode;
                ConnModeValue.ToolTip = _engine.ConnectionLinksTooltip();
                UpdateLinkBadge(LinkBadgeWifi, LinkBadgeWifiText, _engine.GetConnectionLinkStatuses(), LinkKinds.Wifi);
                UpdateLinkBadge(LinkBadgeUsb, LinkBadgeUsbText, _engine.GetConnectionLinkStatuses(), LinkKinds.Usb);
                UpdateLinkBadge(LinkBadgeBt, LinkBadgeBtText, _engine.GetConnectionLinkStatuses(), LinkKinds.Bt);
                var allLinks = _engine.GetConnectionLinkStatuses();
                int onlineCount = allLinks.Count(l => l.Active);
                string primaryName = allLinks.FirstOrDefault(l => l.IsPrimary)?.ShortName ?? "—";
                ConnLinksDetailText.Text = $"在线链路 {onlineCount}/3 · 主链路 {primaryName}（绿框为在线）";
                ConnLinksDetailText.ToolTip = _engine.ConnectionLinksTooltip();
                ConnRttValue.Text = $"{metrics?.RttMs ?? 0:0.0} ms";
                ConnUptimeValue.Text = _engine.ConnectedAt.HasValue ? FormatDuration(DateTimeOffset.Now - _engine.ConnectedAt.Value) : "—";
                StatsMessage? remote = metrics?.RemoteStats;
                ConnRemoteStatsValue.Text = remote != null
                    ? $"fps {remote.Fps:0.0} · 视频 {FormatKbps(remote.VideoKbps)} · 音频 {FormatKbps(remote.AudioKbps)} · 丢帧 {remote.DroppedVideo}/{remote.DroppedAudio} · RTT {remote.RttMs:0.0} ms"
                    : "等待手机端 STATS…";
            }
            else
            {
                ConnDeviceValue.Text = "—";
                ConnDeviceValue.ToolTip = null;
                ConnSessionValue.Text = "—";
                ConnModeValue.Text = "—";
                ConnModeValue.ToolTip = null;
                UpdateLinkBadge(LinkBadgeWifi, LinkBadgeWifiText, null, LinkKinds.Wifi);
                UpdateLinkBadge(LinkBadgeUsb, LinkBadgeUsbText, null, LinkKinds.Usb);
                UpdateLinkBadge(LinkBadgeBt, LinkBadgeBtText, null, LinkKinds.Bt);
                ConnLinksDetailText.Text = "未连接（Wi-Fi / USB / 蓝牙 均可接入）";
                ConnLinksDetailText.ToolTip = null;
                ConnRttValue.Text = "—";
                ConnUptimeValue.Text = "—";
                ConnRemoteStatsValue.Text = "未连接";
            }

            string btStatus = _engine.BluetoothStatusText;
            ConnBtServiceText.Text = "蓝牙服务：" + btStatus;
            ConnBtServiceText.Foreground = (Brush)FindResource(
                _engine.BluetoothStatusHasError ? "WarningBrush" : "TextMutedBrush");
            ConnBtServiceText.ToolTip = btStatus;

            // ---------- 虚拟设备状态卡片 ----------
            string vdevVcamState;
            Brush vdevVcamBrush = (Brush)FindResource("TextSecondaryBrush");
            if (!settings.VirtualCameraEnabled)
            {
                vdevVcamState = "输出已关闭";
            }
            else if (_engine.MfVcamSupported)
            {
                if (!_engine.MfVcamRegistered)
                {
                    vdevVcamState = "未注册";
                    vdevVcamBrush = (Brush)FindResource("WarningBrush");
                }
                else if (_engine.MfVcamRunning && _engine.FrameServerClients > 0)
                {
                    vdevVcamState = "已连接";
                    vdevVcamBrush = (Brush)FindResource("SuccessBrush");
                }
                else if (_engine.MfVcamRunning)
                {
                    vdevVcamState = "运行中";
                    vdevVcamBrush = (Brush)FindResource("SuccessBrush");
                }
                else
                {
                    vdevVcamState = "未启动";
                    vdevVcamBrush = (Brush)FindResource("WarningBrush");
                }
            }
            else if (!_engine.VcamLibLoaded)
            {
                vdevVcamState = "驱动未加载";
                vdevVcamBrush = (Brush)FindResource("WarningBrush");
            }
            else if (!connected || !videoOn)
            {
                vdevVcamState = "未开启";
            }
            else if (_engine.VcamOpen)
            {
                vdevVcamState = "已输出";
                vdevVcamBrush = (Brush)FindResource("SuccessBrush");
            }
            else
            {
                vdevVcamState = "等待画面";
            }

            VdevVcamState.Text = vdevVcamState;
            VdevVcamState.Foreground = vdevVcamBrush;
            VdevVcamDetail.Text = _engine.MfVcamSupported
                ? $"Windows 11：{_engine.MfVcamStatusText} · 帧客户端 {_engine.FrameServerClients} · 已发送 {_engine.MfFramesSent} 帧 · DirectShow：{_engine.VcamOutputStatusText}"
                : $"驱动：{_engine.VcamDriverStatusText} · 输出：{_engine.VcamOutputStatusText} · 消费者：{(_engine.VcamOpen ? (_vcamConnectedCache ? "已连接" : "未连接") : "—")} · 已送帧 {_engine.VcamFramesSent}";

            string vdevVmicState;
            Brush vdevVmicBrush = (Brush)FindResource("TextSecondaryBrush");
            if (!connected || !micOn)
            {
                vdevVmicState = "未开启";
            }
            else if (_engine.VmicActive)
            {
                vdevVmicState = "输出中";
                vdevVmicBrush = (Brush)FindResource("SuccessBrush");
            }
            else
            {
                vdevVmicState = "未输出";
                vdevVmicBrush = (Brush)FindResource("WarningBrush");
            }

            VdevVmicState.Text = vdevVmicState;
            VdevVmicState.Foreground = vdevVmicBrush;
            string vmicDetail = _engine.VmicActive
                ? $"{_engine.VmicStatusText} · 写入 {_engine.VmicBytesWritten / 1024.0:0.0} KB · 欠载 {_engine.VmicUnderrunCount}"
                : _engine.VmicStatusText;
            VdevVmicDetail.Text = $"设备：{(_engine.VmicDeviceDetected ? _engine.VmicDetectedDeviceName : "未检测到 VB-CABLE")} · {vmicDetail}";
            VbCableHint.Visibility = _engine.VmicDeviceDetected ? Visibility.Collapsed : Visibility.Visible;
        }
        catch (Exception ex)
        {
            AppLog.Warn($"概览状态刷新异常: {ex.Message}");
        }
    }

    // ------------------------------------------------------------------
    // 性能条（500ms）
    // ------------------------------------------------------------------

    private void UpdateLinkBadge(Border box, TextBlock label, IReadOnlyList<ConnectionLinkStatus>? statuses, string kind)
    {
        ConnectionLinkStatus? st = statuses?.FirstOrDefault(x => x.Link == kind);
        bool active = st?.Active == true;
        bool primary = st?.IsPrimary == true;
        box.Background = (Brush)FindResource(active ? "PillConnectedBgBrush" : "InsetBrush");
        box.BorderBrush = active ? (Brush)FindResource("SuccessBrush") : (Brush)FindResource("BorderBrush");
        label.Foreground = active ? (Brush)FindResource("SuccessBrush") : (Brush)FindResource("TextMutedBrush");
        label.FontWeight = primary || active ? FontWeights.SemiBold : FontWeights.Normal;
        string name = st?.ShortName ?? (kind == LinkKinds.Usb ? "USB" : kind == LinkKinds.Bt ? "蓝牙" : "Wi-Fi");
        label.Text = active ? (primary ? name + "（主）" : name + " ●") : name;
    }

    private void RefreshPerformance()
    {
        try
        {
            SessionMetrics? metrics = _engine.GetMetrics();
            (double cpu, double memMb) = _engine.SampleProcessPerformance();
            bool connected = _engine.IsConnected;
            PerfFps.Text = connected ? $"{metrics?.RxFps ?? 0:0.0}" : "0.0";
            PerfVideoKbps.Text = connected ? FormatKbps(metrics?.RxVideoKbps ?? 0) : "0 kbps";
            PerfAudioKbps.Text = connected ? FormatKbps((metrics?.RxAudioKbps ?? 0) + (metrics?.TxAudioKbps ?? 0)) : "0 kbps";
            PerfLatency.Text = connected ? $"{metrics?.RttMs ?? 0:0.0} ms" : "0.0 ms";
            PerfDrops.Text = connected ? $"{metrics?.DroppedVideo ?? 0}/{metrics?.DroppedAudio ?? 0}" : "0";
            PerfCpu.Text = $"{cpu:0.0} %";
            PerfMem.Text = $"{memMb:0.0} MB";
        }
        catch (Exception ex)
        {
            AppLog.Warn($"性能条刷新异常: {ex.Message}");
        }
    }

    // ------------------------------------------------------------------
    // 最近设备
    // ------------------------------------------------------------------

    private void RefreshRecentDevices()
    {
        try
        {
            var items = new List<RecentDeviceItem>();
            IReadOnlyList<PhoneBridge.Core.Settings.DeviceRecord> history = _engine.GetHistory();
            foreach (var rec in history.Take(6))
            {
                items.Add(new RecentDeviceItem
                {
                    Name = rec.DisplayName,
                    Detail = $"{rec.LastIp}:{rec.LastPort} · {rec.ConnectionMode} · 最近连接",
                    TimeText = FormatRelativeTime(rec.LastConnectedAt),
                });
            }

            foreach (var dev in _engine.GetRecentProbeDevices())
            {
                if (!string.IsNullOrEmpty(dev.DeviceId) && history.Any(h => h.DeviceId == dev.DeviceId))
                {
                    continue;
                }

                items.Add(new RecentDeviceItem
                {
                    Name = string.IsNullOrEmpty(dev.DeviceId) ? $"局域网设备 {dev.Ip}" : dev.DeviceId,
                    Detail = $"{dev.Ip} · 局域网发现（{dev.Role}）· 尚未配对",
                    TimeText = FormatRelativeTime(dev.LastSeen),
                });
                if (items.Count >= 8)
                {
                    break;
                }
            }

            RecentDevicesList.ItemsSource = items;
            RecentEmptyText.Visibility = items.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        }
        catch (Exception ex)
        {
            AppLog.Warn($"刷新最近设备异常: {ex.Message}");
        }
    }

    // ------------------------------------------------------------------
    // 交互
    // ------------------------------------------------------------------

    private static void SetToggle(ToggleButton toggle, bool isChecked, bool enabled)
    {
        toggle.IsChecked = isChecked;
        toggle.IsEnabled = enabled;
    }

    private bool _refreshRunning;

    private void RotateButton_Click(object sender, RoutedEventArgs e)
    {
        _engine.RotateVideoClockwise();
        RefreshState();
    }

    private async void RefreshButton_Click(object sender, RoutedEventArgs e)
    {
        if (_refreshRunning)
        {
            return;
        }

        _refreshRunning = true;
        RefreshButton.IsEnabled = false;
        RefreshButton.Content = "正在刷新…";
        try
        {
            await _engine.RestartServerAsync();
        }
        catch (Exception ex)
        {
            AppLog.Warn($"刷新连接异常: {ex.Message}");
        }
        finally
        {
            _refreshRunning = false;
            RefreshButton.IsEnabled = true;
            RefreshButton.Content = "刷新连接";
        }

        RefreshState();
    }

    private void VideoToggle_Click(object sender, RoutedEventArgs e)
    {
        bool want = VideoToggle.IsChecked == true;
        if (!_engine.IsConnected)
        {
            VideoToggle.IsChecked = false;
            return;
        }

        bool changed = _engine.ToggleVideo(want);
        if (!changed)
        {
            AppLog.Info($"视频通道切换未生效（当前实际状态 {(_engine.VideoOn ? "on" : "off")}）");
        }

        RefreshState();
    }

    private void MicToggle_Click(object sender, RoutedEventArgs e)
    {
        bool want = MicToggle.IsChecked == true;
        if (!_engine.IsConnected)
        {
            MicToggle.IsChecked = false;
            return;
        }

        bool changed = _engine.ToggleMicrophone(want);
        if (!changed)
        {
            AppLog.Info($"麦克风通道切换未生效（当前实际状态 {(_engine.MicrophoneOn ? "on" : "off")}）");
        }

        RefreshState();
    }

    private void SpeakerToggle_Click(object sender, RoutedEventArgs e)
    {
        bool want = SpeakerToggle.IsChecked == true;
        if (!_engine.IsConnected)
        {
            SpeakerToggle.IsChecked = false;
            return;
        }

        bool changed = _engine.ToggleSpeaker(want);
        if (!changed)
        {
            AppLog.Info($"扬声器通道切换未生效（当前实际状态 {(_engine.SpeakerOn ? "on" : "off")}）");
        }

        RefreshState();
    }

    private async void RegisterVcamButton_Click(object sender, RoutedEventArgs e)
    {
        if (_vcamOpRunning)
        {
            return;
        }

        _vcamOpRunning = true;
        RegisterVcamButton.IsEnabled = false;
        RegisterVcamButton.Content = "等待管理员授权…";
        try
        {
            bool mf = _engine.MfVcamSupported;
            SoftcamOperationResult result = mf ? await _engine.RegisterMfVcamAsync() : await _engine.RegisterSoftcamAsync();
            _vcamOpRunning = false;
            RegisterVcamButton.Content = mf ? "注册 Windows 相机摄像头" : "立即注册";
            VcamStatusText.Text = $"虚拟摄像头：{result.Message}";
            VcamStatusText.Foreground = result.Success ? (Brush)FindResource("SuccessBrush") : (Brush)FindResource("WarningBrush");
            RefreshState();
        }
        catch (Exception ex)
        {
            _vcamOpRunning = false;
            RegisterVcamButton.Content = "立即注册";
            RegisterVcamButton.IsEnabled = true;
            AppLog.Error("注册虚拟摄像头异常", ex);
        }
    }

    private void Hyperlink_RequestNavigate(object sender, RequestNavigateEventArgs e)
    {
        try
        {
            Process.Start(new ProcessStartInfo(e.Uri.AbsoluteUri) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            AppLog.Warn($"打开链接失败: {ex.Message}");
        }

        e.Handled = true;
    }

    // ------------------------------------------------------------------
    // 文案与格式化
    // ------------------------------------------------------------------

    private static string FormatKbps(double kbps)
    {
        if (kbps <= 0) return "0 kbps";
        if (kbps >= 100) return $"{kbps:0} kbps";
        if (kbps >= 10) return $"{kbps:0.0} kbps";
        return $"{kbps:0.00} kbps";
    }

    private static string FormatSampleRate(int rate) => rate switch
    {
        16000 => "16 kHz",
        44100 => "44.1 kHz",
        48000 => "48 kHz",
        _ => $"{rate / 1000.0:0.#} kHz",
    };

    private static string FormatDuration(TimeSpan span)
    {
        if (span.TotalHours >= 1)
        {
            return $"{(int)span.TotalHours}:{span.Minutes:00}:{span.Seconds:00}";
        }

        return $"{span.Minutes:00}:{span.Seconds:00}";
    }

    private static string FormatRelativeTime(DateTimeOffset time)
    {
        TimeSpan delta = DateTimeOffset.Now - time;
        if (delta.TotalSeconds < 60) return "刚刚";
        if (delta.TotalMinutes < 60) return $"{(int)delta.TotalMinutes} 分钟前";
        if (delta.TotalHours < 24) return $"{(int)delta.TotalHours} 小时前";
        return time.ToString("MM-dd HH:mm", CultureInfo.InvariantCulture);
    }

    private static string Truncate(string? text, int maxLength)
    {
        if (string.IsNullOrEmpty(text)) return string.Empty;
        return text.Length <= maxLength ? text : text[..maxLength] + "…";
    }

    /// <summary>只读设置视图，避免在渲染时直接修改 AppSettings。</summary>
    private readonly struct AppSettingsView
    {
        public int Port { get; }
        public string Pin { get; }
        public int MicSampleRate { get; }
        public int SpeakerSampleRate { get; }
        public bool VirtualCameraEnabled { get; }

        public AppSettingsView(PhoneBridge.Core.Settings.AppSettings settings)
        {
            Port = settings.Port;
            Pin = settings.Pin ?? string.Empty;
            MicSampleRate = settings.MicSampleRate;
            SpeakerSampleRate = settings.SpeakerSampleRate;
            VirtualCameraEnabled = settings.VirtualCameraEnabled;
        }
    }
}

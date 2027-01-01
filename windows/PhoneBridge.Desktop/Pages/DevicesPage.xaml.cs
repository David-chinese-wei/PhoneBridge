using System.Globalization;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Discovery;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Session;
using PhoneBridge.Core.Settings;
using PhoneBridge.Desktop.Services;
using QRCoder;

namespace PhoneBridge.Desktop.Pages;

public partial class DevicesPage : UserControl
{
    private sealed class ScanItem
    {
        public string Name { get; init; } = string.Empty;
        public string Detail { get; init; } = string.Empty;
        public string Badge { get; init; } = string.Empty;
        public DiscoveredListener Listener { get; init; } = null!;
    }

    private sealed class RecordItem
    {
        public string Name { get; init; } = string.Empty;
        public string Detail { get; init; } = string.Empty;
        public string TimeText { get; init; } = string.Empty;
    }

    private readonly BridgeEngine _engine;
    private readonly AdbService _adb;
    private readonly DispatcherTimer _adbTimer;
    private DiscoveryClient? _scanClient;
    private CancellationTokenSource? _scanCts;
    private string _qrUri = string.Empty;
    private bool _dialing;
    private bool _scanning;

    public DevicesPage(BridgeEngine engine)
    {
        InitializeComponent();
        _engine = engine;
        _adb = new AdbService(() => _engine.Settings);
        _adb.StatusChanged += OnAdbStatusChanged;
        _engine.StateChanged += OnEngineStateChanged;
        _engine.DevicesChanged += OnEngineDevicesChanged;

        _adbTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2) };
        _adbTimer.Tick += (_, _) => TriggerAdbRefresh();
        _adbTimer.Start();
        Loaded += (_, _) => RefreshAll();
        Unloaded += (_, _) => _adbTimer.Stop();
    }

    public void OnNavigatedTo() => RefreshAll();

    /// <summary>应用退出时停止轮询与局域网扫描。</summary>
    public void Shutdown()
    {
        try
        {
            _adbTimer.Stop();
        }
        catch
        {
            // ignore
        }

        try
        {
            _scanCts?.Cancel();
        }
        catch
        {
            // ignore
        }

        _scanCts?.Dispose();
        _scanCts = null;
        if (_scanClient != null)
        {
            _scanClient.DevicesChanged -= OnScanDevicesChanged;
            try
            {
                _scanClient.Dispose();
            }
            catch
            {
                // ignore
            }

            _scanClient = null;
        }

        _scanning = false;
    }

    private void OnEngineStateChanged()
    {
        Dispatcher.BeginInvoke(new Action(RefreshPairingInfo));
    }

    private void OnEngineDevicesChanged()
    {
        Dispatcher.BeginInvoke(new Action(RefreshHistory));
    }

    private void OnAdbStatusChanged()
    {
        Dispatcher.BeginInvoke(new Action(UpdateAdbUi));
    }

    private void RefreshAll()
    {
        RefreshPairingInfo();
        RefreshHistory();
        UpdateAdbUi();
        TriggerAdbRefresh();
        UpdateScanListUi();
    }

    // ------------------------------------------------------------------
    // 配对信息 + 二维码
    // ------------------------------------------------------------------

    private void RefreshPairingInfo()
    {
        try
        {
            AppSettings settings = _engine.Settings;
            IReadOnlyList<string> ips = _engine.LocalIPv4Addresses;
            LocalIpsText.Text = ips.Count > 0 ? string.Join("   /   ", ips) : _engine.PrimaryIp;
            string btMac = _engine.LocalBluetoothMac;
            LocalBtText.Text = string.IsNullOrEmpty(btMac)
                ? "未检测到蓝牙适配器（蓝牙配对不可用，仅 Wi-Fi 可用）"
                : (string.IsNullOrEmpty(_engine.LocalBluetoothName) ? btMac : $"{btMac}  ·  {_engine.LocalBluetoothName}");
            PairPortText.Text = settings.Port.ToString(CultureInfo.InvariantCulture);
            if (!PairPinBox.IsKeyboardFocused && PairPinBox.Text != settings.Pin)
            {
                PairPinBox.Text = settings.Pin;
            }

            string uri = _engine.PairingUri;
            if (uri != _qrUri || QrImage.Source == null)
            {
                _qrUri = uri;
                PairUriText.Text = uri;
                QrImage.Source = GenerateQrBitmap(uri);
            }

            if (string.IsNullOrWhiteSpace(ManualPortBox.Text) || ManualPortBox.Text == "47811")
            {
                ManualPortBox.Text = settings.Port.ToString(CultureInfo.InvariantCulture);
            }

            AdbCommandText.Text = $"adb -s <serial> reverse tcp:{settings.Port} tcp:{settings.Port}";
        }
        catch (Exception ex)
        {
            AppLog.Warn($"刷新配对信息异常: {ex.Message}");
        }
    }

    private static BitmapImage? GenerateQrBitmap(string text)
    {
        try
        {
            using var generator = new QRCodeGenerator();
            using QRCodeData data = generator.CreateQrCode(text, QRCodeGenerator.ECCLevel.M, forceUtf8: true);
            var png = new PngByteQRCode(data);
            byte[] bytes = png.GetGraphic(10);
            var bitmap = new BitmapImage();
            using var ms = new MemoryStream(bytes);
            bitmap.BeginInit();
            bitmap.CacheOption = BitmapCacheOption.OnLoad;
            bitmap.StreamSource = ms;
            bitmap.EndInit();
            bitmap.Freeze();
            return bitmap;
        }
        catch (Exception ex)
        {
            AppLog.Warn($"生成二维码失败: {ex.Message}");
            return null;
        }
    }

    private async void SavePinButton_Click(object sender, RoutedEventArgs e)
    {
        string pin = (PairPinBox.Text ?? string.Empty).Trim();
        if (pin.Length > 16)
        {
            SetStatus(PairSaveStatus, "PIN 过长（最多 16 个字符）", error: true);
            return;
        }

        (bool ok, string message) = await _engine.ApplyNetworkSettingsAsync(_engine.Settings.Port, pin, _engine.Settings.ServerName);
        SetStatus(PairSaveStatus, ok ? $"PIN 已保存{(pin.Length > 0 ? "并启用校验" : "（留空：不校验 PIN）")}" : message, error: !ok);
        if (ok)
        {
            RefreshPairingInfo();
        }
    }

    // ------------------------------------------------------------------
    // 手动 IP 配对（DialAsync）
    // ------------------------------------------------------------------

    private async void DialButton_Click(object sender, RoutedEventArgs e)
    {
        if (_dialing)
        {
            return;
        }

        if (_engine.IsConnected)
        {
            SetStatus(DialStatusText, "当前已有活动连接，请先断开后再拨号", error: true);
            return;
        }

        string host = (ManualIpBox.Text ?? string.Empty).Trim();
        if (host.Length == 0)
        {
            SetStatus(DialStatusText, "请输入手机 IP 地址", error: true);
            return;
        }

        if (!int.TryParse((ManualPortBox.Text ?? string.Empty).Trim(), out int port) || port < 1 || port > 65535)
        {
            SetStatus(DialStatusText, "端口无效（需为 1-65535）", error: true);
            return;
        }

        string pin = (ManualPinBox.Text ?? string.Empty).Trim();
        _dialing = true;
        DialButton.IsEnabled = false;
        DialButton.Content = "连接中…";
        SetStatus(DialStatusText, $"正在连接 {host}:{port} …", error: false);
        try
        {
            Session session = await _engine.DialAsync(host, port, pin);
            SetStatus(DialStatusText, $"已连接 {session.RemoteName}（会话 {session.SessionShortId}）", error: false);
        }
        catch (HandshakeException ex)
        {
            SetStatus(DialStatusText, DescribeHandshakeError(ex), error: true);
        }
        catch (Exception ex)
        {
            SetStatus(DialStatusText, $"连接失败：{ex.Message}", error: true);
        }
        finally
        {
            _dialing = false;
            DialButton.IsEnabled = true;
            DialButton.Content = "连接";
        }

        RefreshPairingInfo();
    }

    private static string DescribeHandshakeError(HandshakeException ex) => ex.Code switch
    {
        "pin_required" => "对方需要 PIN，请输入正确的 PIN 后重试",
        "pin_invalid" => "PIN 不正确，请重新输入",
        "busy" => "对方已有活动会话（busy），请稍后重试",
        "version_unsupported" => "协议版本不支持，请升级客户端",
        "rejected" => $"对方拒绝了连接：{ex.Message}",
        "timeout" => "连接超时，请检查 IP/端口与网络是否可达",
        "connect_failed" => $"无法连接：{ex.Message}",
        _ => $"连接失败（{ex.Code}）：{ex.Message}",
    };

    // ------------------------------------------------------------------
    // 局域网扫描（DiscoveryClient）
    // ------------------------------------------------------------------

    private async void ScanButton_Click(object sender, RoutedEventArgs e)
    {
        if (_scanning)
        {
            StopScan("已停止扫描");
            return;
        }

        await StartScanAsync();
    }

    private async Task StartScanAsync()
    {
        try
        {
            _scanClient?.Dispose();
            var client = new DiscoveryClient(ProtocolConstants.DiscoveryUdpPort, _engine.ServerId);
            client.AddExclusion(_engine.ServerId);
            client.DevicesChanged += OnScanDevicesChanged;
            _scanClient = client;
            _scanCts = new CancellationTokenSource();
            await client.StartAsync();
            _scanning = true;
            ScanButton.Content = "停止扫描";
            ScanStatusText.Text = "正在扫描局域网监听端（约 12 秒）…";
            UpdateScanListUi();
            AppLog.Info("开始扫描局域网监听端（每 1.5s 广播 probe，监听 UDP 47810）");

            CancellationToken token = _scanCts.Token;
            _ = Task.Run(async () =>
            {
                try
                {
                    await Task.Delay(12000, token).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    return;
                }

                await Dispatcher.BeginInvoke(new Action(() =>
                {
                    if (_scanning)
                    {
                        StopScan("扫描结束");
                    }
                }));
            });
        }
        catch (Exception ex)
        {
            _scanning = false;
            ScanButton.Content = "扫描局域网";
            ScanStatusText.Text = "扫描启动失败";
            AppLog.Warn($"启动局域网扫描失败: {ex.Message}");
        }
    }

    private void StopScan(string status)
    {
        _scanning = false;
        try
        {
            _scanCts?.Cancel();
        }
        catch
        {
            // ignore
        }

        _scanCts?.Dispose();
        _scanCts = null;
        if (_scanClient != null)
        {
            _scanClient.DevicesChanged -= OnScanDevicesChanged;
            try
            {
                _scanClient.Dispose();
            }
            catch
            {
                // ignore
            }

            _scanClient = null;
        }

        ScanButton.Content = "扫描局域网";
        int count = (ScanList.ItemsSource as List<ScanItem>)?.Count ?? 0;
        ScanStatusText.Text = $"{status}，发现 {count} 个监听端";
        UpdateScanListUi();
        AppLog.Info($"局域网扫描结束，发现 {count} 个监听端");
    }

    private void OnScanDevicesChanged()
    {
        Dispatcher.BeginInvoke(new Action(UpdateScanListUi));
    }

    private void UpdateScanListUi()
    {
        try
        {
            IReadOnlyList<DiscoveredListener> source = _scanClient?.Devices ?? Array.Empty<DiscoveredListener>();
            var items = source.Select(d => new ScanItem
            {
                Name = d.Name,
                Detail = $"{d.Ip}:{d.TcpPort} · {d.ListenerRole} · {(d.PinRequired ? "需要 PIN" : "无需 PIN")} · v{d.AppVersion}",
                Badge = "点击填入",
                Listener = d,
            }).ToList();
            ScanList.ItemsSource = items;

            if (items.Count > 0)
            {
                ScanEmptyText.Visibility = Visibility.Collapsed;
            }
            else
            {
                ScanEmptyText.Visibility = Visibility.Visible;
                ScanEmptyText.Text = _scanning ? "正在搜索局域网中的监听端…" : "点击「扫描局域网」发现处于监听模式的手机";
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"更新扫描列表异常: {ex.Message}");
        }
    }

    private void ScanList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (ScanList.SelectedItem is not ScanItem item)
        {
            return;
        }

        ManualIpBox.Text = item.Listener.Ip;
        ManualPortBox.Text = item.Listener.TcpPort.ToString(CultureInfo.InvariantCulture);
        if (item.Listener.PinRequired)
        {
            ManualPinBox.Focus();
            SetStatus(DialStatusText, $"已填入 {item.Listener.Name}（{item.Listener.Ip}:{item.Listener.TcpPort}），请输入手机端 PIN 后点击「连接」", error: false);
        }
        else
        {
            ManualPinBox.Text = string.Empty;
            SetStatus(DialStatusText, $"已填入 {item.Listener.Name}（{item.Listener.Ip}:{item.Listener.TcpPort}），无需 PIN，点击「连接」即可", error: false);
        }

        ScanList.SelectedItem = null;
    }

    // ------------------------------------------------------------------
    // USB（adb）与历史设备
    // ------------------------------------------------------------------

    private void TriggerAdbRefresh()
    {
        _ = _adb.RefreshAsync(_engine.Port);
    }

    private void AdbRefreshButton_Click(object sender, RoutedEventArgs e)
    {
        TriggerAdbRefresh();
    }

    private void UpdateAdbUi()
    {
        try
        {
            AdbStatus status = _adb.Status;
            AdbStateText.Text = status.Message;
            AdbDetailText.Text = status.Detail;
            string colorKey = status.State switch
            {
                AdbState.ForwardReady => "SuccessBrush",
                AdbState.Failed => "ErrorBrush",
                AdbState.NoDevice => "WarningBrush",
                _ => "TextSecondaryBrush",
            };
            AdbDot.Fill = (Brush)FindResource(colorKey);
            AdbStateText.Foreground = status.State == AdbState.ForwardReady
                ? (Brush)FindResource("SuccessBrush")
                : status.State == AdbState.Failed
                    ? (Brush)FindResource("ErrorBrush")
                    : (Brush)FindResource("TextPrimaryBrush");
        }
        catch (Exception ex)
        {
            AppLog.Warn($"更新 adb 状态异常: {ex.Message}");
        }
    }

    private void RefreshHistory()
    {
        try
        {
            IReadOnlyList<DeviceRecord> history = _engine.GetHistory();
            var items = history.Select(r => new RecordItem
            {
                Name = r.DisplayName,
                Detail = $"{r.LastIp}:{r.LastPort} · {r.ConnectionMode} · {r.Role}" + (string.IsNullOrEmpty(r.DeviceId) ? string.Empty : $" · {r.DeviceId}"),
                TimeText = r.LastConnectedAt.ToLocalTime().ToString("MM-dd HH:mm", CultureInfo.InvariantCulture),
            }).ToList();
            HistoryList.ItemsSource = items;
            HistoryEmptyText.Visibility = items.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        }
        catch (Exception ex)
        {
            AppLog.Warn($"刷新历史设备异常: {ex.Message}");
        }
    }

    private static void SetStatus(TextBlock block, string text, bool error)
    {
        block.Text = text;
        block.Foreground = (Brush)Application.Current.FindResource(error ? "ErrorBrush" : "TextSecondaryBrush");
    }
}

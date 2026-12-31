using Avalonia.Controls;
using Avalonia.Interactivity;
using Avalonia.Threading;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Session;
using PhoneBridge.Linux.Services;

namespace PhoneBridge.Linux;

public sealed partial class MainWindow : Window
{
    private readonly LinuxBridgeEngine _engine = new();
    private readonly DispatcherTimer _timer;
    private bool _closing;

    public MainWindow()
    {
        InitializeComponent();
        TbName.Text = _engine.Settings.ServerName;
        TbPort.Text = _engine.Settings.Port.ToString();
        TbPin.Text = _engine.Settings.Pin;
        CbBluetooth.IsChecked = _engine.Settings.BluetoothEnabled;
        CbTouchpad.IsChecked = _engine.Settings.TouchpadEnabled;
        CbKeyboard.IsChecked = _engine.Settings.KeyboardEnabled;

        _engine.StateChanged += () => Dispatcher.UIThread.Post(RefreshUi);
        AppLog.EntryAdded += OnLogEntry;
        foreach (var entry in AppLog.GetEntries()) AppendLog(entry.Format());

        _timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1), IsEnabled = true };
        _timer.Tick += (_, _) => RefreshUi();

        Opened += async (_, _) =>
        {
            try { await _engine.StartAsync(); }
            catch (Exception ex)
            {
                AppLog.Error("启动服务失败", ex);
                FooterText.Text = "启动失败：" + ex.Message;
            }
            RefreshUi();
        };
        Closing += (_, _) => _closing = true;
        Closed += (_, _) =>
        {
            _timer.Stop();
            AppLog.EntryAdded -= OnLogEntry;
            _engine.Dispose();
        };
        RefreshUi();
    }

    private void OnLogEntry(LogEntry entry)
    {
        if (_closing) return;
        Dispatcher.UIThread.Post(() => AppendLog(entry.Format()));
    }

    private void AppendLog(string line)
    {
        string current = LogBox.Text ?? string.Empty;
        string next = current.Length + line.Length > 24000
            ? current[(current.Length + line.Length - 24000)..] + Environment.NewLine + line
            : (current.Length > 0 ? current + Environment.NewLine : "") + line;
        LogBox.Text = next;
    }

    private void RefreshUi()
    {
        if (_closing) return;
        bool running = _engine.IsRunning;
        BtnToggleService.Content = running ? "停止服务" : "启动服务";
        ServiceStatusText.Text = running ? "● 服务运行中" : "○ 服务未启动";
        ServiceStatusText.Foreground = Avalonia.Media.Brushes.LightGreen;
        EndpointText.Text = _engine.LocalEndpointText;
        ConnectionModeText.Text = _engine.ConnectionMode;
        RemoteText.Text = _engine.RemoteSummary;
        BtServiceText.Text = _engine.BluetoothStatusText;
        InputBackendText.Text = _engine.InputStatusText;
        BtnDisconnect.IsEnabled = _engine.IsConnected;

        foreach (var st in _engine.GetLinkStatuses())
        {
            Border card = st.Link switch
            {
                LinkKinds.Wifi => CardWifi,
                LinkKinds.Usb => CardUsb,
                _ => CardBt,
            };
            TextBlock state = st.Link switch
            {
                LinkKinds.Wifi => WifiStateText,
                LinkKinds.Usb => UsbStateText,
                _ => BtStateText,
            };
            TextBlock detail = st.Link switch
            {
                LinkKinds.Wifi => WifiDetailText,
                LinkKinds.Usb => UsbDetailText,
                _ => BtDetailText,
            };
            card.BorderThickness = st.Active ? new Avalonia.Thickness(2) : new Avalonia.Thickness(1);
            card.BorderBrush = st.Active
                ? Avalonia.Media.Brush.Parse("#7EE0A0")
                : Avalonia.Media.Brush.Parse("#2A3A24");
            card.Background = st.Active
                ? Avalonia.Media.Brush.Parse("#1D2B18")
                : Avalonia.Media.Brush.Parse("#161E13");
            state.Text = st.Active ? (st.IsPrimary ? "● 在线（首选）" : "● 在线") : "○ 未连接";
            state.FontWeight = st.Active ? Avalonia.Media.FontWeight.Bold : Avalonia.Media.FontWeight.Normal;
            detail.Text = st.Detail;
        }
        FooterText.Text = running
            ? $"服务运行中 · 在线链路 {_engine.Sessions.Count} 条 · 蓝牙 4.2–5.4 兼容"
            : "服务未启动";
    }

    private async void BtnToggleService_Click(object? sender, RoutedEventArgs e)
    {
        BtnToggleService.IsEnabled = false;
        try
        {
            if (_engine.IsRunning) await _engine.StopAsync();
            else await _engine.StartAsync();
        }
        catch (Exception ex) { AppLog.Error("切换服务状态失败", ex); }
        finally { BtnToggleService.IsEnabled = true; RefreshUi(); }
    }

    private async void BtnDisconnect_Click(object? sender, RoutedEventArgs e)
    {
        try { await _engine.DisconnectAsync(); }
        catch (Exception ex) { AppLog.Error("断开连接失败", ex); }
        RefreshUi();
    }

    private void BtnSaveSettings_Click(object? sender, RoutedEventArgs e)
    {
        var next = new LinuxSettings
        {
            ServerName = TbName.Text?.Trim() ?? Environment.MachineName,
            Pin = TbPin.Text?.Trim() ?? string.Empty,
            TouchpadEnabled = CbTouchpad.IsChecked == true,
            KeyboardEnabled = CbKeyboard.IsChecked == true,
            BluetoothEnabled = CbBluetooth.IsChecked == true,
            TouchpadCursorSensitivity = _engine.Settings.TouchpadCursorSensitivity,
            TouchpadScrollSensitivity = _engine.Settings.TouchpadScrollSensitivity,
            TouchpadPinchSensitivity = _engine.Settings.TouchpadPinchSensitivity,
        };
        if (int.TryParse(TbPort.Text?.Trim(), out int port)) next.Port = port;
        bool portChanged = next.Port != _engine.Settings.Port;
        _engine.UpdateSettings(next);
        AppLog.Info("设置已保存" + (portChanged ? "，端口变更需重启服务生效" : ""));
        RefreshUi();
    }

    private void BtnClearLog_Click(object? sender, RoutedEventArgs e)
    {
        AppLog.Clear();
        LogBox.Text = string.Empty;
    }
}

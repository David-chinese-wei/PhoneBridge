using System.IO;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Desktop.Services;

namespace PhoneBridge.Desktop.Pages;

/// <summary>米家设备列表行（开关状态来自 MIoT 属性回读）。</summary>
public sealed class MiJiaDeviceRow
{
    public string Did { get; init; } = string.Empty;
    public string Name { get; init; } = string.Empty;
    public string Detail { get; init; } = string.Empty;
    public int Siid { get; init; }
    public int Piid { get; init; }
    public bool On { get; set; }
}

/// <summary>
/// 电脑端米家设备接入：与手机端共用 MiJiaService 云端凭证，支持扫码登录（过期自动换新）、
/// 设备列表与开关控制；两端开关状态通过 BridgeEngine 双向实时同步。
/// </summary>
public partial class MiJiaPage : UserControl
{
    private readonly BridgeEngine _engine;
    private readonly DispatcherTimer _pollTimer;
    private readonly DispatcherTimer _syncTimer;
    private bool _busy;
    private bool _refreshQrAfterBusy;
    private DateTime _lastAutoRefreshUtc = DateTime.MinValue;
    private DateTime _qrShownAt = DateTime.MinValue;
    private bool _lastLoggedIn;
    private List<MiJiaDeviceRow> _rows = new();

    public MiJiaPage(BridgeEngine engine)
    {
        InitializeComponent();
        _engine = engine;
        _pollTimer = new DispatcherTimer(DispatcherPriority.Background) { Interval = TimeSpan.FromSeconds(2) };
        _pollTimer.Tick += PollTimer_Tick;
        _syncTimer = new DispatcherTimer(DispatcherPriority.Background) { Interval = TimeSpan.FromSeconds(3) };
        _syncTimer.Tick += SyncTimer_Tick;
        Loaded += (_, _) =>
        {
            _syncTimer.Start();
            _ = RefreshAllAsync();
        };
        Unloaded += (_, _) =>
        {
            _pollTimer.Stop();
            _syncTimer.Stop();
        };
        _engine.MiJiaPropChanged += OnEngineMiJiaPropChanged;
    }

    public void OnNavigatedTo() => _ = RefreshAllAsync();

    private async Task RefreshAllAsync()
    {
        _lastLoggedIn = RefreshStatus();
        if (_lastLoggedIn)
        {
            await LoadDevicesAsync();
        }
    }

    private bool RefreshStatus()
    {
        MiJiaLoginStatus st = _engine.MiJia.Status();
        if (st.LoggedIn)
        {
            DateTime expire = DateTimeOffset.FromUnixTimeMilliseconds(st.ExpireMs).ToLocalTime().DateTime;
            StatusText.Text = $"登录状态：已登录（本地凭证有效至 {expire:MM-dd HH:mm}，手机端共用）";
        }
        else
        {
            StatusText.Text = string.IsNullOrEmpty(st.Error)
                ? "登录状态：未登录（点「登录（显示二维码）」，用米家 App 扫码授权）"
                : "登录状态：" + st.Error;
        }

        LoginButton.IsEnabled = !st.LoggedIn && !_busy;
        LogoutButton.IsEnabled = st.LoggedIn || st.ExpireMs > 0;
        return st.LoggedIn;
    }

    // ------------------------------------------------------------------
    // 扫码登录（二维码过期自动换新，与设置页共用 MiJiaService 会话）
    // ------------------------------------------------------------------

    private void LoginButton_Click(object sender, RoutedEventArgs e) => _ = StartLoginAsync();

    private async Task StartLoginAsync()
    {
        if (_busy)
        {
            return;
        }

        _busy = true;
        _lastAutoRefreshUtc = DateTime.UtcNow;
        LoginButton.IsEnabled = false;
        ErrorText.Text = "正在向小米账号服务申请登录二维码…";
        try
        {
            MiJiaLoginStart start = await _engine.MiJia.BeginLoginAsync();
            if (!start.Ok)
            {
                _pollTimer.Stop();
                QrBox.Visibility = Visibility.Collapsed;
                ErrorText.Text = "获取二维码失败：" + (string.IsNullOrEmpty(start.Error) ? "未知错误" : start.Error);
                return;
            }

            if (start.AlreadyLoggedIn)
            {
                _pollTimer.Stop();
                QrBox.Visibility = Visibility.Collapsed;
                RefreshStatus();
                await LoadDevicesAsync();
                return;
            }

            BitmapImage? bitmap = QrBitmap(start.QrPng);
            if (bitmap == null)
            {
                _pollTimer.Stop();
                QrBox.Visibility = Visibility.Collapsed;
                ErrorText.Text = "二维码图片生成失败，请重试";
                return;
            }

            QrImage.Source = bitmap;
            QrBox.Visibility = Visibility.Visible;
            _qrShownAt = DateTime.UtcNow;
            ErrorText.Text = "已获取二维码，请用米家 App 扫码（约 2 分钟有效，过期自动更新）";
            _pollTimer.Start();
        }
        catch (Exception ex)
        {
            _pollTimer.Stop();
            QrBox.Visibility = Visibility.Collapsed;
            ErrorText.Text = "获取二维码异常：" + ex.Message;
            AppLog.Warn($"米家：米家页获取二维码异常: {ex.Message}");
        }
        finally
        {
            _busy = false;
            RefreshStatus();
        }
    }

    private async void PollTimer_Tick(object? sender, EventArgs e)
    {
        if (_busy)
        {
            return;
        }

        _busy = true;
        try
        {
            MiJiaPollResult r = await _engine.MiJia.PollScanAsync();
            if (string.Equals(r.Status, "ok", StringComparison.Ordinal))
            {
                _pollTimer.Stop();
                QrBox.Visibility = Visibility.Collapsed;
                QrImage.Source = null;
                ErrorText.Text = "扫码成功，已登录米家（与手机端同步）";
                RefreshStatus();
                await LoadDevicesAsync();
            }
            else if (string.Equals(r.Status, "expired", StringComparison.Ordinal))
            {
                ErrorText.Text = "二维码已过期，正在自动更新…";
                _refreshQrAfterBusy = true;
            }
            else if (string.Equals(r.Status, "error", StringComparison.Ordinal))
            {
                // 网络抖动不终止轮询，继续重试；连续失败由 MiJiaService 触发自动换新
                ErrorText.Text = (string.IsNullOrEmpty(r.Error) ? "扫码轮询异常" : r.Error) + "，自动重试中";
            }
            else if (!string.IsNullOrEmpty(r.Error))
            {
                ErrorText.Text = r.Error;
            }

            // 本地有效期兜底：服务端未及时报 expired 时也会自动换新
            if (_qrShownAt != DateTime.MinValue && (DateTime.UtcNow - _qrShownAt).TotalSeconds >= 100)
            {
                _refreshQrAfterBusy = true;
            }
        }
        catch (Exception ex)
        {
            ErrorText.Text = "扫码轮询异常：" + ex.Message + "，自动重试中";
            AppLog.Warn($"米家：米家页扫码轮询异常: {ex.Message}");
        }
        finally
        {
            _busy = false;
            if (_refreshQrAfterBusy)
            {
                _refreshQrAfterBusy = false;
                if ((DateTime.UtcNow - _lastAutoRefreshUtc).TotalSeconds >= 5)
                {
                    _ = StartLoginAsync();
                }
            }
        }
    }

    private void RefreshButton_Click(object sender, RoutedEventArgs e) => _ = LoadDevicesAsync();

    private void LogoutButton_Click(object sender, RoutedEventArgs e)
    {
        _pollTimer.Stop();
        _refreshQrAfterBusy = false;
        QrBox.Visibility = Visibility.Collapsed;
        QrImage.Source = null;
        try
        {
            _engine.MiJia.Logout();
            _rows = new List<MiJiaDeviceRow>();
            DeviceList.ItemsSource = null;
            DevicesHeader.Text = "设备（0）";
            _lastLoggedIn = false;
            RefreshStatus();
            ErrorText.Text = "已退出米家登录（手机端同步失效，需重新扫码）";
        }
        catch (Exception ex)
        {
            ErrorText.Text = "退出登录失败：" + ex.Message;
        }
    }

    // ------------------------------------------------------------------
    // 设备列表与开关控制
    // ------------------------------------------------------------------

    private async Task LoadDevicesAsync()
    {
        if (_busy)
        {
            return;
        }

        _busy = true;
        try
        {
            // 有缓存先秒开（含开关状态），网络再慢页面也不会空白显示 0 台
            IReadOnlyList<MiJiaDeviceEntry>? cached = _rows.Count == 0 ? _engine.MiJia.CachedDevices : null;
            if (cached != null && cached.Count > 0)
            {
                RenderRows(cached);
                DevicesHeader.Text = $"设备（{cached.Count} · 缓存）";
                ErrorText.Text = "正在读取最新设备列表…（当前为缓存数据）";
            }
            else
            {
                ErrorText.Text = "正在读取米家设备列表…";
            }

            (List<MiJiaDeviceEntry> devices, string? error) = await _engine.MiJia.ListDevicesAsync();
            if (error != null)
            {
                // 已有缓存时保留列表只提示错误，避免闪回「设备（0）」
                if (_rows.Count == 0)
                {
                    DevicesHeader.Text = "设备（0）";
                    DeviceList.ItemsSource = null;
                }

                ErrorText.Text = "读取设备失败：" + error + (_rows.Count > 0 ? "（当前显示缓存数据）" : string.Empty);
                return;
            }

            // 单次批量回读全部开关属性（云端一次往返，不再逐台并发 8 路）
            await _engine.MiJia.FillSwitchStatesAsync(devices);
            RenderRows(devices);
            DevicesHeader.Text = $"设备（{devices.Count}）";
            ErrorText.Text = devices.Count > 40 ? "设备较多，仅显示并读取前 40 台的开关状态" : string.Empty;
        }
        catch (Exception ex)
        {
            ErrorText.Text = "读取设备异常：" + ex.Message;
            AppLog.Warn($"米家：米家页读取设备异常: {ex.Message}");
        }
        finally
        {
            _busy = false;
            RefreshStatus();
        }
    }

    /// <summary>把云端设备条目渲染成列表行（开关状态取自云端回读，未读到显示「状态未知」）。</summary>
    private void RenderRows(IReadOnlyList<MiJiaDeviceEntry> devices)
    {
        var rows = new List<MiJiaDeviceRow>();
        foreach (MiJiaDeviceEntry d in devices.Take(40))
        {
            string detail = (d.Online ? "在线" : "离线")
                + (string.IsNullOrEmpty(d.Model) ? string.Empty : " · " + d.Model)
                + (string.IsNullOrEmpty(d.LocalIp) ? string.Empty : " · " + d.LocalIp)
                + " · did=" + d.Did;
            rows.Add(new MiJiaDeviceRow
            {
                Did = d.Did,
                Name = string.IsNullOrEmpty(d.Name) ? d.Did : d.Name,
                Detail = detail,
                Siid = d.Siid,
                Piid = d.Piid,
                On = d.HasPower && d.Power,
            });
        }

        _rows = rows;
        DeviceList.ItemsSource = rows;
    }

    private async void DeviceSwitch_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not ToggleButton btn || btn.Tag is not MiJiaDeviceRow row)
        {
            return;
        }

        bool target = btn.IsChecked == true;
        btn.IsEnabled = false;
        try
        {
            JsonElement value = JsonSerializer.SerializeToElement(target);
            MiJiaPropResult r = await _engine.MiJia.SetPropAsync(row.Did, row.Siid, row.Piid, value);
            if (r.Ok)
            {
                row.On = target;
                _engine.PushMiJiaPropToPhone(row.Did, row.Siid, row.Piid, value);
                ErrorText.Text = $"已下发「{row.Name}」→ {(target ? "开" : "关")}，已同步手机端";
            }
            else
            {
                row.On = !target;
                btn.IsChecked = !target;
                ErrorText.Text = $"设置「{row.Name}」失败：{r.Error}";
            }
        }
        catch (Exception ex)
        {
            row.On = !target;
            btn.IsChecked = !target;
            ErrorText.Text = "设置开关异常：" + ex.Message;
        }
        finally
        {
            btn.IsEnabled = true;
            DeviceList.Items.Refresh();
        }
    }

    /// <summary>手机端点开关后，把最新属性同步到电脑端米家页。</summary>
    private void OnEngineMiJiaPropChanged(object? sender, BridgeEngine.MiJiaPropChangedEventArgs args)
    {
        try
        {
            Dispatcher.Invoke(() =>
            {
                MiJiaDeviceRow? row = _rows.FirstOrDefault(r =>
                    string.Equals(r.Did, args.Did, StringComparison.Ordinal)
                    && r.Siid == args.Siid && r.Piid == args.Piid);
                if (row == null)
                {
                    return;
                }

                row.On = ToBool(args.Value);
                DeviceList.Items.Refresh();
                ErrorText.Text = $"手机端已同步「{row.Name}」→ {(row.On ? "开" : "关")}";
            });
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：同步手机端开关状态失败: {ex.Message}");
        }
    }

    /// <summary>手机端扫码登录 / 退出登录后，电脑端页自动跟随刷新。</summary>
    private void SyncTimer_Tick(object? sender, EventArgs e)
    {
        try
        {
            bool loggedIn = _engine.MiJia.Status().LoggedIn;
            if (loggedIn == _lastLoggedIn)
            {
                return;
            }

            _lastLoggedIn = loggedIn;
            RefreshStatus();
            if (loggedIn)
            {
                _ = LoadDevicesAsync();
            }
            else
            {
                _rows = new List<MiJiaDeviceRow>();
                DeviceList.ItemsSource = null;
                DevicesHeader.Text = "设备（0）";
                QrBox.Visibility = Visibility.Collapsed;
                _pollTimer.Stop();
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：同步登录状态异常: {ex.Message}");
        }
    }

    private static bool ToBool(JsonElement value) => value.ValueKind switch
    {
        JsonValueKind.True => true,
        JsonValueKind.False => false,
        JsonValueKind.Number => value.TryGetDouble(out double n) && n != 0,
        JsonValueKind.String => bool.TryParse(value.GetString(), out bool b)
            ? b
            : string.Equals(value.GetString(), "on", StringComparison.OrdinalIgnoreCase),
        _ => false,
    };

    private static BitmapImage? QrBitmap(byte[]? png)
    {
        if (png == null || png.Length == 0)
        {
            return null;
        }

        try
        {
            var img = new BitmapImage();
            using var ms = new MemoryStream(png);
            img.BeginInit();
            img.CacheOption = BitmapCacheOption.OnLoad;
            img.StreamSource = ms;
            img.EndInit();
            img.Freeze();
            return img;
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：二维码 PNG 解码失败: {ex.Message}");
            return null;
        }
    }
}

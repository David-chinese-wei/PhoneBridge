using System.Net;
using System.Net.NetworkInformation;
using System.Text.Json;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Discovery;
using PhoneBridge.Core.Input;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Session;
using PhoneBridge.Core.Settings;

namespace PhoneBridge.Linux.Services;

public sealed record LinuxLinkStatus(string Link, string Name, bool Active, bool IsPrimary, string Detail);

/// <summary>
/// Linux 客户端连接引擎：复用 PhoneBridge.Core 的 TCP 多链路服务器、UDP 发现、
/// 触控板/键盘输入引擎（uinput / X11 XTest），并接入 BlueZ RFCOMM 蓝牙服务。
/// </summary>
public sealed class LinuxBridgeEngine : IDisposable
{
    private readonly object _gate = new();
    private PhoneBridgeServer? _server;
    private DiscoveryResponder? _responder;
    private LinuxBluetoothRfcommServer? _btServer;
    private TouchpadEngine? _touchpad;
    private KeyboardEngine? _keyboard;
    private LinuxSettings _settings;
    private CancellationTokenSource? _serviceCts;
    private bool _disposed;

    public LinuxSettings Settings => _settings;
    public TouchpadEngine? Touchpad => _touchpad;
    public KeyboardEngine? Keyboard => _keyboard;
    public PhoneBridgeServer? Server => _server;
    public LinuxBluetoothRfcommServer? Bluetooth => _btServer;
    public string AppVersion => ProtocolConstants.AppVersion;

    public event Action? StateChanged;

    public LinuxBridgeEngine()
    {
        AppPaths.EnsureDataDirectory();
        AppLog.Initialize();
        _settings = LinuxSettings.Load();
        TouchpadEngine.SetLogger(msg => AppLog.Info(msg));
        KeyboardEngine.SetLogger(msg => AppLog.Info(msg));
        InitEngines();
    }

    private void InitEngines()
    {
        try { _touchpad?.Dispose(); } catch { }
        try { _keyboard?.Dispose(); } catch { }
        _touchpad = new TouchpadEngine(_settings.TouchpadEnabled,
            _settings.TouchpadCursorSensitivity, _settings.TouchpadScrollSensitivity,
            _settings.TouchpadPinchSensitivity);
        _keyboard = new KeyboardEngine(_settings.KeyboardEnabled);
    }

    public bool IsRunning => _server?.IsRunning == true;
    public bool BluetoothEnabled => _settings.BluetoothEnabled;
    public string BluetoothStatusText => _btServer?.StatusText
        ?? (_settings.BluetoothEnabled ? "蓝牙 RFCOMM 未启动" : "蓝牙附加链路已关闭");
    public string BluetoothError => _btServer?.LastError ?? string.Empty;
    public string InputStatusText
    {
        get
        {
            string tp = _touchpad?.ModeDisplayName ?? "未初始化";
            string kb = _keyboard?.ModeDisplayName ?? "未初始化";
            return "触控板：" + tp + "\n键盘：" + kb;
        }
    }

    public string PrimaryIp
    {
        get
        {
            try
            {
                foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    foreach (var ip in ni.GetIPProperties().UnicastAddresses)
                    {
                        if (ip.Address.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork)
                            return ip.Address.ToString();
                    }
                }
            }
            catch { }
            return "127.0.0.1";
        }
    }

    public string LocalEndpointText => PrimaryIp + ":" + _settings.Port;

    public IReadOnlyList<Session> Sessions => _server?.Sessions ?? Array.Empty<Session>();
    public bool IsConnected => Sessions.Count > 0;

    public string ConnectionMode
    {
        get
        {
            var names = Sessions.Select(s => LinkKinds.DisplayName(s.Link)).Distinct().ToArray();
            return names.Length > 0 ? string.Join(" + ", names) : "未连接";
        }
    }

    public IReadOnlyList<LinuxLinkStatus> GetLinkStatuses()
    {
        var sessions = Sessions;
        var primary = sessions.FirstOrDefault(s => s.Link == LinkKinds.Wifi)
                      ?? sessions.FirstOrDefault();
        string[] links = { LinkKinds.Wifi, LinkKinds.Usb, LinkKinds.Bt };
        var result = new List<LinuxLinkStatus>();
        foreach (string link in links)
        {
            var s = sessions.FirstOrDefault(x => string.Equals(x.Link, link, StringComparison.OrdinalIgnoreCase));
            string detail = s == null
                ? (link == LinkKinds.Bt ? BluetoothStatusText : "等待接入")
                : $"{s.RemoteName} · {s.SessionShortId}";
            result.Add(new LinuxLinkStatus(link, LinkKinds.DisplayName(link), s != null,
                s != null && ReferenceEquals(s, primary), detail));
        }
        return result;
    }

    public string RemoteSummary
    {
        get
        {
            var sessions = Sessions;
            if (sessions.Count == 0) return "未连接";
            return string.Join("\n", sessions.Select(s =>
                $"{LinkKinds.DisplayName(s.Link)}：{s.RemoteName}（{s.SessionShortId}）"));
        }
    }

    public async Task StartAsync()
    {
        if (IsRunning) return;
        var options = new ServerOptions
        {
            Port = _settings.Port,
            Pin = _settings.Pin,
            ServerName = string.IsNullOrWhiteSpace(_settings.ServerName) ? Environment.MachineName : _settings.ServerName.Trim(),
            AppVersion = ProtocolConstants.AppVersion,
        };
        var server = new PhoneBridgeServer(options);
        server.SessionStarted += OnSessionStarted;
        server.SessionEnded += OnSessionEnded;
        server.StateChanged += () => StateChanged?.Invoke();
        await server.StartAsync().ConfigureAwait(false);
        _server = server;

        var responder = new DiscoveryResponder(() => new DiscoveryAnnounce
        {
            ListenerRole = "windows",
            ServerId = options.ServerId,
            Name = options.ServerName,
            Ip = PrimaryIp,
            TcpPort = server.BoundPort,
            PinRequired = !string.IsNullOrEmpty(options.Pin),
            AppVersion = ProtocolConstants.AppVersion,
        });
        await responder.StartAsync().ConfigureAwait(false);
        _responder = responder;

        _serviceCts = new CancellationTokenSource();
        if (_settings.BluetoothEnabled)
        {
            var bt = new LinuxBluetoothRfcommServer(async (stream, remote, forcedLink) =>
            {
                if (_serviceCts != null && !_serviceCts.IsCancellationRequested)
                {
                    await server.HandleStreamAsync(stream, remote, _serviceCts.Token, forcedLink).ConfigureAwait(false);
                }
            });
            bt.Start();
            _btServer = bt;
        }
        StateChanged?.Invoke();
    }

    public async Task StopAsync()
    {
        try { _serviceCts?.Cancel(); } catch { }
        try { _btServer?.Dispose(); } catch { }
        _btServer = null;
        try { if (_responder != null) await _responder.StopAsync().ConfigureAwait(false); } catch { }
        _responder = null;
        try { if (_server != null) await _server.StopAsync().ConfigureAwait(false); } catch { }
        _touchpad?.ReleaseAll();
        _keyboard?.ReleaseAll();
        StateChanged?.Invoke();
    }

    public async Task DisconnectAsync()
    {
        if (_server != null) await _server.DisconnectAsync("user_disconnect").ConfigureAwait(false);
        StateChanged?.Invoke();
    }

    public void UpdateSettings(LinuxSettings next, bool restartBluetooth = false)
    {
        next.Sanitize();
        bool inputChanged = next.TouchpadEnabled != _settings.TouchpadEnabled
            || next.KeyboardEnabled != _settings.KeyboardEnabled;
        bool btChanged = next.BluetoothEnabled != _settings.BluetoothEnabled || restartBluetooth;
        _settings = next;
        _settings.Save();
        if (_server != null)
        {
            _server.Options.Pin = _settings.Pin;
            _server.Options.ServerName = string.IsNullOrWhiteSpace(_settings.ServerName)
                ? Environment.MachineName : _settings.ServerName.Trim();
        }
        if (inputChanged) InitEngines();
        if (btChanged && IsRunning)
        {
            try { _btServer?.Dispose(); } catch { }
            _btServer = null;
            if (_settings.BluetoothEnabled && _serviceCts != null)
            {
                var server = _server!;
                var cts = _serviceCts;
                var bt = new LinuxBluetoothRfcommServer(async (stream, remote, forcedLink) =>
                {
                    if (!cts.IsCancellationRequested)
                        await server.HandleStreamAsync(stream, remote, cts.Token, forcedLink).ConfigureAwait(false);
                });
                bt.Start();
                _btServer = bt;
            }
            StateChanged?.Invoke();
        }
    }

    private void OnSessionStarted(Session session)
    {
        session.TouchpadFrameReceived += (_, payload) =>
        {
            try { _touchpad?.HandleWirePacket(payload); } catch (Exception ex) { AppLog.Warn("触控板处理失败：" + ex.Message); }
        };
        session.KeyboardFrameReceived += (_, payload) =>
        {
            try { _keyboard?.HandleWirePacket(payload); } catch (Exception ex) { AppLog.Warn("键盘处理失败：" + ex.Message); }
        };
        session.ChannelChanged += (_, _, state, _) =>
        {
            if (state != null && !state.IsOn)
            {
                _touchpad?.ReleaseAll();
                _keyboard?.ReleaseAll();
            }
        };
        session.Closed += (_, _) =>
        {
            _touchpad?.ReleaseAll();
            _keyboard?.ReleaseAll();
        };
        AppLog.Info($"会话接入：{session.RemoteName}（{session.Link}，{session.SessionShortId}）");
        StateChanged?.Invoke();
    }

    private void OnSessionEnded(Session session, string reason)
    {
        _touchpad?.ReleaseAll();
        _keyboard?.ReleaseAll();
        AppLog.Info($"会话结束：{session.RemoteName}（{session.Link}，{reason}）");
        StateChanged?.Invoke();
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        try { StopAsync().GetAwaiter().GetResult(); } catch { }
        try { _touchpad?.Dispose(); } catch { }
        try { _keyboard?.Dispose(); } catch { }
        try { _server?.Dispose(); } catch { }
        try { _responder?.Dispose(); } catch { }
    }
}

/// <summary>Linux 客户端设置（独立于 Windows WPF SettingsStore，共用 AppPaths 目录）。</summary>
public sealed class LinuxSettings
{
    public int Port { get; set; } = ProtocolConstants.DefaultTcpPort;
    public string Pin { get; set; } = string.Empty;
    public string ServerName { get; set; } = Environment.MachineName;
    public bool TouchpadEnabled { get; set; } = true;
    public bool KeyboardEnabled { get; set; } = true;
    public bool BluetoothEnabled { get; set; } = true;
    public double TouchpadCursorSensitivity { get; set; } = 1.5;
    public double TouchpadScrollSensitivity { get; set; } = 1.0;
    public double TouchpadPinchSensitivity { get; set; } = 1.0;

    public void Sanitize()
    {
        if (Port < 1 || Port > 65535) Port = ProtocolConstants.DefaultTcpPort;
        Pin = (Pin ?? string.Empty).Trim();
        if (string.IsNullOrWhiteSpace(ServerName)) ServerName = Environment.MachineName;
        ServerName = ServerName.Trim();
    }

    public static LinuxSettings Load()
    {
        try
        {
            string path = Path.Combine(AppPaths.DataDirectory, "settings-linux.json");
            if (File.Exists(path))
            {
                var loaded = JsonSerializer.Deserialize<LinuxSettings>(File.ReadAllText(path));
                if (loaded != null) { loaded.Sanitize(); return loaded; }
            }
        }
        catch (Exception ex) { AppLog.Warn("读取 Linux 设置失败：" + ex.Message); }
        return new LinuxSettings();
    }

    public void Save()
    {
        try
        {
            AppPaths.EnsureDataDirectory();
            string path = Path.Combine(AppPaths.DataDirectory, "settings-linux.json");
            File.WriteAllText(path, JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true }));
        }
        catch (Exception ex) { AppLog.Warn("保存 Linux 设置失败：" + ex.Message); }
    }
}

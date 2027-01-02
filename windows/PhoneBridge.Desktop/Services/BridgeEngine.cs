using System.Diagnostics;
using System.Text.Json;
using System.Net;
using System.Threading.Channels;
using NAudio.CoreAudioApi;
using PhoneBridge.Audio;
using PhoneBridge.Core.Audio;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Input;
using PhoneBridge.Core.Discovery;
using PhoneBridge.Core.Net;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Session;
using PhoneBridge.Core.Settings;
using PhoneBridge.Video;

namespace PhoneBridge.Desktop.Services;

/// <summary>供预览显示的 BGRA32 帧（不可变，可跨线程传递引用）。</summary>
public sealed class PreviewFrame
{
    public byte[] Bgra32 { get; init; } = Array.Empty<byte>();
    public int Width { get; init; }
    public int Height { get; init; }
    public long Version { get; init; }
}

/// <summary>
/// 桌面端桥接引擎：持有 TCP 服务端、UDP 发现响应器、当前会话（监听或手动拨号）、
/// 三通道真实设备（softcam 虚拟摄像头 / VB-CABLE 虚拟麦克风输出 / WASAPI 系统声音回环）与统计。
/// 所有状态均来自真实会话/设备；无连接或设备缺失时如实返回空态，不模拟数据。
/// </summary>
public sealed class BridgeEngine : IDisposable
{
    private readonly SettingsStore _settingsStore;
    private readonly DeviceHistoryStore _history;
    private readonly ServerOptions _serverOptions = new();
    private readonly string _serverId;
    private readonly CancellationTokenSource _cts = new();
    private readonly Channel<Action> _workChannel = Channel.CreateUnbounded<Action>(new UnboundedChannelOptions { SingleReader = true });
    private readonly Channel<MicPlaybackItem> _micPlayChannel = Channel.CreateBounded<MicPlaybackItem>(
        new BoundedChannelOptions(200) { FullMode = BoundedChannelFullMode.DropOldest, SingleReader = true });
    private long _lastMicTsUs;

    /// <summary>桌面「进程」页与手机端共用同一采样器：按需采样一次（sort = cpu/mem/name/pid）。</summary>
    public ProcessSampleResult SampleProcesses(string? sort, int limit) => _processSampler.Sample(sort, limit);

    /// <summary>桌面「进程」页结束进程（与手机端同一套保护规则）。</summary>
    public (bool Ok, string? Error, string Name) KillProcess(int pid) => _processSampler.Kill(pid);

    private readonly record struct MicPlaybackItem(byte[] Pcm, int SampleRate);

    private PhoneBridgeServer? _server;
    private DiscoveryResponder? _responder;
    private VirtualMicOutput? _vmic;
    private SystemAudioLoopback? _loopback;
    private UdpAudioLink? _udpAudio;
    private long _lastUdpMicTickMs;
    private readonly EchoCancelFilter _echoCanceller = new EchoCancelFilter();
    private SoftcamVirtualCamera? _vcam;
    private Nv12FrameServer? _nv12Server;
    private MfVirtualCameraSession? _mfVcam;
    private long _lastNv12PublishTick;
    private Session? _session;
    private readonly ChannelScheduler _scheduler = new();
    private string _connectionMode = string.Empty;
    private Task? _workTask;
    private Task? _videoTask;
    private Timer? _volumeTimer;
    private Timer? _clipboardTimer;
    private string? _lastClipboardText;
    /// <summary>剪贴板历史环形缓冲（手机可拉取最近 20 条并点选回填）。</summary>
    private readonly ClipboardHistory _clipHistory = new();
    /// <summary>进程查看器采样器（手机端「进程」页按需请求时才采样，不常驻轮询）。</summary>
    private readonly ProcessSampler _processSampler = new();
    /// <summary>米家（小米智能家居）云端接入：扫码登录 / 设备列表 / MIoT 属性读写。</summary>
    private readonly MiJiaService _mijia = new();

    /// <summary>供设置页、米家页与手机端复用的米家服务（登录状态 / 二维码 / 设备）。</summary>
    public MiJiaService MiJia => _mijia;

    /// <summary>手机端下发米家属性设置成功时通知桌面端米家页同步开关状态。</summary>
    public event EventHandler<MiJiaPropChangedEventArgs>? MiJiaPropChanged;

    public sealed class MiJiaPropChangedEventArgs : EventArgs
    {
        public string Did { get; init; } = string.Empty;
        public int Siid { get; init; }
        public int Piid { get; init; }
        public JsonElement Value { get; init; }
    }

    /// <summary>桌面端设置米家属性成功后，把最新状态同步到已连接手机端。</summary>
    public void PushMiJiaPropToPhone(string did, int siid, int piid, JsonElement value)
    {
        _scheduler.SendControl(new ControlMessage
        {
            Command = "mijia_prop",
            Did = did,
            Siid = siid,
            Piid = piid,
            Ok = true,
            Value = value,
        });
    }
    private int _clipboardPolling;
    private double _lastSyncedVolume = -1;
    private long _lastVolumeErrLogTick;
    private readonly WindowsMediaSession _mediaSession = new();
    private readonly PcStatsProvider _pcStats = new();
    private readonly KeyboardVolumeHook _keyboardVolume = new();
    private BluetoothRfcommServer? _btServer;
    private long _lastPcStatsTick;
    private string _lastStatsSource = string.Empty;
    private long _lastMediaQueryTick;
    private long _lastMediaAtTick;
    private WindowsMediaSession.MediaSessionInfo _lastMedia = new();
    private string _lastMediaCoverHashSent = "none";
    private long _lastMediaCoverSentTick;
    private static readonly bool AudioDiag = Environment.GetEnvironmentVariable("PHONEBRIDGE_AUDIO_DIAG") == "1";
    private long _audioDiagLastTick;
    private long _audioDiagLastChunks;
    private long _audioDiagLastSourceBytes;
    private int _started;

    // ---- 视频管线 ----
    private readonly SemaphoreSlim _videoSignal = new(0, 1);
    private sealed record PendingVideoPacket(byte[] Data, bool IsH264, Session Source);
    private readonly object _pendingLock = new();
    private readonly Queue<PendingVideoPacket> _pendingVideoQ = new();
    private Session? _videoSourceSession;
    private long _lastSourceVideoTickMs;
    private bool _lastPacketIsH264;
    private bool _hasPacketFormat;
    private bool _h264Discontinuity;
    private bool _h264WaitingKey = true;
    private int _h264NoOutputStreak;
    private long _lastKeyFrameReqTickMs;
    private long _lastH264ResetTickMs;
    private long _lastH264DecodedTickMs;
    private bool _warnedH264Unavailable;
    private readonly object _attachLock = new();
    private readonly HashSet<Session> _attachedSessions = new();
    private readonly object _previewLock = new();
    private byte[]? _previewBgra;
    private int _previewWidth;
    private int _previewHeight;
    private long _previewVersion;
    private long _lastDecodeErrLogTick;
    private long _lastVcamErrLogTick;

    // ---- 电平 ----
    private readonly object _levelLock = new();
    private double _micLevel;
    private long _micLevelTick;

    // ---- 虚拟摄像头状态 ----
    private readonly object _vcamSync = new();
    private long _vcamFramesSent;
    private string _vcamError = string.Empty;

    // ---- Windows 11 Media Foundation 虚拟摄像头 ----
    private bool _mfVcamRegistered;
    private string _mfVcamRegistrationDetail = "未检测";
    private string _mfVcamError = string.Empty;

    // ---- 音频设备探测 ----
    private readonly object _renderDevicesLock = new();
    private readonly List<AudioDeviceInfo> _renderDevices = new();
    private bool _vmicDeviceDetected;
    private string _vmicDetectedName = string.Empty;

    // ---- 网络信息 ----
    private string _primaryIp = "127.0.0.1";
    private IReadOnlyList<string> _localIps = Array.Empty<string>();

    // ---- 进程性能采样 ----
    private Process? _selfProcess;
    private TimeSpan _lastProcCpu;
    private long _lastProcTick;
    private double _lastCpuPercent;

    // ---- 设置页待应用的网络参数（重启服务端时保留） ----

    public BridgeEngine(SettingsStore settingsStore, AppSettings settings, DeviceHistoryStore history)
    {
        _settingsStore = settingsStore;
        _history = history;
        Settings = settings;
        _serverId = IdentityStore.GetOrCreateServerId();
        TouchpadEngine.SetLogger(msg => AppLog.Info(msg));
        _touchpad = new TouchpadEngine(Settings.TouchpadEnabled, Settings.TouchpadCursorSensitivity, Settings.TouchpadScrollSensitivity, Settings.TouchpadPinchSensitivity);
        _keyboard = new KeyboardEngine(Settings.KeyboardEnabled);
        RefreshNetworkInfo();
    }

    private readonly TouchpadEngine _touchpad;
    private readonly KeyboardEngine _keyboard;
    public TouchpadEngine Touchpad => _touchpad;
    public KeyboardEngine Keyboard => _keyboard;

    public AppSettings Settings { get; }
    public SettingsStore SettingsStore => _settingsStore;
    public DeviceHistoryStore History => _history;
    public string ServerId => _serverId;
    public string AppVersion => ProtocolConstants.AppVersion;
    public string CompanyName => ProtocolConstants.CompanyName;
    public PhoneBridgeServer? Server => _server;
    public DiscoveryResponder? Responder => _responder;
    public Session? CurrentSession => _session;

    public bool IsConnected => _session is { IsClosed: false };
    public ChannelScheduler Scheduler => _scheduler;
    public bool ServerListening => _server?.IsRunning == true;
    public string ServerErrorText { get; private set; } = string.Empty;
    /// <summary>蓝牙 RFCOMM 服务当前状态/失败原因，供界面直接展示，避免蓝牙静默不可用。</summary>
    public string BluetoothStatusText => _btServer?.StatusText ?? "蓝牙服务未启动";
    public bool BluetoothStatusHasError => _btServer != null && !string.IsNullOrEmpty(_btServer.LastError);
    /// <summary>本机蓝牙适配器 MAC（AA:BB:CC:DD:EE:FF），写入二维码供手机蓝牙直连；无适配器为空。</summary>
    public string LocalBluetoothMac => _btServer?.LocalAddress ?? string.Empty;
    /// <summary>本机蓝牙适配器名称。</summary>
    public string LocalBluetoothName => _btServer?.LocalName ?? string.Empty;
    public string ConnectionMode
    {
        get
        {
            if (!IsConnected) return string.Empty;
            var names = new List<string>();
            foreach (var st in GetConnectionLinkStatuses())
            {
                if (!st.Active) continue;
                if (!names.Contains(st.ShortName)) names.Add(st.ShortName);
            }
            return names.Count > 0 ? string.Join(" + ", names) : _connectionMode;
        }
    }

    /// <summary>三路物理链路（Wi-Fi / USB / 蓝牙）各自的在线状态，供电脑端同时展示多种连接方式而非只显示一种。</summary>
    public IReadOnlyList<ConnectionLinkStatus> GetConnectionLinkStatuses()
    {
        Session? primary = _session;
        bool primaryAlive = primary != null && !primary.IsClosed;
        string primaryLink = primaryAlive && primary != null ? LinkKinds.Normalize(primary.Link) : string.Empty;
        var snaps = _scheduler.GetLinkSnapshots();
        var result = new List<ConnectionLinkStatus>(3);
        foreach (string kind in LinkKinds.All)
        {
            string shortName = kind switch
            {
                LinkKinds.Usb => "USB",
                LinkKinds.Bt => "蓝牙",
                _ => "Wi-Fi",
            };
            var activeSnaps = snaps.Where(s => LinkKinds.Normalize(s.Link) == kind && s.Active).ToList();
            bool active = activeSnaps.Count > 0;
            if (!active && primaryAlive && LinkKinds.Normalize(primaryLink) == kind && GetActiveSessions().Count == 0)
            {
                // 兜底：调度器尚未注册但主会话已在线
                active = true;
            }
            double rtt = activeSnaps.Count > 0 ? activeSnaps.Max(s => s.RttMs) : (primary != null && active && primaryLink == kind ? primary.RttMs : 0);
            string ep = activeSnaps.FirstOrDefault()?.RemoteEndPoint ?? string.Empty;
            result.Add(new ConnectionLinkStatus(kind, shortName, active, primaryAlive && primaryLink == kind, rtt, ep));
        }
        return result;
    }

    public string ConnectionLinksTooltip()
    {
        var lines = new List<string>();
        foreach (var st in GetConnectionLinkStatuses())
        {
            string state = st.Active ? (st.IsPrimary ? "在线（主链路）" : "在线") : "未连接";
            string extra = st.Active && st.RttMs > 0 ? $" · RTT {st.RttMs:0.0} ms" : string.Empty;
            lines.Add($"{st.ShortName}：{state}{extra}");
        }
        return string.Join("\n", lines);
    }
    public string RemoteDeviceName => _session?.RemoteName ?? string.Empty;
    public string SessionShortId => _session?.SessionShortId ?? string.Empty;
    public DateTimeOffset? ConnectedAt => _session?.ConnectedAt;
    public int Port => Settings.Port;
    public string PrimaryIp => _primaryIp;
    public IReadOnlyList<string> LocalIPv4Addresses => _localIps;
    public string LocalEndpointText => $"{_primaryIp}:{Settings.Port}";

    /// <summary>二维码配对 URI：同时包含 Wi-Fi 局域网（ip/port）与蓝牙（bt/btn）配对信息。</summary>
    public string PairingUri => LocalNetwork.BuildPairingUri(_primaryIp, Settings.Port, Settings.Pin, _serverId,
        Settings.ServerName, LocalBluetoothMac, LocalBluetoothName);

    public bool VideoOn => IsConnected && _session!.GetChannelState(StreamChannel.Video).IsOn;
    public bool MicrophoneOn => IsConnected && _session!.GetChannelState(StreamChannel.Microphone).IsOn;
    public bool SpeakerOn => IsConnected && _session!.GetChannelState(StreamChannel.Speaker).IsOn;

    public ChannelState? GetChannelState(StreamChannel channel) => IsConnected ? _session!.GetChannelState(channel) : null;

    public SessionMetrics? GetMetrics()
    {
        List<Session> all = GetActiveSessions();
        if (all.Count == 0) return null;
        Session primary = (_session != null && !_session.IsClosed) ? _session : all[0];
        SessionMetrics merged = primary.GetMetrics();
        // 视频/音频帧每次只经调度器选中的一条链路发送，因此“当前码率”不能跨链路相加：
        // 各会话的统计窗口相位不同，直接相加会把 1 秒内的正常抖动放大成 1.2~1.6Mbps 的假波动。
        // 取各链路同一时刻的最大真实速率；累计字节数仍然相加。
        double rxFps = merged.RxFps;
        double rxVideoKbps = merged.RxVideoKbps;
        double rxAudioKbps = merged.RxAudioKbps;
        double txAudioKbps = merged.TxAudioKbps;
        foreach (Session s in all)
        {
            if (ReferenceEquals(s, primary)) continue;
            SessionMetrics m = s.GetMetrics();
            merged.TotalVideoFrames += m.TotalVideoFrames;
            merged.TotalVideoBytes += m.TotalVideoBytes;
            merged.TotalMicFrames += m.TotalMicFrames;
            merged.TotalMicBytes += m.TotalMicBytes;
            merged.TotalTxAudioFrames += m.TotalTxAudioFrames;
            merged.TotalTxAudioBytes += m.TotalTxAudioBytes;
            rxFps = Math.Max(rxFps, m.RxFps);
            rxVideoKbps = Math.Max(rxVideoKbps, m.RxVideoKbps);
            rxAudioKbps = Math.Max(rxAudioKbps, m.RxAudioKbps);
            txAudioKbps = Math.Max(txAudioKbps, m.TxAudioKbps);
            merged.DroppedVideo += m.DroppedVideo;
            merged.DroppedAudio += m.DroppedAudio;
            merged.QueueVideo += m.QueueVideo;
            merged.QueueMic += m.QueueMic;
            merged.QueueSpeaker += m.QueueSpeaker;
            merged.QueueControl += m.QueueControl;
        }
        merged.RxFps = rxFps;
        merged.RxVideoKbps = rxVideoKbps;
        merged.RxAudioKbps = rxAudioKbps;
        merged.TxAudioKbps = txAudioKbps;

        // 多链路并行时手机按会话各自发送 STATS：汇总各链路真实发送帧率/码率，避免主会话恰好没分到流而显示 0
        var remotes = all.Select(s => s.GetMetrics().RemoteStats).Where(r => r != null).Cast<StatsMessage>().ToList();
        if (remotes.Count > 0)
        {
            merged.RemoteStats = new StatsMessage
            {
                Fps = remotes.Sum(r => r.Fps),
                VideoKbps = remotes.Sum(r => r.VideoKbps),
                AudioKbps = remotes.Sum(r => r.AudioKbps),
                DroppedVideo = remotes.Sum(r => r.DroppedVideo),
                DroppedAudio = remotes.Sum(r => r.DroppedAudio),
                RttMs = primary.RttMs,
                MediaQueueMs = remotes.Max(r => r.MediaQueueMs),
            };
        }
        return merged;
    }

    // ---- 虚拟摄像头状态 ----
    public bool VcamLibLoaded { get; private set; }
    public string VcamLibError { get; private set; } = string.Empty;
    public string VcamDriverStatusText { get; private set; } = "未检测";
    public bool VcamOpen => _vcam?.IsOpen == true;
    public bool VcamConnected => _vcam is { IsOpen: true } && _vcam.IsConnected;
    public long VcamFramesSent => Interlocked.Read(ref _vcamFramesSent);

    // ---- Windows 11 Media Foundation 虚拟摄像头（Windows 相机 / Teams / OBS 的 Media Foundation 输入） ----
    public bool MfVcamSupported => MfVirtualCameraRegistration.IsSupported;
    public bool MfVcamRegistered => _mfVcamRegistered;
    public string MfVcamRegistrationDetail => _mfVcamRegistrationDetail;
    public bool MfVcamRunning => _mfVcam?.IsRunning == true;
    public string MfVcamLastError => _mfVcam?.LastError ?? _mfVcamError;
    public int FrameServerClients => _nv12Server?.ClientCount ?? 0;
    public long MfFramesPublished => _nv12Server?.FramesPublished ?? 0;
    public long MfFramesSent => _nv12Server?.FramesSent ?? 0;

    /// <summary>Windows 11 MF 虚拟摄像头的真实状态（未注册/已停止/等待相机连接/运行中/失败）。</summary>
    public string MfVcamStatusText
    {
        get
        {
            if (!MfVcamSupported) return "当前系统不支持（需要 Windows 11 build 22000+，请使用 DirectShow softcam）";
            if (!MfVcamRegistered) return $"未注册（{_mfVcamRegistrationDetail}）";
            if (!Settings.VirtualCameraEnabled) return "输出已关闭";
            if (_mfVcam is { IsRunning: true })
            {
                return FrameServerClients > 0
                    ? $"运行中 · 相机已连接 · 已发送 {MfFramesSent} 帧"
                    : "运行中 · 等待 Windows 相机连接";
            }

            string err = _mfVcam?.LastError ?? string.Empty;
            if (string.IsNullOrEmpty(err)) err = _mfVcamError;
            return string.IsNullOrEmpty(err) ? "待启动" : $"启动失败：{err}";
        }
    }

    public string VcamOutputStatusText
    {
        get
        {
            if (!VcamLibLoaded) return "驱动未加载";
            if (!Settings.VirtualCameraEnabled) return "输出已关闭";
            if (!VideoOn) return "未开启（摄像头通道关闭）";
            if (_vcam == null) return "未初始化";
            if (_vcam.IsOpen) return _vcam.OutputDescription;
            string err;
            lock (_vcamSync)
            {
                err = _vcamError;
            }

            if (string.IsNullOrEmpty(err))
            {
                err = _vcam.LastError;
            }

            if (!string.IsNullOrEmpty(err)) return $"失败：{err}";
            return "等待视频帧…";
        }
    }

    // ---- 虚拟麦克风状态 ----
    public bool VmicActive => _vmic?.IsActive == true;
    public bool VmicDeviceAvailable => _vmic?.DeviceAvailable == true;
    public string VmicDeviceName => _vmic?.DeviceName ?? string.Empty;
    public string VmicStatusText => _vmic?.StatusText ?? "未启动";
    public bool VmicDeviceDetected => _vmicDeviceDetected;
    public string VmicDetectedDeviceName => _vmicDetectedName;
    public long VmicBytesWritten => _vmic?.BytesWritten ?? 0;
    public long VmicUnderrunCount => _vmic?.UnderrunCount ?? 0;

    public double MicLevel
    {
        get
        {
            lock (_levelLock)
            {
                double elapsed = (Stopwatch.GetTimestamp() - _micLevelTick) / (double)Stopwatch.Frequency;
                return Math.Clamp(_micLevel * Math.Exp(-elapsed / 0.35), 0, 1);
            }
        }
    }

    // ---- 系统声音回环状态 ----
    public bool LoopbackActive => _loopback?.IsActive == true;
    public string LoopbackStatusText => _loopback?.StatusText ?? "未启动";
    public string LoopbackSourceFormat => _loopback?.SourceFormatText ?? "-";
    public int LoopbackTargetRate => _loopback?.TargetSampleRate ?? Settings.SpeakerSampleRate;
    public int LoopbackTargetChannels => _loopback?.TargetChannels ?? 2;
    public long LoopbackChunks => _loopback?.ChunksEmitted ?? 0;
    public double LoopbackLevel => _loopback?.Level ?? 0;

    /// <summary>会话/通道/虚拟设备状态变化（可能来自后台线程，UI 需自行切回 Dispatcher）。</summary>
    public event Action? StateChanged;

    /// <summary>最近设备/历史设备变化（可能来自后台线程）。</summary>
    public event Action? DevicesChanged;

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    public async Task StartAsync()
    {
        if (Interlocked.Exchange(ref _started, 1) != 0)
        {
            return;
        }

        AppLog.Info($"PhoneBridge {AppVersion}（{CompanyName}）启动，数据目录: {AppPaths.DataDirectory}");
        RefreshNetworkInfo();

        _vcam = new SoftcamVirtualCamera();
        RefreshVcamLibStatus(log: true);
        Nv12FrameServer frameServer = new();
        frameServer.ClientsChanged += () => AppLog.Info($"虚拟摄像头帧客户端变更: {frameServer.ClientCount} 个连接");
        _nv12Server = frameServer;
        if (frameServer.Start())
        {
            AppLog.Info($"虚拟摄像头帧服务已启动: 127.0.0.1:{Nv12FrameProtocol.Port}（PBF1 / NV12 1280x720）");
        }
        else
        {
            AppLog.Warn($"虚拟摄像头帧服务启动失败: {frameServer.LastError}");
        }

        RefreshMfVcamRegistration(log: true);
        if (MfVcamSupported && Settings.VirtualCameraEnabled && MfVcamRegistered)
        {
            TryStartMfVcam(log: true);
        }

        _vmic = new VirtualMicOutput();
        _vmic.EchoReference = _echoCanceller;
        RefreshAudioDevices(log: true);

        _serverOptions.ServerId = _serverId;
        _serverOptions.Port = Settings.Port;
        _serverOptions.Pin = Settings.Pin;
        _serverOptions.ServerName = Settings.ServerName;
        _serverOptions.AppVersion = ProtocolConstants.AppVersion;
        _serverOptions.VideoConfig = Settings.ToVideoConfig();
        _serverOptions.MicConfig = Settings.ToMicConfig();
        _serverOptions.SpeakerConfig = Settings.ToSpeakerConfig();

        _server = new PhoneBridgeServer(_serverOptions);
        _server.SyncSourceProvider = candidate =>
        {
            Session? cur = _session;
            return cur != null && !cur.IsClosed && !ReferenceEquals(cur, candidate) ? cur : null;
        };
        _server.SessionStarted += OnServerSessionStarted;
        _server.SessionEnded += (s, reason) => AppLog.Info($"服务端会话结束: {s.RemoteName}，原因={reason}");
        try
        {
            await _server.StartAsync();
            ServerErrorText = string.Empty;
        }
        catch (Exception ex)
        {
            ServerErrorText = $"TCP 服务端启动失败（端口 {Settings.Port}）: {ex.Message}";
            AppLog.Error(ServerErrorText);
        }

        _responder = new DiscoveryResponder(BuildAnnounce);
        _responder.DevicesChanged += RaiseDevicesChanged;
        if (_server.IsRunning)
        {
            try
            {
                await _responder.StartAsync();
            }
            catch (Exception ex)
            {
                AppLog.Warn($"UDP 发现响应器启动失败: {ex.Message}");
            }
        }

        _workTask = Task.Run(() => WorkLoopAsync(_cts.Token));
        _videoTask = Task.Run(() => VideoWorkerAsync(_cts.Token));
        _ = Task.Run(() => MicPlaybackLoopAsync(_cts.Token));
        _selfProcess = Process.GetCurrentProcess();
        // 500ms 轮询一次：电脑状态（pc_stats）每 2 次 tick 精确 1000ms 采样一次，与任务管理器 1 秒刷新窗口对齐
        _volumeTimer = new Timer(_ => PollVolumeSync(), null, 600, 500);
        _clipboardTimer = new Timer(_ => PollClipboard(), null, 1200, 600);
        _keyboardVolume.VolumeKeyPressed += OnKeyboardVolumeKey;
        _keyboardVolume.Start();

        _btServer = new BluetoothRfcommServer();
        _btServer.OnConnection = async (stream, remote, forcedLink) =>
        {
            PhoneBridgeServer? server = _server;
            if (server != null && server.IsRunning)
            {
                await server.HandleStreamAsync(stream, remote, _cts.Token, forcedLink).ConfigureAwait(false);
            }
            else
            {
                stream.Dispose();
            }
        };
        _btServer.StatusChanged += () => RaiseStateChanged();
        _ = _btServer.StartAsync();
        try
        {
            _udpAudio = new UdpAudioLink(UdpAudioLink.DefaultPort);
            _udpAudio.AudioReceived += OnUdpAudioReceived;
            _udpAudio.Start();
        }
        catch (Exception ex)
        {
            AppLog.Warn("UDP 音频初始化失败（自动使用 TCP 音频）: " + ex.Message);
        }
        RaiseStateChanged();
    }

    public async Task StopAsync()
    {
        AppLog.Info("PhoneBridge 正在退出...");
        try
        {
            await DisconnectAsync().ConfigureAwait(false);
        }
        catch
        {
            // ignore
        }

        try
        {
            _volumeTimer?.Dispose();
            _volumeTimer = null;
            _clipboardTimer?.Dispose();
            _clipboardTimer = null;
            _keyboardVolume.VolumeKeyPressed -= OnKeyboardVolumeKey;
            _keyboardVolume.Dispose();
            try { _udpAudio?.Dispose(); } catch { }
            _udpAudio = null;
            _btServer?.Dispose();
            _btServer = null;
        }
        catch
        {
            // ignore
        }

        try
        {
            _cts.Cancel();
        }
        catch
        {
            // ignore
        }

        _workChannel.Writer.TryComplete();
        try
        {
            if (_videoSignal.CurrentCount == 0)
            {
                _videoSignal.Release();
            }
        }
        catch
        {
            // ignore
        }

        try
        {
            if (_server != null)
            {
                await _server.StopAsync().ConfigureAwait(false);
            }
        }
        catch
        {
            // ignore
        }

        try
        {
            _responder?.Dispose();
        }
        catch
        {
            // ignore
        }

        try
        {
            await Task.WhenAny(Task.WhenAll(new[] { _workTask ?? Task.CompletedTask, _videoTask ?? Task.CompletedTask }), Task.Delay(1500)).ConfigureAwait(false);
        }
        catch
        {
            // ignore
        }

        try
        {
            if (_loopback != null)
            {
                _loopback.ChunkReady -= OnLoopbackChunkReady;
                _loopback.Dispose();
            }
        }
        catch
        {
            // ignore
        }

        try
        {
            _vmic?.Dispose();
        }
        catch
        {
            // ignore
        }

        try
        {
            try
            {
                _mfVcam?.Dispose();
                _mfVcam = null;
            }
            catch
            {
                // ignore
            }

            try
            {
                _nv12Server?.Dispose();
                _nv12Server = null;
            }
            catch
            {
                // ignore
            }

            _vcam?.Dispose();
        }
        catch
        {
            // ignore
        }

        try
        {
            _server?.Dispose();
        }
        catch
        {
            // ignore
        }

        try
        {
            _selfProcess?.Dispose();
        }
        catch
        {
            // ignore
        }

        AppLog.Info("PhoneBridge 已退出");
    }

    public void Dispose()
    {
        try
        {
            StopAsync().Wait(TimeSpan.FromSeconds(4));
        }
        catch
        {
            // ignore
        }
        try { _touchpad.Dispose(); } catch { }
        try { _keyboard.Dispose(); } catch { }
    }

    // ------------------------------------------------------------------
    // 服务端事件 / 会话挂接
    // ------------------------------------------------------------------

    private DiscoveryAnnounce BuildAnnounce()
    {
        int port = _server is { BoundPort: > 0 } ? _server.BoundPort : Settings.Port;
        return new DiscoveryAnnounce
        {
            Pb = "discover",
            Protocol = ProtocolConstants.ProtocolVersion,
            Kind = "announce",
            ListenerRole = "windows",
            ServerId = _serverId,
            Name = Settings.ServerName,
            Ip = _primaryIp,
            TcpPort = port,
            PinRequired = !string.IsNullOrEmpty(Settings.Pin),
            AppVersion = ProtocolConstants.AppVersion,
        };
    }

    private void OnServerSessionStarted(Session session)
    {
        string endpoint = session.RemoteEndPoint;
        string ip = endpoint;
        int port = 0;
        int idx = endpoint.LastIndexOf(':');
        if (idx > 0)
        {
            ip = endpoint[..idx];
            int.TryParse(endpoint[(idx + 1)..], out port);
        }

        string mode = LinkKinds.Normalize(session.Link) switch
        {
            LinkKinds.Usb => "USB",
            LinkKinds.Bt => "蓝牙",
            _ => "Wi-Fi",
        };

        AppLog.Info($"手机已连接: {session.RemoteName}（{session.RemoteDeviceId}）来自 {endpoint}，链路 {session.Link} / {mode}，会话 {session.SessionShortId}");
        AttachSession(session, mode, ip, port);
        _scheduler.Register(session);
    }

    private void AttachSession(Session session, string mode, string ip, int port)
    {
        lock (_attachLock)
        {
            if (_attachedSessions.Contains(session))
            {
                // 幂等：同一 Session 重复触发 SessionStarted 时绝不重复挂接事件
                return;
            }
            _attachedSessions.Add(session);
        }

        // 多链路时，界面/统计应使用“最好”的会话（USB > Wi-Fi > 蓝牙）作为主会话；同链路替换时切到新会话
        int newRank = LinkRank(session.Link);
        int curRank = _session == null || _session.IsClosed ? -1 : LinkRank(_session.Link);
        if (_session == null || _session.IsClosed || newRank > curRank || string.Equals(_session.Link, session.Link, StringComparison.OrdinalIgnoreCase))
        {
            if (!ReferenceEquals(_session, session))
            {
                _session = session;
                _connectionMode = mode;
                lock (_pendingLock)
                {
                    _videoSourceSession = null;
                    _pendingVideoQ.Clear();
                    _h264Discontinuity = true;
                }
                H264FrameDecoder.Reset();
            }
        }
        _lastSyncedVolume = -1;
        _lastClipboardText = null;
        session.VideoFrameReceived += OnVideoFrameReceived;
        session.MicrophoneFrameReceived += OnMicrophoneFrameReceived;
        session.ChannelChanged += OnChannelChanged;
        session.ControlReceived += OnSessionControlReceived;
        session.TouchpadFrameReceived += OnSessionTouchpadFrame;
        session.KeyboardFrameReceived += OnSessionKeyboardFrame;
        session.ErrorReceived += (_, err) => AppLog.Warn($"手机端 ERROR: {err.Code} {err.Message}");
        session.Closed += OnSessionClosed;

        try
        {
            _history.Record(new DeviceRecord
            {
                DeviceId = session.RemoteDeviceId,
                Name = session.RemoteName,
                Model = session.RemoteHello?.Model,
                Role = session.RemoteRole,
                LastIp = string.IsNullOrEmpty(ip) ? "127.0.0.1" : ip,
                LastPort = port > 0 ? port : Settings.Port,
                LastConnectedAt = DateTimeOffset.Now,
                ConnectionMode = mode,
            });
        }
        catch (Exception ex)
        {
            AppLog.Warn($"记录设备历史失败: {ex.Message}");
        }

        RaiseStateChanged();
        RaiseDevicesChanged();
    }

    private void OnSessionControlReceived(Session session, ControlMessage control)
    {
        switch (control.Command)
        {
            case "set_speaker_config":
                // 由会话层处理（回传音频格式协商）
                break;
            case "set_pc_volume":
                if (control.Volume is double v)
                {
                    bool ok = WindowsMediaController.SetMasterVolume(v);
                    AppLog.Info($"手机反控: 电脑系统音量 → {v * 100:0}%（{(ok ? "成功" : "失败")}）");
                    _lastSyncedVolume = -1; // 让媒体状态/音量同步立即回传最新值
                }
                else
                {
                    AppLog.Warn("set_pc_volume 缺少 volume 参数");
                }

                break;
            case "media_key":
                if (!string.IsNullOrEmpty(control.Key))
                {
                    bool ok = WindowsMediaController.SendMediaKey(control.Key);
                    AppLog.Info($"手机反控: 媒体键 {control.Key}（{(ok ? "已执行" : "失败")}）");
                }

                break;
            case "media_seek":
                if (control.PositionMs is long seekMs)
                {
                    bool ok = _mediaSession.Seek(seekMs);
                    AppLog.Info($"手机反控: 媒体进度 → {seekMs} ms（{(ok ? "已执行" : "失败或当前会话不支持")}）");
                }

                break;
            case "pc_action":
                if (!string.IsNullOrEmpty(control.Action))
                {
                    bool ok = WindowsMediaController.RunAction(control.Action, control.Target);
                    string what = string.Equals(control.Action, "launch", StringComparison.OrdinalIgnoreCase)
                        ? $"启动应用 {control.Target}"
                        : $"快捷操作 {control.Action}";
                    AppLog.Info($"手机反控: {what}（{(ok ? "已执行" : "失败")}）");
                }

                break;
            case "touchpad_config":
                {
                    bool en = Settings.TouchpadEnabled;
                    if (control.On.HasValue) en = control.On.Value;
                    else if (control.Extra != null && control.Extra.TryGetValue("enabled", out JsonElement enEl) && enEl.ValueKind is JsonValueKind.True or JsonValueKind.False) en = enEl.GetBoolean();
                    double? cur = TryReadDouble(control.Extra, "cursorSensitivity");
                    double? scr = TryReadDouble(control.Extra, "scrollSensitivity");
                    double? pin = TryReadDouble(control.Extra, "pinchSensitivity");
                    Settings.TouchpadEnabled = en;
                    if (cur.HasValue) Settings.TouchpadCursorSensitivity = cur.Value;
                    if (scr.HasValue) Settings.TouchpadScrollSensitivity = scr.Value;
                    if (pin.HasValue) Settings.TouchpadPinchSensitivity = pin.Value;
                    _touchpad.UpdateSettings(en, cur, scr, pin);
                    try { _settingsStore.Save(Settings); } catch (Exception ex) { AppLog.Warn($"触控板设置保存失败: {ex.Message}"); }
                    AppLog.Info($"触控板设置更新: enabled={en}, cursor={Settings.TouchpadCursorSensitivity:0.##}, scroll={Settings.TouchpadScrollSensitivity:0.##}, pinch={Settings.TouchpadPinchSensitivity:0.##}");
                    break;
                }

            case "keyboard_config":
                {
                    bool en = Settings.KeyboardEnabled;
                    if (control.On.HasValue) en = control.On.Value;
                    else if (control.Extra != null && control.Extra.TryGetValue("enabled", out JsonElement enEl) && enEl.ValueKind is JsonValueKind.True or JsonValueKind.False) en = enEl.GetBoolean();
                    Settings.KeyboardEnabled = en;
                    _keyboard.UpdateSettings(en);
                    try { _settingsStore.Save(Settings); } catch (Exception ex) { AppLog.Warn($"键盘设置保存失败: {ex.Message}"); }
                    AppLog.Info($"电脑键盘设置更新: enabled={en}");
                    break;
                }

            case "link_plan":
                _scheduler.ApplyPlan(control);
                AppLog.Info($"多链路分流计划已应用: {_scheduler.Plan.ToJson()}");
                break;
            case "pc_screenshot":
                // 手机请求电脑截屏：抓取主屏 → JPEG base64 回传 screenshot_data，由手机保存到相册
                HandleScreenshotRequest();
                break;
            case "process_list":
                {
                    // 手机端「进程」页按需请求：真实采样后回传（同一 command 名，带 processes 数组）
                    ProcessSampleResult res = _processSampler.Sample(control.Sort, control.Limit ?? 80);
                    _scheduler.SendControl(new ControlMessage
                    {
                        Command = "process_list",
                        Sort = res.Sort,
                        Total = res.Total,
                        Processes = res.Items.Select(x => new ProcessEntry
                        {
                            Pid = x.Pid,
                            Name = x.Name,
                            App = x.App,
                            Cpu = x.Cpu,
                            MemMb = x.MemMb,
                            StartedAt = x.StartedAt,
                            Window = x.Window,
                            Protected = x.Protected,
                        }).ToList(),
                    });
                    AppLog.Info($"进程列表已回传: {res.Items.Count} 条 / 共 {res.Total} 个进程（排序 {res.Sort}）");
                    break;
                }

            case "process_kill":
                {
                    int pid = control.Pid ?? 0;
                    (bool Ok, string? Error, string Name) r = _processSampler.Kill(pid);
                    _scheduler.SendControl(new ControlMessage
                    {
                        Command = "process_kill",
                        Pid = pid,
                        Ok = r.Ok,
                        Target = r.Name,
                        Error = r.Error,
                    });
                    AppLog.Info(r.Ok
                        ? $"手机反控: 结束进程 {r.Name} (PID {pid}) 成功"
                        : $"手机反控: 结束进程 PID {pid} 失败 — {r.Error}");
                    break;
                }

            case "clipboard":
                if (!string.IsNullOrEmpty(control.Text))
                {
                    _lastClipboardText = control.Text; // 防回环：自己写入的内容不再回传给手机
                    bool ok = ClipboardSync.TrySetText(control.Text);
                    _clipHistory.Add(control.Text, "phone");
                    AppLog.Info($"手机反控: 剪贴板 → 电脑（{control.Text.Length} 字符，{(ok ? "成功" : "失败")}）");
                }

                break;
            case "clipboard_history":
                // 手机拉取历史：返回环形缓冲快照（最新在前），纯文本，不含图片
                _scheduler.SendControl(new ControlMessage
                {
                    Command = "clipboard_history",
                    Items = _clipHistory.Snapshot().Select(x => new ClipboardEntry
                    {
                        Text = x.Text,
                        Ts = x.Ts,
                        Source = x.Source,
                    }).ToList(),
                    Total = _clipHistory.Count,
                });
                AppLog.Info($"剪贴板历史已回传: {_clipHistory.Count} 条");
                break;
            case "mijia_status":
                // 米家登录态：只读本地凭证，无需网络
                _ = Task.Run(() => HandleMiJiaStatus());
                break;
            case "mijia_login":
                // 获取扫码登录二维码（内部含 HTTP 请求，必须离开读线程）
                _ = Task.Run(HandleMiJiaLoginAsync);
                break;
            case "mijia_poll":
                _ = Task.Run(HandleMiJiaPollAsync);
                break;
            case "mijia_devices":
                _ = Task.Run(HandleMiJiaDevicesAsync);
                break;
            case "mijia_get":
                {
                    ControlMessage req = control;
                    _ = Task.Run(() => HandleMiJiaGetAsync(req));
                    break;
                }

            case "mijia_set":
                {
                    ControlMessage req = control;
                    _ = Task.Run(() => HandleMiJiaSetAsync(req));
                    break;
                }

            case "mijia_logout":
                _ = Task.Run(() =>
                {
                    try
                    {
                        _mijia.Logout();
                    }
                    catch (Exception ex)
                    {
                        AppLog.Warn($"米家退出登录异常: {ex.Message}");
                    }

                    _scheduler.SendControl(new ControlMessage { Command = "mijia_logout", Ok = true });
                });
                break;
            case "volume_key":
                if (!string.IsNullOrEmpty(control.Key))
                {
                    double cur = ReadDefaultRenderVolume();
                    if (cur < 0) cur = 0;
                    double next = cur;
                    if (control.Key == "up") next = Math.Clamp(cur + 0.05, 0, 1);
                    else if (control.Key == "down") next = Math.Clamp(cur - 0.05, 0, 1);
                    else if (control.Key == "mute") next = 0;
                    else if (control.Key.StartsWith("set:", StringComparison.OrdinalIgnoreCase)
                             && double.TryParse(control.Key.Substring(4), System.Globalization.NumberStyles.Float,
                                 System.Globalization.CultureInfo.InvariantCulture, out double abs))
                    {
                        next = Math.Clamp(abs, 0, 1);
                    }

                    bool ok = WindowsMediaController.SetMasterVolume(next);
                    _lastSyncedVolume = -1; // 立即同步到手机
                    AppLog.Info($"键盘音量键映射 {control.Key} → 电脑音量 {next * 100:0}%（{(ok ? "成功" : "失败")}）");
                }

                break;
            default:
                AppLog.Info($"收到控制命令: {control.Command}（PC 端已忽略）");
                break;
        }
    }

    private static double? TryReadDouble(Dictionary<string, JsonElement>? extra, string key)
    {
        if (extra != null && extra.TryGetValue(key, out JsonElement el) && el.ValueKind == JsonValueKind.Number && el.TryGetDouble(out double v)) return v;
        return null;
    }

    private void OnSessionTouchpadFrame(Session session, byte[] payload)
    {
        Session? current = _session;
        if (current != null && !ReferenceEquals(current, session)) return; // 只处理主会话输入，避免多链路重复注入
        _touchpad.HandleWirePacket(payload);
    }

    private void OnSessionKeyboardFrame(Session session, byte[] payload)
    {
        Session? current = _session;
        if (current != null && !ReferenceEquals(current, session)) return; // 只处理主会话输入，避免多链路重复输入
        _keyboard.HandleWirePacket(payload);
    }

    private void OnSessionClosed(Session session, string reason)
    {
        AppLog.Info($"链路 {session.Link} 已断开: {session.RemoteName}，原因={reason}");
        lock (_attachLock) _attachedSessions.Remove(session);
        _scheduler.Unregister(session);
        session.VideoFrameReceived -= OnVideoFrameReceived;
        session.MicrophoneFrameReceived -= OnMicrophoneFrameReceived;
        session.ChannelChanged -= OnChannelChanged;
        session.ControlReceived -= OnSessionControlReceived;
        session.TouchpadFrameReceived -= OnSessionTouchpadFrame;
        session.KeyboardFrameReceived -= OnSessionKeyboardFrame;
        _touchpad.ReleaseAll();
        _keyboard.ReleaseAll();
        session.Closed -= OnSessionClosed;
        ChannelState[] previousStates = session.GetAllChannelStates();
        PostWork(() =>
        {
            Session? current = _session;
            // 若关闭的是非主会话，只需确认剩余主会话仍在线
            if (current != null && !ReferenceEquals(current, session) && !current.IsClosed)
            {
                return;
            }

            _session = null;
            Session? remaining = null;
            lock (_attachLock)
            {
                foreach (Session s in _attachedSessions)
                {
                    if (ReferenceEquals(s, session) || s.IsClosed) continue;
                    if (remaining == null || LinkRank(s.Link) > LinkRank(remaining.Link)) remaining = s;
                }
            }

            if (remaining != null)
            {
                _session = remaining;
                _connectionMode = LinkKinds.Normalize(remaining.Link) switch
                {
                    LinkKinds.Usb => "USB",
                    LinkKinds.Bt => "蓝牙",
                    _ => "Wi-Fi",
                };
                // 把断开主会话的真实通道状态推到接管会话并通知手机，保持硬件开关不中断
                foreach (ChannelState st in previousStates)
                {
                    remaining.SetLocalChannelState(st.Channel, st.IsOn, st.Video, st.Audio);
                }
                foreach (Session s in GetActiveSessions())
                {
                    if (!ReferenceEquals(s, remaining) && !s.IsClosed)
                    {
                        s.SyncChannelSlotsFrom(remaining);
                    }
                }
                lock (_pendingLock)
                {
                    _videoSourceSession = remaining;
                    _pendingVideoQ.Clear();
                    _h264Discontinuity = true;
                }
                H264FrameDecoder.Reset();
                Interlocked.Exchange(ref _lastMicTsUs, 0);
                AppLog.Info($"仍有其他链路在线，切换到主会话 {remaining.Link}");
            }
            else if (!GetActiveSessions().Any(s => !s.IsClosed))
            {
                StopAllDevices();
            }
        });
        RaiseStateChanged();
    }

    /// <summary>主会话优先级：USB（adb reverse 实际带宽最高最稳）> Wi-Fi > 蓝牙。</summary>
    private static int LinkRank(string? link) => LinkKinds.Normalize(link) switch
    {
        LinkKinds.Usb => 3,
        LinkKinds.Wifi => 2,
        LinkKinds.Bt => 1,
        _ => 0,
    };

    private void StopAllDevices()
    {
        lock (_pendingLock)
        {
            _pendingVideoQ.Clear();
            _videoSourceSession = null;
            _hasPacketFormat = false;
        }
        _h264NoOutputStreak = 0;
        H264FrameDecoder.Reset();

        ClearPreview();
        try
        {
            _loopback?.Stop();
        }
        catch (Exception ex)
        {
            AppLog.Warn($"停止系统声音回环异常: {ex.Message}");
        }

        try
        {
            _vmic?.Stop();
        }
        catch (Exception ex)
        {
            AppLog.Warn($"停止虚拟麦克风异常: {ex.Message}");
        }

        try
        {
            _vcam?.Close();
        }
        catch (Exception ex)
        {
            AppLog.Warn($"关闭虚拟摄像头异常: {ex.Message}");
        }

        lock (_vcamSync)
        {
            _vcamFramesSent = 0;
            _vcamError = string.Empty;
        }

        lock (_levelLock)
        {
            _micLevel = 0;
            _micLevelTick = Stopwatch.GetTimestamp();
        }
    }

    // ------------------------------------------------------------------
    // 拨号 / 断开 / 本地通道切换
    // ------------------------------------------------------------------

    public async Task<Session> DialAsync(string host, int port, string? pin)
    {
        if (IsConnected)
        {
            throw new InvalidOperationException("已有活动连接，请先断开");
        }

        if (string.IsNullOrWhiteSpace(host))
        {
            throw new HandshakeException("connect_failed", "请输入手机 IP 地址");
        }

        if (port < 1 || port > 65535)
        {
            throw new HandshakeException("connect_failed", "端口需在 1-65535 之间");
        }

        var options = new ServerOptions
        {
            Port = Settings.Port,
            Pin = pin ?? string.Empty,
            ServerName = Settings.ServerName,
            ServerId = _serverId,
            AppVersion = ProtocolConstants.AppVersion,
            VideoConfig = Settings.ToVideoConfig(),
            MicConfig = Settings.ToMicConfig(),
            SpeakerConfig = Settings.ToSpeakerConfig(),
        };

        AppLog.Info($"手动配对：正在连接 {host}:{port} ...");
        Session session = await Session.DialAsync(host, port, pin, options).ConfigureAwait(false);
        if (IsConnected)
        {
            await session.CloseAsync("busy", sendBye: true).ConfigureAwait(false);
            throw new InvalidOperationException("已有活动连接，请先断开");
        }

        AppLog.Info($"手动配对成功: {session.RemoteName}（{session.RemoteDeviceId}），会话 {session.SessionShortId}");
        AttachSession(session, "手动", host, port);
        _scheduler.Register(session);
        return session;
    }

    public async Task DisconnectAsync()
    {
        Session? session = _session;
        if (session != null && !session.IsClosed)
        {
            try
            {
                await session.CloseAsync("user_disconnect", sendBye: true, byeReason: "user_disconnect").ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                AppLog.Warn($"断开连接异常: {ex.Message}");
            }
        }

        try
        {
            if (_server != null)
            {
                await _server.DisconnectAsync("user_disconnect").ConfigureAwait(false);
            }
            foreach (Session s in GetActiveSessions())
            {
                try { await s.CloseAsync("user_disconnect", sendBye: true, byeReason: "user_disconnect").ConfigureAwait(false); }
                catch { /* ignore */ }
            }
            _scheduler.Clear();
            Interlocked.Exchange(ref _lastMicTsUs, 0);
        }
        catch
        {
            // ignore
        }
    }

    private List<Session> GetActiveSessions()
    {
        var result = new List<Session>();
        if (_session != null && !_session.IsClosed) result.Add(_session);
        if (_server != null)
        {
            foreach (Session s in _server.Sessions)
            {
                if (!s.IsClosed && !result.Contains(s)) result.Add(s);
            }
        }
        return result;
    }

    public bool ToggleVideo(bool on)
    {
        List<Session> all = GetActiveSessions();
        if (all.Count == 0) return false;

        bool primaryOk = all[0].SetLocalChannelState(StreamChannel.Video, on, Settings.ToVideoConfig());
        foreach (Session s in all.Skip(1))
        {
            s.SetLocalChannelState(StreamChannel.Video, on, Settings.ToVideoConfig());
        }
        return primaryOk || all.Count > 1;
    }

    public bool ToggleMicrophone(bool on)
    {
        List<Session> all = GetActiveSessions();
        if (all.Count == 0) return false;

        bool primaryOk = all[0].SetLocalChannelState(StreamChannel.Microphone, on, audio: Settings.ToMicConfig());
        foreach (Session s in all.Skip(1))
        {
            s.SetLocalChannelState(StreamChannel.Microphone, on, audio: Settings.ToMicConfig());
        }
        return primaryOk || all.Count > 1;
    }

    public bool ToggleSpeaker(bool on)
    {
        List<Session> all = GetActiveSessions();
        if (all.Count == 0) return false;

        bool primaryOk = all[0].SetLocalChannelState(StreamChannel.Speaker, on, audio: Settings.ToSpeakerConfig());
        foreach (Session s in all.Skip(1))
        {
            s.SetLocalChannelState(StreamChannel.Speaker, on, audio: Settings.ToSpeakerConfig());
        }
        return primaryOk || all.Count > 1;
    }

    // ------------------------------------------------------------------
    // 设置应用
    // ------------------------------------------------------------------

    public void SaveSettings()
    {
        try
        {
            _settingsStore.Save(Settings);
        }
        catch (Exception ex)
        {
            AppLog.Warn($"保存设置失败: {ex.Message}");
        }
    }

    public void ApplyVideoSettings()
    {
        SaveSettings();
        _serverOptions.VideoConfig = Settings.ToVideoConfig();
        Session? session = _session;
        if (session != null && !session.IsClosed)
        {
            bool sent = session.SendSetVideoConfig(Settings.VideoWidth, Settings.VideoHeight, Settings.VideoFps);
            AppLog.Info($"视频设置已保存: {Settings.VideoWidth}x{Settings.VideoHeight}@{Settings.VideoFps}，set_video_config {(sent ? "已发送到手机" : "发送失败")}");
        }
        else
        {
            AppLog.Info($"视频设置已保存: {Settings.VideoWidth}x{Settings.VideoHeight}@{Settings.VideoFps}（未连接，连接后生效）");
        }

        RaiseStateChanged();
    }

    public void ApplyMicSettings()
    {
        SaveSettings();
        _serverOptions.MicConfig = Settings.ToMicConfig();
        Session? session = _session;
        if (session != null && !session.IsClosed)
        {
            bool sent = session.SendSetMicConfig(Settings.MicSampleRate);
            AppLog.Info($"麦克风设置已保存: {Settings.MicSampleRate}Hz，set_mic_config {(sent ? "已发送到手机" : "发送失败")}");
        }
        else
        {
            AppLog.Info($"麦克风设置已保存: {Settings.MicSampleRate}Hz（未连接，连接后生效）");
        }

        RaiseStateChanged();
    }

    public void ApplySpeakerSettings()
    {
        SaveSettings();
        _serverOptions.SpeakerConfig = Settings.ToSpeakerConfig();
        Session? session = _session;
        if (session != null && !session.IsClosed)
        {
            session.UpdateSpeakerConfigLocal(Settings.ToSpeakerConfig(), notifyPeer: true);
            AppLog.Info($"扬声器回传设置已保存并应用: {Settings.SpeakerSampleRate}Hz/2ch");
        }
        else
        {
            AppLog.Info($"扬声器回传设置已保存: {Settings.SpeakerSampleRate}Hz/2ch（未连接，连接后生效）");
        }

        RaiseStateChanged();
    }

    /// <summary>应用网络设置（端口/PIN/名称）。端口变化时重启监听；失败恢复原端口。</summary>
    public async Task<(bool Ok, string Message)> ApplyNetworkSettingsAsync(int port, string? pin, string? serverName)
    {
        if (port < 1 || port > 65535)
        {
            return (false, "端口需在 1-65535 之间");
        }

        string newPin = (pin ?? string.Empty).Trim();
        string newName = string.IsNullOrWhiteSpace(serverName) ? Environment.MachineName : serverName.Trim();
        int oldPort = Settings.Port;
        bool portChanged = port != oldPort;

        Settings.Port = port;
        Settings.Pin = newPin;
        Settings.ServerName = newName;
        SaveSettings();
        _serverOptions.Pin = newPin;
        _serverOptions.ServerName = newName;

        if (portChanged && _server != null)
        {
            try
            {
                await _server.StopAsync().ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                AppLog.Warn($"停止旧端口监听异常: {ex.Message}");
            }

            _serverOptions.Port = port;
            try
            {
                await _server.StartAsync().ConfigureAwait(false);
                ServerErrorText = string.Empty;
                AppLog.Info($"网络设置已应用: 监听端口 {oldPort} → {port}，PIN {(newPin.Length > 0 ? "已启用" : "已停用")}，本机名称 {newName}");
            }
            catch (Exception ex)
            {
                Settings.Port = oldPort;
                SaveSettings();
                _serverOptions.Port = oldPort;
                try
                {
                    await _server.StartAsync().ConfigureAwait(false);
                }
                catch
                {
                    // ignore
                }

                ServerErrorText = $"端口 {port} 启动失败: {ex.Message}";
                AppLog.Error(ServerErrorText);
                RaiseStateChanged();
                return (false, $"端口 {port} 启动失败，已恢复 {oldPort}：{ex.Message}");
            }
        }
        else
        {
            AppLog.Info($"网络设置已应用: PIN {(newPin.Length > 0 ? "已启用" : "已停用")}，本机名称 {newName}");
        }

        RefreshNetworkInfo();
        RaiseStateChanged();
        RaiseDevicesChanged();
        return (true, "网络设置已保存并生效");
    }

    // ------------------------------------------------------------------
    // 虚拟设备
    // ------------------------------------------------------------------

    public void RefreshVcamLibStatus(bool log = false)
    {
        bool loaded = SoftcamRegistration.TryLoad(out string? error);
        VcamLibLoaded = loaded;
        VcamLibError = error ?? string.Empty;
        VcamDriverStatusText = loaded ? "已加载（softcam.dll 可用）" : $"未加载（{error}）";
        if (log)
        {
            AppLog.Info($"虚拟摄像头驱动（softcam）: {VcamDriverStatusText}");
        }
    }

    /// <summary>重新读取 Windows 11 MF 虚拟摄像头媒体源 DLL 的 COM 注册状态。</summary>
    public void RefreshMfVcamRegistration(bool log = false)
    {
        if (!MfVirtualCameraRegistration.IsSupported)
        {
            _mfVcamRegistered = false;
            _mfVcamRegistrationDetail = "当前系统不是 Windows 11（build 22000+）";
        }
        else
        {
            MfVirtualCameraRegistration.TryGetState(out bool registered, out string detail);
            _mfVcamRegistered = registered;
            _mfVcamRegistrationDetail = detail;
        }

        if (log)
        {
            AppLog.Info($"Windows 11 虚拟摄像头注册状态: {_mfVcamRegistrationDetail}");
        }
    }

    private bool TryStartMfVcam(bool log)
    {
        if (!MfVirtualCameraRegistration.IsSupported)
        {
            return false;
        }

        if (!_mfVcamRegistered)
        {
            _mfVcamError = "媒体源 DLL 尚未注册";
            return false;
        }

        try
        {
            _mfVcam ??= new MfVirtualCameraSession();
            bool ok = _mfVcam.Start();
            if (ok)
            {
                _mfVcamError = string.Empty;
                if (log)
                {
                    AppLog.Info($"Windows 11 虚拟摄像头已启动: {MfVirtualCameraRegistration.FriendlyName}（会话级；等待 Windows 相机连接 127.0.0.1:{Nv12FrameProtocol.Port}）");
                }
            }
            else
            {
                _mfVcamError = _mfVcam.LastError;
                if (log)
                {
                    AppLog.Warn($"Windows 11 虚拟摄像头启动失败: {_mfVcam.LastError}");
                }
            }

            return ok;
        }
        catch (Exception ex)
        {
            _mfVcamError = ex.Message;
            if (log)
            {
                AppLog.Warn($"Windows 11 虚拟摄像头启动异常: {ex.Message}");
            }

            return false;
        }
    }

    private void StopMfVcam()
    {
        MfVirtualCameraSession? session = _mfVcam;
        if (session == null)
        {
            return;
        }

        try
        {
            bool wasRunning = session.IsRunning;
            session.Stop();
            if (wasRunning)
            {
                AppLog.Info("Windows 11 虚拟摄像头已停止");
            }

            if (!string.IsNullOrEmpty(session.LastError))
            {
                _mfVcamError = session.LastError;
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"停止 Windows 11 虚拟摄像头异常: {ex.Message}");
        }
    }

    /// <summary>注册 Windows 11 Media Foundation 虚拟摄像头媒体源（UAC），成功后若输出开启则立即启动。</summary>
    public async Task<SoftcamOperationResult> RegisterMfVcamAsync()
    {
        AppLog.Info("正在请求管理员权限注册 Windows 11 虚拟摄像头媒体源...");
        SoftcamOperationResult result = await Task.Run(() => MfVirtualCameraRegistration.Register()).ConfigureAwait(false);
        if (result.Success)
        {
            AppLog.Info($"Windows 11 虚拟摄像头注册: {result.Message}");
        }
        else
        {
            AppLog.Warn($"Windows 11 虚拟摄像头注册未完成: {result.Message}");
        }

        RefreshMfVcamRegistration();
        if (result.Success)
        {
            if (!Settings.VirtualCameraEnabled)
            {
                SetVirtualCameraEnabled(true);
            }
            else
            {
                PostWork(() =>
                {
                    TryStartMfVcam(log: true);
                    RaiseStateChanged();
                });
            }
        }

        RaiseStateChanged();
        return result;
    }

    /// <summary>停止并移除 Windows 11 虚拟摄像头注册（UAC）。</summary>
    public async Task<SoftcamOperationResult> UnregisterMfVcamAsync()
    {
        StopMfVcam();
        RaiseStateChanged();
        AppLog.Info("正在请求管理员权限移除 Windows 11 虚拟摄像头注册...");
        SoftcamOperationResult result = await Task.Run(() => MfVirtualCameraRegistration.Unregister()).ConfigureAwait(false);
        if (result.Success)
        {
            AppLog.Info($"Windows 11 虚拟摄像头注销: {result.Message}");
        }
        else
        {
            AppLog.Warn($"Windows 11 虚拟摄像头注销未完成: {result.Message}");
        }

        RefreshMfVcamRegistration();
        RaiseStateChanged();
        return result;
    }

    public async Task<SoftcamOperationResult> RegisterSoftcamAsync()
    {
        AppLog.Info("正在请求管理员权限注册 softcam 虚拟摄像头驱动...");
        SoftcamOperationResult result = await Task.Run(() => SoftcamRegistration.Register()).ConfigureAwait(false);
        if (result.Success)
        {
            AppLog.Info($"softcam 注册: {result.Message}");
        }
        else
        {
            AppLog.Warn($"softcam 注册未完成: {result.Message}");
        }

        RefreshVcamLibStatus();
        if (result.Success && !Settings.VirtualCameraEnabled)
        {
            // 注册成功后默认开启虚拟摄像头输出，避免“注册了但没喂帧”的困惑
            SetVirtualCameraEnabled(true);
        }

        RaiseStateChanged();
        return result;
    }

    /// <summary>画面手动旋转附加角度（叠加在手机上报的 rotation 元数据上）。</summary>
    public int VideoRotationOffset => Settings.VideoRotationOffset;

    /// <summary>点击旋转：顺时针附加 90°（0→90→180→270→0），同时作用于预览与虚拟摄像头输出。</summary>
    public void RotateVideoClockwise()
    {
        Settings.VideoRotationOffset = ((Settings.VideoRotationOffset + 90) % 360 + 360) % 360;
        SaveSettings();
        AppLog.Info($"画面手动旋转: 附加 {Settings.VideoRotationOffset}°（叠加手机上报角度）");
        RaiseStateChanged();
    }

    public async Task<SoftcamOperationResult> UnregisterSoftcamAsync()
    {
        AppLog.Info("正在请求管理员权限注销 softcam 虚拟摄像头驱动...");
        SoftcamOperationResult result = await Task.Run(() => SoftcamRegistration.Unregister()).ConfigureAwait(false);
        if (result.Success)
        {
            AppLog.Info($"softcam 注销: {result.Message}");
        }
        else
        {
            AppLog.Warn($"softcam 注销未完成: {result.Message}");
        }

        RefreshVcamLibStatus();
        RaiseStateChanged();
        return result;
    }

    public void SetVirtualCameraEnabled(bool enabled)
    {
        Settings.VirtualCameraEnabled = enabled;
        SaveSettings();
        if (!enabled)
        {
            PostWork(() =>
            {
                try
                {
                    _vcam?.Close();
                }
                catch (Exception ex)
                {
                    AppLog.Warn($"关闭虚拟摄像头异常: {ex.Message}");
                }

                StopMfVcam();

                lock (_vcamSync)
                {
                    _vcamFramesSent = 0;
                    _vcamError = string.Empty;
                }

                RaiseStateChanged();
            });
        }
        else if (MfVcamSupported && MfVcamRegistered)
        {
            PostWork(() =>
            {
                TryStartMfVcam(log: true);
                RaiseStateChanged();
            });
        }

        AppLog.Info($"虚拟摄像头输出: {(enabled ? "已开启" : "已关闭")}");
        RaiseStateChanged();
    }

    /// <summary>电脑截屏并回传手机（pc_screenshot → screenshot_data）。</summary>
    private void HandleScreenshotRequest()
    {
        try
        {
            byte[]? jpeg = ScreenCapture.CaptureJpeg(85, out int sw, out int sh, out string err);
            if (jpeg == null)
            {
                AppLog.Warn($"手机请求截屏失败: {err}");
                _scheduler.SendControl(new ControlMessage
                {
                    Command = "screenshot_data",
                    Mime = "image/jpeg",
                    Error = string.IsNullOrEmpty(err) ? "截屏失败" : err,
                });
                return;
            }

            bool sent = _scheduler.SendControl(new ControlMessage
            {
                Command = "screenshot_data",
                Id = Guid.NewGuid().ToString("N"),
                Mime = "image/jpeg",
                Width = sw,
                Height = sh,
                Data = Convert.ToBase64String(jpeg),
            });
            AppLog.Info($"手机请求截屏: 已回传 {sw}x{sh} JPEG（{jpeg.Length} 字节，{(sent ? "发送成功" : "发送失败")}）");
        }
        catch (Exception ex)
        {
            AppLog.Warn($"处理截屏请求异常: {ex.Message}");
        }
    }

    // ------------------------------------------------------------------
    // 手机端「米家」页：云端登录 / 设备列表 / 属性读写
    // 全部在线程池执行（Task.Run 入口），绝不占用会话读线程。
    // ------------------------------------------------------------------

    private void HandleMiJiaStatus()
    {
        try
        {
            MiJiaLoginStatus st = _mijia.Status();
            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_status",
                Ok = st.Error == null,
                LoggedIn = st.LoggedIn,
                ExpireMs = st.ExpireMs,
                Error = st.Error,
            });
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：查询登录状态失败: {ex.Message}");
            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_status",
                Ok = false,
                LoggedIn = false,
                ExpireMs = 0L,
                Error = "查询米家登录状态失败：" + ex.Message,
            });
        }
    }

    private async Task HandleMiJiaLoginAsync()
    {
        try
        {
            MiJiaLoginStatus st = _mijia.Status();
            if (st.LoggedIn)
            {
                _scheduler.SendControl(new ControlMessage
                {
                    Command = "mijia_qr",
                    Ok = true,
                    LoggedIn = true,
                    ExpireMs = st.ExpireMs,
                    Error = "米家已登录，无需重复扫码",
                });
                return;
            }

            MiJiaLoginStart start = await _mijia.BeginLoginAsync().ConfigureAwait(false);
            if (!start.Ok)
            {
                _scheduler.SendControl(new ControlMessage
                {
                    Command = "mijia_qr",
                    Ok = false,
                    LoggedIn = false,
                    Error = string.IsNullOrEmpty(start.Error) ? "获取米家登录二维码失败" : start.Error,
                });
                AppLog.Warn($"米家：获取登录二维码失败 — {start.Error}");
                return;
            }

            if (start.AlreadyLoggedIn)
            {
                _scheduler.SendControl(new ControlMessage
                {
                    Command = "mijia_qr",
                    Ok = true,
                    LoggedIn = true,
                    Error = "米家已登录，无需重复扫码",
                });
                return;
            }

            if (start.QrPng == null || start.QrPng.Length == 0)
            {
                _scheduler.SendControl(new ControlMessage
                {
                    Command = "mijia_qr",
                    Ok = false,
                    LoginUrl = start.LoginUrl,
                    Error = "二维码图片生成失败",
                });
                return;
            }

            bool sent = _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_qr",
                Ok = true,
                LoggedIn = false,
                LoginUrl = start.LoginUrl,
                QrPng = Convert.ToBase64String(start.QrPng),
            });
            AppLog.Info($"米家：登录二维码已回传手机（{start.QrPng.Length} 字节，{(sent ? "发送成功" : "发送失败")}）");
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：获取登录二维码异常: {ex.Message}");
            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_qr",
                Ok = false,
                Error = "获取米家登录二维码异常：" + ex.Message,
            });
        }
    }

    private async Task HandleMiJiaPollAsync()
    {
        try
        {
            MiJiaPollResult r = await _mijia.PollScanAsync().ConfigureAwait(false);
            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_poll",
                Ok = string.Equals(r.Status, "ok", StringComparison.Ordinal),
                Status = r.Status,
                LoggedIn = string.Equals(r.Status, "ok", StringComparison.Ordinal),
                Error = r.Error,
            });
            if (string.Equals(r.Status, "ok", StringComparison.Ordinal))
            {
                AppLog.Info("米家：手机端轮询确认扫码登录成功");
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：扫码轮询异常: {ex.Message}");
            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_poll",
                Ok = false,
                Status = "error",
                Error = "扫码轮询异常：" + ex.Message,
            });
        }
    }

    private async Task HandleMiJiaDevicesAsync()
    {
        try
        {
            (List<MiJiaDeviceEntry> devices, string? error) = await _mijia.ListDevicesAsync().ConfigureAwait(false);
            int filled = 0;
            if (error == null)
            {
                // 单次批量回读全部开关属性，随列表一并回传手机（避免手机逐台 mijia_get 造成 20+ 次云端往返与界面反复重渲）
                filled = await _mijia.FillSwitchStatesAsync(devices).ConfigureAwait(false);
            }

            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_devices",
                Ok = error == null,
                Devices = devices,
                Total = devices.Count,
                Error = error,
            });
            AppLog.Info(error == null
                ? $"米家：设备列表已回传手机（{devices.Count} 台，开关状态 {filled} 台）"
                : $"米家：设备列表获取失败 — {error}");
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：获取设备列表异常: {ex.Message}");
            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_devices",
                Ok = false,
                Devices = new List<MiJiaDeviceEntry>(),
                Total = 0,
                Error = "获取米家设备列表异常：" + ex.Message,
            });
        }
    }

    private async Task HandleMiJiaGetAsync(ControlMessage req)
    {
        string did = req.Did ?? string.Empty;
        int siid = req.Siid ?? 2;
        int piid = req.Piid ?? 1;
        try
        {
            MiJiaPropResult r = await _mijia.GetPropAsync(did, siid, piid).ConfigureAwait(false);
            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_prop",
                Did = did,
                Siid = siid,
                Piid = piid,
                Ok = r.Ok,
                Value = r.Value,
                Error = r.Error,
            });
            AppLog.Info(r.Ok
                ? $"米家：读取属性 did={did} siid={siid} piid={piid} 成功"
                : $"米家：读取属性 did={did} siid={siid} piid={piid} 失败 — {r.Error}");
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：读取属性异常: {ex.Message}");
            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_prop",
                Did = did,
                Siid = siid,
                Piid = piid,
                Ok = false,
                Error = "读取米家属性异常：" + ex.Message,
            });
        }
    }

    private async Task HandleMiJiaSetAsync(ControlMessage req)
    {
        string did = req.Did ?? string.Empty;
        int siid = req.Siid ?? 2;
        int piid = req.Piid ?? 1;
        try
        {
            if (req.Value is not JsonElement value)
            {
                _scheduler.SendControl(new ControlMessage
                {
                    Command = "mijia_set",
                    Did = did,
                    Ok = false,
                    Error = "缺少属性值 value",
                });
                return;
            }

            MiJiaPropResult r = await _mijia.SetPropAsync(did, siid, piid, value).ConfigureAwait(false);
            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_set",
                Did = did,
                Siid = siid,
                Piid = piid,
                Ok = r.Ok,
                Error = r.Error,
            });
            if (r.Ok)
            {
                MiJiaPropChanged?.Invoke(this, new MiJiaPropChangedEventArgs
                {
                    Did = did,
                    Siid = siid,
                    Piid = piid,
                    Value = value,
                });
            }

            AppLog.Info(r.Ok
                ? $"米家：设置属性 did={did} siid={siid} piid={piid} → {value.GetRawText()} 成功"
                : $"米家：设置属性 did={did} siid={siid} piid={piid} 失败 — {r.Error}");
        }
        catch (Exception ex)
        {
            AppLog.Warn($"米家：设置属性异常: {ex.Message}");
            _scheduler.SendControl(new ControlMessage
            {
                Command = "mijia_set",
                Did = did,
                Siid = siid,
                Piid = piid,
                Ok = false,
                Error = "设置米家属性异常：" + ex.Message,
            });
        }
    }

    /// <summary>每 ~600ms 检查 Windows 剪贴板文本，变化时通过 CONTROL clipboard 同步到手机。</summary>
    private void PollClipboard()
    {
        // 定时器回调可能重叠，确保同一时刻只有一次轮询
        if (Interlocked.Exchange(ref _clipboardPolling, 1) == 1)
        {
            return;
        }

        try
        {
            Session? session = _session;
            if (session == null || session.IsClosed)
            {
                _lastClipboardText = null;
                return;
            }

            string? cur = ClipboardSync.TryGetText();
            if (string.IsNullOrEmpty(cur))
            {
                return;
            }

            // 首次轮询只记录当前剪贴板，不主动覆盖手机剪贴板
            if (_lastClipboardText == null)
            {
                _lastClipboardText = cur;
                return;
            }

            if (string.Equals(cur, _lastClipboardText, StringComparison.Ordinal))
            {
                return;
            }

            if (cur.Length > 20000)
            {
                return; // 超长文本（如大段日志/文件内容）不同步，避免拖垮控制通道
            }

            _lastClipboardText = cur;
            _clipHistory.Add(cur, "pc");
            bool sent = _scheduler.SendControl(new ControlMessage
            {
                Command = "clipboard",
                Text = cur,
            });
            if (sent)
            {
                AppLog.Info($"剪贴板同步: 电脑 → 手机（{cur.Length} 字符）");
            }
        }
        catch (Exception ex)
        {
            LogThrottled(ref _lastVolumeErrLogTick, $"剪贴板同步异常: {ex.Message}");
        }
        finally
        {
            Interlocked.Exchange(ref _clipboardPolling, 0);
        }
    }

    /// <summary>每 ~400ms 检查 Windows 系统音量，变化时通过 CONTROL set_speaker_volume 同步到手机。</summary>
    private void PollVolumeSync()
    {
        try
        {
            Session? session = _session;
            if (session == null || session.IsClosed)
            {
                _lastSyncedVolume = -1;
                return;
            }

            long nowTick = Environment.TickCount64;

            if (AudioDiag && nowTick - _audioDiagLastTick >= 1000)
            {
                long chunks = _loopback?.ChunksEmitted ?? 0;
                long sourceBytes = _loopback?.SourceBytes ?? 0;
                double dt = Math.Max(0.001, (nowTick - _audioDiagLastTick) / 1000.0);
                SessionMetrics? dm = GetMetrics();
                AppLog.Info($"音频诊断: loopback块/秒={(chunks - _audioDiagLastChunks) / dt:0.0} 源字节/秒={(sourceBytes - _audioDiagLastSourceBytes) / dt:0} 统计TxPCM={dm?.TxAudioKbps ?? 0:0}kbps 丢块={dm?.DroppedAudio ?? 0} 队列Mic={dm?.QueueMic ?? 0} 队列Speaker={dm?.QueueSpeaker ?? 0}");
                _audioDiagLastChunks = chunks;
                _audioDiagLastSourceBytes = sourceBytes;
                _audioDiagLastTick = nowTick;
            }

            // 电脑状态（CPU / 内存 / 运行时长）每秒上报一次，供手机仪表盘“PC 监控”与趋势图显示
            if (nowTick - _lastPcStatsTick >= 1000)
            {
                _lastPcStatsTick = nowTick;
                PcStatsSnapshot pc = _pcStats.Sample();
                if (!string.Equals(_lastStatsSource, pc.StatsSource, StringComparison.Ordinal))
                {
                    _lastStatsSource = pc.StatsSource;
                    AppLog.Info($"电脑状态数据源: {pc.StatsSource}（CPU={pc.CpuPercent:0.0}% GPU={pc.GpuPercent:0.0}% GPU引擎计数器={_pcStats.GpuCounterCount}）");
                }

                _scheduler.SendControl(new ControlMessage
                {
                    Command = "pc_stats",
                    CpuPercent = pc.CpuPercent,
                    MemUsedMb = pc.MemUsedMb,
                    MemTotalMb = pc.MemTotalMb,
                    UptimeSec = pc.UptimeSec,
                    NetDownKbps = pc.NetDownKbps,
                    NetUpKbps = pc.NetUpKbps,
                    DiskFreeGb = pc.DiskFreeGb,
                    DiskTotalGb = pc.DiskTotalGb,
                    CpuFreqMhz = pc.CpuFreqMhz,
                    CpuLogical = pc.CpuLogical,
                    PcName = pc.PcName,
                    OsCaption = pc.OsCaption,
                    GpuPercent = pc.GpuPercent,
                    DiskActivePercent = pc.DiskActivePercent,
                    DiskReadKbps = pc.DiskReadKbps,
                    DiskWriteKbps = pc.DiskWriteKbps,
                    ActiveNicName = pc.ActiveNicName,
                    MemCommitMb = pc.MemCommitMb,
                    MemCommitLimitMb = pc.MemCommitLimitMb,
                    StatsSource = pc.StatsSource,
                });

                // 多链路实时分流状态（真实速率、排队、丢帧）→ 手机端 UI
                _scheduler.SendControlJson(System.Text.Json.JsonSerializer.Serialize(new
                {
                    command = "link_status",
                    links = _scheduler.GetLinkSnapshots(),
                    channels = _scheduler.GetChannelSnapshots(),
                    audio_priority = _scheduler.Plan.AudioPriority,
                }));
            }

            // 双向音量同步不依赖扬声器通道是否开启：只要连着，就保持手机媒体音量 = 电脑音量。
            double volume = ReadDefaultRenderVolume();
            if (volume < 0)
            {
                return;
            }

            if (_lastSyncedVolume < 0 || Math.Abs(volume - _lastSyncedVolume) >= 0.02)
            {
                _lastSyncedVolume = volume;
                bool sent = _scheduler.SendControl(new ControlMessage
                {
                    Command = "set_speaker_volume",
                    Volume = Math.Round(Math.Clamp(volume, 0.0, 1.0), 3),
                });
                if (sent)
                {
                    AppLog.Info($"音量同步: 电脑系统音量 {volume * 100:0}% → 手机扬声器");
                }
            }

            // 系统媒体会话（曲名/艺术家/进度/时长），每 ~800ms 查询一次
            if (nowTick - _lastMediaQueryTick >= 800)
            {
                _lastMediaQueryTick = nowTick;
                _lastMedia = _mediaSession.Query();
                _lastMediaAtTick = nowTick;
            }

            // 两份副本：WinRT 返回的是不可变对象，交给另一个线程序列化前先取出字段
            WindowsMediaSession.MediaSessionInfo mi = _lastMedia;
            long posMs = mi.PositionMs;
            if (mi.HasSession && mi.IsPlaying)
            {
                posMs += Math.Max(0, nowTick - _lastMediaAtTick);
                if (mi.DurationMs > 0 && posMs > mi.DurationMs)
                {
                    posMs = mi.DurationMs;
                }
            }

            // 供手机“音乐播放器”模块显示电脑播放状态、曲目、进度、音量与实时电平（每 ~400ms 一次）
            SystemAudioLoopback? loopback = _loopback;
            double level = loopback != null ? Math.Clamp(loopback.Level, 0.0, 1.0) : 0;
            string coverHash = string.IsNullOrEmpty(mi.ArtworkHash) ? "none" : mi.ArtworkHash;
            string? coverToSend = null;
            if (!string.Equals(coverHash, _lastMediaCoverHashSent, StringComparison.Ordinal)
                || nowTick - _lastMediaCoverSentTick >= 5000)
            {
                coverToSend = mi.Artwork != null && mi.Artwork.Length > 0
                    ? Convert.ToBase64String(mi.Artwork)
                    : string.Empty;
                _lastMediaCoverHashSent = coverHash;
                _lastMediaCoverSentTick = nowTick;
            }
            _scheduler.SendControl(new ControlMessage
            {
                Command = "media_state",
                Volume = Math.Round(Math.Clamp(volume, 0.0, 1.0), 3),
                Level = Math.Round(level, 4),
                MicLevel = Math.Round(this.MicLevel, 4),
                Playing = mi.IsPlaying || level > 0.01,
                Title = mi.Title,
                Artist = mi.Artist,
                PositionMs = posMs,
                DurationMs = mi.DurationMs,
                HasSession = mi.HasSession,
                CoverHash = coverHash,
                Cover = coverToSend,
            });
        }
        catch (Exception ex)
        {
            LogThrottled(ref _lastVolumeErrLogTick, $"音量同步异常: {ex.Message}");
        }
    }

    /// <summary>键盘音量键映射事件：系统音量键立即同步手机；自定义组合键直接调整电脑音量。</summary>
    private void OnKeyboardVolumeKey(string key, bool swallow)
    {
        if (swallow)
        {
            double cur = ReadDefaultRenderVolume();
            if (cur < 0) cur = 0;
            double next = key switch
            {
                "up" => Math.Clamp(cur + 0.05, 0, 1),
                "down" => Math.Clamp(cur - 0.05, 0, 1),
                "mute" => 0,
                _ => cur,
            };
            if (WindowsMediaController.SetMasterVolume(next))
            {
                AppLog.Info($"键盘映射 {key} → 电脑音量 {next * 100:0}%");
            }
        }

        _lastSyncedVolume = -1;
        PollVolumeSync();
    }

    /// <summary>读取 Windows 默认播放设备的系统音量（0..1）；失败返回 -1。</summary>
    private static double ReadDefaultRenderVolume()
    {
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            using MMDevice device = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
            return Math.Clamp(device.AudioEndpointVolume.MasterVolumeLevelScalar, 0.0, 1.0);
        }
        catch
        {
            return -1;
        }
    }

    /// <summary>刷新连接：断开当前会话、重启 TCP 监听与 UDP 发现（掉线/监听失败后一键恢复，手机端会自动重连）。</summary>
    public async Task<bool> RestartServerAsync()
    {
        AppLog.Info("刷新连接：断开当前会话并重新启动监听...");
        try
        {
            await DisconnectAsync().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            AppLog.Warn($"刷新时断开旧会话异常: {ex.Message}");
        }

        try
        {
            if (_responder != null)
            {
                await _responder.StopAsync().ConfigureAwait(false);
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"刷新时停止发现响应器异常: {ex.Message}");
        }

        try
        {
            if (_server != null)
            {
                await _server.StopAsync().ConfigureAwait(false);
                await _server.StartAsync().ConfigureAwait(false);
            }

            ServerErrorText = string.Empty;
            if (_responder != null && _server != null && _server.IsRunning)
            {
                await _responder.StartAsync().ConfigureAwait(false);
            }
        }
        catch (Exception ex)
        {
            ServerErrorText = $"重新监听失败（端口 {Settings.Port}）: {ex.Message}";
            AppLog.Error(ServerErrorText);
            RaiseStateChanged();
            return false;
        }

        AppLog.Info($"监听已恢复: 0.0.0.0:{(_server?.BoundPort ?? Settings.Port)}，等待手机重新连接");
        RaiseStateChanged();
        return true;
    }

    /// <summary>重新枚举 Render 设备，并判断是否存在 CABLE Input / 指定设备。</summary>
    public void RefreshAudioDevices(bool log = false)
    {
        IReadOnlyList<AudioDeviceInfo> devices = VirtualMicOutput.EnumerateRenderDevices();
        lock (_renderDevicesLock)
        {
            _renderDevices.Clear();
            _renderDevices.AddRange(devices);
        }

        string target = (Settings.VirtualMicDevice ?? string.Empty).Trim();
        AudioDeviceInfo? matched = null;
        if (target.Length > 0)
        {
            matched = devices.FirstOrDefault(d =>
                string.Equals(d.FriendlyName, target, StringComparison.OrdinalIgnoreCase) ||
                d.FriendlyName.Contains(target, StringComparison.OrdinalIgnoreCase));
        }
        else
        {
            AudioDeviceInfo? best = null;
            int bestScore = int.MaxValue;
            foreach (AudioDeviceInfo d in devices)
            {
                int score = VirtualMicOutput.VirtualCableMatchScore(d.FriendlyName);
                if (score >= 0 && score < bestScore)
                {
                    best = d;
                    bestScore = score;
                }
            }

            matched = best;
        }

        _vmicDeviceDetected = matched != null;
        _vmicDetectedName = matched?.FriendlyName ?? string.Empty;

        if (log)
        {
            if (_vmicDeviceDetected)
            {
                AppLog.Info($"虚拟麦克风：检测到输出设备 \"{_vmicDetectedName}\"");
            }
            else
            {
                AppLog.Warn(target.Length > 0
                    ? $"虚拟麦克风：未找到指定输出设备 \"{target}\"（未输出）"
                    : "虚拟麦克风：未检测到 VB-CABLE（CABLE Input / VB-Audio Virtual Cable，未安装）");
            }
        }
    }

    public IReadOnlyList<AudioDeviceInfo> GetRenderDevices()
    {
        lock (_renderDevicesLock)
        {
            return _renderDevices.ToList();
        }
    }

    /// <summary>切换虚拟麦克风输出目标设备（""=自动匹配 CABLE Input）。</summary>
    public void RefreshVirtualMicDevice(string? deviceName)
    {
        string target = (deviceName ?? string.Empty).Trim();
        Settings.VirtualMicDevice = target;
        SaveSettings();
        RefreshAudioDevices(log: true);
        PostWork(() =>
        {
            if (_vmic == null)
            {
                return;
            }

            bool wasActive = _vmic.IsActive;
            bool micOn = IsConnected && _session!.GetChannelState(StreamChannel.Microphone).IsOn;
            if (wasActive)
            {
                try
                {
                    _vmic.Stop();
                }
                catch (Exception ex)
                {
                    AppLog.Warn($"停止虚拟麦克风异常: {ex.Message}");
                }
            }

            if (micOn)
            {
                bool ok = _vmic.Start(target);
                if (ok)
                {
                    AppLog.Info($"虚拟麦克风输出已切换到: {_vmic.StatusText}");
                }
                else
                {
                    AppLog.Warn($"虚拟麦克风输出未启动: {_vmic.StatusText}");
                }

                if (ok)
                {
                    _vmicDeviceDetected = true;
                    _vmicDetectedName = _vmic.DeviceName;
                }
            }

            RaiseStateChanged();
        });
        RaiseStateChanged();
    }

    // ------------------------------------------------------------------
    // 预览 / 性能 / 列表
    // ------------------------------------------------------------------

    public bool HasPreview
    {
        get
        {
            lock (_previewLock)
            {
                return _previewBgra != null;
            }
        }
    }

    /// <summary>获取比 sinceVersion 更新的预览帧（无新帧或当前无预览返回 false）。</summary>
    public bool TryGetPreview(out PreviewFrame frame, long sinceVersion = -1)
    {
        lock (_previewLock)
        {
            if (_previewBgra == null || _previewVersion == sinceVersion)
            {
                frame = null!;
                return false;
            }

            frame = new PreviewFrame
            {
                Bgra32 = _previewBgra,
                Width = _previewWidth,
                Height = _previewHeight,
                Version = _previewVersion,
            };
            return true;
        }
    }

    private void ClearPreview()
    {
        lock (_previewLock)
        {
            _previewBgra = null;
            _previewWidth = 0;
            _previewHeight = 0;
            _previewVersion++;
        }
    }

    /// <summary>真实进程性能采样（CPU% / 工作集 MB），每次调用返回自上次调用以来的 CPU 使用率。</summary>
    public (double CpuPercent, double WorkingSetMb) SampleProcessPerformance()
    {
        try
        {
            Process proc = _selfProcess ??= Process.GetCurrentProcess();
            proc.Refresh();
            long now = Stopwatch.GetTimestamp();
            TimeSpan cpu = proc.TotalProcessorTime;
            if (_lastProcTick != 0)
            {
                double elapsedSec = (now - _lastProcTick) / (double)Stopwatch.Frequency;
                if (elapsedSec > 0.05)
                {
                    double deltaCpu = (cpu - _lastProcCpu).TotalSeconds;
                    _lastCpuPercent = Math.Clamp(deltaCpu / elapsedSec / Math.Max(1, Environment.ProcessorCount) * 100.0, 0, 100);
                }
            }

            _lastProcCpu = cpu;
            _lastProcTick = now;
            double memMb = proc.WorkingSet64 / (1024.0 * 1024.0);
            return (Math.Round(_lastCpuPercent, 1), Math.Round(memMb, 1));
        }
        catch
        {
            return (_lastCpuPercent, 0);
        }
    }

    public IReadOnlyList<DiscoveredDevice> GetRecentProbeDevices()
    {
        try
        {
            return _responder?.GetRecentDevices() ?? Array.Empty<DiscoveredDevice>();
        }
        catch
        {
            return Array.Empty<DiscoveredDevice>();
        }
    }

    public IReadOnlyList<DeviceRecord> GetHistory() => _history.GetAll();

    public void RefreshNetworkInfo()
    {
        _primaryIp = LocalNetwork.GetPrimaryAddress();
        _localIps = LocalNetwork.GetIPv4Addresses();
    }

    // ------------------------------------------------------------------
    // 媒体管线（接收线程 → 工作线程/视频解码线程）
    // ------------------------------------------------------------------

    private void OnVideoFrameReceived(Session session, Frame frame)
    {
        if (session.IsClosed || frame.Payload == null || frame.Payload.Length == 0) return;
        bool isH264 = (frame.Flags & FrameFlags.H264Video) != 0;
        lock (_pendingLock)
        {
            long now = Environment.TickCount64;
            Session? src = _videoSourceSession;
            bool sourceAlive = src != null && !src.IsClosed && now - _lastSourceVideoTickMs <= 1200;
            // 只认“当前活跃视频承载会话”：另一链路偶发插帧绝不抢占，只有当前来源断流>1.2s或关闭才切换，
            // 否则多链路下两个 TCP 会话交替到达会不停清空队列并 flush H.264 解码器，导致画面卡死/掉到几帧。
            if (src == null || src.IsClosed || !sourceAlive || ReferenceEquals(src, session))
            {
                if (src != null && !ReferenceEquals(src, session))
                {
                    // 视频承载链路发生切换：清空另一来源残留帧并请求关键帧恢复参考链
                    _pendingVideoQ.Clear();
                    _h264Discontinuity = true;
                }
                _videoSourceSession = session;
                _lastSourceVideoTickMs = now;
            }
            else
            {
                // 已有活跃视频来源会话，忽略其它链路交错到达的帧（防多链路交叉污染 H.264 解码器）
                return;
            }

            if (_hasPacketFormat && isH264 != _lastPacketIsH264)
            {
                _pendingVideoQ.Clear();
                _h264Discontinuity = true;
            }
            _hasPacketFormat = true;
            _lastPacketIsH264 = isH264;

            if (isH264)
            {
                // H.264 依赖 P 帧参考链：尽量按序完整送入解码器；只有极端积压才丢最旧并触发关键帧恢复
                if (_pendingVideoQ.Count >= 16)
                {
                    _pendingVideoQ.Dequeue();
                    _h264Discontinuity = true;
                }
            }
            else
            {
                // MJPEG 帧间独立，只保留最新一帧降低延迟
                _pendingVideoQ.Clear();
            }
            _pendingVideoQ.Enqueue(new PendingVideoPacket(frame.Payload, isH264, session));
        }

        if (_videoSignal.CurrentCount == 0)
        {
            try
            {
                _videoSignal.Release();
            }
            catch (SemaphoreFullException)
            {
                // ignore
            }
        }
    }

    private void UpdateMicLevel(byte[] pcm)
    {
        if (pcm == null || pcm.Length == 0) return;
        double rms = PcmConvert.ComputeRms(pcm);
        lock (_levelLock)
        {
            double elapsed = (Stopwatch.GetTimestamp() - _micLevelTick) / (double)Stopwatch.Frequency;
            double decayed = _micLevel * Math.Exp(-elapsed / 0.35);
            _micLevel = Math.Clamp(0.55 * decayed + 0.45 * rms, 0, 1);
            _micLevelTick = Stopwatch.GetTimestamp();
        }
    }

    private void OnUdpAudioReceived(byte[] pcm, int sampleRate, int channels, long timestampUs, byte channelKind, string remoteIp)
    {
        if (channelKind != UdpAudioLink.ChannelMic) return;
        // 只接受来自当前活跃 WiFi 会话来源 IP 的 UDP 麦克风包（防局域网串台）
        if (!IsKnownWifiPeerIp(remoteIp)) return;
        Interlocked.Exchange(ref _lastUdpMicTickMs, Environment.TickCount64);
        UpdateMicLevel(pcm);
        _micPlayChannel.Writer.TryWrite(new MicPlaybackItem(pcm, sampleRate));
    }

    private bool IsKnownWifiPeerIp(string ip)
    {
        if (string.IsNullOrWhiteSpace(ip)) return false;
        foreach (Session s in GetActiveSessions())
        {
            if (s.Link == LinkKinds.Wifi && TryGetSessionIpv4(s, out string peerIp) && string.Equals(peerIp, ip, StringComparison.Ordinal))
                return true;
        }
        return false;
    }

    internal static bool TryGetSessionIpv4(Session s, out string ip)
    {
        ip = string.Empty;
        string ep = s.RemoteEndPoint;
        if (string.IsNullOrWhiteSpace(ep)) return false;
        if (ep.StartsWith("bt:", StringComparison.OrdinalIgnoreCase)) return false;
        if (ep.StartsWith("["))
        {
            int close = ep.IndexOf(']');
            if (close > 0) ep = ep.Substring(1, close - 1);
        }
        else
        {
            int colon = ep.LastIndexOf(':');
            if (colon > 0 && ep.IndexOf(':') == colon) ep = ep.Substring(0, colon);
        }
        if (System.Net.IPAddress.TryParse(ep, out var parsed) &&
            parsed.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork &&
            !System.Net.IPAddress.IsLoopback(parsed))
        {
            ip = parsed.ToString();
            return true;
        }
        return false;
    }

    private void OnMicrophoneFrameReceived(Session session, Frame frame)
    {
        // WiFi UDP 音频正在工作：直接忽略同一路 TCP 麦克风冗余帧，避免双重播放/回音
        if (Environment.TickCount64 - Interlocked.Read(ref _lastUdpMicTickMs) < 1200) return;
        // 在 socket 读线程里只做轻量去重与入队，绝不在读线程做重采样/WASAPI 写入（否则会阻塞心跳与视频接收）。
        byte[] pcm = frame.Payload;
        if (pcm == null || pcm.Length < 2) return;
        UpdateMicLevel(pcm);

        // 多链路切换瞬间，旧链路晚到的残余帧或重发帧（时间戳 ≤ 已接收最大时间戳）直接丢弃，防止重音/回音
        long ts = frame.Timestamp;
        if (ts > 0)
        {
            long last = Interlocked.Read(ref _lastMicTsUs);
            if (ts <= last) return;
            Interlocked.Exchange(ref _lastMicTsUs, ts);
        }

        int rate = session.GetChannelState(StreamChannel.Microphone).Audio?.SampleRate ?? Settings.MicSampleRate;
        // BoundedChannel(DropOldest) 队列满时自动丢最旧，写入永不阻塞
        _micPlayChannel.Writer.TryWrite(new MicPlaybackItem(pcm, rate));
    }

    private async Task MicPlaybackLoopAsync(CancellationToken ct)
    {
        try
        {
            await foreach (MicPlaybackItem item in _micPlayChannel.Reader.ReadAllAsync(ct).ConfigureAwait(false))
            {
                VirtualMicOutput? vmic = _vmic;
                if (vmic != null && vmic.IsActive)
                {
                    try
                    {
                        vmic.WritePcm(item.Pcm, item.SampleRate, 1);
                    }
                    catch (Exception ex)
                    {
                        AppLog.Warn($"虚拟麦写入异常: {ex.Message}");
                    }
                }

                double rms = PcmConvert.ComputeRms(item.Pcm);
                lock (_levelLock)
                {
                    double elapsed = (Stopwatch.GetTimestamp() - _micLevelTick) / (double)Stopwatch.Frequency;
                    double decayed = _micLevel * Math.Exp(-elapsed / 0.35);
                    _micLevel = Math.Clamp(0.55 * decayed + 0.45 * rms, 0, 1);
                    _micLevelTick = Stopwatch.GetTimestamp();
                }
            }
        }
        catch (OperationCanceledException)
        {
            // 正常退出
        }
    }

    private void OnLoopbackChunkReady(AudioChunk chunk)
    {
        Session? session = _session;
        if (session == null || session.IsClosed)
        {
            return;
        }

        // 安全兜底：如果系统不支持进程回环、只能回退到默认端点回环，且默认输出是 VB-CABLE，
        // 那么回环流里会混入手机麦克风。此时绝不再把这一路送给扬声器，宁可回退为“开麦时暂停系统声音回传”，
        // 也不能让用户听到自己的麦克风被播放回来。Windows 11 正常走进程回环时不会进入这里。
        if (session.GetChannelState(StreamChannel.Microphone).IsOn
            && _loopback != null
            && !_loopback.ProcessLoopbackActive
            && VirtualMicOutput.VirtualCableMatchScore(_loopback.CaptureDeviceName) >= 0)
        {
            return;
        }

        // WiFi 链路同时走独立 UDP+Opus 音频（手机端在 UDP 活跃时自动忽略重复 TCP 包，UDP 被拦则无缝落回 TCP）
        UdpAudioLink? udp = _udpAudio;
        if (udp != null && udp.IsRunning)
        {
            foreach (Session s in GetActiveSessions())
            {
                if (s.Link == LinkKinds.Wifi && !s.IsClosed && TryGetSessionIpv4(s, out string phoneIp))
                {
                    udp.Send(phoneIp, UdpAudioLink.ChannelSpeaker, chunk.Data, chunk.SampleRate, chunk.Channels, chunk.TimestampUs);
                }
            }
        }
        _scheduler.SendAudioFrame(StreamChannel.Speaker, chunk.Data, chunk.TimestampUs);
    }

    private void OnChannelChanged(Session session, StreamChannel channel, ChannelState state, bool fromRemote)
    {
        if (!ReferenceEquals(_session, session))
        {
            // 只有主链路是通道状态的权威来源。副链路上的 STREAM_STATE 可能是重连/分流瞬间的迟到帧，
            // 若拿它去覆盖主链路，会让麦克风/扬声器在两条链路之间来回启停（实测每秒数十次）。
            // 主链路自己会按同一顺序收到本地开关和所有对端变更；主链路断开时，
            // 晋升逻辑会把主链路状态复制给接管会话。
            return;
        }

        // 主会话通道变化时同步到其余链路会话本地槽位，保证各链路 Opus 解码采样率与状态一致（不重复发 STREAM_STATE）
        foreach (Session other in GetActiveSessions())
        {
            if (!ReferenceEquals(other, session)) other.SyncChannelSlotsFrom(session);
        }
        string source = fromRemote ? "对端请求" : "本地切换";
        AppLog.Info($"[{source}] 通道 {channel.ToProtocolName()} -> {(state.IsOn ? "on" : "off")} {state.DescribeConfig()}");
        PostWork(() => ApplyChannelState(session, channel, state));
        RaiseStateChanged();
    }

    private void ApplyChannelState(Session session, StreamChannel channel, ChannelState state)
    {
        if (!ReferenceEquals(_session, session) || session.IsClosed)
        {
            // 过期工作任务（已切换到新主会话）不执行，也不误停新会话设备
            return;
        }

        switch (channel)
        {
            case StreamChannel.Video:
                lock (_pendingLock)
                {
                    _pendingVideoQ.Clear();
                    _videoSourceSession = session;
                    _lastSourceVideoTickMs = Environment.TickCount64;
                    _h264Discontinuity = true;
                    _h264NoOutputStreak = 0;
                }
                H264FrameDecoder.Reset();

                if (!state.IsOn)
                {
                    ClearPreview();
                    try
                    {
                        _vcam?.Close();
                    }
                    catch (Exception ex)
                    {
                        AppLog.Warn($"关闭虚拟摄像头异常: {ex.Message}");
                    }

                    lock (_vcamSync)
                    {
                        _vcamFramesSent = 0;
                        _vcamError = string.Empty;
                    }
                }

                break;
            case StreamChannel.Microphone:
                if (state.IsOn)
                {
                    if (_vmic != null)
                    {
                        bool ok = _vmic.Start(Settings.VirtualMicDevice);
                        if (ok)
                        {
                            _vmicDeviceDetected = true;
                            _vmicDetectedName = _vmic.DeviceName;
                            AppLog.Info($"虚拟麦克风输出已启动: {_vmic.StatusText}");
                        }
                        else
                        {
                            AppLog.Warn($"虚拟麦克风未输出: {_vmic.StatusText}（继续接收音频并统计，但不会输出）");
                        }
                    }
                }
                else
                {
                    try
                    {
                        _vmic?.Stop();
                    }
                    catch (Exception ex)
                    {
                        AppLog.Warn($"停止虚拟麦克风异常: {ex.Message}");
                    }

                    lock (_levelLock)
                    {
                        _micLevel = 0;
                        _micLevelTick = Stopwatch.GetTimestamp();
                    }
                }

                break;
            case StreamChannel.Speaker:
                if (state.IsOn)
                {
                    _loopback ??= new SystemAudioLoopback();
                    _loopback.ChunkReady -= OnLoopbackChunkReady;
                    _loopback.ChunkReady += OnLoopbackChunkReady;
                    _loopback.EchoCanceller = _echoCanceller;
                    _lastSyncedVolume = -1;
                    int rate = state.Audio?.SampleRate ?? Settings.SpeakerSampleRate;
                    int channels = state.Audio?.Channels ?? 2;
                    bool started = _loopback.Start(rate, channels);
                    if (started)
                    {
                        // 默认输出是 VB-CABLE 时，回环里会混入写入 CABLE Input 的手机麦克风 → 启用 NLMS 回声消除
                        // 进程回环已经排除了 PhoneBridge 自身（手机麦克风写入的虚拟麦），
                        // 因此不需要也不应再做回声消除；只有回退到默认端点回环且该端点是 VB-CABLE 时才启用。
                        bool vbCapture = !_loopback.ProcessLoopbackActive
                            && VirtualMicOutput.VirtualCableMatchScore(_loopback.CaptureDeviceName) >= 0;
                        _echoCanceller.Reset();
                        _echoCanceller.Enabled = vbCapture;
                        AppLog.Info($"WASAPI 回环捕获已启动: {_loopback.StatusText}");
                        if (vbCapture)
                        {
                            AppLog.Warn("检测到 Windows 默认输出为 VB-CABLE（CABLE Input），且系统不支持进程回环：已启用软件回声消除；建议升级 Windows 11 或把默认输出改为真实扬声器/耳机");
                        }
                        else if (_loopback.ProcessLoopbackActive)
                        {
                            AppLog.Info("系统声音采用进程回环捕获：已排除 PhoneBridge 自身，手机麦克风不会进入电脑声音回传");
                        }
                    }
                    else
                    {
                        AppLog.Warn($"WASAPI 回环捕获启动失败: {_loopback.StatusText}");
                    }
                }
                else
                {
                    try
                    {
                        _loopback?.Stop();
                    }
                    catch (Exception ex)
                    {
                        AppLog.Warn($"停止 WASAPI 回环异常: {ex.Message}");
                    }
                }

                break;
        }

        RaiseStateChanged();
    }

    private async Task VideoWorkerAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                await _videoSignal.WaitAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }

            // 一次唤醒排空队列：H.264 按序逐帧解码，避免漏释放信号造成队列卡死
            while (!ct.IsCancellationRequested)
            {
                PendingVideoPacket packet;
                lock (_pendingLock)
                {
                    if (_pendingVideoQ.Count == 0) break;
                    packet = _pendingVideoQ.Dequeue();
                }
                ProcessVideoPacket(packet);
            }
        }
    }

    private static void ClassifyH264Nal(byte[] data, out bool hasSps, out bool hasIdr)
    {
        hasSps = false;
        hasIdr = false;
        for (int i = 0; i + 4 < data.Length; i++)
        {
            if (data[i] != 0 || data[i + 1] != 0) continue;
            int hdr;
            if (data[i + 2] == 1) hdr = i + 3;
            else if (data[i + 2] == 0 && data[i + 3] == 1) hdr = i + 4;
            else continue;
            if (hdr >= data.Length) break;
            int type = data[hdr] & 0x1F;
            if (type == 7) hasSps = true;
            else if (type == 5) hasIdr = true;
            i = hdr;
        }
    }

    private void ProcessVideoPacket(PendingVideoPacket packet)
    {
        if (packet.Source.IsClosed) return;
        Session session = _session != null && !_session.IsClosed ? _session : packet.Source;

        if (packet.IsH264 && !H264FrameDecoder.IsAvailable)
        {
            if (!_warnedH264Unavailable)
            {
                _warnedH264Unavailable = true;
                AppLog.Warn("H.264 解码组件不可用，自动请求手机回退 MJPEG");
                foreach (Session s in GetActiveSessions())
                {
                    // 用“用户请求的配置”而不是手机回报的实际配置回退，避免把相机的异常实际值（如回退后的 1fps）回声成新请求
                    VideoConfig cfg = Settings.ToVideoConfig();
                    cfg.Format = "mjpeg";
                    s.SetLocalChannelState(StreamChannel.Video, true, cfg);
                }
            }
            return;
        }

        ChannelState videoState = session.GetChannelState(StreamChannel.Video);
        // 以帧内真实编码标记（FLAG_VIDEO_H264）为准解码；slot 仅提供旋转/镜像信息。
        // 不再因副链路帧先到时 slot 尚未翻转 IsOn 而把真实帧全部丢弃。
        int rotation = (((videoState.Video?.Rotation ?? 0) + Settings.VideoRotationOffset) % 360 + 360) % 360;
        bool mirror = videoState.Video?.Mirror ?? false;
        DecodedFrame decoded;
        string? h264Err = null, mjErr = null;
        bool needKey = false;
        if (packet.IsH264)
        {
            long now = Environment.TickCount64;
            if (_h264Discontinuity)
            {
                H264FrameDecoder.Reset();
                _h264Discontinuity = false;
                _h264NoOutputStreak = 0;
                _h264WaitingKey = true;
            }

            bool hasSps, hasIdr;
            ClassifyH264Nal(packet.Data, out hasSps, out hasIdr);
            // 收到新 SPS/PPS 后若尚未收到关键帧，则关键帧前置条件已满足（SPS/PPS 本身不是图像帧）
            // 在等待关键帧期间丢弃孤立 P 帧并节流请求 IDR，避免非参考帧引发解码器 PPS 缺失报错。
            if (_h264WaitingKey && !hasIdr)
            {
                if (hasSps)
                {
                    // 纯参数集包：喂给解码器初始化参数即可，不计入失败/不出图统计
                    H264FrameDecoder.TryDecodeToDisplay(packet.Data, rotation, mirror, out _, out _, out _);
                }
                RequestVideoKeyFrameThrottled(now);
                return;
            }

            bool decodedOk = H264FrameDecoder.TryDecodeToDisplay(packet.Data, rotation, mirror, out decoded, out h264Err, out bool bufferedOnly);
            if (bufferedOnly)
            {
                // 解码器内部正常缓冲/参考帧重组尚未产出，不算解码失败，不请求关键帧也不 flush
                return;
            }
            if (!decodedOk)
            {
                _h264NoOutputStreak++;
                // 仅在确实收到图像包但未出图时记录/累计；等待参考帧补齐属于正常流程
                LogThrottled(ref _lastDecodeErrLogTick, $"视频帧解码失败(H264): {h264Err}");
                if (hasIdr) _h264WaitingKey = true; // 本次 IDR 未解出图像，仍需下一关键帧

                if (_h264NoOutputStreak >= 3 || hasIdr)
                {
                    needKey = true;
                    if (now - _lastH264DecodedTickMs > 1500 && now - _lastH264ResetTickMs > 2000)
                    {
                        H264FrameDecoder.Reset();
                        _h264WaitingKey = true;
                        _lastH264ResetTickMs = now;
                        _h264NoOutputStreak = 0;
                    }
                }
                if (needKey) RequestVideoKeyFrameThrottled(now);
                return;
            }
            _h264NoOutputStreak = 0;
            _h264WaitingKey = false;
            _lastH264DecodedTickMs = now;
        }
        else
        {
            bool decodedOk = JpegFrameDecoder.TryDecodeToDisplay(packet.Data, rotation, mirror, out decoded, out mjErr);
            if (!decodedOk)
            {
                LogThrottled(ref _lastDecodeErrLogTick, $"视频帧解码失败(MJPEG): {mjErr}");
                return;
            }
        }

        lock (_previewLock)
        {
            _previewBgra = decoded.Bgra32;
            _previewWidth = decoded.Width;
            _previewHeight = decoded.Height;
            _previewVersion++;
        }

        // ---- Windows 11 Media Foundation 虚拟摄像头：转换为 1280x720 NV12 并广播给媒体源 DLL ----
        Nv12FrameServer? frameServer = _nv12Server;
        if (Settings.VirtualCameraEnabled && frameServer is { IsRunning: true } && frameServer.ClientCount > 0 && _mfVcam is { IsRunning: true })
        {
            long nowTick = Environment.TickCount64;
            if (nowTick - Interlocked.Read(ref _lastNv12PublishTick) >= 15)
            {
                Interlocked.Exchange(ref _lastNv12PublishTick, nowTick);
                try
                {
                    byte[] nv12 = Nv12FrameConverter.FitBgra32(decoded.Bgra32, decoded.Width, decoded.Height);
                    frameServer.Publish(nv12);
                }
                catch (Exception ex)
                {
                    LogThrottled(ref _lastVcamErrLogTick, $"Windows 11 虚拟摄像头 NV12 转换/广播失败: {ex.Message}");
                }
            }
        }

        SoftcamVirtualCamera? vcam = _vcam;
        if (Settings.VirtualCameraEnabled && vcam != null && VcamLibLoaded)
        {
            try
            {
                if (!vcam.IsOpen || vcam.SourceWidth != decoded.Width || vcam.SourceHeight != decoded.Height)
                {
                    bool wasOpen = vcam.IsOpen;
                    string oldDesc = vcam.OutputDescription;
                    if (!vcam.Open(decoded.Width, decoded.Height))
                    {
                        lock (_vcamSync)
                        {
                            _vcamError = vcam.LastError;
                        }

                        LogThrottled(ref _lastVcamErrLogTick, $"打开 softcam 虚拟摄像头失败: {vcam.LastError}");
                        return;
                    }

                    // 旋转/分辨率变化导致输出尺寸改变时，需要重新创建 softcam 实例
                    AppLog.Info(wasOpen
                        ? $"softcam 虚拟摄像头输出尺寸切换: {oldDesc} -> {vcam.OutputDescription}"
                        : $"softcam 虚拟摄像头已开启: {vcam.OutputDescription}");
                }

                // 只有 DirectShow 消费者真正连着时才打包并送帧。
                // 没有消费者（例如只用 Windows 11 的 MF 虚拟摄像头）时跳过每帧 BGRA→RGB24 转换与共享内存拷贝，
                // 否则会白白吃掉大量 CPU；softcam 仍保持 Open，消费者随时可以连接。
                if (vcam.IsConnected)
                {
                    if (vcam.SendFrame(decoded.Bgra32, decoded.Width, decoded.Height))
                    {
                        Interlocked.Increment(ref _vcamFramesSent);
                    }
                    else
                    {
                        lock (_vcamSync)
                        {
                            _vcamError = vcam.LastError;
                        }

                        LogThrottled(ref _lastVcamErrLogTick, $"softcam 送帧失败: {vcam.LastError}");
                    }
                }
            }
            catch (Exception ex)
            {
                lock (_vcamSync)
                {
                    _vcamError = ex.Message;
                }

                LogThrottled(ref _lastVcamErrLogTick, $"softcam 送帧异常: {ex.Message}");
            }
        }
    }

    private void RequestVideoKeyFrameThrottled(long nowTickMs)
    {
        if (nowTickMs - Interlocked.Read(ref _lastKeyFrameReqTickMs) < 800) return;
        Interlocked.Exchange(ref _lastKeyFrameReqTickMs, nowTickMs);
        foreach (Session s in GetActiveSessions())
        {
            if (!s.IsClosed) s.SendRequestKeyFrame();
        }
    }

    private void PostWork(Action work)
    {
        _workChannel.Writer.TryWrite(work);
    }

    private async Task WorkLoopAsync(CancellationToken ct)
    {
        try
        {
            await foreach (Action work in _workChannel.Reader.ReadAllAsync(ct).ConfigureAwait(false))
            {
                try
                {
                    work();
                }
                catch (Exception ex)
                {
                    AppLog.Error("后台任务执行异常", ex);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // 正常退出
        }
    }

    private static void LogThrottled(ref long lastTick, string message)
    {
        long now = Environment.TickCount64;
        long last = Volatile.Read(ref lastTick);
        if (now - last < 2000 || Interlocked.CompareExchange(ref lastTick, now, last) != last)
        {
            return;
        }

        AppLog.Warn(message);
    }

    private void RaiseStateChanged()
    {
        try
        {
            StateChanged?.Invoke();
        }
        catch (Exception ex)
        {
            AppLog.Warn($"StateChanged 订阅者异常: {ex.Message}");
        }
    }

    private void RaiseDevicesChanged()
    {
        try
        {
            DevicesChanged?.Invoke();
        }
        catch (Exception ex)
        {
            AppLog.Warn($"DevicesChanged 订阅者异常: {ex.Message}");
        }
    }

}

public sealed record ConnectionLinkStatus(string Link, string ShortName, bool Active, bool IsPrimary, double RttMs, string Endpoint);

using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Settings;

namespace PhoneBridge.Core.Session;

/// <summary>
/// 监听方 TCP 服务端（默认 0.0.0.0:47811）。按物理链路支持多条并行会话（wifi / usb）；
/// accept 循环 + HELLO/PIN 握手。同一链路新连接会替换旧会话，不同链路互不阻塞。
/// 握手流程：读 HELLO → 版本校验 → PIN 校验（同连接最多 MaxPinAttempts 次）→ HELLO_ACK{ok:true} → ACTIVE。
/// </summary>
public sealed class PhoneBridgeServer : IDisposable
{
    private readonly object _gate = new();
    private readonly ServerOptions _options;
    private TcpListener? _listener;
    private CancellationTokenSource? _cts;
    private Task? _acceptTask;
    private readonly Dictionary<string, Session> _sessions = new(StringComparer.OrdinalIgnoreCase);
    private int _boundPort;
    private int _running;
    private long _totalConnections;
    private long _rejectedPin;
    private long _rejectedBusy;

    public PhoneBridgeServer(ServerOptions? options = null)
    {
        _options = options ?? new ServerOptions();
        if (string.IsNullOrEmpty(_options.ServerId))
        {
            _options.ServerId = IdentityStore.GetOrCreateServerId();
        }
    }

    public ServerOptions Options => _options;

    /// <summary>
    /// 由宿主（Windows / Linux 桌面端）注入本机蓝牙 4.2–5.4 能力信息，供 HELLO_ACK 回传；
    /// 未注入时回退为 4.2 基线，不破坏旧客户端。
    /// </summary>
    public static Func<BluetoothInfo?>? LocalBluetoothInfoProvider { get; set; }

    public bool IsRunning => Volatile.Read(ref _running) == 1;

    /// <summary>配置的监听端口。</summary>
    public int Port => _options.Port;

    /// <summary>实际绑定端口（配置为 0 时由系统分配）。</summary>
    public int BoundPort => Volatile.Read(ref _boundPort);

    /// <summary>兼容旧调用：优先返回 Wi-Fi 会话，否则返回任意一条活跃会话。</summary>
    public Session? ActiveSession
    {
        get
        {
            lock (_gate)
            {
                foreach (var kv in _sessions)
                {
                    if (!kv.Value.IsClosed && kv.Key == LinkKinds.Wifi) return kv.Value;
                }

                foreach (var kv in _sessions)
                {
                    if (!kv.Value.IsClosed) return kv.Value;
                }

                return null;
            }
        }
    }

    /// <summary>当前全部活跃链路会话（最多 wifi / usb / bt 三条）。</summary>
    public IReadOnlyList<Session> Sessions
    {
        get
        {
            lock (_gate)
            {
                return _sessions.Values.Where(s => !s.IsClosed).ToArray();
            }
        }
    }

    public bool HasActiveSession => ActiveSession != null;

    public long TotalConnections => Interlocked.Read(ref _totalConnections);
    public long RejectedPinCount => Interlocked.Read(ref _rejectedPin);
    public long RejectedBusyCount => Interlocked.Read(ref _rejectedBusy);

    public event Action<Session>? SessionStarted;
    public event Action<Session, string>? SessionEnded;
    public event Action? StateChanged;

    /// <summary>新链路 Run() 前的状态同步来源（返回当前主会话以继承其通道开关/配置）。</summary>
    public Func<Session, Session?>? SyncSourceProvider { get; set; }

    public Task StartAsync()
    {
        if (Interlocked.Exchange(ref _running, 1) != 0)
        {
            return Task.CompletedTask;
        }

        var listener = new TcpListener(IPAddress.Any, _options.Port);
        try
        {
            listener.Start(32);
        }
        catch
        {
            Interlocked.Exchange(ref _running, 0);
            listener.Stop();
            throw;
        }

        _listener = listener;
        Volatile.Write(ref _boundPort, ((IPEndPoint)listener.LocalEndpoint).Port);
        _cts = new CancellationTokenSource();
        _acceptTask = Task.Run(() => AcceptLoopAsync(listener, _cts.Token));
        AppLog.Info($"TCP 服务端启动，监听 0.0.0.0:{BoundPort}");
        StateChanged?.Invoke();
        return Task.CompletedTask;
    }

    public async Task StopAsync()
    {
        if (Interlocked.Exchange(ref _running, 0) == 0)
        {
            return;
        }

        CancellationTokenSource? cts;
        TcpListener? listener;
        Session[] active;
        lock (_gate)
        {
            cts = _cts;
            _cts = null;
            listener = _listener;
            _listener = null;
            active = _sessions.Values.ToArray();
            _sessions.Clear();
        }

        try
        {
            cts?.Cancel();
        }
        catch
        {
            // ignore
        }

        try
        {
            listener?.Stop();
        }
        catch
        {
            // ignore
        }

        foreach (Session s in active)
        {
            try
            {
                await s.CloseAsync("server_stopped", sendBye: true).ConfigureAwait(false);
            }
            catch
            {
                // ignore
            }
        }

        if (_acceptTask != null)
        {
            try
            {
                await _acceptTask.WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false);
            }
            catch
            {
                // ignore
            }

            _acceptTask = null;
        }

        cts?.Dispose();
        AppLog.Info("TCP 服务端已停止");
        StateChanged?.Invoke();
    }

    /// <summary>主动断开全部链路会话。</summary>
    public async Task DisconnectAsync(string reason = "user_disconnect")
    {
        foreach (Session s in Sessions)
        {
            await s.CloseAsync(reason, sendBye: true, byeReason: reason).ConfigureAwait(false);
        }
    }

    private async Task AcceptLoopAsync(TcpListener listener, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (SocketException ex)
            {
                if (ct.IsCancellationRequested)
                {
                    break;
                }

                AppLog.Warn($"accept 失败: {ex.Message}");
                try
                {
                    await Task.Delay(100, ct).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    break;
                }

                continue;
            }

            _ = Task.Run(() => HandleClientAsync(client, ct));
        }
    }

    private Task HandleClientAsync(TcpClient client, CancellationToken serverCt)
    {
        string remote = "unknown";
        try
        {
            remote = client.Client.RemoteEndPoint?.ToString() ?? "unknown";
            client.NoDelay = true;
            // 大接收缓冲：USB2.0 adb reverse / 高速 Wi-Fi 下避免 TCP 接收窗口成为吞吐瓶颈
            client.ReceiveBufferSize = 2 * 1024 * 1024;
            client.SendBufferSize = 512 * 1024;
        }
        catch
        {
            // ignore
        }

        // 64KB 缓冲流：把 24 字节帧头与负载的读取合并为批量 socket 读，减少 syscall。
        // 读写必须使用各自独立的 BufferedStream：单个 BufferedStream 在读缓冲非空时禁止写入
        // （握手后一发送 STREAM_STATE 就抛异常 → send_failed → 无限重连，1.2.16 连接问题的根因）。
        return HandleStreamAsync(new DuplexBufferedStream(client.GetStream(), 64 * 1024), remote, serverCt, client: client);
    }

    /// <summary>接入一条任意全双工字节流（蓝牙 RFCOMM 等），复用同一套 HELLO/PIN 握手与多会话管理。</summary>
    public async Task HandleStreamAsync(Stream stream, string remote, CancellationToken serverCt,
        string? forcedLink = null, TcpClient? client = null)
    {
        try
        {
            Interlocked.Increment(ref _totalConnections);
            int attempts = 0;

            while (!serverCt.IsCancellationRequested)
            {
                Frame? frame;
                try
                {
                    frame = await ReadWithTimeoutAsync(stream, _options.HandshakeTimeout, serverCt).ConfigureAwait(false);
                }
                catch (ProtocolException pe)
                {
                    AppLog.Warn($"握手帧协议错误 ({remote}): {pe.Message}");
                    if (pe.Code == "version_unsupported")
                    {
                        await TrySendErrorAsync(stream, "version_unsupported", "协议版本不支持").ConfigureAwait(false);
                    }

                    CloseStream(client, stream);
                    return;
                }
                catch (OperationCanceledException)
                {
                    CloseStream(client, stream);
                    return;
                }
                catch (Exception ex)
                {
                    AppLog.Debug($"握手读取结束 ({remote}): {ex.Message}");
                    CloseStream(client, stream);
                    return;
                }

                if (frame == null)
                {
                    CloseStream(client, stream);
                    return;
                }

                if (frame.Type != MessageTypes.Hello || frame.Channel != Channels.Control)
                {
                    AppLog.Warn($"握手阶段收到非 HELLO 帧 (type=0x{frame.Type:X2}) 来自 {remote}");
                    await TrySendErrorAsync(stream, "protocol_error", "握手阶段只接受 HELLO").ConfigureAwait(false);
                    CloseStream(client, stream);
                    return;
                }

                HelloMessage? hello;
                try
                {
                    hello = ProtocolJson.Deserialize<HelloMessage>(frame.Payload);
                }
                catch (JsonException)
                {
                    hello = null;
                }

                if (hello == null)
                {
                    await SendAckAsync(stream, new HelloAckMessage { Ok = false, Code = "rejected", Message = "HELLO 负载无效" }).ConfigureAwait(false);
                    CloseStream(client, stream);
                    return;
                }

                if (hello.Protocol != ProtocolConstants.ProtocolVersion)
                {
                    AppLog.Warn($"拒绝 {remote} 的握手: version_unsupported (protocol={hello.Protocol})");
                    await SendAckAsync(stream, new HelloAckMessage { Ok = false, Code = "version_unsupported", Message = "协议版本不支持" }).ConfigureAwait(false);
                    CloseStream(client, stream);
                    return;
                }

                // 识别链路：优先 forcedLink（蓝牙 RFCOMM 等外部明确传入）；TCP 下 HELLO.link 与远端地址交叉校验，
                // 防止非 USB 地址误报 usb 把真正的 USB 主会话挤掉（link_replaced）。
                string endpointLink = InferLinkFromEndPoint(remote);
                string declaredLink = string.IsNullOrWhiteSpace(hello.Link) ? endpointLink : LinkKinds.Normalize(hello.Link);
                string link = forcedLink
                    ?? (declaredLink == LinkKinds.Usb && endpointLink != LinkKinds.Usb ? endpointLink : declaredLink);

                string expectedPin = _options.Pin ?? string.Empty;
                if (expectedPin.Length > 0)
                {
                    string provided = hello.Pin ?? string.Empty;
                    string? failCode = null;
                    string? failMessage = null;
                    if (provided.Length == 0)
                    {
                        failCode = "pin_required";
                        failMessage = "需要 PIN";
                    }
                    else if (!string.Equals(provided, expectedPin, StringComparison.Ordinal))
                    {
                        failCode = "pin_invalid";
                        failMessage = "PIN 不正确";
                    }

                    if (failCode != null)
                    {
                        attempts++;
                        Interlocked.Increment(ref _rejectedPin);
                        AppLog.Warn($"PIN 校验失败 ({remote}): {failCode} 第 {attempts}/{_options.MaxPinAttempts} 次");
                        await SendAckAsync(stream, new HelloAckMessage { Ok = false, Code = failCode, Message = failMessage }).ConfigureAwait(false);
                        if (attempts >= _options.MaxPinAttempts)
                        {
                            AppLog.Warn($"PIN 重试超过 {_options.MaxPinAttempts} 次，断开 {remote}");
                            CloseStream(client, stream);
                            return;
                        }

                        continue;
                    }
                }

                // 校验通过：同链路替换旧会话，不同链路并行共存
                Session session;
                Session? replaced;
                lock (_gate)
                {
                    _sessions.TryGetValue(link, out replaced);
                    session = new Session(client, stream, isDialer: false, _options, Guid.NewGuid().ToString(), DateTimeOffset.UtcNow, remote)
                    {
                        Link = link,
                        // 仅蓝牙链路启用 Opus 压缩，且必须双方都声明支持
                        OpusAudioEnabled = hello.Capabilities.OpusAudio && link == LinkKinds.Bt,
                    };
                    session.ApplyRemoteHello(hello);
                    session.Link = link; // 始终以服务端识别出的物理链路为准

                    // 必须在放入 _sessions 并替换旧会话“之前”继承当前通道开关/配置：
                    // 1) 防止 OnSessionClosed 把尚未同步的默认全 off 槽位当成状态源；
                    // 2) 保证 SessionStarted 里 _session 切换后槽位已是真实状态，Run() 也不会广播默认全 off。
                    Session? inheritedFrom = null;
                    try { inheritedFrom = SyncSourceProvider?.Invoke(session); }
                    catch (Exception ex) { AppLog.Warn($"SyncSourceProvider 异常: {ex.Message}"); }
                    if (inheritedFrom == null || ReferenceEquals(inheritedFrom, session) || inheritedFrom.IsClosed)
                    {
                        inheritedFrom = _sessions.Values
                            .Where(s => !ReferenceEquals(s, session) && !s.IsClosed)
                            .OrderByDescending(s => LinkPriority(s.Link))
                            .FirstOrDefault();
                    }
                    inheritedFrom ??= replaced;
                    if (inheritedFrom != null && !ReferenceEquals(inheritedFrom, session) && !inheritedFrom.IsClosed)
                    {
                        session.SyncChannelSlotsFrom(inheritedFrom);
                        AppLog.Info($"新链路 {link} 会话已继承现有会话 {inheritedFrom.Link} 的通道开关/配置");
                    }

                    _sessions[link] = session;
                }

                if (replaced != null && !replaced.IsClosed)
                {
                    AppLog.Info($"链路 {link} 新连接接入，替换旧会话 {replaced.SessionShortId}");
                    try
                    {
                        await replaced.CloseAsync("link_replaced", sendBye: true, byeReason: "link_replaced").ConfigureAwait(false);
                    }
                    catch
                    {
                        // ignore
                    }
                }

                var ack = new HelloAckMessage
                {
                    Protocol = ProtocolConstants.ProtocolVersion,
                    Ok = true,
                    ServerId = _options.ServerId,
                    Name = _options.ServerName,
                    SessionId = session.SessionId,
                    PinRequired = expectedPin.Length > 0,
                    ServerTimeMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                    Config = _options.BuildConfigSet(),
                    Link = link,
                    OpusAudio = session.OpusAudioEnabled,
                    Bluetooth = link == LinkKinds.Bt
                        ? (LocalBluetoothInfoProvider?.Invoke() ?? BluetoothInfo.ForLink(null, null))
                        : null,
                };

                try
                {
                    await session.WriteHandshakeJsonAsync(MessageTypes.HelloAck, ProtocolJson.SerializeToUtf8Bytes(ack)).ConfigureAwait(false);
                }
                catch (Exception ex)
                {
                    AppLog.Warn($"发送 HELLO_ACK 失败 ({remote}): {ex.Message}");
                    lock (_gate)
                    {
                        if (_sessions.TryGetValue(link, out Session? cur) && ReferenceEquals(cur, session))
                        {
                            _sessions.Remove(link);
                        }
                    }

                    await session.CloseAsync("handshake_send_failed", sendBye: false).ConfigureAwait(false);
                    CloseStream(client, stream);
                    return;
                }

                string btNegotiation = string.Empty;
                if (link == LinkKinds.Bt)
                {
                    string peerSpec = hello.Bluetooth?.Spec ?? "4.2(旧端默认)";
                    string localSpec = ack.Bluetooth?.Spec ?? "4.2";
                    btNegotiation = $"，蓝牙规格 本机 {localSpec} / 对端 {peerSpec}（基线 4.2，SPP RFCOMM）";
                }
                AppLog.Info($"握手成功: {hello.Name}（{hello.DeviceId}）来自 {remote}，链路 {link}，会话 {session.SessionShortId}{btNegotiation}");
                session.Closed += OnSessionClosed;
                try
                {
                    // 先完成状态继承并挂接事件订阅，再 Run() 启动发送/接收循环，杜绝事件漏挂与默认 off 抢跑
                    SessionStarted?.Invoke(session);
                }
                catch (Exception ex)
                {
                    AppLog.Error("SessionStarted 处理异常", ex);
                }

                session.Run();
                StateChanged?.Invoke();
                // 会话仍在运行：HandleStreamAsync 必须等到它真正结束才返回。
                // 蓝牙 RFCOMM 的 OnConnectionReceived 在 await 返回后会立刻释放 stream/socket：
                // 以前 Run() 后直接 return → 握手刚成功几十毫秒流就被释放（connection_lost 闪断）。
                await session.WaitForClosedAsync().ConfigureAwait(false);
                return;
            }
        }
        catch (Exception ex)
        {
            AppLog.Error($"处理客户端连接异常 ({remote})", ex);
            CloseStream(client, stream);
        }
    }

    private void OnSessionClosed(Session session, string reason)
    {
        bool wasActive = false;
        lock (_gate)
        {
            if (_sessions.TryGetValue(session.Link, out Session? cur) && ReferenceEquals(cur, session))
            {
                _sessions.Remove(session.Link);
                wasActive = true;
            }
        }

        if (wasActive)
        {
            AppLog.Info($"链路 {session.Link} 会话已结束: {session.RemoteName}，原因={reason}");
            try
            {
                SessionEnded?.Invoke(session, reason);
            }
            catch (Exception ex)
            {
                AppLog.Error("SessionEnded 处理异常", ex);
            }

            StateChanged?.Invoke();
        }
    }

    private static int LinkPriority(string? link) => LinkKinds.Normalize(link) switch
    {
        LinkKinds.Usb => 3,
        LinkKinds.Wifi => 2,
        LinkKinds.Bt => 1,
        _ => 0,
    };

    private static string InferLinkFromEndPoint(string remote)
    {
        string host = remote;
        int bracket = host.LastIndexOf(']');
        if (bracket >= 0 && bracket + 1 < host.Length && host[bracket + 1] == ':')
        {
            host = host.Substring(0, bracket + 1);
        }
        else
        {
            int colon = host.LastIndexOf(':');
            if (colon > 0 && host.IndexOf(':') == colon) host = host.Substring(0, colon);
        }

        host = host.Trim('[', ']');
        if (IPAddress.TryParse(host, out IPAddress? ip) && IPAddress.IsLoopback(ip))
        {
            return LinkKinds.Usb;
        }
        if (ip != null)
        {
            byte[] b = ip.GetAddressBytes();
            // Android USB 网络共享默认 192.168.42.0/24，Windows ICS 默认 192.168.137.0/24
            if (b[0] == 192 && b[1] == 168 && (b[2] == 42 || b[2] == 137)) return LinkKinds.Usb;
        }

        return LinkKinds.Wifi;
    }

    private static async Task<Frame?> ReadWithTimeoutAsync(Stream stream, TimeSpan timeout, CancellationToken outer)
    {
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(outer);
        linked.CancelAfter(timeout);
        try
        {
            return await FrameCodec.ReadFrameAsync(stream, linked.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (!outer.IsCancellationRequested)
        {
            throw new TimeoutException("握手超时");
        }
    }

    private static async Task SendAckAsync(Stream stream, HelloAckMessage ack)
    {
        try
        {
            var frame = new Frame
            {
                Type = MessageTypes.HelloAck,
                Channel = Channels.Control,
                Flags = FrameFlags.Json,
                Seq = 0,
                Timestamp = 0,
                Payload = ProtocolJson.SerializeToUtf8Bytes(ack),
            };
            await FrameCodec.WriteFrameAsync(stream, frame).ConfigureAwait(false);
        }
        catch
        {
            // 对端可能已断开
        }
    }

    private static async Task TrySendErrorAsync(Stream stream, string code, string message)
    {
        try
        {
            var frame = new Frame
            {
                Type = MessageTypes.Error,
                Channel = Channels.Control,
                Flags = FrameFlags.Json,
                Seq = 0,
                Timestamp = 0,
                Payload = ProtocolJson.SerializeToUtf8Bytes(new ErrorMessage { Code = code, Message = message }),
            };
            await FrameCodec.WriteFrameAsync(stream, frame).ConfigureAwait(false);
        }
        catch
        {
            // ignore
        }
    }

    private static void CloseStream(TcpClient? client, Stream stream)
    {
        if (client != null)
        {
            try
            {
                // 优雅关闭发送方向并短暂排空接收缓冲：
                // 若直接关闭仍有未读的入站数据，Windows 会发送 RST，可能丢掉刚写出的 HELLO_ACK / ERROR 帧。
                client.Client.Shutdown(SocketShutdown.Send);
                var drain = new byte[512];
                long deadline = Environment.TickCount64 + 150;
                while (Environment.TickCount64 < deadline && client.Client.Poll(2000, SelectMode.SelectRead))
                {
                    if (client.Client.Receive(drain) <= 0)
                    {
                        break;
                    }
                }
            }
            catch
            {
                // ignore
            }

            try
            {
                client.Dispose();
            }
            catch
            {
                // ignore
            }
        }
        else
        {
            try { stream.Dispose(); } catch { }
        }
    }

    public void Dispose()
    {
        try
        {
            StopAsync().Wait(TimeSpan.FromSeconds(3));
        }
        catch
        {
            // ignore
        }
    }
}

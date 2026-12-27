using System.Net;
using System.Net.Sockets;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;

namespace PhoneBridge.Core.Discovery;

/// <summary>局域网内发现到的监听端。</summary>
public sealed class DiscoveredListener
{
    public string ServerId { get; init; } = string.Empty;
    public string Name { get; init; } = string.Empty;
    public string Ip { get; init; } = string.Empty;
    public int TcpPort { get; init; }
    public bool PinRequired { get; init; }
    public string ListenerRole { get; init; } = "android";
    public string AppVersion { get; init; } = string.Empty;
    public DateTimeOffset LastSeen { get; init; }
}

/// <summary>
/// 发现客户端（PC 作为 dialer 时扫描局域网监听端）：
/// 每 1.5s 向广播地址发 probe，接收 announce，按 serverId 去重，6s 过期。
/// 优先绑定 UDP 47810（ReuseAddress）以接收广播 announce；失败则退回临时端口（仍可收单播应答）。
/// </summary>
public sealed class DiscoveryClient : IDisposable
{
    private readonly int _port;
    private readonly string _localDeviceId;
    private readonly TimeSpan _probeInterval;
    private readonly TimeSpan _expiry;
    private readonly HashSet<string> _excludeServerIds = new();
    private readonly object _sync = new();
    private readonly Dictionary<string, DiscoveredListener> _devices = new();
    private Socket? _socket;
    private CancellationTokenSource? _cts;
    private Task? _probeTask;
    private Task? _receiveTask;
    private Task? _expireTask;
    private int _running;

    public DiscoveryClient(int port = ProtocolConstants.DiscoveryUdpPort, string localDeviceId = "windows", TimeSpan? probeInterval = null, TimeSpan? expiry = null)
    {
        _port = port;
        _localDeviceId = localDeviceId;
        _probeInterval = probeInterval ?? TimeSpan.FromSeconds(1.5);
        _expiry = expiry ?? TimeSpan.FromSeconds(6);
    }

    public bool IsRunning => Volatile.Read(ref _running) == 1;
    public int BoundPort { get; private set; }

    public event Action? DevicesChanged;

    public IReadOnlyList<DiscoveredListener> Devices
    {
        get
        {
            lock (_sync)
            {
                return _devices.Values.OrderByDescending(d => d.LastSeen).ToList();
            }
        }
    }

    public void AddExclusion(string serverId)
    {
        if (!string.IsNullOrEmpty(serverId))
        {
            lock (_sync)
            {
                _excludeServerIds.Add(serverId);
            }
        }
    }

    public Task StartAsync()
    {
        if (Interlocked.Exchange(ref _running, 1) != 0)
        {
            return Task.CompletedTask;
        }

        var socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
        try
        {
            socket.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            socket.EnableBroadcast = true;
            try
            {
                socket.Bind(new IPEndPoint(IPAddress.Any, _port));
            }
            catch (SocketException)
            {
                // 47810 被独占时退回临时端口，仍可接收对 probe 的单播应答
                socket.Bind(new IPEndPoint(IPAddress.Any, 0));
            }

            BoundPort = ((IPEndPoint)socket.LocalEndPoint!).Port;
            socket.ReceiveBufferSize = 64 * 1024;
        }
        catch
        {
            socket.Dispose();
            Interlocked.Exchange(ref _running, 0);
            throw;
        }

        _socket = socket;
        _cts = new CancellationTokenSource();
        _probeTask = Task.Run(() => ProbeLoopAsync(socket, _cts.Token));
        _receiveTask = Task.Run(() => ReceiveLoopAsync(socket, _cts.Token));
        _expireTask = Task.Run(() => ExpireLoopAsync(_cts.Token));
        AppLog.Info($"发现客户端已启动，本地端口 {BoundPort}，每 {_probeInterval.TotalSeconds:0.#}s 发送 probe");
        return Task.CompletedTask;
    }

    public async Task StopAsync()
    {
        if (Interlocked.Exchange(ref _running, 0) == 0)
        {
            return;
        }

        CancellationTokenSource? cts = _cts;
        _cts = null;
        Socket? socket = _socket;
        _socket = null;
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
            socket?.Close();
        }
        catch
        {
            // ignore
        }

        foreach (Task? task in new[] { _probeTask, _receiveTask, _expireTask })
        {
            if (task == null) continue;
            try
            {
                await task.WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false);
            }
            catch
            {
                // ignore
            }
        }

        _probeTask = null;
        _receiveTask = null;
        _expireTask = null;
        cts?.Dispose();
        AppLog.Info("发现客户端已停止");
    }

    private async Task ProbeLoopAsync(Socket socket, CancellationToken ct)
    {
        byte[] payload = ProtocolJson.SerializeToUtf8Bytes(DiscoveryProtocol.CreateProbe("windows", _localDeviceId));
        while (!ct.IsCancellationRequested)
        {
            foreach (IPAddress address in Net.LocalNetwork.GetBroadcastAddresses())
            {
                try
                {
                    await socket.SendToAsync(payload.AsMemory(), SocketFlags.None, new IPEndPoint(address, _port), ct).ConfigureAwait(false);
                }
                catch (Exception ex) when (ex is SocketException or ObjectDisposedException)
                {
                    if (ct.IsCancellationRequested) break;
                }
            }

            try
            {
                await Task.Delay(_probeInterval, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    private async Task ReceiveLoopAsync(Socket socket, CancellationToken ct)
    {
        var buffer = new byte[4096];
        EndPoint anyRemote = new IPEndPoint(IPAddress.Any, 0);
        while (!ct.IsCancellationRequested)
        {
            SocketReceiveFromResult result;
            try
            {
                result = await socket.ReceiveFromAsync(buffer.AsMemory(), SocketFlags.None, anyRemote, ct).ConfigureAwait(false);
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
                if (ct.IsCancellationRequested) break;
                AppLog.Debug($"发现客户端接收失败: {ex.Message}");
                try
                {
                    await Task.Delay(50, ct).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    break;
                }

                continue;
            }

            if (result.ReceivedBytes <= 0)
            {
                continue;
            }

            if (!DiscoveryProtocol.TryParseAnnounce(buffer.AsSpan(0, result.ReceivedBytes), out DiscoveryAnnounce announce))
            {
                continue;
            }

            string sourceIp = ((IPEndPoint)result.RemoteEndPoint).Address.ToString();
            string ip = string.IsNullOrEmpty(announce.Ip) ? sourceIp : announce.Ip;
            var listener = new DiscoveredListener
            {
                ServerId = announce.ServerId,
                Name = string.IsNullOrWhiteSpace(announce.Name) ? announce.ServerId : announce.Name,
                Ip = ip,
                TcpPort = announce.TcpPort,
                PinRequired = announce.PinRequired,
                ListenerRole = announce.ListenerRole,
                AppVersion = announce.AppVersion ?? string.Empty,
                LastSeen = DateTimeOffset.UtcNow,
            };

            bool changed = false;
            lock (_sync)
            {
                if (_excludeServerIds.Contains(listener.ServerId))
                {
                    continue;
                }

                if (!_devices.TryGetValue(listener.ServerId, out var existing) ||
                    existing.Ip != listener.Ip || existing.TcpPort != listener.TcpPort ||
                    existing.Name != listener.Name || existing.PinRequired != listener.PinRequired ||
                    existing.ListenerRole != listener.ListenerRole)
                {
                    changed = true;
                }

                _devices[listener.ServerId] = listener;
            }

            if (changed)
            {
                AppLog.Info($"发现监听端: {listener.Name} @ {listener.Ip}:{listener.TcpPort}（{listener.ListenerRole}，PIN {(listener.PinRequired ? "需要" : "不需要")}）");
                RaiseDevicesChanged();
            }
        }
    }

    private async Task ExpireLoopAsync(CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested)
            {
                await Task.Delay(1000, ct).ConfigureAwait(false);
                DateTimeOffset cutoff = DateTimeOffset.UtcNow - _expiry;
                bool removed = false;
                lock (_sync)
                {
                    var expired = _devices.Where(kv => kv.Value.LastSeen < cutoff).Select(kv => kv.Key).ToList();
                    foreach (string key in expired)
                    {
                        _devices.Remove(key);
                        removed = true;
                    }
                }

                if (removed)
                {
                    RaiseDevicesChanged();
                }
            }
        }
        catch (OperationCanceledException)
        {
        }
    }

    private void RaiseDevicesChanged()
    {
        try
        {
            DevicesChanged?.Invoke();
        }
        catch
        {
            // ignore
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

        _cts?.Dispose();
    }
}

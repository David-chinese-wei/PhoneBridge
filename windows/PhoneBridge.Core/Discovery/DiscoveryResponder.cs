using System.Net;
using System.Net.Sockets;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;

namespace PhoneBridge.Core.Discovery;

/// <summary>最近发起探测的设备。</summary>
public sealed class DiscoveredDevice
{
    public string DeviceId { get; init; } = string.Empty;
    public string Role { get; init; } = string.Empty;
    public string Ip { get; init; } = string.Empty;
    public DateTimeOffset LastSeen { get; init; }
}

/// <summary>
/// 发现响应器（UDP 47810，ReuseAddress）：
/// - 收到 probe JSON → 单播回 announce JSON；
/// - 每 2 秒向 255.255.255.255:47810（及各网卡子网广播地址）广播 announce；
/// - 记录最近 probe 的设备（供“发现的手机”列表）。
/// </summary>
public sealed class DiscoveryResponder : IDisposable
{
    private readonly int _port;
    private readonly Func<DiscoveryAnnounce?> _announceFactory;
    private readonly TimeSpan _broadcastInterval;
    private readonly object _sync = new();
    private readonly Dictionary<string, DiscoveredDevice> _devices = new();
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private Socket? _socket;
    private CancellationTokenSource? _cts;
    private Task? _receiveTask;
    private Task? _broadcastTask;
    private int _running;
    private long _probeCount;
    private long _announceSentCount;

    public DiscoveryResponder(Func<DiscoveryAnnounce?> announceFactory, int port = ProtocolConstants.DiscoveryUdpPort, TimeSpan? broadcastInterval = null)
    {
        _announceFactory = announceFactory ?? throw new ArgumentNullException(nameof(announceFactory));
        _port = port;
        _broadcastInterval = broadcastInterval ?? TimeSpan.FromSeconds(2);
    }

    public bool IsRunning => Volatile.Read(ref _running) == 1;
    public int Port => _port;
    public int BoundPort { get; private set; }
    public long ProbeCount => Interlocked.Read(ref _probeCount);
    public long AnnounceSentCount => Interlocked.Read(ref _announceSentCount);

    public event Action? DevicesChanged;

    public IReadOnlyList<DiscoveredDevice> GetRecentDevices(TimeSpan? maxAge = null)
    {
        TimeSpan window = maxAge ?? TimeSpan.FromSeconds(60);
        DateTimeOffset cutoff = DateTimeOffset.UtcNow - window;
        lock (_sync)
        {
            PruneLocked(cutoff);
            return _devices.Values.OrderByDescending(d => d.LastSeen).ToList();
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
            socket.Bind(new IPEndPoint(IPAddress.Any, _port));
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
        _receiveTask = Task.Run(() => ReceiveLoopAsync(socket, _cts.Token));
        _broadcastTask = Task.Run(() => BroadcastLoopAsync(socket, _cts.Token));
        AppLog.Info($"UDP 发现响应器已启动，监听 0.0.0.0:{BoundPort}（广播每 {_broadcastInterval.TotalSeconds:0.#}s）");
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

        foreach (Task? task in new[] { _receiveTask, _broadcastTask })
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

        _receiveTask = null;
        _broadcastTask = null;
        cts?.Dispose();
        AppLog.Info("UDP 发现响应器已停止");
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
                if (ct.IsCancellationRequested)
                {
                    break;
                }

                AppLog.Debug($"发现响应器接收失败: {ex.Message}");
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

            if (!DiscoveryProtocol.TryParseProbe(buffer.AsSpan(0, result.ReceivedBytes), out DiscoveryProbe probe))
            {
                continue;
            }

            Interlocked.Increment(ref _probeCount);
            var remote = (IPEndPoint)result.RemoteEndPoint;
            RecordProbe(probe, remote.Address.ToString());

            DiscoveryAnnounce? announce = null;
            try
            {
                announce = _announceFactory();
            }
            catch (Exception ex)
            {
                AppLog.Warn($"生成 announce 失败: {ex.Message}");
            }

            if (announce == null)
            {
                continue;
            }

            try
            {
                byte[] payload = ProtocolJson.SerializeToUtf8Bytes(announce);
                await SendToAsync(socket, payload, result.RemoteEndPoint, ct).ConfigureAwait(false);
                AppLog.Debug($"已单播 announce 到 {result.RemoteEndPoint}（probe 来自 {probe.Role}/{probe.DeviceId}）");
            }
            catch (Exception ex)
            {
                AppLog.Debug($"单播 announce 失败 ({result.RemoteEndPoint}): {ex.Message}");
            }
        }
    }

    private async Task BroadcastLoopAsync(Socket socket, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                DiscoveryAnnounce? announce = _announceFactory();
                if (announce != null)
                {
                    byte[] payload = ProtocolJson.SerializeToUtf8Bytes(announce);
                    foreach (IPAddress address in Net.LocalNetwork.GetBroadcastAddresses())
                    {
                        try
                        {
                            await SendToAsync(socket, payload, new IPEndPoint(address, _port), ct).ConfigureAwait(false);
                        }
                        catch (Exception ex) when (ex is SocketException or ObjectDisposedException)
                        {
                            if (ct.IsCancellationRequested) break;
                        }
                    }

                    Interlocked.Increment(ref _announceSentCount);
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                if (ct.IsCancellationRequested) break;
                AppLog.Debug($"广播 announce 异常: {ex.Message}");
            }

            try
            {
                await Task.Delay(_broadcastInterval, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    private async Task SendToAsync(Socket socket, byte[] payload, EndPoint remote, CancellationToken ct)
    {
        await _sendLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await socket.SendToAsync(payload.AsMemory(), SocketFlags.None, remote, ct).ConfigureAwait(false);
        }
        finally
        {
            _sendLock.Release();
        }
    }

    private void RecordProbe(DiscoveryProbe probe, string ip)
    {
        string key = string.IsNullOrEmpty(probe.DeviceId) ? "ip:" + ip : probe.DeviceId!;
        bool changed = false;
        lock (_sync)
        {
            var now = DateTimeOffset.UtcNow;
            if (!_devices.TryGetValue(key, out var existing) || existing.Ip != ip || existing.Role != (probe.Role ?? string.Empty))
            {
                changed = true;
            }

            _devices[key] = new DiscoveredDevice
            {
                DeviceId = probe.DeviceId ?? string.Empty,
                Role = probe.Role ?? string.Empty,
                Ip = ip,
                LastSeen = now,
            };
            PruneLocked(now - TimeSpan.FromSeconds(120));
        }

        if (changed)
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
    }

    private void PruneLocked(DateTimeOffset cutoff)
    {
        var expired = _devices.Where(kv => kv.Value.LastSeen < cutoff).Select(kv => kv.Key).ToList();
        foreach (string key in expired)
        {
            _devices.Remove(key);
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

        _sendLock.Dispose();
        _cts?.Dispose();
    }
}

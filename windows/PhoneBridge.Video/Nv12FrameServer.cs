using System.Net;
using System.Net.Sockets;
using System.Threading.Channels;

namespace PhoneBridge.Video;

/// <summary>
/// 本地帧服务：监听 127.0.0.1:47812，把 PhoneBridge 解码后的画面以 PBF1 帧广播给
/// Windows 11 虚拟摄像头媒体源 DLL（每个 FrameServer 媒体源实例一条连接）。
/// 客户端过慢时只保留最新一帧（丢弃旧帧），不会阻塞手机视频管线。
/// </summary>
public sealed class Nv12FrameServer : IDisposable
{
    private sealed class ClientConnection
    {
        public TcpClient Tcp = null!;
        public NetworkStream Stream = null!;
        public Channel<byte[]> Queue = null!;
    }

    private readonly object _lock = new();
    private readonly List<ClientConnection> _clients = new();
    private TcpListener? _listener;
    private CancellationTokenSource? _cts;
    private Task? _acceptTask;
    private long _framesPublished;
    private long _framesSent;

    public bool IsRunning { get; private set; }

    public string LastError { get; private set; } = string.Empty;

    public int ClientCount
    {
        get
        {
            lock (_lock)
            {
                return _clients.Count;
            }
        }
    }

    public long FramesPublished => Interlocked.Read(ref _framesPublished);

    public long FramesSent => Interlocked.Read(ref _framesSent);

    /// <summary>有媒体源连接/断开（可能在后台线程触发）。</summary>
    public event Action? ClientsChanged;

    public bool Start()
    {
        if (IsRunning)
        {
            return true;
        }

        try
        {
            var listener = new TcpListener(IPAddress.Loopback, Nv12FrameProtocol.Port);
            listener.Start(8);
            _listener = listener;
            _cts = new CancellationTokenSource();
            IsRunning = true;
            LastError = string.Empty;
            _acceptTask = Task.Run(() => AcceptLoopAsync(listener, _cts.Token));
            return true;
        }
        catch (Exception ex)
        {
            LastError = $"无法监听 127.0.0.1:{Nv12FrameProtocol.Port}：{ex.Message}";
            try
            {
                _listener?.Stop();
            }
            catch
            {
                // ignore
            }

            _listener = null;
            _cts?.Dispose();
            _cts = null;
            IsRunning = false;
            return false;
        }
    }

    public void Stop()
    {
        if (!IsRunning && _listener == null)
        {
            return;
        }

        IsRunning = false;
        try
        {
            _cts?.Cancel();
        }
        catch
        {
            // ignore
        }

        try
        {
            _listener?.Stop();
        }
        catch
        {
            // ignore
        }

        ClientConnection[] snapshot;
        lock (_lock)
        {
            snapshot = _clients.ToArray();
            _clients.Clear();
        }

        foreach (ClientConnection c in snapshot)
        {
            try
            {
                c.Queue.Writer.TryComplete();
                c.Tcp.Close();
            }
            catch
            {
                // ignore
            }
        }

        try
        {
            _acceptTask?.Wait(1000);
        }
        catch
        {
            // ignore
        }

        _acceptTask = null;
        _listener = null;
        try
        {
            _cts?.Dispose();
        }
        catch
        {
            // ignore
        }

        _cts = null;
    }

    /// <summary>广播一帧 1280x720 NV12（长度必须为 FrameBytes）。没有客户端时直接丢弃。</summary>
    public void Publish(ReadOnlySpan<byte> nv12)
    {
        if (!IsRunning || nv12.Length < Nv12FrameProtocol.FrameBytes)
        {
            return;
        }

        ClientConnection[] snapshot;
        lock (_lock)
        {
            if (_clients.Count == 0)
            {
                return;
            }

            snapshot = _clients.ToArray();
        }

        byte[] packet = Nv12FrameProtocol.BuildPacket(nv12);
        Interlocked.Increment(ref _framesPublished);
        foreach (ClientConnection c in snapshot)
        {
            c.Queue.Writer.TryWrite(packet);
        }
    }

    private async Task AcceptLoopAsync(TcpListener listener, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            TcpClient tcp;
            try
            {
                tcp = await listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (Exception ex)
            {
                if (!ct.IsCancellationRequested)
                {
                    LastError = $"接受帧客户端失败：{ex.Message}";
                }

                break;
            }

            var conn = new ClientConnection
            {
                Tcp = tcp,
                Stream = tcp.GetStream(),
                Queue = Channel.CreateBounded<byte[]>(new BoundedChannelOptions(1)
                {
                    FullMode = BoundedChannelFullMode.DropOldest,
                    SingleReader = true,
                    SingleWriter = true,
                }),
            };

            try
            {
                tcp.NoDelay = true;
            }
            catch
            {
                // ignore
            }

            lock (_lock)
            {
                _clients.Add(conn);
            }

            _ = Task.Run(() => WriterLoopAsync(conn, ct), CancellationToken.None);
            RaiseClientsChanged();
        }
    }

    private async Task WriterLoopAsync(ClientConnection conn, CancellationToken ct)
    {
        try
        {
            ChannelReader<byte[]> reader = conn.Queue.Reader;
            while (await reader.WaitToReadAsync(ct).ConfigureAwait(false))
            {
                while (reader.TryRead(out byte[]? packet))
                {
                    await conn.Stream.WriteAsync(packet.AsMemory(), ct).ConfigureAwait(false);
                    Interlocked.Increment(ref _framesSent);
                }
            }
        }
        catch
        {
            // 客户端断开或服务停止
        }
        finally
        {
            RemoveClient(conn);
        }
    }

    private void RemoveClient(ClientConnection conn)
    {
        bool removed;
        lock (_lock)
        {
            removed = _clients.Remove(conn);
        }

        try
        {
            conn.Queue.Writer.TryComplete();
            conn.Tcp.Close();
        }
        catch
        {
            // ignore
        }

        if (removed)
        {
            RaiseClientsChanged();
        }
    }

    private void RaiseClientsChanged()
    {
        try
        {
            ClientsChanged?.Invoke();
        }
        catch
        {
            // ignore
        }
    }

    public void Dispose()
    {
        Stop();
    }
}

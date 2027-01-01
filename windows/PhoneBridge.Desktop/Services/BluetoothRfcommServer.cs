using System.IO;
using System.Runtime.InteropServices.WindowsRuntime;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Net;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Session;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Networking.Sockets;

namespace PhoneBridge.Desktop.Services;

/// <summary>读写分离的双向流（WinRT StreamSocket 的 InputStream / OutputStream → .NET Stream）。</summary>
internal sealed class DuplexStream : Stream
{
    private readonly Stream _read;
    private readonly Stream _write;

    public DuplexStream(Stream read, Stream write)
    {
        _read = read;
        _write = write;
    }

    public override bool CanRead => true;
    public override bool CanSeek => false;
    public override bool CanWrite => true;
    public override long Length => throw new NotSupportedException();
    public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
    public override void Flush() => _write.Flush();
    public override Task FlushAsync(CancellationToken ct) => _write.FlushAsync(ct);
    public override int Read(byte[] buffer, int offset, int count) => _read.Read(buffer, offset, count);
    public override Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken ct) => _read.ReadAsync(buffer, offset, count, ct);
    public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default) => _read.ReadAsync(buffer, ct);
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();
    public override void Write(byte[] buffer, int offset, int count) => _write.Write(buffer, offset, count);
    public override Task WriteAsync(byte[] buffer, int offset, int count, CancellationToken ct) => _write.WriteAsync(buffer, offset, count, ct);
    public override ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken ct = default) => _write.WriteAsync(buffer, ct);

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            try { _read.Dispose(); } catch { }
            try { _write.Dispose(); } catch { }
        }
        base.Dispose(disposing);
    }
}

/// <summary>
/// 蓝牙 RFCOMM 链路服务端：同时注册 PhoneBridge 自定义 UUID 与标准 SPP UUID 两套 SDP 服务，
/// 兼容 Android 6.0 等老蓝牙栈的 SDP 查询；接受手机连接后把流交给 PhoneBridgeServer 复用同一套握手与多链路调度。
/// </summary>
public sealed class BluetoothRfcommServer : IDisposable
{
    public static readonly Guid ServiceUuid = new("a4f8e1b0-7c2d-4e35-9a10-6b5c0d8e2f41");
    public static readonly Guid SppCompatUuid = new("00001101-0000-1000-8000-00805f9b34fb");

    private sealed class ServiceHost
    {
        public Guid Uuid;
        public string Label = string.Empty;
        public RfcommServiceProvider? Provider;
        public StreamSocketListener? Listener;
    }

    private readonly List<ServiceHost> _hosts = new();
    private bool _disposed;

    public bool IsRunning { get; private set; }
    public string StatusText { get; private set; } = "未启动";
    public string LastError { get; private set; } = string.Empty;
    /// <summary>本机蓝牙适配器 MAC（AA:BB:CC:DD:EE:FF），用于写入二维码供手机蓝牙直连；未启动/无适配器为空。</summary>
    public string LocalAddress { get; private set; } = string.Empty;
    /// <summary>本机蓝牙适配器名称（写入二维码 btn 参数，仅展示用）。</summary>
    public string LocalName { get; private set; } = string.Empty;
    /// <summary>本机蓝牙控制器规范（4.2 最低基线，目标设备常见 5.4）。</summary>
    public BluetoothInfo LocalInfo { get; private set; } = new();
    /// <summary>启动/失败/停止后触发，通知界面刷新配对二维码（含新拿到的蓝牙地址）。</summary>
    public event Action? StatusChanged;

    private static BluetoothInfo BuildLocalInfo(BluetoothAdapter adapter)
    {
        // WinRT 投影在不同 Windows SDK / .NET 版本上不一定暴露 HCI 版本属性；
        // 能读到就上报真实版本，读不到则保守声明 4.2 兼容基线（不虚报、不破坏旧客户端）。
        string spec = "4.2";
        try
        {
            var majorProp = adapter.GetType().GetProperty("BluetoothMajorVersion");
            var minorProp = adapter.GetType().GetProperty("BluetoothMinorVersion");
            if (majorProp != null && minorProp != null)
            {
                uint major = Convert.ToUInt32(majorProp.GetValue(adapter));
                uint minor = Convert.ToUInt32(minorProp.GetValue(adapter));
                if (major >= 4 && major <= 9) spec = $"{major}.{minor}";
            }
        }
        catch
        {
            // 保持 4.2 基线
        }
        return new BluetoothInfo
        {
            MinSpec = "4.2",
            Spec = spec,
            Transport = "br-edr",
            Profile = "spp",
            Uuid = ServiceUuid.ToString(),
            // BT 4.2 老栈保守单帧上限；5.x 同样按基线协商，避免 4.2 对端分片异常
            MaxFrameBytes = 1013,
            Encrypted = true,
        };
    }

    /// <summary>收到蓝牙连接：(stream, remoteEndPoint, forcedLink)。</summary>
    public Func<Stream, string, string, Task>? OnConnection;

    public async Task<bool> StartAsync()
    {
        try
        {
            BluetoothAdapter? adapter = await BluetoothAdapter.GetDefaultAsync();
            if (adapter == null)
            {
                throw new InvalidOperationException("未检测到电脑蓝牙适配器（请确认已开启蓝牙或使用带蓝牙的主机）");
            }

            LocalInfo = BuildLocalInfo(adapter);
            try
            {
                LocalAddress = LocalNetwork.FormatBluetoothAddress(adapter.BluetoothAddress);
            }
            catch
            {
                LocalAddress = string.Empty;
            }
            try
            {
                // BluetoothAdapter 没有公开 Name，Windows 经典蓝牙对外广播名通常就是计算机名
                LocalName = Environment.MachineName;
            }
            catch
            {
                LocalName = string.Empty;
            }
            PhoneBridgeServer.LocalBluetoothInfoProvider = () => LocalInfo;

            var specs = new[]
            {
                (Uuid: ServiceUuid, Label: "PhoneBridge 自定义服务"),
                (Uuid: SppCompatUuid, Label: "SPP 兼容服务"),
            };

            int started = 0;
            var errors = new List<string>();
            foreach (var spec in specs)
            {
                try
                {
                    var host = new ServiceHost { Uuid = spec.Uuid, Label = spec.Label };
                    await BindHostAsync(host).ConfigureAwait(false);
                    _hosts.Add(host);
                    started++;
                    AppLog.Info($"蓝牙 RFCOMM 已注册 {spec.Label}: {spec.Uuid}");
                }
                catch (Exception ex)
                {
                    errors.Add($"{spec.Label}：{ex.Message}");
                    AppLog.Warn($"蓝牙 RFCOMM 注册失败 {spec.Label}: {ex.Message}");
                }
            }

            if (started == 0)
            {
                throw new InvalidOperationException(string.Join("；", errors));
            }

            IsRunning = true;
            LastError = errors.Count > 0 ? string.Join("；", errors) : string.Empty;
            StatusText = errors.Count == 0
                ? $"蓝牙 RFCOMM 已就绪（本机 BT {LocalInfo.Spec}，兼容 4.2+ · 自定义 + SPP SDP 已注册）"
                : $"蓝牙 RFCOMM 部分就绪（BT {LocalInfo.Spec}，{started}/2 服务）：{LastError}";
            AppLog.Info(StatusText);
            try { StatusChanged?.Invoke(); } catch { }
            return true;
        }
        catch (Exception ex)
        {
            IsRunning = false;
            LastError = ex.Message;
            StatusText = $"蓝牙 RFCOMM 启动失败：{ex.Message}（请确认电脑蓝牙已开启、受 Windows 蓝牙设置支持）";
            AppLog.Warn(StatusText);
            try { StatusChanged?.Invoke(); } catch { }
            Dispose();
            return false;
        }
    }

    private async Task BindHostAsync(ServiceHost host)
    {
        RfcommServiceProvider provider = await RfcommServiceProvider.CreateAsync(
            RfcommServiceId.FromUuid(host.Uuid));
        host.Provider = provider;
        string serviceName = provider.ServiceId.AsString();

        Exception? lastBindError = null;
        var levels = new[]
        {
            SocketProtectionLevel.BluetoothEncryptionWithAuthentication,
            SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication,
        };

        foreach (SocketProtectionLevel level in levels)
        {
            // 关键：BindServiceNameAsync 失败后 listener 可能处于半绑定状态，
            // 必须丢弃旧 listener 并新建，否则回退绑定会直接抛“已绑定/无效句柄”。
            StreamSocketListener listener = new StreamSocketListener();
            listener.ConnectionReceived += OnConnectionReceived;
            try
            {
                await listener.BindServiceNameAsync(serviceName, level);
                host.Listener = listener;
                try
                {
                    provider.StartAdvertising(listener, true);
                }
                catch (Exception)
                {
                    // 部分适配器不支持 radioDiscoverable 重载，退回普通广播
                    provider.StartAdvertising(listener);
                }
                return;
            }
            catch (Exception ex)
            {
                lastBindError = ex;
                listener.ConnectionReceived -= OnConnectionReceived;
                try { listener.Dispose(); } catch { }
            }
        }

        try { provider.StopAdvertising(); } catch { }
        throw lastBindError ?? new InvalidOperationException("RFCOMM 服务绑定失败");
    }

    private async void OnConnectionReceived(StreamSocketListener sender, StreamSocketListenerConnectionReceivedEventArgs args)
    {
        StreamSocket socket = args.Socket;
        Stream? stream = null;
        try
        {
            string remote = "bt:" + (socket.Information.RemoteAddress?.ToString() ?? "unknown");
            stream = new DuplexStream(
                socket.InputStream.AsStreamForRead(),
                socket.OutputStream.AsStreamForWrite());
            AppLog.Info($"蓝牙 RFCOMM 接入: {remote}");
            Func<Stream, string, string, Task>? handler = OnConnection;
            if (handler != null)
            {
                await handler(stream, remote, LinkKinds.Bt).ConfigureAwait(false);
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"蓝牙连接处理失败: {ex.Message}");
        }
        finally
        {
            // 异常或没有处理器时释放底层 RFCOMM 套接字，避免蓝牙通道泄漏后无法再次连接
            try { stream?.Dispose(); } catch { }
            try { socket.Dispose(); } catch { }
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        IsRunning = false;
        foreach (ServiceHost host in _hosts)
        {
            if (host.Provider != null)
            {
                try { host.Provider.StopAdvertising(); } catch { }
            }
            if (host.Listener != null)
            {
                try { host.Listener.ConnectionReceived -= OnConnectionReceived; } catch { }
                try { host.Listener.Dispose(); } catch { }
                host.Listener = null;
            }
            host.Provider = null;
        }
        _hosts.Clear();
    }
}

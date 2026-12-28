using System.IO;
using System.Runtime.InteropServices.WindowsRuntime;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Session;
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
/// 蓝牙 RFCOMM 链路服务端：注册 SDP 服务（UUID 与 Android 端一致），
/// 接受手机蓝牙连接后把流交给 PhoneBridgeServer 复用同一套 HELLO/PIN 握手与多链路调度。
/// </summary>
public sealed class BluetoothRfcommServer : IDisposable
{
    public static readonly Guid ServiceUuid = new("a4f8e1b0-7c2d-4e35-9a10-6b5c0d8e2f41");

    private RfcommServiceProvider? _provider;
    private StreamSocketListener? _listener;
    private bool _disposed;

    public bool IsRunning { get; private set; }
    public string StatusText { get; private set; } = "未启动";
    public string LastError { get; private set; } = string.Empty;

    /// <summary>收到蓝牙连接：(stream, remoteEndPoint, forcedLink)。</summary>
    public Func<Stream, string, string, Task>? OnConnection;

    public async Task<bool> StartAsync()
    {
        try
        {
            _provider = await RfcommServiceProvider.CreateAsync(RfcommServiceId.FromUuid(ServiceUuid));
            _listener = new StreamSocketListener();
            _listener.ConnectionReceived += OnConnectionReceived;
            try
            {
                // 优先要求配对加密，避免未配对设备半路接入导致握手失败
                await _listener.BindServiceNameAsync(
                    _provider.ServiceId.AsString(),
                    SocketProtectionLevel.BluetoothEncryptionWithAuthentication);
            }
            catch (Exception)
            {
                // 部分旧适配器/系统不支持认证保护，回退到允许空认证
                await _listener.BindServiceNameAsync(
                    _provider.ServiceId.AsString(),
                    SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication);
            }
            _provider.StartAdvertising(_listener);
            IsRunning = true;
            LastError = string.Empty;
            StatusText = "蓝牙 RFCOMM 已就绪（SDP 已注册，等待手机连接）";
            AppLog.Info(StatusText);
            return true;
        }
        catch (Exception ex)
        {
            IsRunning = false;
            LastError = ex.Message;
            StatusText = $"蓝牙 RFCOMM 启动失败：{ex.Message}";
            AppLog.Warn(StatusText);
            Dispose();
            return false;
        }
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
                await handler(stream, remote, LinkKinds.Bt);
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
        if (_provider != null)
        {
            try { _provider.StopAdvertising(); } catch { }
        }

        if (_listener != null)
        {
            try { _listener.ConnectionReceived -= OnConnectionReceived; } catch { }
            try { _listener.Dispose(); } catch { }
            _listener = null;
        }

        _provider = null;
    }
}

using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Session;

namespace PhoneBridge.Linux.Services;

/// <summary>
/// Linux BlueZ RFCOMM 服务端（蓝牙 4.2–5.4 兼容，SPP / BR-EDR）。
/// 直接使用 AF_BLUETOOTH + BTPROTO_RFCOMM 原生 socket 监听指定 RFCOMM 通道，
/// 并通过 sdptool / BlueZ D-Bus 尽力注册 SPP 与自定义 UUID 的 SDP 服务记录。
/// Android 6.0 的 createRfcommSocketToServiceRecord / createInsecureRfcommSocketToServiceRecord /
/// 反射通道连接均可对接；本服务会把本机控制器版本通过 PhoneBridgeServer.LocalBluetoothInfoProvider
/// 上报给 HELLO_ACK，用于双端蓝牙能力协商。
/// </summary>
public sealed class LinuxBluetoothRfcommServer : IDisposable
{
    public static readonly Guid ServiceUuid = new("a4f8e1b0-7c2d-4e35-9a10-6b5c0d8e2f41");
    public static readonly Guid SppUuid = new("00001101-0000-1000-8000-00805f9b34fb");

    private const int AF_BLUETOOTH = 31;
    private const int SOCK_STREAM = 1;
    private const int BTPROTO_RFCOMM = 3;

    private readonly Func<Stream, string, string, Task> _handler;
    private readonly object _gate = new();
    private int _listenFd = -1;
    private int _channel = -1;
    private CancellationTokenSource? _cts;
    private Thread? _acceptThread;
    private bool _disposed;

    public bool IsRunning { get; private set; }
    public int Channel => _channel;
    public string StatusText { get; private set; } = "蓝牙 RFCOMM 未启动";
    public string LastError { get; private set; } = string.Empty;
    public string LocalSpec { get; private set; } = "4.2";
    public bool SdpRegistered { get; private set; }

    public LinuxBluetoothRfcommServer(Func<Stream, string, string, Task> handler)
    {
        _handler = handler;
    }

    /// <summary>读取本机蓝牙控制器规范版本（如 4.2 / 5.0 / 5.4），失败回退兼容性基线 4.2。</summary>
    public static string DetectLocalSpec()
    {
        string[] commands = { "hciconfig -a", "bluetoothctl show" };
        foreach (string cmd in commands)
        {
            try
            {
                string output = RunCommand("sh", "-c \"" + cmd + " 2>/dev/null\"", 2500);
                var m = Regex.Match(output, @"(?:HCI Version|Version):\s*(\d+\.\d+)", RegexOptions.IgnoreCase);
                if (m.Success && Version.TryParse(m.Groups[1].Value, out _))
                {
                    return m.Groups[1].Value;
                }
            }
            catch { }
        }
        return "4.2";
    }

    public void Start()
    {
        lock (_gate)
        {
            if (IsRunning || _disposed) return;
            LocalSpec = DetectLocalSpec();
            PhoneBridgeServer.LocalBluetoothInfoProvider = () => new BluetoothInfo
            {
                MinSpec = "4.2",
                Spec = LocalSpec,
                Transport = "br-edr",
                Profile = "spp",
                Uuid = ServiceUuid.ToString(),
                MaxFrameBytes = 1013,
            };

            int[] channels = { 12, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 14, 15, 16, 17, 18, 19, 20 };
            int fd = -1;
            int chosen = -1;
            string lastErr = "";
            foreach (int ch in channels)
            {
                int candidate = socket(AF_BLUETOOTH, SOCK_STREAM, BTPROTO_RFCOMM);
                if (candidate < 0)
                {
                    lastErr = $"socket(AF_BLUETOOTH, RFCOMM) 失败 errno={Marshal.GetLastWin32Error()}";
                    break;
                }
                var addr = new SockAddrRc { Family = AF_BLUETOOTH, Channel = (byte)ch };
                if (bind(candidate, ref addr, (uint)Marshal.SizeOf<SockAddrRc>()) == 0
                    && listen(candidate, 4) == 0)
                {
                    fd = candidate;
                    chosen = ch;
                    break;
                }
                lastErr = $"RFCOMM 通道 {ch} 绑定失败 errno={Marshal.GetLastWin32Error()}";
                close(candidate);
            }

            if (fd < 0)
            {
                LastError = lastErr.Length > 0 ? lastErr : "无法创建 RFCOMM 监听通道";
                StatusText = "蓝牙 RFCOMM 启动失败：" + LastError;
                AppLog.Warn(StatusText);
                return;
            }

            _listenFd = fd;
            _channel = chosen;
            SdpRegistered = TryRegisterSdp(chosen, out string sdpNote);
            LastError = SdpRegistered ? "" : sdpNote;
            IsRunning = true;
            StatusText = SdpRegistered
                ? $"蓝牙 RFCOMM 已就绪（通道 {chosen}，SDP 已注册，蓝牙 {LocalSpec}，兼容 4.2+）"
                : $"蓝牙 RFCOMM 部分就绪（通道 {chosen}，蓝牙 {LocalSpec}；SDP：{sdpNote}）";
            AppLog.Info(StatusText);

            _cts = new CancellationTokenSource();
            _acceptThread = new Thread(AcceptLoop) { IsBackground = true, Name = "pb-linux-rfcomm" };
            _acceptThread.Start();
        }
    }

    /// <summary>尽力向 BlueZ 注册 SPP + 自定义 UUID 的 SDP 服务记录；失败不阻断通道直连。</summary>
    private static bool TryRegisterSdp(int channel, out string note)
    {
        var notes = new List<string>();
        bool ok = false;
        try
        {
            string out1 = RunCommand("sdptool", $"add --channel={channel} SP", 3000);
            if (!out1.Contains("Failed", StringComparison.OrdinalIgnoreCase)
                && !out1.Contains("not found", StringComparison.OrdinalIgnoreCase))
            {
                ok = true;
                notes.Add("SPP 已注册");
            }
            else notes.Add("sdptool 不可用");
        }
        catch (Exception ex) { notes.Add("sdptool 异常：" + ex.Message); }

        // 部分 BlueZ 版本允许通过 D-Bus ProfileManager1 注册自定义 UUID（失败不影响 SPP）
        try
        {
            string dbus = "dbus-send --system --print-reply --dest=org.bluez " +
                          "/org/bluez org.bluez.ProfileManager1.RegisterProfile " +
                          "string:org.phonebridge.spp " +
                          $"string:{ServiceUuid} " +
                          $"dict:string:variant:Channel,uint8:{channel},RequireAuthentication,boolean:false,AutoConnect,boolean:false";
            string out2 = RunCommand("sh", "-c \"" + dbus.Replace("\"", "\\\"") + " 2>/dev/null\"", 3000);
            if (out2.Contains("method return", StringComparison.OrdinalIgnoreCase))
            {
                ok = true;
                notes.Add("自定义 UUID 已注册");
            }
        }
        catch { }

        note = ok ? string.Join("，", notes)
                  : "未注册 SDP（可在手机端用反射通道 " + channel + " 连接，或安装 bluez-tools）";
        return ok;
    }

    private static string RunCommand(string file, string args, int timeoutMs)
    {
        using var p = new Process
        {
            StartInfo = new ProcessStartInfo
            {
                FileName = file,
                Arguments = args,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                UseShellExecute = false,
                CreateNoWindow = true,
            },
        };
        p.Start();
        string stdout = p.StandardOutput.ReadToEnd();
        if (!p.WaitForExit(timeoutMs))
        {
            try { p.Kill(); } catch { }
        }
        return stdout;
    }

    private void AcceptLoop()
    {
        while (!_disposed && _cts is { IsCancellationRequested: false })
        {
            int client;
            try
            {
                client = accept(_listenFd, IntPtr.Zero, IntPtr.Zero);
            }
            catch (Exception ex)
            {
                if (!_disposed)
                {
                    LastError = "RFCOMM accept 异常：" + ex.Message;
                    AppLog.Warn(LastError);
                }
                break;
            }
            if (client < 0)
            {
                if (_disposed) break;
                int errno = Marshal.GetLastWin32Error();
                if (errno == 4) break; // EINTR
                LastError = $"RFCOMM accept 失败 errno={errno}";
                Thread.Sleep(300);
                continue;
            }

            byte[] remoteBytes = new byte[6];
            try
            {
                var rc = new SockAddrRc { Family = AF_BLUETOOTH };
                int len = Marshal.SizeOf<SockAddrRc>();
                if (getpeername(client, ref rc, ref len) >= 0)
                {
                    remoteBytes = new[] { rc.B0, rc.B1, rc.B2, rc.B3, rc.B4, rc.B5 };
                }
            }
            catch { }

            string mac = string.Join(":", remoteBytes.Select(b => b.ToString("X2")));
            var stream = new RfcommStream(client);
            _ = Task.Run(async () =>
            {
                try
                {
                    await _handler(stream, "bt:" + mac, LinkKinds.Bt).ConfigureAwait(false);
                }
                catch (Exception ex)
                {
                    AppLog.Warn("蓝牙 RFCOMM 会话处理失败：" + ex.Message);
                }
                finally
                {
                    stream.Dispose();
                }
            });
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        IsRunning = false;
        try { _cts?.Cancel(); } catch { }
        lock (_gate)
        {
            if (_listenFd >= 0)
            {
                try { close(_listenFd); } catch { }
                _listenFd = -1;
            }
        }
        try
        {
            RunCommand("sdptool", $"del --channel={_channel} SP", 2000);
        }
        catch { }
    }

    [StructLayout(LayoutKind.Sequential, Pack = 1)]
    private struct SockAddrRc
    {
        public ushort Family;
        public byte B0, B1, B2, B3, B4, B5;
        public byte Channel;
    }

    [DllImport("libc", SetLastError = true)] private static extern int socket(int domain, int type, int protocol);
    [DllImport("libc", SetLastError = true)] private static extern int bind(int fd, ref SockAddrRc addr, uint addrLen);
    [DllImport("libc", SetLastError = true)] private static extern int listen(int fd, int backlog);
    [DllImport("libc", SetLastError = true)] private static extern int accept(int fd, IntPtr addr, IntPtr addrLen);
    [DllImport("libc", SetLastError = true)] private static extern int getpeername(int fd, ref SockAddrRc addr, ref int addrLen);
    [DllImport("libc", SetLastError = true)] private static extern int close(int fd);
    [DllImport("libc", SetLastError = true)] private static extern int shutdown(int fd, int how);
    [DllImport("libc", SetLastError = true)] private static extern IntPtr read(int fd, IntPtr buf, UIntPtr count);
    [DllImport("libc", SetLastError = true)] private static extern IntPtr write(int fd, IntPtr buf, UIntPtr count);

    /// <summary>把原生 RFCOMM fd 包装为双向 Stream，供 Core 的 HELLO 握手与帧协议直接复用。</summary>
    private sealed class RfcommStream : Stream
    {
        private int _fd;
        public RfcommStream(int fd) => _fd = fd;

        public override bool CanRead => _fd >= 0;
        public override bool CanSeek => false;
        public override bool CanWrite => _fd >= 0;
        public override long Length => throw new NotSupportedException();
        public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
        public override void Flush() { }
        public override Task FlushAsync(CancellationToken ct) => Task.CompletedTask;
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();

        public override unsafe int Read(byte[] buffer, int offset, int count)
        {
            if (_fd < 0) return 0;
            fixed (byte* p = buffer)
            {
                IntPtr n = read(_fd, (IntPtr)(p + offset), (UIntPtr)count);
                if (n == IntPtr.Zero) return 0;
                long v = (long)n;
                if (v < 0)
                {
                    int err = Marshal.GetLastWin32Error();
                    if (err == 4) return 0; // EINTR
                    throw new IOException($"RFCOMM 读取失败 errno={err}");
                }
                return (int)v;
            }
        }

        public override unsafe void Write(byte[] buffer, int offset, int count)
        {
            if (_fd < 0) throw new IOException("RFCOMM 已关闭");
            fixed (byte* p = buffer)
            {
                int left = count;
                int off = offset;
                while (left > 0)
                {
                    IntPtr n = write(_fd, (IntPtr)(p + off), (UIntPtr)left);
                    long v = (long)n;
                    if (v < 0)
                    {
                        int err = Marshal.GetLastWin32Error();
                        if (err == 4) continue; // EINTR
                        throw new IOException($"RFCOMM 写入失败 errno={err}");
                    }
                    if (v == 0) throw new IOException("RFCOMM 写入返回 0");
                    off += (int)v;
                    left -= (int)v;
                }
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (_fd >= 0)
            {
                try { shutdown(_fd, 2); } catch { }
                try { close(_fd); } catch { }
                _fd = -1;
            }
            base.Dispose(disposing);
        }
    }
}

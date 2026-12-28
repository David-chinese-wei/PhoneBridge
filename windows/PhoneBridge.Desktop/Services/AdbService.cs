using System.Diagnostics;
using System.IO;
using System.Text;
using PhoneBridge.Core.Settings;

namespace PhoneBridge.Desktop.Services;

public enum AdbState
{
    NotFound,
    NoDevice,
    ForwardReady,
    Failed,
}

public sealed class AdbStatus
{
    public AdbState State { get; init; }
    public string AdbPath { get; init; } = string.Empty;
    public string Serial { get; init; } = string.Empty;
    public string Message { get; init; } = string.Empty;
    public string Detail { get; init; } = string.Empty;
}

/// <summary>
/// USB 连接辅助：每 2s 轮询 `adb devices`（隐藏窗口），
/// 检测到 device 状态设备后自动执行 `adb -s &lt;serial&gt; reverse tcp:47811 tcp:47811`。
/// adb 路径优先级：设置值 → PATH → %ANDROID_HOME%\platform-tools\adb.exe → %LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe → %ANDROID_SDK_ROOT%。
/// </summary>
public sealed class AdbService
{
    private readonly Func<AppSettings> _settingsProvider;
    private readonly object _sync = new();
    private bool _busy;
    private AdbStatus _status = new() { State = AdbState.NotFound, Message = "正在检测 adb…" };

    public AdbService(Func<AppSettings> settingsProvider)
    {
        _settingsProvider = settingsProvider;
    }

    public AdbStatus Status
    {
        get
        {
            lock (_sync)
            {
                return _status;
            }
        }
    }

    /// <summary>状态更新（在后台线程触发，UI 需切换回 Dispatcher）。</summary>
    public event Action? StatusChanged;

    public static string? ResolveAdbPath(string? configured)
    {
        // 优先使用安装包内置的官方 platform-tools\adb.exe（无需用户预装 Android SDK）
        try
        {
            string bundled = Path.Combine(AppContext.BaseDirectory, "platform-tools", "adb.exe");
            if (File.Exists(bundled)) return bundled;
        }
        catch
        {
            // ignore
        }

        if (!string.IsNullOrWhiteSpace(configured))
        {
            try
            {
                string p = configured.Trim().Trim('"');
                if (File.Exists(p) && p.EndsWith("adb.exe", StringComparison.OrdinalIgnoreCase))
                {
                    return p;
                }

                if (Directory.Exists(p))
                {
                    string cand = Path.Combine(p, "adb.exe");
                    if (File.Exists(cand))
                    {
                        return cand;
                    }
                }
            }
            catch
            {
                // 忽略非法路径，继续自动搜索
            }
        }

        string? pathEnv = Environment.GetEnvironmentVariable("PATH");
        if (!string.IsNullOrEmpty(pathEnv))
        {
            foreach (string dir in pathEnv.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
            {
                try
                {
                    string cand = Path.Combine(dir.Trim().Trim('"'), "adb.exe");
                    if (File.Exists(cand))
                    {
                        return cand;
                    }
                }
                catch
                {
                    // 忽略非法 PATH 项
                }
            }
        }

        string? androidHome = Environment.GetEnvironmentVariable("ANDROID_HOME");
        if (!string.IsNullOrWhiteSpace(androidHome))
        {
            try
            {
                string cand = Path.Combine(androidHome.Trim(), "platform-tools", "adb.exe");
                if (File.Exists(cand))
                {
                    return cand;
                }
            }
            catch
            {
                // ignore
            }
        }

        try
        {
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            string cand = Path.Combine(local, "Android", "Sdk", "platform-tools", "adb.exe");
            if (File.Exists(cand))
            {
                return cand;
            }
        }
        catch
        {
            // ignore
        }

        string? sdkRoot = Environment.GetEnvironmentVariable("ANDROID_SDK_ROOT");
        if (!string.IsNullOrWhiteSpace(sdkRoot))
        {
            try
            {
                string cand = Path.Combine(sdkRoot.Trim(), "platform-tools", "adb.exe");
                if (File.Exists(cand))
                {
                    return cand;
                }
            }
            catch
            {
                // ignore
            }
        }

        return null;
    }

    public async Task RefreshAsync(int port)
    {
        lock (_sync)
        {
            if (_busy) return;
            _busy = true;
        }

        try
        {
            AdbStatus status = await Task.Run(() => Poll(port)).ConfigureAwait(false);
            lock (_sync)
            {
                _status = status;
            }

            try
            {
                StatusChanged?.Invoke();
            }
            catch
            {
                // ignore
            }
        }
        catch (Exception ex)
        {
            lock (_sync)
            {
                _status = new AdbStatus { State = AdbState.Failed, Message = $"adb 检测失败：{ex.Message}" };
            }

            try
            {
                StatusChanged?.Invoke();
            }
            catch
            {
                // ignore
            }
        }
        finally
        {
            lock (_sync)
            {
                _busy = false;
            }
        }
    }

    private AdbStatus Poll(int port)
    {
        AppSettings settings = _settingsProvider();
        string? adb = ResolveAdbPath(settings.AdbPath);
        if (adb == null)
        {
            return new AdbStatus
            {
                State = AdbState.NotFound,
                Message = "未找到 adb",
                Detail = string.IsNullOrWhiteSpace(settings.AdbPath)
                    ? "已搜索设置值、PATH、%ANDROID_HOME%\\platform-tools、%LOCALAPPDATA%\\Android\\Sdk\\platform-tools；可在设置页填写 adb.exe 路径"
                    : $"设置的 adb 路径无效：{settings.AdbPath}",
            };
        }

        (int code, string stdout, string stderr) = RunAdb(adb, "devices", 4000);
        if (code != 0)
        {
            string err = string.IsNullOrWhiteSpace(stderr) ? stdout.Trim() : stderr.Trim();
            return new AdbStatus
            {
                State = AdbState.Failed,
                AdbPath = adb,
                Message = "adb devices 执行失败",
                Detail = $"{adb} · {Truncate(err, 180)}",
            };
        }

        string? serial = null;
        string stateNote = string.Empty;
        bool anyDeviceLine = false;
        foreach (string raw in stdout.Split('\n'))
        {
            string line = raw.Trim();
            if (line.Length == 0 ||
                line.StartsWith("List of devices", StringComparison.OrdinalIgnoreCase) ||
                line.StartsWith("*", StringComparison.Ordinal))
            {
                continue;
            }

            string[] parts = line.Split(new[] { '\t', ' ' }, StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length < 2)
            {
                continue;
            }

            anyDeviceLine = true;
            if (parts[1] == "device")
            {
                serial = parts[0];
                break;
            }

            stateNote = $"{parts[0]}（{parts[1]}）";
        }

        if (string.IsNullOrEmpty(serial))
        {
            return new AdbStatus
            {
                State = AdbState.NoDevice,
                AdbPath = adb,
                Message = "未检测到设备",
                Detail = anyDeviceLine
                    ? $"设备未就绪：{stateNote}（请在手机上允许 USB 调试）"
                    : $"{adb} · 未发现已连接的 Android 设备",
            };
        }

        (int rCode, string rOut, string rErr) = RunAdb(adb, $"-s {serial} reverse tcp:{port} tcp:{port}", 4000);
        string rErrTrim = rErr.Trim();
        if (rCode == 0 && string.IsNullOrEmpty(rErrTrim) && !rOut.Contains("error", StringComparison.OrdinalIgnoreCase))
        {
            return new AdbStatus
            {
                State = AdbState.ForwardReady,
                AdbPath = adb,
                Serial = serial,
                Message = $"已连接 {serial} · 转发就绪",
                Detail = $"{adb} · adb -s {serial} reverse tcp:{port} tcp:{port}",
            };
        }

        string reason = !string.IsNullOrEmpty(rErrTrim)
            ? rErrTrim
            : (!string.IsNullOrWhiteSpace(rOut) ? rOut.Trim() : $"退出码 {rCode}");
        return new AdbStatus
        {
            State = AdbState.Failed,
            AdbPath = adb,
            Serial = serial,
            Message = $"已连接 {serial} · 端口转发失败",
            Detail = $"adb -s {serial} reverse tcp:{port} tcp:{port} → {Truncate(reason, 180)}",
        };
    }

    /// <summary>隐藏窗口运行 adb（CreateNoWindow=true），带超时。</summary>
    private static (int ExitCode, string StdOut, string StdErr) RunAdb(string adbPath, string arguments, int timeoutMs)
    {
        var psi = new ProcessStartInfo
        {
            FileName = adbPath,
            Arguments = arguments,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8,
        };

        using Process process = Process.Start(psi) ?? throw new InvalidOperationException("无法启动 adb 进程");
        Task<string> outTask = process.StandardOutput.ReadToEndAsync();
        Task<string> errTask = process.StandardError.ReadToEndAsync();
        if (!process.WaitForExit(timeoutMs))
        {
            try
            {
                process.Kill(entireProcessTree: true);
            }
            catch
            {
                // ignore
            }

            return (-1, string.Empty, "adb 执行超时");
        }

        string stdout = outTask.GetAwaiter().GetResult();
        string stderr = errTask.GetAwaiter().GetResult();
        return (process.ExitCode, stdout, stderr);
    }

    private static string Truncate(string text, int maxLength)
    {
        if (string.IsNullOrEmpty(text)) return string.Empty;
        text = text.Replace("\r", " ").Replace("\n", " ").Trim();
        return text.Length <= maxLength ? text : text[..maxLength] + "…";
    }
}

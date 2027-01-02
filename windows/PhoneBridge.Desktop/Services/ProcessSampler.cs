using System.Diagnostics;

namespace PhoneBridge.Desktop.Services;

/// <summary>单个进程采样结果（全部为真实系统数据，不做任何估算/填充）。</summary>
public sealed class ProcessEntryDto
{
    public int Pid { get; init; }
    public string Name { get; init; } = string.Empty;
    public string App { get; init; } = string.Empty;
    public double Cpu { get; init; }
    public double MemMb { get; init; }
    public long StartedAt { get; init; }
    public string? Window { get; init; }
    public bool Protected { get; init; }
}

/// <summary>一次采样结果。</summary>
public sealed class ProcessSampleResult
{
    public List<ProcessEntryDto> Items { get; init; } = new();
    public int Total { get; init; }
    public string Sort { get; init; } = "cpu";
    public long SampledAtMs { get; init; }
}

/// <summary>
/// 进程采样器：CPU 占用按两次采样之间 TotalProcessorTime 增量 / (耗时 × 逻辑核心数) 计算，
/// 内存取 WorkingSet64，应用名取可执行文件的 ProductName/FileDescription；
/// 受保护的关键系统进程与自身进程不允许结束。
/// </summary>
public sealed class ProcessSampler
{
    private readonly object _lock = new();
    private readonly Dictionary<int, double> _lastCpuMs = new();
    private readonly Dictionary<string, string> _appNameCache = new(StringComparer.OrdinalIgnoreCase);
    private int _cpuCount = Math.Max(1, Environment.ProcessorCount);
    private DateTime _lastAt = DateTime.MinValue;

    /// <summary>关键系统进程（结束会导致系统不稳定/蓝屏），一律拒绝。</summary>
    private static readonly HashSet<string> ProtectedNames = new(StringComparer.OrdinalIgnoreCase)
    {
        "System", "Idle", "Registry", "Memory Compression", "Secure System",
        "smss", "csrss", "wininit", "winlogon", "services", "lsass", "lsm",
        "svchost", "dwm", "fontdrvhost", "sihost", "ctfmon", "taskhostw",
        "spoolsv", "audiodg", "conhost", "WUDFHost", "MsMpEng", "SecurityHealthService",
        "PhoneBridge", "explorer",
    };

    /// <summary>采样一次；sort = cpu | mem | name | pid，limit 为返回条数上限（1~300）。</summary>
    public ProcessSampleResult Sample(string? sort, int limit)
    {
        string s = string.IsNullOrWhiteSpace(sort) ? "cpu" : sort.Trim().ToLowerInvariant();
        int max = Math.Clamp(limit <= 0 ? 80 : limit, 1, 300);
        var items = new List<ProcessEntryDto>(256);
        int total;

        lock (_lock)
        {
            var now = DateTime.UtcNow;
            double dtMs = _lastAt == DateTime.MinValue ? 0 : (now - _lastAt).TotalMilliseconds;
            if (dtMs <= 40)
            {
                // 两次请求过于接近，补一个最小的采样窗口，保证 CPU 数值真实可用
                Thread.Sleep(120);
                now = DateTime.UtcNow;
                dtMs = _lastAt == DateTime.MinValue ? 0 : (now - _lastAt).TotalMilliseconds;
            }

            Process[] procs;
            try
            {
                procs = Process.GetProcesses();
            }
            catch (Exception)
            {
                return new ProcessSampleResult { SampledAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() };
            }

            total = procs.Length;
            var nextCpu = new Dictionary<int, double>(procs.Length);
            foreach (Process p in procs)
            {
                try
                {
                    double cpuMs = p.TotalProcessorTime.TotalMilliseconds;
                    nextCpu[p.Id] = cpuMs;

                    double cpu = 0;
                    bool baseline = _lastAt == DateTime.MinValue;
                    if (!baseline && dtMs > 40 && _lastCpuMs.TryGetValue(p.Id, out double prev) && cpuMs >= prev)
                    {
                        cpu = (cpuMs - prev) / (dtMs * _cpuCount) * 100.0;
                        if (cpu < 0) cpu = 0;
                        if (cpu > 100) cpu = 100;
                    }

                    string name = p.ProcessName;
                    string app = ResolveAppName(p, name);
                    long startedAt = 0;
                    try
                    {
                        startedAt = new DateTimeOffset(p.StartTime.ToUniversalTime()).ToUnixTimeSeconds();
                    }
                    catch (Exception)
                    {
                        // 受保护/已退出的进程取不到启动时间，如实留 0
                    }

                    string? window = null;
                    try
                    {
                        string t = p.MainWindowTitle;
                        if (!string.IsNullOrWhiteSpace(t)) window = t;
                    }
                    catch (Exception)
                    {
                        // 无窗口权限，忽略
                    }

                    items.Add(new ProcessEntryDto
                    {
                        Pid = p.Id,
                        Name = name,
                        App = app,
                        Cpu = Math.Round(cpu, 1),
                        MemMb = Math.Round(p.WorkingSet64 / 1048576.0, 1),
                        StartedAt = startedAt,
                        Window = window,
                        Protected = IsProtectedName(name) || p.Id == Environment.ProcessId,
                    });
                }
                catch (Exception)
                {
                    // 进程在枚举过程中退出或无访问权限，跳过
                }
                finally
                {
                    p.Dispose();
                }
            }

            _lastCpuMs.Clear();
            foreach (var kv in nextCpu) _lastCpuMs[kv.Key] = kv.Value;
            _lastAt = now;

            if (_lastCpuMs.Count > 4000)
            {
                // 极端情况下的内存保护：重新开始一轮基线
                _lastCpuMs.Clear();
                _lastAt = DateTime.MinValue;
            }
        }

        IEnumerable<ProcessEntryDto> ordered = s switch
        {
            "mem" => items.OrderByDescending(x => x.MemMb),
            "name" => items.OrderBy(x => x.App, StringComparer.CurrentCultureIgnoreCase).ThenBy(x => x.Name, StringComparer.OrdinalIgnoreCase),
            "pid" => items.OrderBy(x => x.Pid),
            _ => items.OrderByDescending(x => x.Cpu).ThenByDescending(x => x.MemMb),
        };

        return new ProcessSampleResult
        {
            Items = ordered.Take(max).ToList(),
            Total = total,
            Sort = s,
            SampledAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
        };
    }

    /// <summary>结束进程；受保护进程与自身进程直接拒绝并返回原因。</summary>
    public (bool Ok, string? Error, string Name) Kill(int pid)
    {
        if (pid <= 0)
        {
            return (false, "PID 非法", string.Empty);
        }
        if (pid == Environment.ProcessId)
        {
            return (false, "不能结束 PhoneBridge 自身", string.Empty);
        }
        try
        {
            using Process p = Process.GetProcessById(pid);
            string name = p.ProcessName;
            if (IsProtectedName(name))
            {
                return (false, "该进程受保护，已拒绝结束：" + name, name);
            }
            p.Kill();
            try
            {
                p.WaitForExit(1500);
            }
            catch (Exception)
            {
                // 已退出或无需等待
            }
            return (true, null, name);
        }
        catch (ArgumentException)
        {
            return (false, "进程不存在或已退出", string.Empty);
        }
        catch (Exception ex)
        {
            return (false, ex.GetType().Name + ": " + ex.Message, string.Empty);
        }
    }

    private static bool IsProtectedName(string name) => ProtectedNames.Contains(name);

    private string ResolveAppName(Process p, string processName)
    {
        string key = processName;
        if (_appNameCache.TryGetValue(key, out string? cached))
        {
            return cached;
        }
        string app = processName;
        try
        {
            FileVersionInfo? vi = p.MainModule?.FileVersionInfo;
            if (vi != null)
            {
                if (!string.IsNullOrWhiteSpace(vi.ProductName)) app = vi.ProductName.Trim();
                else if (!string.IsNullOrWhiteSpace(vi.FileDescription)) app = vi.FileDescription.Trim();
            }
        }
        catch (Exception)
        {
            // 无权限读取版本信息，退回进程名
        }
        if (app.Length == 0) app = processName;
        _appNameCache[key] = app;
        return app;
    }
}

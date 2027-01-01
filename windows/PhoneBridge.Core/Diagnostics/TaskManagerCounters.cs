using System.Runtime.InteropServices;

namespace PhoneBridge.Core.Diagnostics;

/// <summary>
/// Windows 任务管理器同源性能计数器（PDH）。
/// 直接读取任务管理器「性能」页使用的 \Processor Information、\Memory、\PhysicalDisk、\GPU Engine 计数器，
/// 保证 CPU / 内存 / 磁盘 / GPU 利用率口径与任务管理器一致；不可用时返回 false 由调用方回退 Win32 API。
/// </summary>
public sealed class TaskManagerCounters : IDisposable
{
    private const uint PDH_FMT_DOUBLE = 0x00000200;
    private const uint PDH_FMT_LARGE = 0x00000400;
    private const int PDH_CSTATUS_VALID_DATA = 0;
    private const int PDH_CSTATUS_NEW_DATA = 1;
    private const int PDH_MORE_DATA = unchecked((int)0x800007D2);

    [StructLayout(LayoutKind.Explicit)]
    private struct PDH_FMT_COUNTERVALUE
    {
        [FieldOffset(0)] public uint CStatus;
        [FieldOffset(8)] public double DoubleValue;
        [FieldOffset(8)] public long LargeValue;
    }

    [DllImport("pdh.dll", CharSet = CharSet.Unicode)]
    private static extern int PdhOpenQuery(string? dataSource, IntPtr userData, out IntPtr query);

    [DllImport("pdh.dll", CharSet = CharSet.Unicode)]
    private static extern int PdhAddEnglishCounterW(IntPtr query, string counterPath, IntPtr userData, out IntPtr counter);

    [DllImport("pdh.dll")]
    private static extern int PdhCollectQueryData(IntPtr query);

    [DllImport("pdh.dll")]
    private static extern int PdhGetFormattedCounterValue(IntPtr counter, uint format, out uint type, out PDH_FMT_COUNTERVALUE value);

    [DllImport("pdh.dll", CharSet = CharSet.Unicode)]
    private static extern int PdhExpandWildCardPathW(string? dataSource, string wildCardPath, IntPtr buffer, ref uint bufferSize);

    [DllImport("pdh.dll")]
    private static extern int PdhCloseQuery(IntPtr query);

    private IntPtr _query;
    private readonly Dictionary<string, IntPtr> _counters = new(StringComparer.OrdinalIgnoreCase);
    private readonly Dictionary<string, IntPtr> _netRx = new(StringComparer.OrdinalIgnoreCase);
    private readonly Dictionary<string, IntPtr> _netTx = new(StringComparer.OrdinalIgnoreCase);
    private readonly List<(string EngineKey, IntPtr Handle)> _gpuCounters = new();
    private readonly HashSet<string> _gpuPaths = new(StringComparer.OrdinalIgnoreCase);
    private long _lastGpuRefreshTick;
    private bool _primed;
    private bool _failed;

    public TaskManagerCounters()
    {
        try
        {
            if (PdhOpenQuery(null, IntPtr.Zero, out _query) != 0)
            {
                _failed = true;
                return;
            }

            // 任务管理器「性能 → CPU」显示的是 % Processor Utility（含睿频/频率加权），不是 % Processor Time。
            // 优先用它；个别系统若缺少该计数器，再依次回退到 Processor Information / Processor 的 % Processor Time。
            Add("cpu_utility", @"\Processor Information(_Total)\% Processor Utility");
            Add("cpu_time", @"\Processor Information(_Total)\% Processor Time");
            Add("cpu_legacy", @"\Processor(_Total)\% Processor Time");
            Add("mem_available_mb", @"\Memory\Available MBytes");
            Add("mem_committed_bytes", @"\Memory\Committed Bytes");
            Add("mem_commit_limit", @"\Memory\Commit Limit");
            Add("disk_active", @"\PhysicalDisk(_Total)\% Disk Time");
            Add("disk_read_bps", @"\PhysicalDisk(_Total)\Disk Read Bytes/sec");
            Add("disk_write_bps", @"\PhysicalDisk(_Total)\Disk Write Bytes/sec");
            RefreshGpuEngines();
            AddNetworkInterfaces();
        }
        catch
        {
            _failed = true;
        }
    }

    private void Add(string key, string path)
    {
        if (PdhAddEnglishCounterW(_query, path, IntPtr.Zero, out IntPtr h) == 0)
        {
            _counters[key] = h;
        }
    }

    private static List<(string Instance, string Path)> Expand(string wildcard)
    {
        var result = new List<(string, string)>();
        // PdhExpandWildCardPathW 的 bufferSize 单位是 WCHAR（字符数），不是字节数。
        // 若按字符数分配字节缓冲，第二次调用会写入 2 倍字节导致堆越界崩溃。
        uint chars = 0;
        int rc = PdhExpandWildCardPathW(null, wildcard, IntPtr.Zero, ref chars);
        if (rc != PDH_MORE_DATA || chars < 4) return result;
        IntPtr buf = Marshal.AllocHGlobal((int)chars * sizeof(char));
        try
        {
            rc = PdhExpandWildCardPathW(null, wildcard, buf, ref chars);
            if (rc != 0) return result;
            string raw = Marshal.PtrToStringUni(buf, (int)chars) ?? string.Empty;
            foreach (string path in raw.Split('\0', StringSplitOptions.RemoveEmptyEntries))
            {
                int a = path.IndexOf('(');
                int b = path.LastIndexOf(')');
                if (a > 0 && b > a) result.Add((path.Substring(a + 1, b - a - 1), path));
            }
        }
        finally
        {
            Marshal.FreeHGlobal(buf);
        }

        return result;
    }

    private void RefreshGpuEngines()
    {
        foreach (var item in Expand(@"\GPU Engine(*)\Utilization Percentage"))
        {
            if (!_gpuPaths.Add(item.Path)) continue;
            if (PdhAddEnglishCounterW(_query, item.Path, IntPtr.Zero, out IntPtr h) == 0)
            {
                _gpuCounters.Add((GpuEngineKey(item.Instance), h));
            }
        }
    }

    /// <summary>
    /// 把 GPU 引擎实例名归一化为「引擎」键：去掉开头的 pid_数字_ 和结尾的 _数字 实例序号，
    /// 同一引擎（同一显卡同一 eng/engtype）下不同进程的实例归为一组。
    /// </summary>
    private static string GpuEngineKey(string instance)
    {
        if (string.IsNullOrEmpty(instance)) return instance;
        string key = instance;
        if (key.StartsWith("pid_", StringComparison.OrdinalIgnoreCase))
        {
            int u = key.IndexOf('_', 4);
            if (u > 0) key = key.Substring(u + 1);
        }

        int last = key.LastIndexOf('_');
        if (last > 0 && last < key.Length - 1)
        {
            bool digits = true;
            for (int i = last + 1; i < key.Length; i++)
            {
                if (!char.IsDigit(key[i]))
                {
                    digits = false;
                    break;
                }
            }

            if (digits) key = key.Substring(0, last);
        }

        return key;
    }

    private void AddNetworkInterfaces()
    {
        foreach (var item in Expand(@"\Network Interface(*)\Bytes Received/sec"))
        {
            if (PdhAddEnglishCounterW(_query, item.Path, IntPtr.Zero, out IntPtr h) == 0)
            {
                _netRx[item.Instance] = h;
            }
        }

        foreach (var item in Expand(@"\Network Interface(*)\Bytes Sent/sec"))
        {
            if (PdhAddEnglishCounterW(_query, item.Path, IntPtr.Zero, out IntPtr h) == 0)
            {
                _netTx[item.Instance] = h;
            }
        }
    }

    /// <summary>读取活动网卡的任务管理器同源网络吞吐（IPv4 + IPv6 合计，kbps）。</summary>
    public bool TryNetwork(string nicName, out double downKbps, out double upKbps)
    {
        downKbps = 0;
        upKbps = 0;
        if (string.IsNullOrEmpty(nicName)) return false;
        foreach (var kv in _netRx)
        {
            if (!kv.Key.Contains(nicName, StringComparison.OrdinalIgnoreCase)
                && !nicName.Contains(kv.Key, StringComparison.OrdinalIgnoreCase)) continue;
            if (!_netTx.TryGetValue(kv.Key, out IntPtr txHandle)) continue;
            if (PdhGetFormattedCounterValue(kv.Value, PDH_FMT_DOUBLE, out _, out PDH_FMT_COUNTERVALUE rv) == 0
                && (rv.CStatus == PDH_CSTATUS_VALID_DATA || rv.CStatus == PDH_CSTATUS_NEW_DATA))
            {
                downKbps = Math.Round(rv.DoubleValue * 8.0 / 1000.0, 1);
            }
            if (PdhGetFormattedCounterValue(txHandle, PDH_FMT_DOUBLE, out _, out PDH_FMT_COUNTERVALUE tv) == 0
                && (tv.CStatus == PDH_CSTATUS_VALID_DATA || tv.CStatus == PDH_CSTATUS_NEW_DATA))
            {
                upKbps = Math.Round(tv.DoubleValue * 8.0 / 1000.0, 1);
            }

            return true;
        }

        return false;
    }

    /// <summary>已注册的 GPU 引擎实例计数器数量（诊断用）。</summary>
    public int GpuCounterCount => _gpuCounters.Count;

    public sealed class Sample
    {
        public double? CpuPercent;
        public double? MemAvailableMb;
        public double? MemCommittedMb;
        public double? MemCommitLimitMb;
        public double? DiskActivePercent;
        public double? DiskReadKbps;
        public double? DiskWriteKbps;
        public double? GpuPercent;
    }

    /// <summary>采集一次任务管理器同源计数器；首次调用仅建立基线返回 false。</summary>
    public bool TrySample(out Sample sample)
    {
        sample = new Sample();
        if (_failed || _query == IntPtr.Zero) return false;
        try
        {
            int rc = PdhCollectQueryData(_query);
            if (rc != 0) return false;
            if (!_primed)
            {
                _primed = true;
                return false;
            }

            // CPU：优先 % Processor Utility（任务管理器口径），缺失时回退 PDH 的 % Processor Time
            if (TryDouble("cpu_utility", out double cpu)
                || TryDouble("cpu_time", out cpu)
                || TryDouble("cpu_legacy", out cpu))
            {
                sample.CpuPercent = Math.Clamp(cpu, 0, 100);
            }

            if (TryDouble("mem_available_mb", out double avail)) sample.MemAvailableMb = avail;
            if (TryLarge("mem_committed_bytes", out long committed)) sample.MemCommittedMb = committed / (1024.0 * 1024.0);
            if (TryLarge("mem_commit_limit", out long limit)) sample.MemCommitLimitMb = limit / (1024.0 * 1024.0);
            if (TryDouble("disk_active", out double disk)) sample.DiskActivePercent = Math.Clamp(disk, 0, 100);
            if (TryDouble("disk_read_bps", out double rd)) sample.DiskReadKbps = Math.Round(rd * 8.0 / 1000.0, 1);
            if (TryDouble("disk_write_bps", out double wr)) sample.DiskWriteKbps = Math.Round(wr * 8.0 / 1000.0, 1);

            // 每 ~10 秒补抓一次 GPU 引擎实例（新启动的进程会创建新的 pid 实例）
            long nowTick = Environment.TickCount64;
            if (nowTick - _lastGpuRefreshTick >= 10000)
            {
                _lastGpuRefreshTick = nowTick;
                RefreshGpuEngines();
            }

            if (_gpuCounters.Count > 0)
            {
                // 任务管理器 GPU 利用率口径：先按「引擎」把各进程的利用率相加，再取最忙的那个引擎，
                // 不是把所有引擎（3D/Copy/Compute/Video…）直接相加，否则会明显偏高。
                var sums = new Dictionary<string, double>(StringComparer.Ordinal);
                foreach (var (key, h) in _gpuCounters)
                {
                    if (PdhGetFormattedCounterValue(h, PDH_FMT_DOUBLE, out _, out PDH_FMT_COUNTERVALUE v) == 0
                        && (v.CStatus == PDH_CSTATUS_VALID_DATA || v.CStatus == PDH_CSTATUS_NEW_DATA))
                    {
                        double val = Math.Max(0, v.DoubleValue);
                        sums.TryGetValue(key, out double acc);
                        sums[key] = acc + val;
                    }
                }

                if (sums.Count > 0)
                {
                    double busiest = 0;
                    foreach (var kv in sums)
                    {
                        if (kv.Value > busiest) busiest = kv.Value;
                    }

                    sample.GpuPercent = Math.Clamp(busiest, 0, 100);
                }
            }

            return sample.CpuPercent.HasValue;
        }
        catch
        {
            return false;
        }
    }

    private bool TryDouble(string key, out double value)
    {
        value = 0;
        if (!_counters.TryGetValue(key, out IntPtr h)) return false;
        if (PdhGetFormattedCounterValue(h, PDH_FMT_DOUBLE, out _, out PDH_FMT_COUNTERVALUE v) != 0) return false;
        if (v.CStatus != PDH_CSTATUS_VALID_DATA && v.CStatus != PDH_CSTATUS_NEW_DATA) return false;
        value = v.DoubleValue;
        return true;
    }

    private bool TryLarge(string key, out long value)
    {
        value = 0;
        if (!_counters.TryGetValue(key, out IntPtr h)) return false;
        if (PdhGetFormattedCounterValue(h, PDH_FMT_LARGE, out _, out PDH_FMT_COUNTERVALUE v) != 0) return false;
        if (v.CStatus != PDH_CSTATUS_VALID_DATA && v.CStatus != PDH_CSTATUS_NEW_DATA) return false;
        value = v.LargeValue;
        return true;
    }

    public void Dispose()
    {
        if (_query != IntPtr.Zero)
        {
            try { PdhCloseQuery(_query); } catch { }
            _query = IntPtr.Zero;
        }
    }
}

using System.Net;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;

namespace PhoneBridge.Core.Diagnostics;

/// <summary>电脑运行状态快照（全部为真实系统数据）。</summary>
public sealed class PcStatsSnapshot
{
    public double CpuPercent { get; init; }
    public int MemUsedMb { get; init; }
    public int MemTotalMb { get; init; }
    public long UptimeSec { get; init; }
    public double NetDownKbps { get; init; }
    public double NetUpKbps { get; init; }
    public double DiskFreeGb { get; init; }
    public double DiskTotalGb { get; init; }
    public int CpuFreqMhz { get; init; }
    public int CpuLogical { get; init; }
    public string PcName { get; init; } = string.Empty;
    public string OsCaption { get; init; } = string.Empty;
    /// <summary>GPU 利用率（任务管理器同源 PDH \GPU Engine）。</summary>
    public double GpuPercent { get; init; }
    /// <summary>磁盘活动时间百分比（\PhysicalDisk(_Total)\% Disk Time）。</summary>
    public double DiskActivePercent { get; init; }
    public double DiskReadKbps { get; init; }
    public double DiskWriteKbps { get; init; }
    /// <summary>当前默认网关活动网卡名称（任务管理器「网络」页对应网卡）。</summary>
    public string ActiveNicName { get; init; } = string.Empty;
    public double MemCommitMb { get; init; }
    public double MemCommitLimitMb { get; init; }
    public string StatsSource { get; init; } = string.Empty;
}

/// <summary>
/// Windows 系统状态采集：CPU 利用率与 GPU 利用率优先走 PDH 任务管理器同源计数器
/// （\Processor Information(_Total)\% Processor Utility、\GPU Engine(*)\Utilization Percentage），
/// 与任务管理器「性能」页显示口径一致；PDH 不可用时 CPU 回退 GetSystemTimes 差值。
/// 内存（GlobalMemoryStatusEx）、网络吞吐（NetworkInterface 字节计数差值）、系统盘容量（DriveInfo）、
/// CPU 频率与逻辑处理器数、主机名与系统版本。无第三方依赖；首次调用 CPU / 网络返回 0，之后正常。
/// </summary>
public sealed class PcStatsProvider : IDisposable
{
    [StructLayout(LayoutKind.Sequential)]
    private struct FILETIME
    {
        public uint Low;
        public uint High;

        public ulong ToUlong() => ((ulong)High << 32) | Low;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Auto)]
    private struct MEMORYSTATUSEX
    {
        public uint dwLength;
        public uint dwMemoryLoad;
        public ulong ullTotalPhys;
        public ulong ullAvailPhys;
        public ulong ullTotalPageFile;
        public ulong ullAvailPageFile;
        public ulong ullTotalVirtual;
        public ulong ullAvailVirtual;
        public ulong ullAvailExtendedVirtual;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetSystemTimes(out FILETIME idleTime, out FILETIME kernelTime, out FILETIME userTime);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GlobalMemoryStatusEx(ref MEMORYSTATUSEX lpBuffer);

    private readonly TaskManagerCounters _tm = new();
    private readonly object _sync = new();
    private ulong _prevIdle;
    private ulong _prevKernel;
    private ulong _prevUser;
    private bool _hasPrev;
    private double _lastCpu;

    private readonly object _netSync = new();
    private long _prevNetRx;
    private long _prevNetTx;
    private long _prevNetTick;
    private double _lastDownKbps;
    private double _lastUpKbps;

    private string _osCaption = string.Empty;
    private int _cpuFreqMhz;

    /// <summary>已注册的 GPU 引擎实例计数器数量（诊断用）。</summary>
    public int GpuCounterCount => _tm.GpuCounterCount;

    public PcStatsSnapshot Sample()
    {
        bool hasTm = _tm.TrySample(out TaskManagerCounters.Sample tm);

        double cpu;
        if (hasTm && tm.CpuPercent.HasValue)
        {
            cpu = tm.CpuPercent.Value;
        }
        else
        {
            lock (_sync)
            {
                cpu = SampleCpuLocked();
            }
        }

        int totalMb = 0;
        int usedMb = 0;
        try
        {
            var mem = new MEMORYSTATUSEX { dwLength = (uint)Marshal.SizeOf<MEMORYSTATUSEX>() };
            if (GlobalMemoryStatusEx(ref mem) && mem.ullTotalPhys > 0)
            {
                totalMb = (int)(mem.ullTotalPhys / (1024 * 1024));
                double availMb = hasTm && tm.MemAvailableMb.HasValue
                    ? tm.MemAvailableMb.Value
                    : mem.ullAvailPhys / (1024.0 * 1024.0);
                usedMb = (int)Math.Max(0, totalMb - availMb);
            }
        }
        catch
        {
            // ignore
        }

        long uptimeSec = 0;
        try
        {
            uptimeSec = Environment.TickCount64 / 1000;
        }
        catch
        {
            // ignore
        }

        SampleNetwork(out double fallbackDown, out double fallbackUp, out string activeNic);
        if (!_tm.TryNetwork(activeNic, out double downKbps, out double upKbps))
        {
            downKbps = fallbackDown;
            upKbps = fallbackUp;
        }

        SampleDisk(out double diskFreeGb, out double diskTotalGb);
        string pcName = string.Empty;
        try
        {
            pcName = Environment.MachineName;
        }
        catch
        {
            // ignore
        }

        return new PcStatsSnapshot
        {
            CpuPercent = Math.Round(Math.Clamp(cpu, 0, 100), 1),
            MemUsedMb = usedMb,
            MemTotalMb = totalMb,
            UptimeSec = uptimeSec,
            NetDownKbps = downKbps,
            NetUpKbps = upKbps,
            DiskFreeGb = diskFreeGb,
            DiskTotalGb = diskTotalGb,
            CpuFreqMhz = GetCpuFreqMhz(),
            CpuLogical = Environment.ProcessorCount,
            PcName = pcName,
            OsCaption = GetOsCaption(),
            GpuPercent = hasTm && tm.GpuPercent.HasValue ? Math.Round(tm.GpuPercent.Value, 1) : 0,
            DiskActivePercent = hasTm && tm.DiskActivePercent.HasValue ? Math.Round(tm.DiskActivePercent.Value, 1) : 0,
            DiskReadKbps = hasTm && tm.DiskReadKbps.HasValue ? tm.DiskReadKbps.Value : 0,
            DiskWriteKbps = hasTm && tm.DiskWriteKbps.HasValue ? tm.DiskWriteKbps.Value : 0,
            ActiveNicName = activeNic,
            MemCommitMb = hasTm && tm.MemCommittedMb.HasValue ? Math.Round(tm.MemCommittedMb.Value, 1) : 0,
            MemCommitLimitMb = hasTm && tm.MemCommitLimitMb.HasValue ? Math.Round(tm.MemCommitLimitMb.Value, 1) : 0,
            StatsSource = hasTm ? "任务管理器(PDH)" : "Win32回退",
        };
    }

    private double SampleCpuLocked()
    {
        try
        {
            if (!GetSystemTimes(out FILETIME idle, out FILETIME kernel, out FILETIME user))
            {
                return _lastCpu;
            }

            ulong idleT = idle.ToUlong();
            ulong kernelT = kernel.ToUlong(); // 包含 idle
            ulong userT = user.ToUlong();

            if (!_hasPrev)
            {
                _hasPrev = true;
                _prevIdle = idleT;
                _prevKernel = kernelT;
                _prevUser = userT;
                return 0;
            }

            ulong dIdle = idleT >= _prevIdle ? idleT - _prevIdle : 0;
            ulong dKernel = kernelT >= _prevKernel ? kernelT - _prevKernel : 0;
            ulong dUser = userT >= _prevUser ? userT - _prevUser : 0;
            _prevIdle = idleT;
            _prevKernel = kernelT;
            _prevUser = userT;

            ulong total = dKernel + dUser;
            if (total == 0)
            {
                return _lastCpu;
            }

            double busy = total > dIdle ? (double)(total - dIdle) * 100.0 / total : 0.0;
            _lastCpu = busy;
            return busy;
        }
        catch
        {
            return _lastCpu;
        }
    }

    /// <summary>
    /// 选取默认网关所在的活动网卡（与任务管理器「网络」页所选网卡一致），
    /// 汇总其 IPv4 + IPv6 字节计数并按时间差换算 kbps。
    /// </summary>
    private void SampleNetwork(out double downKbps, out double upKbps, out string activeNic)
    {
        long rx = 0;
        long tx = 0;
        activeNic = string.Empty;
        try
        {
            NetworkInterface? chosen = null;
            foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback
                    || ni.NetworkInterfaceType == NetworkInterfaceType.Tunnel) continue;

                bool hasGateway = false;
                try
                {
                    foreach (GatewayIPAddressInformation gw in ni.GetIPProperties().GatewayAddresses)
                    {
                        if (gw.Address != null && !gw.Address.Equals(IPAddress.Any)
                            && !gw.Address.Equals(IPAddress.IPv6Any))
                        {
                            hasGateway = true;
                            break;
                        }
                    }
                }
                catch
                {
                    // ignore
                }

                if (hasGateway)
                {
                    chosen = ni;
                    break;
                }

                if (chosen == null) chosen = ni;
            }

            if (chosen != null)
            {
                activeNic = chosen.Name;
                try
                {
                    IPv4InterfaceStatistics st4 = chosen.GetIPv4Statistics();
                    rx += st4.BytesReceived;
                    tx += st4.BytesSent;
                }
                catch { }

            }
        }
        catch
        {
            // ignore
        }

        long now = Environment.TickCount64;
        lock (_netSync)
        {
            if (_prevNetTick > 0 && now > _prevNetTick)
            {
                double dtSec = (now - _prevNetTick) / 1000.0;
                if (dtSec >= 0.2)
                {
                    double dRx = Math.Max(0, rx - _prevNetRx);
                    double dTx = Math.Max(0, tx - _prevNetTx);
                    _lastDownKbps = Math.Round(dRx * 8.0 / 1000.0 / dtSec, 1);
                    _lastUpKbps = Math.Round(dTx * 8.0 / 1000.0 / dtSec, 1);
                    _prevNetRx = rx;
                    _prevNetTx = tx;
                    _prevNetTick = now;
                }
            }
            else
            {
                _prevNetRx = rx;
                _prevNetTx = tx;
                _prevNetTick = now;
            }

            downKbps = _lastDownKbps;
            upKbps = _lastUpKbps;
        }
    }

    private static void SampleDisk(out double freeGb, out double totalGb)
    {
        freeGb = 0;
        totalGb = 0;
        try
        {
            string root = Path.GetPathRoot(Environment.SystemDirectory) ?? "C:\\";
            var drive = new DriveInfo(root);
            if (drive.IsReady && drive.TotalSize > 0)
            {
                totalGb = Math.Round(drive.TotalSize / (1024.0 * 1024 * 1024), 1);
                freeGb = Math.Round(drive.AvailableFreeSpace / (1024.0 * 1024 * 1024), 1);
            }
        }
        catch
        {
            // ignore
        }
    }

    [DllImport("advapi32.dll", CharSet = CharSet.Unicode)]
    private static extern int RegGetValueW(
        IntPtr hkey,
        string? lpSubKey,
        string? lpValue,
        uint dwFlags,
        out uint pdwType,
        byte[]? pvData,
        ref uint pcbData);

    private const uint RRF_RT_REG_DWORD = 0x00000010;

    private int GetCpuFreqMhz()
    {
        if (_cpuFreqMhz > 0)
        {
            return _cpuFreqMhz;
        }

        try
        {
            // HKEY_LOCAL_MACHINE\HARDWARE\DESCRIPTION\System\CentralProcessor\0 的 "~MHz"（DWORD）
            IntPtr hklm = new IntPtr(unchecked((int)0x80000002));
            byte[] buf = new byte[4];
            uint size = 4;
            int rc = RegGetValueW(hklm, @"HARDWARE\DESCRIPTION\System\CentralProcessor\0", "~MHz",
                RRF_RT_REG_DWORD, out _, buf, ref size);
            if (rc == 0 && size >= 4)
            {
                int mhz = BitConverter.ToInt32(buf, 0);
                if (mhz > 0)
                {
                    _cpuFreqMhz = mhz;
                }
            }
        }
        catch
        {
            // ignore
        }

        return _cpuFreqMhz;
    }

    private string GetOsCaption()
    {
        if (_osCaption.Length > 0)
        {
            return _osCaption;
        }

        try
        {
            _osCaption = RuntimeInformation.OSDescription;
        }
        catch
        {
            _osCaption = string.Empty;
        }

        return _osCaption;
    }

    public void Dispose()
    {
        _tm.Dispose();
    }
}

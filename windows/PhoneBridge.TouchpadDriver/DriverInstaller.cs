using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using static PhoneBridge.TouchpadDriver.NativeMethods;

namespace PhoneBridge.TouchpadDriver;

public sealed record DriverStatusInfo
{
    public bool IsSupportedOs { get; init; }
    public string OsDescription { get; init; } = "";
    public bool IsAdministrator { get; init; }
    public bool DriverPackageFound { get; init; }
    public string DriverDir { get; init; } = "";
    public bool CertInRoot { get; init; }
    public bool CertInTrustedPublisher { get; init; }
    public bool RootDevNodePresent { get; init; }
    public bool RootDevNodeOk { get; init; }
    public int RootDevNodeProblem { get; init; }
    public bool InterfaceReachable { get; init; }
    public string? InterfaceError { get; init; }
    public uint ProtocolVersion { get; init; }
    public uint DriverVersion { get; init; }
    public uint DeviceState { get; init; }
    public uint InputMode { get; init; }

    public bool IsFullyInstalled =>
        IsSupportedOs && CertInRoot && CertInTrustedPublisher && RootDevNodePresent && RootDevNodeOk && InterfaceReachable;
}

public sealed class DriverInstaller
{
    public const string InfFileName = "PhoneBridgeTouchpad.inf";
    public const string DllFileName = "PhoneBridgeTP.dll";
    public const string CatFileName = "PhoneBridgeTouchpad.cat";
    public const string CerFileName = "PhoneBridgeTouchpad.cer";
    public const string HardwareId = "Root\\PhoneBridgeTouchpad";
    public const uint ExpectedProtocolVersion = 1;
    public const uint ExpectedDriverVersion = 0x01020400;

    private readonly Action<string> _log;

    public DriverInstaller(Action<string>? log = null)
    {
        _log = log ?? (_ => { });
    }

    public static bool IsWindowsSupported(out string description)
    {
        description = "";
        if (!OperatingSystem.IsWindows())
        {
            description = "非 Windows 系统（触控板驱动仅支持 Windows 10/11 x64）";
            return false;
        }

        var ver = Environment.OSVersion.Version;
        // 通过 RtlGetVersion 获取真实版本号（不受 manifest 影响，这里 manifest 已声明 Win10+）
        description = $"Windows {ver.Major}.{ver.Minor} (Build {ver.Build})";
        return ver.Major >= 10 && ver.Build >= 19041;
    }

    public static bool IsAdministrator()
    {
        try
        {
            var id = System.Security.Principal.WindowsIdentity.GetCurrent();
            var principal = new System.Security.Principal.WindowsPrincipal(id);
            return principal.IsInRole(System.Security.Principal.WindowsBuiltInRole.Administrator);
        }
        catch
        {
            return false;
        }
    }

    public static string? FindDriverDirectory(string? explicitDir, string baseDir)
    {
        var candidates = new List<string>();
        if (!string.IsNullOrWhiteSpace(explicitDir))
        {
            candidates.Add(explicitDir);
        }
        candidates.Add(Path.Combine(baseDir, "touchpad-driver"));
        candidates.Add(baseDir);
        candidates.Add(Path.Combine(baseDir, "drivers", "windows", "PhoneBridgeTouchpad", "prebuilt"));

        foreach (var dir in candidates)
        {
            try
            {
                if (Directory.Exists(dir) &&
                    File.Exists(Path.Combine(dir, InfFileName)) &&
                    File.Exists(Path.Combine(dir, DllFileName)) &&
                    File.Exists(Path.Combine(dir, CerFileName)))
                {
                    return Path.GetFullPath(dir);
                }
            }
            catch
            {
                // ignore invalid paths
            }
        }
        return null;
    }

    public DriverStatusInfo GetStatus(string baseDir, string? explicitDriverDir = null)
    {
        bool supported = IsWindowsSupported(out string osDesc);
        string? driverDir = FindDriverDirectory(explicitDriverDir, baseDir);
        bool certRoot = false, certTp = false;
        bool nodePresent = false, nodeOk = false;
        int problem = 0;

        var cerPath = driverDir != null ? Path.Combine(driverDir, CerFileName) : null;
        byte[]? thumbprint = null;
        if (cerPath != null && File.Exists(cerPath))
        {
            try
            {
                using var cert = new X509Certificate2(cerPath);
                thumbprint = cert.GetCertHash();
                certRoot = StoreContainsThumbprint(StoreName.Root, thumbprint);
                certTp = StoreContainsThumbprint(StoreName.TrustedPublisher, thumbprint);
            }
            catch (Exception ex)
            {
                _log($"读取证书失败：{ex.Message}");
            }
        }

        foreach (var node in EnumerateOurDevNodes())
        {
            nodePresent = true;
            uint status = 0, prob = 0;
            if (NativeMethods.CM_Get_DevNode_Status(out status, out prob, node.DevInst, 0) == 0)
            {
                problem = (int)prob;
                nodeOk = prob == 0;
            }
        }

        bool ifaceOk = TryQueryInterfaceInfo(out uint proto, out uint drvVer, out uint state, out uint mode, out string? ifaceErr);

        return new DriverStatusInfo
        {
            IsSupportedOs = supported,
            OsDescription = osDesc,
            IsAdministrator = IsAdministrator(),
            DriverPackageFound = driverDir != null,
            DriverDir = driverDir ?? "",
            CertInRoot = certRoot,
            CertInTrustedPublisher = certTp,
            RootDevNodePresent = nodePresent,
            RootDevNodeOk = nodeOk,
            RootDevNodeProblem = problem,
            InterfaceReachable = ifaceOk,
            InterfaceError = ifaceErr,
            ProtocolVersion = proto,
            DriverVersion = drvVer,
            DeviceState = state,
            InputMode = mode,
        };
    }

    public int Install(string baseDir, string? explicitDriverDir)
    {
        if (!IsWindowsSupported(out string osDesc))
        {
            _log($"不支持当前系统：{osDesc}。需要 Windows 10 19041 及以上版本。");
            return 2;
        }

        string? driverDir = FindDriverDirectory(explicitDriverDir, baseDir);
        if (driverDir == null)
        {
            _log("未找到触控板驱动文件目录（需包含 PhoneBridgeTouchpad.inf / PhoneBridgeTP.dll / PhoneBridgeTouchpad.cer）。");
            return 3;
        }

        string infPath = Path.Combine(driverDir, InfFileName);
        string cerPath = Path.Combine(driverDir, CerFileName);
        _log($"驱动目录：{driverDir}");

        try
        {
            // 1. 导入自签名证书到 LocalMachine\Root 和 TrustedPublisher
            ImportCertificate(cerPath);

            // 2. 发布 INF 到 Driver Store（pnputil 会自动打包 CAT 和 DLL）
            RunPnPUtil($" /add-driver \"{infPath}\" /install", "导入并安装驱动包", out string pnpOut);
            // 若 pnpOut 已含设备绑定结果，下面再用 UpdateDriverForPlugAndPlayDevices 兜底

            // 3. 创建或复用 Root\PhoneBridgeTouchpad 根设备节点
            EnsureRootDevNode();

            // 4. 强制为该硬件 ID 更新驱动绑定
            bool ok = NativeMethods.UpdateDriverForPlugAndPlayDevices(
                IntPtr.Zero, HardwareId, infPath, NativeMethods.INSTALLFLAG_FORCE, out bool reboot);
            int err = Marshal.GetLastWin32Error();
            if (ok)
            {
                _log($"UpdateDriverForPlugAndPlayDevices 成功（需要重启：{reboot}）。");
            }
            else
            {
                _log($"UpdateDriverForPlugAndPlayDevices 返回失败（0x{err:X8}），尝试 pnputil /scan-devices 触发即插即用扫描。");
                RunPnPUtil(" /scan-devices", "扫描设备", out _);
            }

            // 5. 启用可能处于禁用状态的节点
            EnableDevNodes();

            // 6. 等待控制接口可用并校验协议版本
            for (int i = 0; i < 30; i++)
            {
                if (TryQueryInterfaceInfo(out uint proto, out uint drvVer, out uint state, out uint mode, out _))
                {
                    _log($"驱动接口已就绪：协议 v{proto}，驱动版本 0x{drvVer:X8}，设备状态 {state}，InputMode={mode}。");
                    if (proto != ExpectedProtocolVersion)
                    {
                        _log($"警告：驱动协议版本 {proto} 与预期 {ExpectedProtocolVersion} 不一致，请重新安装。");
                        return 1;
                    }
                    return 0;
                }
                Thread.Sleep(500);
            }

            _log("驱动包已导入，但 15 秒内尚未检测到触控板控制接口。请在设备管理器中查看“系统设备 → PhoneBridge Virtual Precision Touchpad”状态。");
            return 4;
        }
        catch (Exception ex)
        {
            _log($"安装驱动异常：{ex}");
            return 1;
        }
    }

    public int Uninstall(string baseDir, string? explicitDriverDir, bool removeCertificate = true)
    {
        int exitCode = 0;
        try
        {
            // 1. 删除 Root\PhoneBridgeTouchpad devnode（VHF 子设备会自动随之移除）
            RemoveDevNodes();

            // 2. 扫描 C:\Windows\INF\oem*.inf 找到属于本驱动的 INF 并用 pnputil 卸载（不依赖系统语言文本）
            string infDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows), "INF");
            var oemNames = new List<string>();
            if (Directory.Exists(infDir))
            {
                foreach (string file in Directory.EnumerateFiles(infDir, "oem*.inf", SearchOption.TopDirectoryOnly))
                {
                    try
                    {
                        string text = File.ReadAllText(file);
                        if (text.Contains(HardwareId, StringComparison.OrdinalIgnoreCase) ||
                            (text.Contains(DllFileName, StringComparison.OrdinalIgnoreCase) &&
                             text.Contains("PhoneBridgeTP_Install", StringComparison.OrdinalIgnoreCase)))
                        {
                            oemNames.Add(Path.GetFileName(file));
                        }
                    }
                    catch (Exception ex)
                    {
                        _log($"读取 {file} 失败：{ex.Message}");
                    }
                }
            }

            foreach (string oem in oemNames.Distinct(StringComparer.OrdinalIgnoreCase))
            {
                _log($"卸载驱动包：{oem}");
                int rc = RunPnPUtil($" /delete-driver \"{oem}\" /uninstall /force", $"删除 {oem}", out _);
                if (rc != 0)
                {
                    _log($"pnputil 删除 {oem} 返回 {rc}，尝试 SetupUninstallOEMInf。");
                    if (!NativeMethods.SetupUninstallOEMInf(oem, 1, IntPtr.Zero))
                    {
                        _log($"SetupUninstallOEMInf({oem}) 失败，Win32 错误 {Marshal.GetLastWin32Error()}。");
                        exitCode = 1;
                    }
                }
            }

            if (oemNames.Count == 0)
            {
                _log("未找到需要清理的 oem*.inf 驱动包记录。");
            }

            // 3. 清理本安装包对应的自签名证书（仅精确匹配 Thumbprint）
            if (removeCertificate)
            {
                string? driverDir = FindDriverDirectory(explicitDriverDir, baseDir);
                string? cerPath = driverDir != null ? Path.Combine(driverDir, CerFileName) : null;
                if (cerPath != null && File.Exists(cerPath))
                {
                    using var cert = new X509Certificate2(cerPath);
                    RemoveCertificateByThumbprint(StoreName.Root, cert.GetCertHash());
                    RemoveCertificateByThumbprint(StoreName.TrustedPublisher, cert.GetCertHash());
                    _log("已清理 Root / TrustedPublisher 中的 PhoneBridge 驱动签名证书（仅精确匹配指纹）。");
                }
            }

            _log("卸载流程完成。");
            return exitCode;
        }
        catch (Exception ex)
        {
            _log($"卸载驱动异常：{ex}");
            return 1;
        }
    }

    // ==================== 证书操作 ====================

    private void ImportCertificate(string cerPath)
    {
        using var cert = new X509Certificate2(cerPath);
        ImportToStore(StoreName.Root, cert);
        ImportToStore(StoreName.TrustedPublisher, cert);
        _log($"证书已导入 LocalMachine\\Root 与 TrustedPublisher（主题：{cert.Subject}，指纹：{cert.Thumbprint}）。");
    }

    private static void ImportToStore(StoreName name, X509Certificate2 cert)
    {
        using var store = new X509Store(name, StoreLocation.LocalMachine);
        store.Open(OpenFlags.ReadWrite);
        try
        {
            bool exists = store.Certificates.Cast<X509Certificate2>()
                .Any(c => c.Thumbprint.Equals(cert.Thumbprint, StringComparison.OrdinalIgnoreCase));
            if (!exists)
            {
                store.Add(new X509Certificate2(cert.RawData));
            }
        }
        finally
        {
            store.Close();
        }
    }

    private static bool StoreContainsThumbprint(StoreName name, byte[] thumbprint)
    {
        using var store = new X509Store(name, StoreLocation.LocalMachine);
        store.Open(OpenFlags.ReadOnly);
        try
        {
            var found = store.Certificates.Find(X509FindType.FindByThumbprint, Convert.ToHexString(thumbprint), false);
            return found.Count > 0;
        }
        catch
        {
            return false;
        }
        finally
        {
            store.Close();
        }
    }

    private void RemoveCertificateByThumbprint(StoreName name, byte[] thumbprint)
    {
        using var store = new X509Store(name, StoreLocation.LocalMachine);
        store.Open(OpenFlags.ReadWrite);
        try
        {
            string hex = Convert.ToHexString(thumbprint);
            var toRemove = store.Certificates.Find(X509FindType.FindByThumbprint, hex, false).Cast<X509Certificate2>().ToList();
            foreach (var c in toRemove)
            {
                store.Remove(c);
            }
        }
        finally
        {
            store.Close();
        }
    }

    // ==================== 设备节点操作 ====================

    private struct DevNodeRef
    {
        public uint DevInst;
    }

    private List<DevNodeRef> EnumerateOurDevNodes()
    {
        var result = new List<DevNodeRef>();
        if (!OperatingSystem.IsWindows()) return result;

        IntPtr set = NativeMethods.SetupDiGetClassDevs(IntPtr.Zero, null, IntPtr.Zero, NativeMethods.DIGCF_ALLCLASSES);
        if (set == IntPtr.Zero || set == new IntPtr(-1)) return result;
        try
        {
            uint index = 0;
            while (true)
            {
                var data = SP_DEVINFO_DATA.Create();
                if (!NativeMethods.SetupDiEnumDeviceInfo(set, index, ref data)) break;
                index++;

                string hwId = ReadMultiSzProperty(set, ref data, NativeMethods.SPDRP_HARDWAREID);
                if (hwId.Split('\0').Any(s => s.Equals(HardwareId, StringComparison.OrdinalIgnoreCase)))
                {
                    result.Add(new DevNodeRef { DevInst = data.DevInst });
                }
            }
        }
        finally
        {
            NativeMethods.SetupDiDestroyDeviceInfoList(set);
        }
        return result;
    }

    private void EnsureRootDevNode()
    {
        var existing = EnumerateOurDevNodes();
        if (existing.Count > 0)
        {
            _log($"已存在 {existing.Count} 个 {HardwareId} 设备节点，直接复用。");
            return;
        }

        Guid sysClassGuid = new("4d36e97d-e325-11ce-bfc1-08002be10318"); // System
        IntPtr list = NativeMethods.SetupDiCreateDeviceInfoList(IntPtr.Zero, IntPtr.Zero);
        if (list == IntPtr.Zero || list == new IntPtr(-1))
        {
            throw new Win32Exception(Marshal.GetLastWin32Error(), "SetupDiCreateDeviceInfoList 失败");
        }

        try
        {
            var data = SP_DEVINFO_DATA.Create();
            if (!NativeMethods.SetupDiCreateDeviceInfo(list, "Root\\PhoneBridgeTouchpad", ref sysClassGuid,
                    "PhoneBridge Virtual Precision Touchpad", IntPtr.Zero, 0, ref data))
            {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "SetupDiCreateDeviceInfo 失败");
            }

            byte[] hwBytes = Encoding.Unicode.GetBytes(HardwareId + "\0\0");
            if (!NativeMethods.SetupDiSetDeviceRegistryProperty(list, ref data, NativeMethods.SPDRP_HARDWAREID, hwBytes, (uint)hwBytes.Length))
            {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "写入 HardwareID 失败");
            }

            if (!NativeMethods.SetupDiCallClassInstaller(NativeMethods.DIF_REGISTERDEVICE, list, ref data))
            {
                int err = Marshal.GetLastWin32Error();
                // ERROR_DEVINST_ALREADY_EXISTS 可忽略
                if (err != unchecked((int)0xE0000229) && err != 183)
                {
                    _log($"DIF_REGISTERDEVICE 返回 Win32 错误 0x{err:X8}，继续尝试绑定驱动。");
                }
            }
            else
            {
                _log("已创建新的 Root\\PhoneBridgeTouchpad 根设备节点。");
            }
        }
        finally
        {
            NativeMethods.SetupDiDestroyDeviceInfoList(list);
        }
    }

    private void EnableDevNodes()
    {
        foreach (var node in EnumerateOurDevNodes())
        {
            IntPtr set = NativeMethods.SetupDiGetClassDevs(IntPtr.Zero, null, IntPtr.Zero, NativeMethods.DIGCF_ALLCLASSES);
            if (set == IntPtr.Zero || set == new IntPtr(-1)) continue;
            try
            {
                uint index = 0;
                while (true)
                {
                    var data = SP_DEVINFO_DATA.Create();
                    if (!NativeMethods.SetupDiEnumDeviceInfo(set, index, ref data)) break;
                    index++;
                    if (data.DevInst != node.DevInst) continue;

                    string hwId = ReadMultiSzProperty(set, ref data, NativeMethods.SPDRP_HARDWAREID);
                    if (!hwId.Split('\0').Any(s => s.Equals(HardwareId, StringComparison.OrdinalIgnoreCase))) break;

                    var p = new SP_PROPCHANGE_PARAMS
                    {
                        ClassInstallHeader = new NativeMethods.SP_CLASSINSTALL_HEADER
                        {
                            cbSize = (uint)Marshal.SizeOf<NativeMethods.SP_CLASSINSTALL_HEADER>(),
                            InstallFunction = NativeMethods.DIF_PROPERTYCHANGE
                        },
                        StateChange = NativeMethods.DICS_ENABLE,
                        Scope = NativeMethods.DICS_FLAG_GLOBAL,
                        HwProfile = 0
                    };
                    if (NativeMethods.SetupDiSetClassInstallParams(set, ref data, ref p, (uint)Marshal.SizeOf<SP_PROPCHANGE_PARAMS>()))
                    {
                        NativeMethods.SetupDiCallClassInstaller(NativeMethods.DIF_PROPERTYCHANGE, set, ref data);
                    }
                    break;
                }
            }
            finally
            {
                NativeMethods.SetupDiDestroyDeviceInfoList(set);
            }
        }
    }

    private void RemoveDevNodes()
    {
        var nodes = EnumerateOurDevNodes();
        _log($"找到 {nodes.Count} 个 PhoneBridgeTouchpad 设备节点待移除。");
        foreach (var node in nodes)
        {
            IntPtr set = NativeMethods.SetupDiGetClassDevs(IntPtr.Zero, null, IntPtr.Zero, NativeMethods.DIGCF_ALLCLASSES);
            if (set == IntPtr.Zero || set == new IntPtr(-1)) continue;
            try
            {
                uint index = 0;
                while (true)
                {
                    var data = SP_DEVINFO_DATA.Create();
                    if (!NativeMethods.SetupDiEnumDeviceInfo(set, index, ref data)) break;
                    index++;
                    if (data.DevInst != node.DevInst) continue;

                    string hwId = ReadMultiSzProperty(set, ref data, NativeMethods.SPDRP_HARDWAREID);
                    if (!hwId.Split('\0').Any(s => s.Equals(HardwareId, StringComparison.OrdinalIgnoreCase))) break;

                    if (NativeMethods.SetupDiCallClassInstaller(NativeMethods.DIF_REMOVE, set, ref data))
                    {
                        _log("已通过 DIF_REMOVE 移除设备节点。");
                    }
                    else
                    {
                        _log($"DIF_REMOVE 失败，Win32 错误 0x{Marshal.GetLastWin32Error():X8}");
                    }
                    break;
                }
            }
            finally
            {
                NativeMethods.SetupDiDestroyDeviceInfoList(set);
            }
        }
    }

    private static string ReadMultiSzProperty(IntPtr set, ref NativeMethods.SP_DEVINFO_DATA data, uint prop)
    {
        uint required = 0;
        NativeMethods.SetupDiGetDeviceRegistryProperty(set, ref data, prop, out _, IntPtr.Zero, 0, out required);
        if (required == 0) return "";
        IntPtr buf = Marshal.AllocHGlobal((int)required + 8);
        try
        {
            if (!NativeMethods.SetupDiGetDeviceRegistryProperty(set, ref data, prop, out _, buf, required + 8, out required))
                return "";
            string s = Marshal.PtrToStringUni(buf, (int)(required / 2)) ?? "";
            return s;
        }
        finally
        {
            Marshal.FreeHGlobal(buf);
        }
    }

    // ==================== 驱动接口查询 ====================

    public static bool TryQueryInterfaceInfo(out uint protocolVersion, out uint driverVersion, out uint state, out uint inputMode, out string? error)
    {
        protocolVersion = driverVersion = state = inputMode = 0;
        error = null;
        if (!OperatingSystem.IsWindows())
        {
            error = "非 Windows 系统";
            return false;
        }

        Guid guid = NativeMethods.GUID_DEVINTERFACE_PHONEBRIDGE_TP;
        IntPtr set = NativeMethods.SetupDiGetClassDevs(ref guid, IntPtr.Zero, IntPtr.Zero,
            NativeMethods.DIGCF_PRESENT | NativeMethods.DIGCF_DEVICEINTERFACE);
        if (set == IntPtr.Zero || set == new IntPtr(-1))
        {
            error = "SetupDiGetClassDevs 失败";
            return false;
        }

        try
        {
            uint index = 0;
            while (true)
            {
                var ifaceData = NativeMethods.SP_DEVICE_INTERFACE_DATA.Create();
                if (!NativeMethods.SetupDiEnumDeviceInterfaces(set, IntPtr.Zero, ref guid, index, ref ifaceData))
                    break;
                index++;

                uint req = 0;
                NativeMethods.SetupDiGetDeviceInterfaceDetail(set, ref ifaceData, IntPtr.Zero, 0, out req, IntPtr.Zero);
                if (req == 0 || req > 65536) continue;

                IntPtr detail = Marshal.AllocHGlobal((int)req);
                try
                {
                    // cbSize：x86 为 5（4+1），x64 为 8；C# 进程为 x64，写 8
                    Marshal.WriteInt32(detail, IntPtr.Size == 8 ? 8 : 5);
                    if (!NativeMethods.SetupDiGetDeviceInterfaceDetail(set, ref ifaceData, detail, req, out _, IntPtr.Zero))
                        continue;

                    string path = Marshal.PtrToStringUni(IntPtr.Add(detail, 4)) ?? "";
                    IntPtr handle = NativeMethods.CreateFile(path,
                        NativeMethods.GENERIC_READ | NativeMethods.GENERIC_WRITE,
                        NativeMethods.FILE_SHARE_READ | NativeMethods.FILE_SHARE_WRITE,
                        IntPtr.Zero, NativeMethods.OPEN_EXISTING, 0, IntPtr.Zero);
                    if (handle == IntPtr.Zero || handle == new IntPtr(-1))
                    {
                        error = $"CreateFile 失败：Win32 {Marshal.GetLastWin32Error()}";
                        continue;
                    }

                    try
                    {
                        IntPtr outBuf = Marshal.AllocHGlobal(16);
                        try
                        {
                            if (NativeMethods.DeviceIoControl(handle, NativeMethods.IOCTL_PBTP_GET_INFO,
                                    IntPtr.Zero, 0, outBuf, 16, out uint bytes, IntPtr.Zero) && bytes >= 16)
                            {
                                protocolVersion = (uint)Marshal.ReadInt32(outBuf, 0);
                                driverVersion = (uint)Marshal.ReadInt32(outBuf, 4);
                                state = (uint)Marshal.ReadInt32(outBuf, 8);
                                inputMode = (uint)Marshal.ReadInt32(outBuf, 12);
                                if (protocolVersion != ExpectedProtocolVersion)
                                {
                                    error = $"驱动协议版本不匹配：{protocolVersion}";
                                    continue;
                                }
                                return true;
                            }
                            error = $"IOCTL_PBTP_GET_INFO 失败：Win32 {Marshal.GetLastWin32Error()}";
                        }
                        finally
                        {
                            Marshal.FreeHGlobal(outBuf);
                        }
                    }
                    finally
                    {
                        NativeMethods.CloseHandle(handle);
                    }
                }
                finally
                {
                    Marshal.FreeHGlobal(detail);
                }
            }
            error ??= "未找到已启用且可打开的控制接口（GUID {B7E4C2A1-3D59-4F68-9C21-8A6E5D0F1B23}）";
            return false;
        }
        finally
        {
            NativeMethods.SetupDiDestroyDeviceInfoList(set);
        }
    }

    // ==================== 外部进程与工具 ====================

    private int RunPnPUtil(string args, string label, out string output)
    {
        string pnputil = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System), "pnputil.exe");
        if (!File.Exists(pnputil)) pnputil = "pnputil.exe";

        var psi = new ProcessStartInfo(pnputil, args)
        {
            UseShellExecute = false,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            CreateNoWindow = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8
        };

        using var proc = Process.Start(psi)!;
        string stdout = proc.StandardOutput.ReadToEnd();
        string stderr = proc.StandardError.ReadToEnd();
        if (!proc.WaitForExit(120000))
        {
            try { proc.Kill(); } catch { }
            _log($"{label} 超时。");
            output = stdout + stderr;
            return -1;
        }
        output = (stdout + "\n" + stderr).Trim();
        _log($"{label} (exit {proc.ExitCode}): {output}");
        return proc.ExitCode;
    }

    /// <summary>
    /// 非管理员时以 runas 启动自身提权并等待完成；返回子进程退出码（用户取消 UAC 返回 1223）。
    /// </summary>
    public static int RunElevatedSelf(string args, out string? error)
    {
        error = null;
        try
        {
            string exe = Environment.ProcessPath ?? Application.ExecutablePath;
            var psi = new ProcessStartInfo(exe, args)
            {
                UseShellExecute = true,
                Verb = "runas",
                WorkingDirectory = AppContext.BaseDirectory,
            };
            using var proc = Process.Start(psi);
            if (proc == null)
            {
                error = "无法启动提权进程。";
                return 1;
            }
            proc.WaitForExit();
            return proc.ExitCode;
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            error = "用户取消了管理员权限（UAC）请求。";
            return 1223;
        }
        catch (Exception ex)
        {
            error = ex.Message;
            return 1;
        }
    }
}

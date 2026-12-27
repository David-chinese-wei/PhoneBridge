using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32;

namespace PhoneBridge.Video;

/// <summary>
/// Windows 11（build 22000+）Media Foundation 虚拟摄像头。
/// 需要先以管理员权限注册原生媒体源 DLL 的 COM CLSID（HKLM\SOFTWARE\Classes\CLSID），
/// 再由 <see cref="MfVirtualCameraSession"/> 调用 MFCreateVirtualCamera / IMFVirtualCamera.Start。
/// 设备名 "PhoneBridge Camera"，可在「Windows 相机」、OBS(Media Foundation)、Teams 等 MF 消费端使用。
/// </summary>
public static class MfVirtualCameraRegistration
{
    /// <summary>PhoneBridge.VCam 媒体源 COM CLSID（与 VirtualCameraMediaSourceActivate.h 保持一致）。</summary>
    public const string Clsid = "A7F3C2E1-5B4D-4E6F-9A1B-2C3D4E5F6071";

    public const string FriendlyName = "PhoneBridge Camera";

    private const string InprocKeyPath = @"SOFTWARE\Classes\CLSID\{" + Clsid + @"}\InprocServer32";

    private const string ClsidKeyPath = @"SOFTWARE\Classes\CLSID\{" + Clsid + "}";

    /// <summary>MF 虚拟摄像头 API（MFCreateVirtualCamera）仅 Windows 11 22000+ 提供。</summary>
    public static bool IsSupported => OperatingSystem.IsWindowsVersionAtLeast(10, 0, 22000);

    public static string DllPath => Path.Combine(AppContext.BaseDirectory, "PhoneBridgeVCamSource.dll");

    public static bool DllExists => File.Exists(DllPath);

    /// <summary>
    /// 读取当前注册状态：DLL 存在、InprocServer32 指向本程序目录的 DLL、ThreadingModel=Both。
    /// detail 为面向用户的说明。
    /// </summary>
    public static bool TryGetState(out bool registered, out string detail)
    {
        registered = false;
        if (!IsSupported)
        {
            detail = "当前系统不是 Windows 11（需要 build 22000+）";
            return false;
        }

        if (!File.Exists(DllPath))
        {
            detail = $"未找到 {DllPath}";
            return false;
        }

        try
        {
            using RegistryKey? key = Registry.LocalMachine.OpenSubKey(InprocKeyPath);
            if (key == null)
            {
                detail = "未注册（InprocServer32 不存在）";
                return false;
            }

            string? path = key.GetValue(null) as string;
            string? threading = key.GetValue("ThreadingModel") as string;
            if (string.IsNullOrWhiteSpace(path))
            {
                detail = "未注册（InprocServer32 默认值为空）";
                return false;
            }

            if (!File.Exists(path))
            {
                detail = $"注册指向的 DLL 不存在：{path}";
                return false;
            }

            if (!string.Equals(Path.GetFullPath(path), Path.GetFullPath(DllPath), StringComparison.OrdinalIgnoreCase))
            {
                detail = $"注册指向其他位置：{path}";
                return false;
            }

            if (!string.Equals(threading, "Both", StringComparison.OrdinalIgnoreCase))
            {
                detail = $"ThreadingModel 应为 Both（当前 {threading ?? "空"}）";
                return false;
            }

            registered = true;
            detail = $"已注册（{Path.GetFileName(DllPath)}）";
            return true;
        }
        catch (Exception ex)
        {
            detail = $"读取注册表失败：{ex.Message}";
            return false;
        }
    }

    public static bool IsRegistered()
    {
        TryGetState(out bool registered, out _);
        return registered;
    }

    /// <summary>注册（或修复）媒体源 COM 类：单个 UAC 提示导入 .reg 文件。</summary>
    public static SoftcamOperationResult Register()
    {
        if (!IsSupported)
        {
            return new SoftcamOperationResult { Success = false, Message = "仅 Windows 11（build 22000+）支持 Media Foundation 虚拟摄像头" };
        }

        if (!File.Exists(DllPath))
        {
            return new SoftcamOperationResult { Success = false, Message = $"未找到虚拟摄像头媒体源 DLL：{DllPath}" };
        }

        if (TryGetState(out bool already, out _) && already)
        {
            return new SoftcamOperationResult { Success = true, Message = $"已注册：{FriendlyName}" };
        }

        string dll = DllPath.Replace("\\", "\\\\").Replace("\"", "\\\"");
        string content = string.Join("\r\n", new[]
        {
            "Windows Registry Editor Version 5.00",
            "",
            "[HKEY_LOCAL_MACHINE\\" + InprocKeyPath + "]",
            "@=\"" + dll + "\"",
            "\"ThreadingModel\"=\"Both\"",
            "",
        });

        SoftcamOperationResult result = RunRegImport(content, register: true);
        if (!result.Success)
        {
            return result;
        }

        TryGetState(out bool nowRegistered, out string detail);
        if (!nowRegistered)
        {
            return new SoftcamOperationResult { Success = false, Message = $"注册后校验失败：{detail}" };
        }

        return new SoftcamOperationResult { Success = true, Message = $"Windows 11 虚拟摄像头已注册：{FriendlyName}（可在 Windows 相机中选择）" };
    }

    /// <summary>撤销 COM 类注册（单个 UAC 提示）。</summary>
    public static SoftcamOperationResult Unregister()
    {
        if (!IsSupported)
        {
            return new SoftcamOperationResult { Success = false, Message = "仅 Windows 11（build 22000+）支持 Media Foundation 虚拟摄像头" };
        }

        if (!TryGetState(out bool registered, out string detail) && detail.StartsWith("未注册", StringComparison.Ordinal))
        {
            return new SoftcamOperationResult { Success = true, Message = "虚拟摄像头尚未注册" };
        }

        string content = string.Join("\r\n", new[]
        {
            "Windows Registry Editor Version 5.00",
            "",
            "[-HKEY_LOCAL_MACHINE\\" + ClsidKeyPath + "]",
            "",
        });

        SoftcamOperationResult result = RunRegImport(content, register: false);
        if (result.Success)
        {
            return new SoftcamOperationResult { Success = true, Message = "Windows 11 虚拟摄像头注册已移除" };
        }

        return result;
    }

    private static SoftcamOperationResult RunRegImport(string content, bool register)
    {
        string temp = Path.Combine(Path.GetTempPath(), $"phonebridge-vcam-{Guid.NewGuid():N}.reg");
        try
        {
            // reg import 需要 UTF-16 LE（带 BOM）才能正确识别中文路径。
            File.WriteAllText(temp, content, new UnicodeEncoding(bigEndian: false, byteOrderMark: true));

            var psi = new ProcessStartInfo
            {
                FileName = Path.Combine(Environment.SystemDirectory, "reg.exe"),
                Arguments = $"import \"{temp}\" /reg:64",
                UseShellExecute = true,
                Verb = "runas",
                WindowStyle = ProcessWindowStyle.Hidden,
            };

            using Process? process = Process.Start(psi);
            if (process == null)
            {
                return new SoftcamOperationResult { Success = false, Message = "未能启动 reg.exe" };
            }

            if (!process.WaitForExit(60000))
            {
                try
                {
                    process.Kill();
                }
                catch
                {
                    // ignore
                }

                return new SoftcamOperationResult { Success = false, Message = "注册表导入超时（60s）" };
            }

            int exitCode = process.ExitCode;
            if (exitCode != 0)
            {
                return new SoftcamOperationResult
                {
                    Success = false,
                    ExitCode = exitCode,
                    Message = $"{(register ? "注册" : "注销")}失败（reg import 退出码 {exitCode}）",
                };
            }

            return new SoftcamOperationResult { Success = true, ExitCode = exitCode };
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            return new SoftcamOperationResult { Success = false, CancelledByUser = true, Message = "已取消管理员授权（UAC），虚拟摄像头注册未修改" };
        }
        catch (Exception ex)
        {
            return new SoftcamOperationResult { Success = false, Message = $"导入注册表失败：{ex.Message}" };
        }
        finally
        {
            try
            {
                if (File.Exists(temp))
                {
                    File.Delete(temp);
                }
            }
            catch
            {
                // ignore
            }
        }
    }
}

/// <summary>
/// IMFVirtualCamera 生命周期封装：MFCreateVirtualCamera 创建会话级(Session)软件虚拟摄像头，
/// Start 后系统可见（Windows 相机列表 / FrameServer 激活媒体源 DLL），Stop 后移除。
/// </summary>
public sealed class MfVirtualCameraSession : IDisposable
{
    private IntPtr _camera;

    public bool IsRunning { get; private set; }

    public string LastError { get; private set; } = string.Empty;

    [DllImport("mfsensorgroup.dll", ExactSpelling = true, CharSet = CharSet.Unicode)]
    private static extern int MFCreateVirtualCamera(
        int type,
        int lifetime,
        int access,
        string friendlyName,
        string sourceId,
        IntPtr categories,
        uint categoryCount,
        out IntPtr virtualCamera);

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    private delegate int StartDelegate(IntPtr self, IntPtr callback);

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    private delegate int StopDelegate(IntPtr self);

    private const int StartVtableIndex = 36; // IUnknown 3 + IMFAttributes 30 + AddDeviceSourceInfo/AddProperty/AddRegistryEntry 3
    private const int StopVtableIndex = 37;

    public bool Start()
    {
        if (IsRunning)
        {
            return true;
        }

        if (!MfVirtualCameraRegistration.IsSupported)
        {
            LastError = "当前系统不支持 Media Foundation 虚拟摄像头（需要 Windows 11 build 22000+）";
            return false;
        }

        if (_camera == IntPtr.Zero)
        {
            // type=0 SoftwareCameraSource, lifetime=0 Session, access=0 CurrentUser
            int hr = MFCreateVirtualCamera(
                0,
                0,
                0,
                MfVirtualCameraRegistration.FriendlyName,
                "{" + MfVirtualCameraRegistration.Clsid + "}",
                IntPtr.Zero,
                0,
                out IntPtr camera);

            if (hr < 0 || camera == IntPtr.Zero)
            {
                LastError = $"MFCreateVirtualCamera 失败: 0x{hr:X8} {DescribeHr(hr)}";
                if (camera != IntPtr.Zero)
                {
                    Marshal.Release(camera);
                }

                return false;
            }

            _camera = camera;
        }

        int startHr;
        try
        {
            startHr = InvokeStart(_camera, IntPtr.Zero);
        }
        catch (Exception ex)
        {
            LastError = $"调用 IMFVirtualCamera.Start 异常: {ex.Message}";
            return false;
        }

        if (startHr < 0)
        {
            LastError = $"IMFVirtualCamera.Start 失败: 0x{startHr:X8} {DescribeHr(startHr)}";
            return false;
        }

        IsRunning = true;
        LastError = string.Empty;
        return true;
    }

    public void Stop()
    {
        if (_camera == IntPtr.Zero)
        {
            IsRunning = false;
            return;
        }

        if (IsRunning)
        {
            try
            {
                int hr = InvokeStop(_camera);
                if (hr < 0)
                {
                    LastError = $"IMFVirtualCamera.Stop 失败: 0x{hr:X8} {DescribeHr(hr)}";
                }
            }
            catch (Exception ex)
            {
                LastError = $"调用 IMFVirtualCamera.Stop 异常: {ex.Message}";
            }
        }

        IsRunning = false;
    }

    public void Dispose()
    {
        try
        {
            Stop();
        }
        catch
        {
            // ignore
        }

        if (_camera != IntPtr.Zero)
        {
            try
            {
                Marshal.Release(_camera);
            }
            catch
            {
                // ignore
            }

            _camera = IntPtr.Zero;
        }
    }

    private static int InvokeStart(IntPtr camera, IntPtr callback)
    {
        IntPtr vtable = Marshal.ReadIntPtr(camera);
        IntPtr fn = Marshal.ReadIntPtr(vtable, StartVtableIndex * IntPtr.Size);
        var start = Marshal.GetDelegateForFunctionPointer<StartDelegate>(fn);
        return start(camera, callback);
    }

    private static int InvokeStop(IntPtr camera)
    {
        IntPtr vtable = Marshal.ReadIntPtr(camera);
        IntPtr fn = Marshal.ReadIntPtr(vtable, StopVtableIndex * IntPtr.Size);
        var stop = Marshal.GetDelegateForFunctionPointer<StopDelegate>(fn);
        return stop(camera);
    }

    private static string DescribeHr(int hr)
    {
        try
        {
            return Marshal.GetExceptionForHR(hr)?.Message?.Replace("\r", " ").Replace("\n", " ").Trim() ?? string.Empty;
        }
        catch
        {
            return string.Empty;
        }
    }
}

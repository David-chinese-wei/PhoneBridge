using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;

namespace PhoneBridge.Video;

public sealed class SoftcamOperationResult
{
    public bool Success { get; init; }
    public string Message { get; init; } = string.Empty;
    public int? ExitCode { get; init; }
    public bool CancelledByUser { get; init; }
}

/// <summary>
/// softcam 驱动注册/注销/可加载性检查。
/// Register/Unregister 以管理员权限（UAC runas）运行 softcam_installer.exe register|unregister "&lt;softcam.dll 绝对路径&gt;"。
/// 用户取消 UAC 返回 CancelledByUser=true 与提示。
/// </summary>
public static class SoftcamRegistration
{
    private const int ErrorCancelled = 1223;

    public static string BaseDirectory => AppContext.BaseDirectory;

    public static string DllPath => Path.Combine(BaseDirectory, "softcam.dll");

    public static string InstallerPath => Path.Combine(BaseDirectory, "softcam_installer.exe");

    public static string LicensePath => Path.Combine(BaseDirectory, "LICENSE");

    /// <summary>判断 softcam.dll 是否可被当前进程加载（NativeLibrary.TryLoad）。</summary>
    public static bool TryLoad(out string? error)
    {
        error = null;
        string path = DllPath;
        if (!File.Exists(path))
        {
            error = $"未找到 {path}";
            return false;
        }

        try
        {
            if (NativeLibrary.TryLoad(path, out IntPtr handle))
            {
                NativeLibrary.Free(handle);
                return true;
            }

            error = $"NativeLibrary.TryLoad 失败：{path}";
            return false;
        }
        catch (Exception ex)
        {
            error = ex.Message;
            return false;
        }
    }

    /// <summary>驱动状态：已加载 / 未加载（附原因）。</summary>
    public static string GetDriverStatusText(out bool loaded)
    {
        loaded = TryLoad(out string? error);
        return loaded ? "已加载（softcam.dll 可用）" : $"未加载（{error}）";
    }

    /// <summary>注册 softcam DirectShow 虚拟摄像头（需要管理员权限）。</summary>
    public static SoftcamOperationResult Register() => RunInstaller("register");

    /// <summary>注销 softcam 虚拟摄像头（需要管理员权限）。</summary>
    public static SoftcamOperationResult Unregister() => RunInstaller("unregister");

    private static SoftcamOperationResult RunInstaller(string verb)
    {
        string installer = InstallerPath;
        string dll = DllPath;
        if (!File.Exists(installer))
        {
            return new SoftcamOperationResult { Success = false, Message = $"未找到 softcam_installer.exe：{installer}" };
        }

        if (!File.Exists(dll))
        {
            return new SoftcamOperationResult { Success = false, Message = $"未找到 softcam.dll：{dll}" };
        }

        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = installer,
                Arguments = $"{verb} \"{dll}\"",
                UseShellExecute = true,
                Verb = "runas",
            };

            using Process? process = Process.Start(psi);
            if (process == null)
            {
                return new SoftcamOperationResult { Success = false, Message = "未能启动 softcam_installer.exe" };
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

                return new SoftcamOperationResult { Success = false, Message = "softcam_installer.exe 执行超时（60s）" };
            }

            int? exitCode = null;
            try
            {
                exitCode = process.ExitCode;
            }
            catch
            {
                // ShellExecute 启动时个别环境读不到退出码
            }

            if (exitCode.HasValue && exitCode.Value != 0)
            {
                return new SoftcamOperationResult
                {
                    Success = false,
                    ExitCode = exitCode,
                    Message = $"{verb} 失败（退出码 {exitCode.Value}）",
                };
            }

            string message = verb == "register"
                ? "softcam 虚拟摄像头驱动注册完成（设备名 \"Softcam\"）"
                : "softcam 虚拟摄像头驱动已注销";
            return new SoftcamOperationResult { Success = true, ExitCode = exitCode, Message = message };
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == ErrorCancelled)
        {
            return new SoftcamOperationResult
            {
                Success = false,
                CancelledByUser = true,
                Message = "已取消管理员授权（UAC），驱动注册未修改",
            };
        }
        catch (Exception ex)
        {
            return new SoftcamOperationResult { Success = false, Message = $"运行 softcam_installer.exe 失败：{ex.Message}" };
        }
    }
}

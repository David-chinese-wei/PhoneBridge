using System.Runtime.InteropServices;
using System.Text.Json;

namespace PhoneBridge.TouchpadDriver;

internal static class Program
{
    [STAThread]
    private static int Main(string[] args)
    {
        ApplicationConfiguration.Initialize();

        var opts = CliOptions.Parse(args);
        string baseDir = AppContext.BaseDirectory;
        var logLines = new List<string>();

        void Log(string msg)
        {
            logLines.Add($"[{DateTime.Now:HH:mm:ss.fff}] {msg}");
            if (!opts.Silent)
            {
                try { Console.WriteLine(msg); } catch { }
            }
        }

        string? logFile = null;
        if (opts.Silent || opts.Install || opts.Uninstall || opts.Repair)
        {
            try
            {
                string logDir = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData),
                    "PhoneBridge", "Logs");
                Directory.CreateDirectory(logDir);
                logFile = Path.Combine(logDir, opts.Uninstall ? "touchpad-driver-uninstall.log" : "touchpad-driver-install.log");
            }
            catch { }
        }

        int rc;
        if (!opts.Install && !opts.Uninstall && !opts.Repair && !opts.Status)
        {
            // 无参数（或双击运行）：打开图形界面
            Application.EnableVisualStyles();
            using var form = new InstallerForm(opts.DriverDir);
            Application.Run(form);
            return 0;
        }

        // 安装/卸载需要管理员权限：非管理员自动通过 UAC 提权重新调用自身
        if ((opts.Install || opts.Uninstall || opts.Repair) && !DriverInstaller.IsAdministrator())
        {
            if (!opts.Silent)
            {
                NativeMethods.AttachConsole(NativeMethods.ATTACH_PARENT_PROCESS);
            }
            string childArgs = opts.BuildElevatedArgs();
            rc = DriverInstaller.RunElevatedSelf(childArgs, out string? elevErr);
            if (rc != 0)
            {
                Log(elevErr ?? $"提权进程退出码 {rc}");
            }
            return rc;
        }

        if (!opts.Silent)
        {
            NativeMethods.AttachConsole(NativeMethods.ATTACH_PARENT_PROCESS);
        }

        var installer = new DriverInstaller(Log);
        if (opts.Status)
        {
            var st = installer.GetStatus(baseDir, opts.DriverDir);
            string json = JsonSerializer.Serialize(st, new JsonSerializerOptions { WriteIndented = true });
            Log(json);
            if (!string.IsNullOrEmpty(opts.StatusFile))
            {
                File.WriteAllText(opts.StatusFile!, json);
            }
            return st.IsFullyInstalled ? 0 : 10;
        }

        if (opts.Repair || opts.Uninstall)
        {
            rc = installer.Uninstall(baseDir, opts.DriverDir, removeCertificate: !opts.Repair);
            if (opts.Uninstall)
            {
                if (logFile != null) TryWriteLog(logFile, logLines);
                return opts.IgnoreErrors ? 0 : rc;
            }
        }

        rc = installer.Install(baseDir, opts.DriverDir);
        if (logFile != null) TryWriteLog(logFile, logLines);
        return opts.IgnoreErrors ? 0 : rc;
    }

    private static void TryWriteLog(string path, List<string> lines)
    {
        try
        {
            File.WriteAllText(path, string.Join(Environment.NewLine, lines) + Environment.NewLine);
        }
        catch
        {
            // 写日志失败不影响主流程退出码
        }
    }

    private sealed class CliOptions
    {
        public bool Install;
        public bool Uninstall;
        public bool Repair;
        public bool Status;
        public bool Silent;
        public bool IgnoreErrors;
        public string? DriverDir;
        public string? StatusFile;

        public static CliOptions Parse(string[] args)
        {
            var o = new CliOptions();
            for (int i = 0; i < args.Length; i++)
            {
                string a = args[i].ToLowerInvariant();
                switch (a)
                {
                    case "--install": o.Install = true; break;
                    case "--uninstall": o.Uninstall = true; break;
                    case "--repair": o.Repair = true; break;
                    case "--status": o.Status = true; break;
                    case "--silent": o.Silent = true; break;
                    case "--ignore-errors": o.IgnoreErrors = true; break;
                    case "--driver-dir" when i + 1 < args.Length: o.DriverDir = args[++i]; break;
                    case "--status-file" when i + 1 < args.Length: o.StatusFile = args[++i]; break;
                }
            }
            return o;
        }

        public string BuildElevatedArgs()
        {
            var parts = new List<string>();
            if (Install) parts.Add("--install");
            if (Uninstall) parts.Add("--uninstall");
            if (Repair) parts.Add("--repair");
            if (Status) parts.Add("--status");
            parts.Add("--silent");
            if (IgnoreErrors) parts.Add("--ignore-errors");
            if (!string.IsNullOrEmpty(DriverDir))
            {
                parts.Add($"--driver-dir \"{DriverDir}\"");
            }
            if (!string.IsNullOrEmpty(StatusFile))
            {
                parts.Add($"--status-file \"{StatusFile}\"");
            }
            return string.Join(" ", parts);
        }
    }
}

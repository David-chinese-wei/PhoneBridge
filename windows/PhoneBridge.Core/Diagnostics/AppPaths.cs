namespace PhoneBridge.Core.Diagnostics;

/// <summary>应用数据目录：%APPDATA%\PhoneBridge。测试可通过 OverrideDataDirectory 重定向。</summary>
public static class AppPaths
{
    public static string? OverrideDataDirectory { get; set; }

    public static string DataDirectory
    {
        get
        {
            if (!string.IsNullOrEmpty(OverrideDataDirectory))
            {
                return OverrideDataDirectory;
            }

            return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "PhoneBridge");
        }
    }

    public static string LogsDirectory => Path.Combine(DataDirectory, "logs");
    public static string SettingsFile => Path.Combine(DataDirectory, "settings.json");
    public static string DevicesFile => Path.Combine(DataDirectory, "devices.json");
    public static string IdentityFile => Path.Combine(DataDirectory, "identity.json");

    public static void EnsureDataDirectory()
    {
        Directory.CreateDirectory(DataDirectory);
    }
}

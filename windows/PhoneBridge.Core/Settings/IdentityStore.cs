using System.Security.Cryptography;
using System.Text.Json;
using System.Text.RegularExpressions;
using PhoneBridge.Core.Diagnostics;

namespace PhoneBridge.Core.Settings;

/// <summary>本机持久化标识：windows-&lt;16位hex&gt;，保存在 %APPDATA%\PhoneBridge\identity.json。</summary>
public static partial class IdentityStore
{
    private sealed class IdentityFile
    {
        public string ServerId { get; set; } = string.Empty;
    }

    [GeneratedRegex("^windows-[0-9a-f]{16}$")]
    private static partial Regex ServerIdRegex();

    public static string GetOrCreateServerId(string? filePath = null)
    {
        string path = string.IsNullOrEmpty(filePath) ? AppPaths.IdentityFile : filePath;
        try
        {
            if (File.Exists(path))
            {
                var existing = JsonSerializer.Deserialize<IdentityFile>(File.ReadAllText(path), SettingsStore.AppJsonOptions);
                if (existing != null && IsValidServerId(existing.ServerId))
                {
                    return existing.ServerId;
                }
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"读取本机标识失败，将重新生成: {ex.Message}");
        }

        string id = "windows-" + Convert.ToHexString(RandomNumberGenerator.GetBytes(8)).ToLowerInvariant();
        try
        {
            string? dir = Path.GetDirectoryName(path);
            if (!string.IsNullOrEmpty(dir))
            {
                Directory.CreateDirectory(dir);
            }

            File.WriteAllText(path, JsonSerializer.Serialize(new IdentityFile { ServerId = id }, SettingsStore.AppJsonOptions));
        }
        catch (Exception ex)
        {
            AppLog.Warn($"写入本机标识失败: {ex.Message}");
        }

        return id;
    }

    public static bool IsValidServerId(string? id) => !string.IsNullOrEmpty(id) && ServerIdRegex().IsMatch(id);
}

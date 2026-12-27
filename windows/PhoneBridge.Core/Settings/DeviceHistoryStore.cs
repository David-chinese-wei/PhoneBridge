using System.Text.Json;
using PhoneBridge.Core.Diagnostics;

namespace PhoneBridge.Core.Settings;

/// <summary>历史设备记录。</summary>
public sealed class DeviceRecord
{
    public string DeviceId { get; set; } = string.Empty;
    public string Name { get; set; } = string.Empty;
    public string? Model { get; set; }
    public string Role { get; set; } = "android";
    public string LastIp { get; set; } = string.Empty;
    public int LastPort { get; set; } = 47811;
    public DateTimeOffset LastConnectedAt { get; set; } = DateTimeOffset.Now;
    public string ConnectionMode { get; set; } = "Wi-Fi";

    public string DisplayName => string.IsNullOrWhiteSpace(Name) ? (string.IsNullOrWhiteSpace(DeviceId) ? "未知设备" : DeviceId) : Name;
}

/// <summary>设备历史 %APPDATA%\PhoneBridge\devices.json。</summary>
public sealed class DeviceHistoryStore
{
    private readonly object _sync = new();
    private readonly string _filePath;
    private List<DeviceRecord> _records = new();

    public DeviceHistoryStore(string? filePath = null)
    {
        _filePath = string.IsNullOrEmpty(filePath) ? AppPaths.DevicesFile : filePath;
        Load();
    }

    public string FilePath => _filePath;

    public IReadOnlyList<DeviceRecord> GetAll()
    {
        lock (_sync)
        {
            return _records.Select(Clone).ToList();
        }
    }

    public void Record(DeviceRecord record)
    {
        if (record == null) return;
        lock (_sync)
        {
            string key = string.IsNullOrEmpty(record.DeviceId)
                ? $"{record.Name}|{record.LastIp}"
                : record.DeviceId;
            var existing = _records.FirstOrDefault(r =>
                (!string.IsNullOrEmpty(record.DeviceId) && r.DeviceId == record.DeviceId) ||
                (string.IsNullOrEmpty(r.DeviceId) && r.Name == record.Name && r.LastIp == record.LastIp));
            if (existing != null)
            {
                existing.Name = record.Name;
                existing.Model = record.Model;
                existing.Role = record.Role;
                existing.LastIp = record.LastIp;
                existing.LastPort = record.LastPort;
                existing.LastConnectedAt = record.LastConnectedAt;
                existing.ConnectionMode = record.ConnectionMode;
                if (!string.IsNullOrEmpty(record.DeviceId))
                {
                    existing.DeviceId = record.DeviceId;
                }
            }
            else
            {
                _records.Add(Clone(record));
            }

            _records = _records
                .OrderByDescending(r => r.LastConnectedAt)
                .Take(20)
                .ToList();
            Save();
        }
    }

    public void Remove(string deviceId)
    {
        lock (_sync)
        {
            if (_records.RemoveAll(r => r.DeviceId == deviceId) > 0)
            {
                Save();
            }
        }
    }

    private void Load()
    {
        try
        {
            if (File.Exists(_filePath))
            {
                var list = JsonSerializer.Deserialize<List<DeviceRecord>>(File.ReadAllText(_filePath), SettingsStore.AppJsonOptions);
                if (list != null)
                {
                    _records = list;
                }
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"读取设备历史失败: {ex.Message}");
            _records = new List<DeviceRecord>();
        }
    }

    private void Save()
    {
        try
        {
            string? dir = Path.GetDirectoryName(_filePath);
            if (!string.IsNullOrEmpty(dir))
            {
                Directory.CreateDirectory(dir);
            }

            string temp = _filePath + ".tmp";
            File.WriteAllText(temp, JsonSerializer.Serialize(_records, SettingsStore.AppJsonOptions));
            File.Move(temp, _filePath, overwrite: true);
        }
        catch (Exception ex)
        {
            AppLog.Warn($"写入设备历史失败: {ex.Message}");
        }
    }

    private static DeviceRecord Clone(DeviceRecord r) => new()
    {
        DeviceId = r.DeviceId,
        Name = r.Name,
        Model = r.Model,
        Role = r.Role,
        LastIp = r.LastIp,
        LastPort = r.LastPort,
        LastConnectedAt = r.LastConnectedAt,
        ConnectionMode = r.ConnectionMode,
    };
}

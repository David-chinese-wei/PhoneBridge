using System.Security.Cryptography;
using System.Text.Json;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;

namespace PhoneBridge.Core.Settings;

/// <summary>应用设置，持久化到 %APPDATA%\PhoneBridge\settings.json。</summary>
public sealed class AppSettings
{
    public int Port { get; set; } = ProtocolConstants.DefaultTcpPort;
    public string Pin { get; set; } = string.Empty;
    public string ServerName { get; set; } = Environment.MachineName;
    public int VideoWidth { get; set; } = 1280;
    public int VideoHeight { get; set; } = 720;
    public int VideoFps { get; set; } = 30;
    /// <summary>视频编码：h264（手机 MediaCodec 硬编，默认）或 mjpeg（兼容回退）。</summary>
    public string VideoFormat { get; set; } = "h264";
    public int MicSampleRate { get; set; } = 44100;
    public int SpeakerSampleRate { get; set; } = 48000;
    public bool VirtualCameraEnabled { get; set; } = true;
    /// <summary>画面手动旋转附加角度（0/90/180/270，顺时针，叠加在手机上报的 rotation 元数据之上）。</summary>
    public int VideoRotationOffset { get; set; } = 0;
    public string VirtualMicDevice { get; set; } = string.Empty;
    public string AdbPath { get; set; } = string.Empty;
    public bool MinimizeToTrayOnClose { get; set; } = true;
    public bool StartWithWindows { get; set; } = false;
    /// <summary>手机触控板模块：允许已连接手机通过触控板通道注入鼠标/触控输入。</summary>
    public bool TouchpadEnabled { get; set; } = true;
    public double TouchpadCursorSensitivity { get; set; } = 1.5;
    public double TouchpadScrollSensitivity { get; set; } = 1.0;
    public double TouchpadPinchSensitivity { get; set; } = 1.0;
    /// <summary>手机电脑键盘模块：允许已连接手机调用默认输入法向电脑注入文本与快捷键。</summary>
    public bool KeyboardEnabled { get; set; } = true;

    public AppSettings Clone() => (AppSettings)MemberwiseClone();

    public VideoConfig ToVideoConfig() => new()
    {
        Width = VideoWidth,
        Height = VideoHeight,
        Fps = VideoFps,
        Format = VideoFormat ?? "h264",
    };

    public AudioConfig ToMicConfig() => new()
    {
        SampleRate = MicSampleRate,
        Channels = 1,
        Format = "pcm_s16le",
    };

    public AudioConfig ToSpeakerConfig() => new()
    {
        SampleRate = SpeakerSampleRate,
        Channels = 2,
        Format = "pcm_s16le",
    };

    public void Sanitize()
    {
        if (Port < 1 || Port > 65535) Port = ProtocolConstants.DefaultTcpPort;
        if (ServerName == null || ServerName.Trim().Length == 0) ServerName = Environment.MachineName;
        ServerName = ServerName.Trim();
        Pin = (Pin ?? string.Empty).Trim();
        if (VideoWidth < 160 || VideoWidth > 3840) VideoWidth = 1280;
        if (VideoHeight < 120 || VideoHeight > 2160) VideoHeight = 720;
        if (VideoFps != 15 && VideoFps != 24 && VideoFps != 25 && VideoFps != 30 && VideoFps != 60) VideoFps = 30;
        if (!string.Equals(VideoFormat, "mjpeg", StringComparison.OrdinalIgnoreCase)) VideoFormat = "h264";
        if (MicSampleRate != 16000 && MicSampleRate != 44100 && MicSampleRate != 48000) MicSampleRate = 44100;
        if (SpeakerSampleRate != 44100 && SpeakerSampleRate != 48000) SpeakerSampleRate = 48000;
        VideoRotationOffset = ((VideoRotationOffset % 360) + 360) % 360;
        if (VideoRotationOffset % 90 != 0) VideoRotationOffset = 0;
        VirtualMicDevice ??= string.Empty;
        AdbPath ??= string.Empty;
    }
}

/// <summary>settings.json 读写（原子写入）。首次运行生成随机 4 位 PIN。</summary>
public sealed class SettingsStore
{
    public string FilePath { get; }

    public SettingsStore(string? filePath = null)
    {
        FilePath = string.IsNullOrEmpty(filePath) ? AppPaths.SettingsFile : filePath;
    }

    public AppSettings Load()
    {
        try
        {
            if (File.Exists(FilePath))
            {
                string json = File.ReadAllText(FilePath);
                var loaded = JsonSerializer.Deserialize<AppSettings>(json, AppJsonOptions);
                if (loaded != null)
                {
                    loaded.Sanitize();
                    return loaded;
                }
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"读取设置失败，将重新生成默认设置: {ex.Message}");
        }

        var fresh = new AppSettings
        {
            Pin = GeneratePin(),
        };
        fresh.Sanitize();
        try
        {
            Save(fresh);
        }
        catch (Exception ex)
        {
            AppLog.Warn($"写入默认设置失败: {ex.Message}");
        }

        return fresh;
    }

    public void Save(AppSettings settings)
    {
        ArgumentNullException.ThrowIfNull(settings);
        settings.Sanitize();
        string? dir = Path.GetDirectoryName(FilePath);
        if (!string.IsNullOrEmpty(dir))
        {
            Directory.CreateDirectory(dir);
        }

        string json = JsonSerializer.Serialize(settings, AppJsonOptions);
        string temp = FilePath + ".tmp";
        File.WriteAllText(temp, json);
        File.Move(temp, FilePath, overwrite: true);
    }

    public static string GeneratePin()
    {
        int value = RandomNumberGenerator.GetInt32(1000, 10000);
        return value.ToString();
    }

    internal static readonly JsonSerializerOptions AppJsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        WriteIndented = true,
        ReadCommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true,
    };
}

using System.Text.Json;
using System.Text.Json.Serialization;

namespace PhoneBridge.Core.Protocol;

/// <summary>视频流配置（协议 §5.1）。rotation 为顺时针角度，mirror 为水平镜像。</summary>
public sealed class VideoConfig : IEquatable<VideoConfig>
{
    public int Width { get; set; } = 1280;
    public int Height { get; set; } = 720;
    public int Fps { get; set; } = 30;
    public string Format { get; set; } = "mjpeg";

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingDefault)]
    public int Rotation { get; set; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingDefault)]
    public bool Mirror { get; set; }

    public VideoConfig Clone() => new()
    {
        Width = Width,
        Height = Height,
        Fps = Fps,
        Format = string.IsNullOrEmpty(Format) ? "mjpeg" : Format,
        Rotation = Rotation,
        Mirror = Mirror,
    };

    public VideoConfig Normalized()
    {
        var c = Clone();
        if (c.Width <= 0) c.Width = 1280;
        if (c.Height <= 0) c.Height = 720;
        if (c.Fps <= 0) c.Fps = 30;
        c.Rotation = ((c.Rotation % 360) + 360) % 360;
        if (c.Rotation != 0 && c.Rotation != 90 && c.Rotation != 180 && c.Rotation != 270) c.Rotation = 0;
        return c;
    }

    public bool Equals(VideoConfig? other)
    {
        if (other is null) return false;
        return Width == other.Width
               && Height == other.Height
               && Fps == other.Fps
               && string.Equals(Format ?? "mjpeg", other.Format ?? "mjpeg", StringComparison.OrdinalIgnoreCase)
               && Rotation == other.Rotation
               && Mirror == other.Mirror;
    }

    public override bool Equals(object? obj) => obj is VideoConfig other && Equals(other);

    public override int GetHashCode() => HashCode.Combine(Width, Height, Fps, Rotation, Mirror, Format?.ToLowerInvariant());

    public override string ToString() => $"{Width}x{Height}@{Fps} rot={Rotation} mirror={Mirror}";
}

/// <summary>音频流配置（协议 §5.2 / §5.3）。PCM16LE。</summary>
public sealed class AudioConfig : IEquatable<AudioConfig>
{
    public int SampleRate { get; set; } = 48000;
    public int Channels { get; set; } = 2;
    public string Format { get; set; } = "pcm_s16le";

    public AudioConfig Clone() => new()
    {
        SampleRate = SampleRate,
        Channels = Channels,
        Format = string.IsNullOrEmpty(Format) ? "pcm_s16le" : Format,
    };

    public AudioConfig Normalized()
    {
        var c = Clone();
        if (c.SampleRate <= 0) c.SampleRate = 48000;
        if (c.Channels <= 0) c.Channels = 1;
        return c;
    }

    public bool Equals(AudioConfig? other)
    {
        if (other is null) return false;
        return SampleRate == other.SampleRate
               && Channels == other.Channels
               && string.Equals(Format ?? "pcm_s16le", other.Format ?? "pcm_s16le", StringComparison.OrdinalIgnoreCase);
    }

    public override bool Equals(object? obj) => obj is AudioConfig other && Equals(other);

    public override int GetHashCode() => HashCode.Combine(SampleRate, Channels, (Format ?? "pcm_s16le").ToLowerInvariant());

    public override string ToString() => $"{SampleRate}Hz/{Channels}ch/{Format}";
}

/// <summary>HELLO.capabilities。</summary>
public sealed class ClientCapabilities
{
    public List<string> Video { get; set; } = new() { "mjpeg" };
    public bool Mic { get; set; } = true;
    public bool Speaker { get; set; } = true;
    /// <summary>是否支持蓝牙链路 Opus 音频压缩（Concentus）。</summary>
    public bool OpusAudio { get; set; } = true;
}

/// <summary>HELLO / HELLO_ACK 中的三通道初始配置集合（video / mic / speaker）。</summary>
public sealed class StreamConfigSet
{
    public VideoConfig? Video { get; set; }
    public AudioConfig? Mic { get; set; }
    public AudioConfig? Speaker { get; set; }

    public StreamConfigSet Clone() => new()
    {
        Video = Video?.Clone(),
        Mic = Mic?.Clone(),
        Speaker = Speaker?.Clone(),
    };
}

/// <summary>
/// 蓝牙链路能力协商（HELLO / HELLO_ACK 可选字段，旧端自动忽略）：
/// 基线兼容 Bluetooth 4.2 BR/EDR + SPP RFCOMM；5.0~5.4 设备可声明更高版本，
/// 实际传输按双方 min(spec) 与 min(maxFrameBytes) 保守执行，保证 4.2 设备互通。
/// </summary>
public sealed class BluetoothInfo
{
    /// <summary>支持的最低蓝牙规范版本，固定 4.2。</summary>
    public string MinSpec { get; set; } = "4.2";
    /// <summary>本机蓝牙控制器规范版本（如 4.2 / 5.0 / 5.4）。</summary>
    public string Spec { get; set; } = "4.2";
    /// <summary>物理传输：br-edr（SPP RFCOMM 依赖 BR/EDR，BLE-only 设备不支持）。</summary>
    public string Transport { get; set; } = "br-edr";
    /// <summary>应用层协议：spp（RFCOMM 串口仿真）。</summary>
    public string Profile { get; set; } = "spp";
    /// <summary>服务端注册的 SDP 服务 UUID。</summary>
    public string? Uuid { get; set; }
    /// <summary>单帧建议上限（BT 4.2 老栈保守值 1013 字节，链路层自行分片重组）。</summary>
    public int MaxFrameBytes { get; set; } = 1013;
    /// <summary>本连接是否使用加密 RFCOMM（null 表示未声明/由系统决定）。</summary>
    public bool? Encrypted { get; set; }

    public static BluetoothInfo ForLink(string? uuid, bool? encrypted)
        => new() { Uuid = uuid, Encrypted = encrypted };
}

/// <summary>HELLO（type=0x01）。</summary>
public sealed class HelloMessage
{
    public int Protocol { get; set; } = ProtocolConstants.ProtocolVersion;
    public string Role { get; set; } = "windows";
    public string DeviceId { get; set; } = string.Empty;
    public string Name { get; set; } = string.Empty;
    public string? Model { get; set; }
    public string? OsVersion { get; set; }
    public int? Sdk { get; set; }
    public string AppVersion { get; set; } = ProtocolConstants.AppVersion;
    public string Pin { get; set; } = string.Empty;
    /// <summary>本连接使用的物理链路：wifi / usb / bt；旧客户端省略时按远端地址推断。</summary>
    public string? Link { get; set; }
    public ClientCapabilities Capabilities { get; set; } = new();
    public StreamConfigSet Config { get; set; } = new();
    /// <summary>可选：蓝牙 4.2–5.4 能力声明（仅 bt 链路有意义，旧端忽略）。</summary>
    public BluetoothInfo? Bluetooth { get; set; }
}

/// <summary>HELLO_ACK（type=0x02）。失败时只填 protocol / ok / code / message。</summary>
public sealed class HelloAckMessage
{
    public int Protocol { get; set; } = ProtocolConstants.ProtocolVersion;
    public bool Ok { get; set; }
    public string? Code { get; set; }
    public string? Message { get; set; }
    public string? ServerId { get; set; }
    public string? Name { get; set; }
    public string? SessionId { get; set; }
    public bool? PinRequired { get; set; }
    public long? ServerTimeMs { get; set; }
    public StreamConfigSet? Config { get; set; }
    /// <summary>服务端识别到的本会话链路类型：wifi / usb / bt。</summary>
    public string? Link { get; set; }
    /// <summary>服务端声明支持 Opus 蓝牙音频压缩（仅双方均支持且链路为 bt 时启用）。</summary>
    public bool? OpusAudio { get; set; }
    /// <summary>可选：服务端蓝牙 4.2–5.4 能力声明。</summary>
    public BluetoothInfo? Bluetooth { get; set; }
}

/// <summary>STREAM_STATE（type=0x12）。config 为通道相关的 JSON 对象。</summary>
public sealed class StreamStateMessage
{
    public string Channel { get; set; } = string.Empty;
    public string State { get; set; } = "off";
    public JsonElement? Config { get; set; }
    public string? Reason { get; set; }

    public static StreamStateMessage Off(string channel, string? reason = null) => new()
    {
        Channel = channel,
        State = "off",
        Reason = reason,
    };

    public static StreamStateMessage VideoOn(VideoConfig config, string? reason = null) => new()
    {
        Channel = StreamChannelNames.Video,
        State = "on",
        Config = JsonSerializer.SerializeToElement(config, ProtocolJson.Options),
        Reason = reason,
    };

    public static StreamStateMessage AudioOn(string channel, AudioConfig config, string? reason = null) => new()
    {
        Channel = channel,
        State = "on",
        Config = JsonSerializer.SerializeToElement(config, ProtocolJson.Options),
        Reason = reason,
    };

    public bool TryGetVideoConfig(out VideoConfig config)
    {
        config = new VideoConfig();
        if (Config is not { } element || element.ValueKind != JsonValueKind.Object)
        {
            return false;
        }

        try
        {
            var parsed = element.Deserialize<VideoConfig>(ProtocolJson.Options);
            if (parsed == null) return false;
            config = parsed.Normalized();
            return true;
        }
        catch (JsonException)
        {
            return false;
        }
    }

    public bool TryGetAudioConfig(out AudioConfig config)
    {
        config = new AudioConfig();
        if (Config is not { } element || element.ValueKind != JsonValueKind.Object)
        {
            return false;
        }

        try
        {
            var parsed = element.Deserialize<AudioConfig>(ProtocolJson.Options);
            if (parsed == null) return false;
            config = parsed.Normalized();
            return true;
        }
        catch (JsonException)
        {
            return false;
        }
    }
}

/// <summary>STATS（type=0x30），每秒一次。</summary>
public sealed class StatsMessage
{
    public double Fps { get; set; }
    public double VideoKbps { get; set; }
    public double AudioKbps { get; set; }
    public long DroppedVideo { get; set; }
    public long DroppedAudio { get; set; }
    public double RttMs { get; set; }
    public double MediaQueueMs { get; set; }
}

/// <summary>CONTROL（type=0x40）控制命令。</summary>
public sealed class ControlMessage
{
    public string Command { get; set; } = string.Empty;
    public int? Width { get; set; }
    public int? Height { get; set; }
    public int? Fps { get; set; }
    public bool? Running { get; set; }
    /// <summary>视频质量（JPEG 30..90）。</summary>
    public int? Quality { get; set; }
    /// <summary>最大宽度。</summary>
    public int? MaxWidth { get; set; }
    public string? Mode { get; set; }
    public bool? Touch { get; set; }
    public int? SrcWidth { get; set; }
    public int? SrcHeight { get; set; }
    public double? X { get; set; }
    public double? Y { get; set; }
    public int? Dx { get; set; }
    public int? Dy { get; set; }
    public int? Wheel { get; set; }
    public string? Facing { get; set; }
    public bool? On { get; set; }
    public int? SampleRate { get; set; }
    public int? Channels { get; set; }
    public double? Volume { get; set; }
    /// <summary>media_state 命令：电脑是否正在输出声音（供手机播放器显示）。</summary>
    public bool? Playing { get; set; }
    /// <summary>media_state 命令：系统输出电平 RMS 0..1（可视化）。</summary>
    public double? Level { get; set; }
    /// <summary>media_state 命令：手机麦克风输入到电脑后的电平 RMS 0..1（供手机端显示麦克风 dBFS）。</summary>
    public double? MicLevel { get; set; }
    /// <summary>media_state：当前曲名 / 艺术家（来自 Windows 媒体会话，可能为空）。</summary>
    public string? Title { get; set; }
    public string? Artist { get; set; }
    /// <summary>media_state：播放位置/总时长（毫秒）。media_seek 命令：目标位置（毫秒）。</summary>
    public long? PositionMs { get; set; }
    public long? DurationMs { get; set; }
    /// <summary>media_state：是否存在系统媒体会话。</summary>
    public bool? HasSession { get; set; }
    /// <summary>media_state：专辑封面 JPEG 的 base64（仅在变化或每 5 秒补发时携带，避免每 400ms 重传）。</summary>
    public string? Cover { get; set; }
    /// <summary>media_state：封面内容哈希；none 表示当前曲目无封面。</summary>
    public string? CoverHash { get; set; }
    /// <summary>pc_stats：CPU 使用率（0..100）、内存已用/总量（MB）、系统运行秒数。</summary>
    public double? CpuPercent { get; set; }
    public int? MemUsedMb { get; set; }
    public int? MemTotalMb { get; set; }
    public long? UptimeSec { get; set; }
    /// <summary>pc_stats：网络下行/上行（kbps，全部物理网卡汇总）。</summary>
    public double? NetDownKbps { get; set; }
    public double? NetUpKbps { get; set; }
    /// <summary>pc_stats：系统盘可用/总容量（GB）。</summary>
    public double? DiskFreeGb { get; set; }
    public double? DiskTotalGb { get; set; }
    /// <summary>pc_stats：CPU 标称频率（MHz）、逻辑处理器数。</summary>
    public int? CpuFreqMhz { get; set; }
    public int? CpuLogical { get; set; }
    /// <summary>pc_stats：电脑主机名、系统版本描述。</summary>
    public string? PcName { get; set; }
    public string? OsCaption { get; set; }
    /// <summary>pc_stats：任务管理器同源 GPU / 磁盘 / 活动网卡指标。</summary>
    public double? GpuPercent { get; set; }
    public double? DiskActivePercent { get; set; }
    public double? DiskReadKbps { get; set; }
    public double? DiskWriteKbps { get; set; }
    public string? ActiveNicName { get; set; }
    public double? MemCommitMb { get; set; }
    public double? MemCommitLimitMb { get; set; }
    public string? StatsSource { get; set; }
    /// <summary>media_key 命令：play_pause / next / prev / stop / mute。</summary>
    public string? Key { get; set; }
    /// <summary>pc_action 命令：action ∈ lock/show_desktop/task_manager/sleep/shutdown/restart/screenshot/explorer/settings/alt_tab/run/launch。</summary>
    public string? Action { get; set; }
    /// <summary>pc_action（action=launch）时目标应用：browser/vscode/blender/terminal/explorer/settings。</summary>
    public string? Target { get; set; }
    /// <summary>process_list 请求：排序方式 cpu / mem / name / pid。</summary>
    public string? Sort { get; set; }
    /// <summary>process_list 请求/响应：条数上限与系统进程总数。</summary>
    public int? Limit { get; set; }
    public int? Total { get; set; }
    /// <summary>process_list 响应：进程条目（真实系统数据）。</summary>
    public List<ProcessEntry>? Processes { get; set; }
    /// <summary>process_kill 请求/响应：目标 PID 与执行结果。</summary>
    public int? Pid { get; set; }
    public bool? Ok { get; set; }
    /// <summary>clipboard 命令：同步的纯文本内容。</summary>
    public string? Text { get; set; }
    /// <summary>clipboard_history 响应：最近剪贴板条目（最新在前，已去重）。</summary>
    public List<ClipboardEntry>? Items { get; set; }
    /// <summary>screenshot_data 命令：本次截图请求 id。</summary>
    public string? Id { get; set; }
    /// <summary>screenshot_data 命令：图片 MIME（image/jpeg）。</summary>
    public string? Mime { get; set; }
    /// <summary>screenshot_data 命令：base64 编码的图片字节。</summary>
    public string? Data { get; set; }
    /// <summary>screenshot_data 命令：截屏失败时的错误描述。</summary>
    public string? Error { get; set; }
    /// <summary>mijia_status / mijia_qr 命令：是否已登录米家。</summary>
    public bool? LoggedIn { get; set; }
    /// <summary>mijia_status 命令：米家凭证过期时间（Unix 毫秒，0 表示未登录）。</summary>
    public long? ExpireMs { get; set; }
    /// <summary>mijia_qr 命令：登录二维码 PNG 的 base64。</summary>
    public string? QrPng { get; set; }
    /// <summary>mijia_qr 命令：二维码内容（小米登录 loginUrl）。</summary>
    public string? LoginUrl { get; set; }
    /// <summary>mijia_poll 命令：pending / ok / expired / error。</summary>
    public string? Status { get; set; }
    /// <summary>mijia_devices 命令：米家设备列表（全部来自小米云端真实数据）。</summary>
    public List<MiJiaDeviceEntry>? Devices { get; set; }
    /// <summary>mijia_get / mijia_set 请求：设备 did。</summary>
    public string? Did { get; set; }
    /// <summary>mijia_get / mijia_set 请求：MIoT 属性 siid / piid（开关默认 2 / 1）。</summary>
    public int? Siid { get; set; }
    public int? Piid { get; set; }
    /// <summary>mijia_get / mijia_set 请求：属性值（布尔 / 数值 / 字符串，原样透传）。</summary>
    public JsonElement? Value { get; set; }
    /// <summary>扩展字段（如 link_plan 的 routes / link_mbps / audio_priority）。</summary>
    [System.Text.Json.Serialization.JsonExtensionData]
    public Dictionary<string, JsonElement>? Extra { get; set; }
}

/// <summary>clipboard_history 响应中的单条剪贴板历史（真实收发记录）。</summary>
public sealed class ClipboardEntry
{
    public string Text { get; set; } = string.Empty;
    /// <summary>入队时间（Unix 毫秒）。</summary>
    public long Ts { get; set; }
    /// <summary>来源：pc = 电脑复制，phone = 手机复制。</summary>
    public string Source { get; set; } = "pc";
}

/// <summary>process_list 响应中的单条进程信息（全部来自本机真实采样）。</summary>
public sealed class ProcessEntry
{
    public int Pid { get; set; }
    public string Name { get; set; } = string.Empty;
    public string App { get; set; } = string.Empty;
    /// <summary>CPU 占用百分比（两次采样增量 / 总时间 / 逻辑核心数）。</summary>
    public double Cpu { get; set; }
    /// <summary>工作集内存（MB）。</summary>
    public double MemMb { get; set; }
    /// <summary>启动时间（Unix 秒，取不到为 0）。</summary>
    public long StartedAt { get; set; }
    /// <summary>主窗口标题（无窗口为空）。</summary>
    public string? Window { get; set; }
    /// <summary>是否受保护（关键系统进程 / PhoneBridge 自身，不允许结束）。</summary>
    public bool Protected { get; set; }
}

/// <summary>mijia_devices 响应中的单台米家设备（来自小米云端，未发现的设备不会出现）。</summary>
public sealed class MiJiaDeviceEntry
{
    /// <summary>设备 did（云端唯一标识，可能为纯数字字符串）。</summary>
    public string Did { get; set; } = string.Empty;
    public string Name { get; set; } = string.Empty;
    public string Model { get; set; } = string.Empty;
    public bool Online { get; set; } = true;
    /// <summary>局域网 IP（米家云端未提供时为空）。</summary>
    [JsonPropertyName("localip")]
    public string LocalIp { get; set; } = string.Empty;
    /// <summary>默认开关属性：siid=2 / piid=1。</summary>
    public int Siid { get; set; } = 2;
    public int Piid { get; set; } = 1;
    /// <summary>开关状态是否已从云端回读（false 表示尚未读到，界面不做猜测）。</summary>
    public bool HasPower { get; set; }
    /// <summary>云端回读到的开关值（HasPower=true 时有效）。</summary>
    public bool Power { get; set; }
}

/// <summary>ERROR（type=0x60）。</summary>
public sealed class ErrorMessage
{
    public string Code { get; set; } = string.Empty;
    public string? Message { get; set; }
}

/// <summary>BYE（type=0x7F）。</summary>
public sealed class ByeMessage
{
    public string? Reason { get; set; }
}

using PhoneBridge.Core.Protocol;

namespace PhoneBridge.Core.Session;

/// <summary>PC 端管理的三条流通道。</summary>
public enum StreamChannel
{
    Video = 0,
    Microphone = 1,
    Speaker = 2,
}

public static class StreamChannels
{
    public static string ToProtocolName(this StreamChannel channel) => channel switch
    {
        StreamChannel.Video => StreamChannelNames.Video,
        StreamChannel.Microphone => StreamChannelNames.Microphone,
        StreamChannel.Speaker => StreamChannelNames.Speaker,
        _ => StreamChannelNames.Video,
    };

    public static string ToDisplayName(this StreamChannel channel) => channel switch
    {
        StreamChannel.Video => "摄像头",
        StreamChannel.Microphone => "麦克风",
        StreamChannel.Speaker => "扬声器",
        _ => channel.ToString(),
    };

    public static bool TryParse(string? name, out StreamChannel channel)
    {
        switch (name)
        {
            case StreamChannelNames.Video:
                channel = StreamChannel.Video;
                return true;
            case StreamChannelNames.Microphone:
                channel = StreamChannel.Microphone;
                return true;
            case StreamChannelNames.Speaker:
                channel = StreamChannel.Speaker;
                return true;
            default:
                channel = StreamChannel.Video;
                return false;
        }
    }
}

/// <summary>某一时刻通道的实际生效状态与配置快照。</summary>
public sealed class ChannelState
{
    public StreamChannel Channel { get; init; }
    public bool IsOn { get; init; }
    public VideoConfig? Video { get; init; }
    public AudioConfig? Audio { get; init; }

    public StreamStateMessage ToMessage()
    {
        string name = Channel.ToProtocolName();
        if (!IsOn)
        {
            return StreamStateMessage.Off(name);
        }

        return Channel == StreamChannel.Video
            ? StreamStateMessage.VideoOn(Video ?? new VideoConfig())
            : StreamStateMessage.AudioOn(name, Audio ?? new AudioConfig());
    }

    public string DescribeConfig()
    {
        if (Channel == StreamChannel.Video)
        {
            return Video?.ToString() ?? "-";
        }

        return Audio?.ToString() ?? "-";
    }
}

/// <summary>会话指标快照（PC 视角）。</summary>
public sealed class SessionMetrics
{
    // 累计接收（手机 → 电脑）
    public long TotalVideoFrames { get; set; }
    public long TotalVideoBytes { get; set; }
    public long TotalMicFrames { get; set; }
    public long TotalMicBytes { get; set; }

    // 累计发送（电脑 → 手机，扬声器回传）
    public long TotalTxAudioFrames { get; set; }
    public long TotalTxAudioBytes { get; set; }

    // 最近 1 秒速率
    public double RxFps { get; set; }
    public double RxVideoKbps { get; set; }
    public double RxAudioKbps { get; set; }
    public double TxAudioKbps { get; set; }

    public long DroppedVideo { get; set; }
    public long DroppedAudio { get; set; }
    public double RttMs { get; set; }
    public double MediaQueueMs { get; set; }

    public int QueueVideo { get; set; }
    public int QueueMic { get; set; }
    public int QueueSpeaker { get; set; }
    public int QueueControl { get; set; }

    public StatsMessage? RemoteStats { get; set; }

    public SessionMetrics Clone() => (SessionMetrics)MemberwiseClone();
}

/// <summary>服务端/拨号方共享的本端选项与初始流配置。</summary>
public sealed class ServerOptions
{
    public int Port { get; set; } = ProtocolConstants.DefaultTcpPort;
    public string Pin { get; set; } = string.Empty;
    public string ServerName { get; set; } = Environment.MachineName;
    public string ServerId { get; set; } = string.Empty;
    public string AppVersion { get; set; } = ProtocolConstants.AppVersion;
    public VideoConfig VideoConfig { get; set; } = new() { Width = 1280, Height = 720, Fps = 30 };
    public AudioConfig MicConfig { get; set; } = new() { SampleRate = 44100, Channels = 1 };
    public AudioConfig SpeakerConfig { get; set; } = new() { SampleRate = 48000, Channels = 2 };

    public int MaxPinAttempts { get; set; } = 5;
    public TimeSpan HandshakeTimeout { get; set; } = TimeSpan.FromSeconds(10);
    public TimeSpan HeartbeatInterval { get; set; } = TimeSpan.FromSeconds(2);
    public TimeSpan DeadTimeout { get; set; } = TimeSpan.FromSeconds(10);
    public TimeSpan StatsInterval { get; set; } = TimeSpan.FromSeconds(1);

    public StreamConfigSet BuildConfigSet() => new()
    {
        Video = VideoConfig.Clone(),
        Mic = MicConfig.Clone(),
        Speaker = SpeakerConfig.Clone(),
    };

    public HelloMessage BuildHello(string? pin, string role = "windows", string? model = null, string? osVersion = null)
    {
        return new HelloMessage
        {
            Protocol = ProtocolConstants.ProtocolVersion,
            Role = role,
            DeviceId = ServerId,
            Name = ServerName,
            Model = model,
            OsVersion = osVersion,
            AppVersion = AppVersion,
            Pin = pin ?? string.Empty,
            Capabilities = new ClientCapabilities { Video = new List<string> { "h264", "mjpeg" }, Mic = true, Speaker = true },
            Config = BuildConfigSet(),
        };
    }
}

/// <summary>握手/拨号失败。Code 取协议 code 或 connect_failed / timeout。</summary>
public sealed class HandshakeException : Exception
{
    public string Code { get; }

    public HandshakeException(string code, string message) : base(message)
    {
        Code = code;
    }
}

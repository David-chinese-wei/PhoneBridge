namespace PhoneBridge.Core.Protocol;

/// <summary>PhoneBridge Core Protocol v1 常量。</summary>
public static class ProtocolConstants
{
    public const byte ProtocolVersion = 1;
    public const int HeaderSize = 24;
    public const int MaxPayloadLength = 8388608;
    public const int DefaultTcpPort = 47811;
    public const int DiscoveryUdpPort = 47810;
    public const string Magic = "PBRG";
    public const string ProductName = "PhoneBridge";
    public const string CompanyName = "点星科技";
    public const string AppVersion = "1.2.35";
}

/// <summary>消息类型（帧头 type 字段）。</summary>
public static class MessageTypes
{
    public const byte Hello = 0x01;
    public const byte HelloAck = 0x02;
    public const byte StreamStart = 0x10;
    public const byte StreamStop = 0x11;
    public const byte StreamState = 0x12;
    public const byte VideoFrame = 0x20;
    public const byte AudioFrame = 0x21;
    /// <summary>电脑画面投屏帧（电脑 → 手机，负载为单帧 JPEG）。</summary>
    public const byte ScreenFrame = 0x22;
    public const byte Stats = 0x30;
    public const byte Control = 0x40;
    public const byte Heartbeat = 0x50;
    public const byte HeartbeatAck = 0x51;
    public const byte Error = 0x60;
    public const byte Touchpad = 0x61;
    public const byte Keyboard = 0x62;
    public const byte Bye = 0x7F;
}

/// <summary>通道号（帧头 channel 字段）。</summary>
public static class Channels
{
    public const byte Control = 0;
    public const byte Video = 1;
    public const byte Microphone = 2;
    public const byte Speaker = 3;
    public const byte Heartbeat = 4;
    /// <summary>电脑画面投屏通道。</summary>
    public const byte Screen = 5;
}

/// <summary>帧头 flags 位定义。</summary>
public static class FrameFlags
{
    public const byte None = 0x00;
    public const byte Keyframe = 0x01;
    public const byte Json = 0x02;
    /// <summary>AUDIO_FRAME 负载为 Opus 包（蓝牙低带宽链路压缩）。</summary>
    public const byte OpusAudio = 0x04;
    /// <summary>VIDEO_FRAME 负载为 H.264 Annex-B 码流（硬件编码）；未置位则为 MJPEG。</summary>
    public const byte H264Video = 0x08;
}

/// <summary>STREAM_STATE 中使用的通道名称。</summary>
public static class StreamChannelNames
{
    public const string Video = "video";
    public const string Microphone = "microphone";
    public const string Speaker = "speaker";
}

using System.Text;
using System.Text.Json;
using PhoneBridge.Core.Protocol;
using Xunit;

namespace PhoneBridge.Tests;

public class MessageTests
{
    private const string HelloExampleJson = """
    {
      "protocol": 1,
      "role": "android",
      "deviceId": "android-3f2a9c1b7d4e5f60",
      "name": "Redmi Note 9",
      "model": "Redmi Note 9",
      "osVersion": "6.0.1",
      "sdk": 23,
      "appVersion": "1.0.0",
      "pin": "1234",
      "capabilities": { "video": ["mjpeg"], "mic": true, "speaker": true },
      "config": {
        "video":   { "width": 1280, "height": 720, "fps": 30, "format": "mjpeg" },
        "mic":     { "sampleRate": 44100, "channels": 1, "format": "pcm_s16le" },
        "speaker": { "sampleRate": 48000, "channels": 2, "format": "pcm_s16le" }
      }
    }
    """;

    [Fact]
    public void Hello_Deserialize_FromProtocolExample()
    {
        HelloMessage? hello = ProtocolJson.Deserialize<HelloMessage>(HelloExampleJson);
        Assert.NotNull(hello);
        Assert.Equal(1, hello!.Protocol);
        Assert.Equal("android", hello.Role);
        Assert.Equal("android-3f2a9c1b7d4e5f60", hello.DeviceId);
        Assert.Equal("Redmi Note 9", hello.Name);
        Assert.Equal("Redmi Note 9", hello.Model);
        Assert.Equal("6.0.1", hello.OsVersion);
        Assert.Equal(23, hello.Sdk);
        Assert.Equal("1.0.0", hello.AppVersion);
        Assert.Equal("1234", hello.Pin);
        Assert.Equal(new[] { "mjpeg" }, hello.Capabilities.Video);
        Assert.True(hello.Capabilities.Mic);
        Assert.True(hello.Capabilities.Speaker);
        Assert.Equal(1280, hello.Config.Video!.Width);
        Assert.Equal(720, hello.Config.Video.Height);
        Assert.Equal(30, hello.Config.Video.Fps);
        Assert.Equal("mjpeg", hello.Config.Video.Format);
        Assert.Equal(0, hello.Config.Video.Rotation);
        Assert.False(hello.Config.Video.Mirror);
        Assert.Equal(44100, hello.Config.Mic!.SampleRate);
        Assert.Equal(1, hello.Config.Mic.Channels);
        Assert.Equal("pcm_s16le", hello.Config.Mic.Format);
        Assert.Equal(48000, hello.Config.Speaker!.SampleRate);
        Assert.Equal(2, hello.Config.Speaker.Channels);
        Assert.Equal("pcm_s16le", hello.Config.Speaker.Format);
    }

    [Fact]
    public void Hello_Serialize_UsesProtocolCamelCaseFieldNames()
    {
        var hello = new HelloMessage
        {
            Role = "windows",
            DeviceId = "windows-0123456789abcdef",
            Name = "DESKTOP-ABC",
            Model = "PC",
            OsVersion = "Windows 11",
            AppVersion = "1.0.0",
            Pin = "4321",
            Capabilities = new ClientCapabilities { Video = new List<string> { "mjpeg" }, Mic = true, Speaker = false },
            Config = new StreamConfigSet
            {
                Video = new VideoConfig { Width = 640, Height = 480, Fps = 24, Format = "mjpeg" },
                Mic = new AudioConfig { SampleRate = 44100, Channels = 1, Format = "pcm_s16le" },
                Speaker = new AudioConfig { SampleRate = 48000, Channels = 2, Format = "pcm_s16le" },
            },
        };

        string json = ProtocolJson.Serialize(hello);
        using var doc = JsonDocument.Parse(json);
        JsonElement root = doc.RootElement;

        Assert.Equal(1, root.GetProperty("protocol").GetInt32());
        Assert.Equal("windows", root.GetProperty("role").GetString());
        Assert.Equal("windows-0123456789abcdef", root.GetProperty("deviceId").GetString());
        Assert.Equal("DESKTOP-ABC", root.GetProperty("name").GetString());
        Assert.Equal("PC", root.GetProperty("model").GetString());
        Assert.Equal("Windows 11", root.GetProperty("osVersion").GetString());
        Assert.Equal("1.0.0", root.GetProperty("appVersion").GetString());
        Assert.Equal("4321", root.GetProperty("pin").GetString());
        Assert.Equal("mjpeg", root.GetProperty("capabilities").GetProperty("video")[0].GetString());
        Assert.True(root.GetProperty("capabilities").GetProperty("mic").GetBoolean());
        Assert.False(root.GetProperty("capabilities").GetProperty("speaker").GetBoolean());
        Assert.Equal(640, root.GetProperty("config").GetProperty("video").GetProperty("width").GetInt32());
        Assert.Equal(480, root.GetProperty("config").GetProperty("video").GetProperty("height").GetInt32());
        Assert.Equal(24, root.GetProperty("config").GetProperty("video").GetProperty("fps").GetInt32());
        Assert.Equal("mjpeg", root.GetProperty("config").GetProperty("video").GetProperty("format").GetString());
        Assert.Equal(44100, root.GetProperty("config").GetProperty("mic").GetProperty("sampleRate").GetInt32());
        Assert.Equal(1, root.GetProperty("config").GetProperty("mic").GetProperty("channels").GetInt32());
        Assert.Equal("pcm_s16le", root.GetProperty("config").GetProperty("mic").GetProperty("format").GetString());
        Assert.Equal(48000, root.GetProperty("config").GetProperty("speaker").GetProperty("sampleRate").GetInt32());
        Assert.Equal(2, root.GetProperty("config").GetProperty("speaker").GetProperty("channels").GetInt32());
        Assert.Equal("pcm_s16le", root.GetProperty("config").GetProperty("speaker").GetProperty("format").GetString());

        HelloMessage? roundTrip = ProtocolJson.Deserialize<HelloMessage>(json);
        Assert.NotNull(roundTrip);
        Assert.Equal(hello.DeviceId, roundTrip!.DeviceId);
        Assert.Equal(hello.Config.Video.Width, roundTrip.Config.Video!.Width);
        Assert.Equal(hello.Config.Speaker.Channels, roundTrip.Config.Speaker!.Channels);
    }

    [Fact]
    public void Hello_IgnoresUnknownFields()
    {
        string json = HelloExampleJson.TrimEnd();
        json = json[..^1] + ", \"futureField\": { \"nested\": [1, 2, 3] }, \"anotherUnknown\": \"x\" }";

        HelloMessage? hello = ProtocolJson.Deserialize<HelloMessage>(json);
        Assert.NotNull(hello);
        Assert.Equal("Redmi Note 9", hello!.Name);
        Assert.Equal(1280, hello.Config.Video!.Width);
    }

    [Fact]
    public void VideoConfig_RotationAndMirror_OmittedWhenDefault_IncludedWhenSet()
    {
        var plain = new VideoConfig { Width = 1280, Height = 720, Fps = 30, Format = "mjpeg" };
        string plainJson = ProtocolJson.Serialize(plain);
        Assert.DoesNotContain("rotation", plainJson);
        Assert.DoesNotContain("mirror", plainJson);

        var full = new VideoConfig { Width = 1280, Height = 720, Fps = 30, Format = "mjpeg", Rotation = 90, Mirror = true };
        string fullJson = ProtocolJson.Serialize(full);
        Assert.Contains("\"rotation\":90", fullJson);
        Assert.Contains("\"mirror\":true", fullJson);

        VideoConfig? parsed = ProtocolJson.Deserialize<VideoConfig>(fullJson);
        Assert.NotNull(parsed);
        Assert.Equal(90, parsed!.Rotation);
        Assert.True(parsed.Mirror);
        Assert.True(full.Equals(parsed));
    }

    [Fact]
    public void HelloAck_Success_RoundTrip()
    {
        var ack = new HelloAckMessage
        {
            Protocol = 1,
            Ok = true,
            ServerId = "windows-a1b2c3d4e5f60718",
            Name = "DESKTOP-ABC",
            SessionId = "6f1c2a3e-5b7d-4a90-9e21-0c3d4e5f6071",
            PinRequired = true,
            ServerTimeMs = 1798265236000,
            Config = new StreamConfigSet
            {
                Video = new VideoConfig { Width = 1280, Height = 720, Fps = 30, Format = "mjpeg" },
                Mic = new AudioConfig { SampleRate = 44100, Channels = 1, Format = "pcm_s16le" },
                Speaker = new AudioConfig { SampleRate = 48000, Channels = 2, Format = "pcm_s16le" },
            },
        };

        string json = ProtocolJson.Serialize(ack);
        using var doc = JsonDocument.Parse(json);
        JsonElement root = doc.RootElement;
        Assert.Equal(1, root.GetProperty("protocol").GetInt32());
        Assert.True(root.GetProperty("ok").GetBoolean());
        Assert.Equal("windows-a1b2c3d4e5f60718", root.GetProperty("serverId").GetString());
        Assert.Equal("DESKTOP-ABC", root.GetProperty("name").GetString());
        Assert.Equal("6f1c2a3e-5b7d-4a90-9e21-0c3d4e5f6071", root.GetProperty("sessionId").GetString());
        Assert.True(root.GetProperty("pinRequired").GetBoolean());
        Assert.Equal(1798265236000, root.GetProperty("serverTimeMs").GetInt64());
        Assert.Equal(1280, root.GetProperty("config").GetProperty("video").GetProperty("width").GetInt32());

        HelloAckMessage? parsed = ProtocolJson.Deserialize<HelloAckMessage>(json);
        Assert.NotNull(parsed);
        Assert.True(parsed!.Ok);
        Assert.Equal("DESKTOP-ABC", parsed.Name);
        Assert.True(parsed.PinRequired);
        Assert.Equal(44100, parsed.Config!.Mic!.SampleRate);
    }

    [Fact]
    public void HelloAck_Failure_HasCodeAndMessage_NoSuccessFields()
    {
        var nack = new HelloAckMessage { Ok = false, Code = "pin_invalid", Message = "PIN 不正确" };
        string json = ProtocolJson.Serialize(nack);
        using var doc = JsonDocument.Parse(json);
        JsonElement root = doc.RootElement;
        Assert.Equal(1, root.GetProperty("protocol").GetInt32());
        Assert.False(root.GetProperty("ok").GetBoolean());
        Assert.Equal("pin_invalid", root.GetProperty("code").GetString());
        Assert.Equal("PIN 不正确", root.GetProperty("message").GetString());
        Assert.False(root.TryGetProperty("sessionId", out _));
        Assert.False(root.TryGetProperty("config", out _));

        HelloAckMessage? parsed = ProtocolJson.Deserialize<HelloAckMessage>(json);
        Assert.NotNull(parsed);
        Assert.False(parsed!.Ok);
        Assert.Equal("pin_invalid", parsed.Code);
        Assert.Equal("PIN 不正确", parsed.Message);
    }

    [Fact]
    public void StreamState_Off_OmitsConfig_AndRoundTrips()
    {
        StreamStateMessage msg = StreamStateMessage.Off(StreamChannelNames.Video);
        string json = ProtocolJson.Serialize(msg);
        using var doc = JsonDocument.Parse(json);
        Assert.Equal("video", doc.RootElement.GetProperty("channel").GetString());
        Assert.Equal("off", doc.RootElement.GetProperty("state").GetString());
        Assert.False(doc.RootElement.TryGetProperty("config", out _));

        StreamStateMessage? parsed = ProtocolJson.Deserialize<StreamStateMessage>(json);
        Assert.NotNull(parsed);
        Assert.Equal("video", parsed!.Channel);
        Assert.Equal("off", parsed.State);
        Assert.Null(parsed.Config);
    }

    [Fact]
    public void StreamState_VideoOn_WithRotationMirror_RoundTrips()
    {
        var cfg = new VideoConfig { Width = 1280, Height = 720, Fps = 30, Format = "mjpeg", Rotation = 270, Mirror = true };
        StreamStateMessage msg = StreamStateMessage.VideoOn(cfg);
        string json = ProtocolJson.Serialize(msg);
        using var doc = JsonDocument.Parse(json);
        JsonElement config = doc.RootElement.GetProperty("config");
        Assert.Equal(1280, config.GetProperty("width").GetInt32());
        Assert.Equal(720, config.GetProperty("height").GetInt32());
        Assert.Equal(30, config.GetProperty("fps").GetInt32());
        Assert.Equal("mjpeg", config.GetProperty("format").GetString());
        Assert.Equal(270, config.GetProperty("rotation").GetInt32());
        Assert.True(config.GetProperty("mirror").GetBoolean());

        StreamStateMessage? parsed = ProtocolJson.Deserialize<StreamStateMessage>(json);
        Assert.NotNull(parsed);
        Assert.Equal("video", parsed!.Channel);
        Assert.Equal("on", parsed.State);
        Assert.True(parsed.TryGetVideoConfig(out VideoConfig parsedCfg));
        Assert.Equal(cfg, parsedCfg);
    }

    [Fact]
    public void StreamState_AudioOn_RoundTrips_ForMicrophoneAndSpeaker()
    {
        var mic = new AudioConfig { SampleRate = 44100, Channels = 1, Format = "pcm_s16le" };
        StreamStateMessage msg = StreamStateMessage.AudioOn(StreamChannelNames.Microphone, mic);
        string json = ProtocolJson.Serialize(msg);
        using var doc = JsonDocument.Parse(json);
        Assert.Equal("microphone", doc.RootElement.GetProperty("channel").GetString());
        Assert.Equal("on", doc.RootElement.GetProperty("state").GetString());
        Assert.Equal(44100, doc.RootElement.GetProperty("config").GetProperty("sampleRate").GetInt32());
        Assert.Equal(1, doc.RootElement.GetProperty("config").GetProperty("channels").GetInt32());
        Assert.Equal("pcm_s16le", doc.RootElement.GetProperty("config").GetProperty("format").GetString());

        StreamStateMessage? parsed = ProtocolJson.Deserialize<StreamStateMessage>(json);
        Assert.NotNull(parsed);
        Assert.True(parsed!.TryGetAudioConfig(out AudioConfig parsedCfg));
        Assert.Equal(mic, parsedCfg);
    }

    [Fact]
    public void StreamState_IgnoresUnknownFields()
    {
        const string json = "{\"channel\":\"speaker\",\"state\":\"on\",\"config\":{\"sampleRate\":48000,\"channels\":2,\"format\":\"pcm_s16le\",\"extra\":123},\"reason\":\"test\",\"future\":true}";
        StreamStateMessage? parsed = ProtocolJson.Deserialize<StreamStateMessage>(json);
        Assert.NotNull(parsed);
        Assert.Equal("speaker", parsed!.Channel);
        Assert.Equal("on", parsed.State);
        Assert.Equal("test", parsed.Reason);
        Assert.True(parsed.TryGetAudioConfig(out AudioConfig cfg));
        Assert.Equal(48000, cfg.SampleRate);
        Assert.Equal(2, cfg.Channels);
    }

    [Fact]
    public void Stats_RoundTrip_WithProtocolFieldNames()
    {
        var stats = new StatsMessage
        {
            Fps = 29.4,
            VideoKbps = 2310.5,
            AudioKbps = 705.6,
            DroppedVideo = 0,
            DroppedAudio = 2,
            RttMs = 8.2,
            MediaQueueMs = 0,
        };
        string json = ProtocolJson.Serialize(stats);
        using var doc = JsonDocument.Parse(json);
        JsonElement root = doc.RootElement;
        Assert.Equal(29.4, root.GetProperty("fps").GetDouble(), 3);
        Assert.Equal(2310.5, root.GetProperty("videoKbps").GetDouble(), 3);
        Assert.Equal(705.6, root.GetProperty("audioKbps").GetDouble(), 3);
        Assert.Equal(0, root.GetProperty("droppedVideo").GetInt64());
        Assert.Equal(2, root.GetProperty("droppedAudio").GetInt64());
        Assert.Equal(8.2, root.GetProperty("rttMs").GetDouble(), 3);
        Assert.Equal(0, root.GetProperty("mediaQueueMs").GetDouble(), 3);

        StatsMessage? parsed = ProtocolJson.Deserialize<StatsMessage>(json);
        Assert.NotNull(parsed);
        Assert.Equal(29.4, parsed!.Fps, 3);
        Assert.Equal(2310.5, parsed.VideoKbps, 3);
        Assert.Equal(705.6, parsed.AudioKbps, 3);
        Assert.Equal(2, parsed.DroppedAudio);
        Assert.Equal(8.2, parsed.RttMs, 3);
    }

    [Fact]
    public void Control_SetVideoConfig_RoundTrips()
    {
        var cmd = new ControlMessage { Command = "set_video_config", Width = 640, Height = 480, Fps = 30 };
        string json = ProtocolJson.Serialize(cmd);
        using var doc = JsonDocument.Parse(json);
        Assert.Equal("set_video_config", doc.RootElement.GetProperty("command").GetString());
        Assert.Equal(640, doc.RootElement.GetProperty("width").GetInt32());
        Assert.Equal(480, doc.RootElement.GetProperty("height").GetInt32());
        Assert.Equal(30, doc.RootElement.GetProperty("fps").GetInt32());
        Assert.False(doc.RootElement.TryGetProperty("on", out _));

        ControlMessage? parsed = ProtocolJson.Deserialize<ControlMessage>(json);
        Assert.NotNull(parsed);
        Assert.Equal("set_video_config", parsed!.Command);
        Assert.Equal(640, parsed.Width);
        Assert.Equal(480, parsed.Height);
        Assert.Equal(30, parsed.Fps);
    }

    [Fact]
    public void Control_SetSpeakerConfig_AndTorch_RoundTrip()
    {
        var speaker = new ControlMessage { Command = "set_speaker_config", SampleRate = 44100, Channels = 2 };
        string json = ProtocolJson.Serialize(speaker);
        using var doc = JsonDocument.Parse(json);
        Assert.Equal(44100, doc.RootElement.GetProperty("sampleRate").GetInt32());
        Assert.Equal(2, doc.RootElement.GetProperty("channels").GetInt32());
        ControlMessage? parsed = ProtocolJson.Deserialize<ControlMessage>(json);
        Assert.Equal("set_speaker_config", parsed!.Command);
        Assert.Equal(44100, parsed.SampleRate);
        Assert.Equal(2, parsed.Channels);

        var torch = new ControlMessage { Command = "set_torch", On = false };
        string torchJson = ProtocolJson.Serialize(torch);
        using var torchDoc = JsonDocument.Parse(torchJson);
        Assert.Equal("set_torch", torchDoc.RootElement.GetProperty("command").GetString());
        Assert.False(torchDoc.RootElement.GetProperty("on").GetBoolean());
        ControlMessage? torchParsed = ProtocolJson.Deserialize<ControlMessage>(torchJson);
        Assert.False(torchParsed!.On);
    }

    [Fact]
    public void Control_Clipboard_And_ScreenshotData_RoundTrip()
    {
        var clip = new ControlMessage { Command = "clipboard", Text = "手机复制的文本" };
        string clipJson = ProtocolJson.Serialize(clip);
        using (var doc = JsonDocument.Parse(clipJson))
        {
            Assert.Equal("clipboard", doc.RootElement.GetProperty("command").GetString());
            Assert.Equal("手机复制的文本", doc.RootElement.GetProperty("text").GetString());
        }

        ControlMessage? clipParsed = ProtocolJson.Deserialize<ControlMessage>(clipJson);
        Assert.Equal("clipboard", clipParsed!.Command);
        Assert.Equal("手机复制的文本", clipParsed.Text);

        var shot = new ControlMessage
        {
            Command = "screenshot_data",
            Id = "abc123",
            Mime = "image/jpeg",
            Width = 1920,
            Height = 1080,
            Data = "QUJD",
        };
        string shotJson = ProtocolJson.Serialize(shot);
        using (var doc = JsonDocument.Parse(shotJson))
        {
            Assert.Equal("screenshot_data", doc.RootElement.GetProperty("command").GetString());
            Assert.Equal("image/jpeg", doc.RootElement.GetProperty("mime").GetString());
            Assert.Equal("QUJD", doc.RootElement.GetProperty("data").GetString());
            Assert.False(doc.RootElement.TryGetProperty("error", out _));
        }

        ControlMessage? shotParsed = ProtocolJson.Deserialize<ControlMessage>(shotJson);
        Assert.Equal("abc123", shotParsed!.Id);
        Assert.Equal(1920, shotParsed.Width);
        Assert.Equal("QUJD", shotParsed.Data);
    }

    [Fact]
    public void Error_And_Bye_RoundTrip()
    {
        var error = new ErrorMessage { Code = "camera_in_use", Message = "摄像头被其他应用占用" };
        string errorJson = ProtocolJson.Serialize(error);
        using (var doc = JsonDocument.Parse(errorJson))
        {
            Assert.Equal("camera_in_use", doc.RootElement.GetProperty("code").GetString());
            Assert.Equal("摄像头被其他应用占用", doc.RootElement.GetProperty("message").GetString());
        }

        ErrorMessage? parsedError = ProtocolJson.Deserialize<ErrorMessage>(errorJson);
        Assert.Equal("camera_in_use", parsedError!.Code);

        var bye = new ByeMessage { Reason = "user_disconnect" };
        string byeJson = ProtocolJson.Serialize(bye);
        using (var doc = JsonDocument.Parse(byeJson))
        {
            Assert.Equal("user_disconnect", doc.RootElement.GetProperty("reason").GetString());
        }

        ByeMessage? parsedBye = ProtocolJson.Deserialize<ByeMessage>(byeJson);
        Assert.Equal("user_disconnect", parsedBye!.Reason);
    }

    [Fact]
    public void DiscoveryProbe_RoundTrip()
    {
        DiscoveryProbe probe = DiscoveryProtocol.CreateProbe("android", "android-3f2a9c1b7d4e5f60");
        string json = ProtocolJson.Serialize(probe);
        using var doc = JsonDocument.Parse(json);
        JsonElement root = doc.RootElement;
        Assert.Equal("discover", root.GetProperty("pb").GetString());
        Assert.Equal(1, root.GetProperty("protocol").GetInt32());
        Assert.Equal("probe", root.GetProperty("kind").GetString());
        Assert.Equal("android", root.GetProperty("role").GetString());
        Assert.Equal("android-3f2a9c1b7d4e5f60", root.GetProperty("deviceId").GetString());

        byte[] utf8 = ProtocolJson.SerializeToUtf8Bytes(probe);
        Assert.True(DiscoveryProtocol.TryParseProbe(utf8, out DiscoveryProbe parsed));
        Assert.Equal("android", parsed.Role);
        Assert.Equal("android-3f2a9c1b7d4e5f60", parsed.DeviceId);
    }

    [Fact]
    public void DiscoveryAnnounce_RoundTrip_WithUnknownFieldsIgnored()
    {
        const string example = """
        {
          "pb": "discover", "protocol": 1, "kind": "announce",
          "listenerRole": "windows",
          "serverId": "windows-a1b2c3d4e5f60718",
          "name": "DESKTOP-ABC",
          "ip": "192.168.1.20",
          "tcpPort": 47811,
          "pinRequired": true,
          "appVersion": "1.0.0",
          "futureField": 42
        }
        """;

        byte[] utf8 = Encoding.UTF8.GetBytes(example);
        Assert.True(DiscoveryProtocol.TryParseAnnounce(utf8, out DiscoveryAnnounce announce));
        Assert.Equal("discover", announce.Pb);
        Assert.Equal(1, announce.Protocol);
        Assert.Equal("announce", announce.Kind);
        Assert.Equal("windows", announce.ListenerRole);
        Assert.Equal("windows-a1b2c3d4e5f60718", announce.ServerId);
        Assert.Equal("DESKTOP-ABC", announce.Name);
        Assert.Equal("192.168.1.20", announce.Ip);
        Assert.Equal(47811, announce.TcpPort);
        Assert.True(announce.PinRequired);
        Assert.Equal("1.0.0", announce.AppVersion);

        string json = ProtocolJson.Serialize(announce);
        using var doc = JsonDocument.Parse(json);
        JsonElement root = doc.RootElement;
        Assert.Equal("discover", root.GetProperty("pb").GetString());
        Assert.Equal("announce", root.GetProperty("kind").GetString());
        Assert.Equal("windows", root.GetProperty("listenerRole").GetString());
        Assert.Equal("windows-a1b2c3d4e5f60718", root.GetProperty("serverId").GetString());
        Assert.Equal("DESKTOP-ABC", root.GetProperty("name").GetString());
        Assert.Equal("192.168.1.20", root.GetProperty("ip").GetString());
        Assert.Equal(47811, root.GetProperty("tcpPort").GetInt32());
        Assert.True(root.GetProperty("pinRequired").GetBoolean());
        Assert.Equal("1.0.0", root.GetProperty("appVersion").GetString());
    }

    [Fact]
    public void DiscoveryValidation_RejectsWrongKindOrProtocol()
    {
        Assert.False(DiscoveryProtocol.TryParseProbe(Encoding.UTF8.GetBytes("{\"pb\":\"discover\",\"protocol\":2,\"kind\":\"probe\"}"), out _));
        Assert.False(DiscoveryProtocol.TryParseProbe(Encoding.UTF8.GetBytes("{\"pb\":\"discover\",\"protocol\":1,\"kind\":\"announce\"}"), out _));
        Assert.False(DiscoveryProtocol.TryParseProbe(Encoding.UTF8.GetBytes("not json"), out _));
        Assert.False(DiscoveryProtocol.TryParseAnnounce(Encoding.UTF8.GetBytes("{\"pb\":\"discover\",\"protocol\":1,\"kind\":\"announce\"}"), out _)); // 缺 serverId/ip
    }

    [Fact]
    public void SerializeToUtf8Bytes_IsUtf8WithoutBom()
    {
        byte[] bytes = ProtocolJson.SerializeToUtf8Bytes(new ByeMessage { Reason = "中文" });
        Assert.Equal((byte)'{', bytes[0]);
        Assert.NotEqual(0xEF, bytes[0]);
        string text = Encoding.UTF8.GetString(bytes);
        Assert.Contains("中文", text);
    }

    [Fact]
    public void PairingUri_EncodesNameAndOmitsEmptyPin()
    {
        string uri = Core.Net.LocalNetwork.BuildPairingUri("192.168.1.20", 47811, "1234", "windows-a1b2c3d4e5f60718", "DESKTOP ABC");
        Assert.Equal("phonebridge://pair?ip=192.168.1.20&port=47811&pin=1234&id=windows-a1b2c3d4e5f60718&name=DESKTOP%20ABC", uri);

        string noPin = Core.Net.LocalNetwork.BuildPairingUri("10.0.0.2", 47811, "", "windows-a1b2c3d4e5f60718", "我的电脑");
        Assert.DoesNotContain("pin=", noPin);
        Assert.Contains("port=47811", noPin);
        Assert.Contains("name=" + Uri.EscapeDataString("我的电脑"), noPin);

        // 同时携带蓝牙 MAC 与名称：手机扫码后可选择 Wi-Fi 局域网 / 蓝牙连接
        string withBt = Core.Net.LocalNetwork.BuildPairingUri("192.168.1.20", 47811, "1234",
            "windows-a1b2c3d4e5f60718", "DESKTOP ABC", "AA:BB:CC:DD:EE:FF", "DESKTOP-ABC-BT");
        Assert.Contains("&bt=AA%3ABB%3ACC%3ADD%3AEE%3AFF", withBt);
        Assert.Contains("&btn=DESKTOP-ABC-BT", withBt);

        // 没有蓝牙适配器时不追加 bt/btn 参数
        Assert.DoesNotContain("bt=", noPin);
    }

    [Fact]
    public void BluetoothAddress_FormatsSixBytesBigEndian()
    {
        Assert.Equal("AA:BB:CC:DD:EE:FF", Core.Net.LocalNetwork.FormatBluetoothAddress(0xAABBCCDDEEFFUL));
        Assert.Equal("00:00:00:00:00:01", Core.Net.LocalNetwork.FormatBluetoothAddress(1UL));
        Assert.Equal(string.Empty, Core.Net.LocalNetwork.FormatBluetoothAddress(0UL));
    }
}

using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading.Channels;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Session;
using Xunit;

namespace PhoneBridge.Tests;

/// <summary>
/// 回环 TCP 集成测试：握手 PIN 状态机（pin_required/pin_invalid/5 次断开/busy/版本不支持）、
/// DialAsync、心跳回显、STREAM_STATE 幂等与 set_speaker_config。
/// </summary>
public class SessionHandshakeTests
{
    private sealed class TestClient : IDisposable
    {
        private readonly TcpClient _client;
        private readonly NetworkStream _stream;
        private readonly Channel<Frame> _frames = Channel.CreateUnbounded<Frame>();
        private readonly TaskCompletionSource _closedTcs = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private readonly int[] _seq = new int[5];

        public TestClient(int port)
        {
            _client = new TcpClient { NoDelay = true };
            _client.Connect(IPAddress.Loopback, port);
            _stream = _client.GetStream();
            _ = Task.Run(ReadLoopAsync);
        }

        public ErrorMessage? LastError { get; private set; }

        private async Task ReadLoopAsync()
        {
            try
            {
                while (true)
                {
                    Frame? frame = await FrameCodec.ReadFrameAsync(_stream).ConfigureAwait(false);
                    if (frame == null) break;
                    await _frames.Writer.WriteAsync(frame).ConfigureAwait(false);
                }
            }
            catch
            {
                // 连接关闭或测试结束
            }
            finally
            {
                _frames.Writer.TryComplete();
                _closedTcs.TrySetResult();
            }
        }

        private uint NextSeq(byte channel)
        {
            int idx = channel <= 4 ? channel : 0;
            return (uint)(_seq[idx]++);
        }

        public Task SendJsonAsync(byte type, byte channel, object payload)
        {
            var frame = new Frame
            {
                Type = type,
                Channel = channel,
                Flags = FrameFlags.Json,
                Seq = NextSeq(channel),
                Timestamp = 0,
                Payload = ProtocolJson.SerializeToUtf8Bytes(payload),
            };
            return FrameCodec.WriteFrameAsync(_stream, frame);
        }

        public Task SendHelloAsync(HelloMessage hello) => SendJsonAsync(MessageTypes.Hello, Channels.Control, hello);

        public Task SendStreamStateAsync(StreamStateMessage state) => SendJsonAsync(MessageTypes.StreamState, Channels.Control, state);

        public Task SendControlAsync(ControlMessage control) => SendJsonAsync(MessageTypes.Control, Channels.Control, control);

        public Task SendHeartbeatAsync(byte[] payload)
        {
            var frame = new Frame
            {
                Type = MessageTypes.Heartbeat,
                Channel = Channels.Heartbeat,
                Flags = FrameFlags.None,
                Seq = NextSeq(Channels.Heartbeat),
                Timestamp = 0,
                Payload = payload,
            };
            return FrameCodec.WriteFrameAsync(_stream, frame);
        }

        public async Task SendRawAsync(byte[] bytes)
        {
            await _stream.WriteAsync(bytes).ConfigureAwait(false);
            await _stream.FlushAsync().ConfigureAwait(false);
        }

        public async Task<Frame?> ReadFrameAsync(int timeoutMs = 2000)
        {
            using var cts = new CancellationTokenSource(timeoutMs);
            try
            {
                return await _frames.Reader.ReadAsync(cts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return null;
            }
            catch (ChannelClosedException)
            {
                return null;
            }
        }

        public async Task<HelloAckMessage?> ReadHelloAckAsync(int timeoutMs = 3000)
        {
            long deadline = Environment.TickCount64 + timeoutMs;
            while (true)
            {
                int remaining = (int)(deadline - Environment.TickCount64);
                if (remaining <= 0) return null;
                Frame? frame = await ReadFrameAsync(remaining).ConfigureAwait(false);
                if (frame == null) return null;
                if (frame.Type == MessageTypes.HelloAck)
                {
                    return ProtocolJson.Deserialize<HelloAckMessage>(frame.Payload);
                }

                if (frame.Type == MessageTypes.Error)
                {
                    LastError = ProtocolJson.Deserialize<ErrorMessage>(frame.Payload);
                    return null;
                }
            }
        }

        /// <summary>读取下一个 STREAM_STATE（跳过心跳/统计等非 STREAM_STATE 帧）。超时返回 null。</summary>
        public async Task<StreamStateMessage?> ReadStreamStateAsync(int timeoutMs = 2000)
        {
            long deadline = Environment.TickCount64 + timeoutMs;
            while (true)
            {
                int remaining = (int)(deadline - Environment.TickCount64);
                if (remaining <= 0) return null;
                Frame? frame = await ReadFrameAsync(remaining).ConfigureAwait(false);
                if (frame == null) return null;
                if (frame.Type == MessageTypes.StreamState)
                {
                    return ProtocolJson.Deserialize<StreamStateMessage>(frame.Payload);
                }
            }
        }

        /// <summary>在 ms 内若收到 STREAM_STATE 返回 false，否则（超时）返回 true。</summary>
        public async Task<bool> ExpectNoStreamStateAsync(int ms = 450)
        {
            long deadline = Environment.TickCount64 + ms;
            while (true)
            {
                int remaining = (int)(deadline - Environment.TickCount64);
                if (remaining <= 0) return true;
                Frame? frame = await ReadFrameAsync(remaining).ConfigureAwait(false);
                if (frame == null) return true;
                if (frame.Type == MessageTypes.StreamState) return false;
            }
        }

        public async Task<Frame?> ReadFrameOfTypeAsync(byte type, int timeoutMs = 2000)
        {
            long deadline = Environment.TickCount64 + timeoutMs;
            while (true)
            {
                int remaining = (int)(deadline - Environment.TickCount64);
                if (remaining <= 0) return null;
                Frame? frame = await ReadFrameAsync(remaining).ConfigureAwait(false);
                if (frame == null) return null;
                if (frame.Type == type) return frame;
            }
        }

        public async Task<bool> WaitForCloseAsync(int timeoutMs = 2500)
        {
            try
            {
                await _closedTcs.Task.WaitAsync(TimeSpan.FromMilliseconds(timeoutMs)).ConfigureAwait(false);
                return true;
            }
            catch (TimeoutException)
            {
                return false;
            }
        }

        public void Dispose()
        {
            try
            {
                _client.Client.Shutdown(SocketShutdown.Both);
            }
            catch
            {
                // ignore
            }

            try
            {
                _client.Dispose();
            }
            catch
            {
                // ignore
            }
        }
    }

    private static ServerOptions CreateOptions(string pin, int maxAttempts = 5) => new()
    {
        Port = 0,
        Pin = pin,
        ServerName = "TEST-PC",
        ServerId = "windows-0123456789abcdef",
        MaxPinAttempts = maxAttempts,
        HandshakeTimeout = TimeSpan.FromSeconds(3),
        HeartbeatInterval = TimeSpan.FromSeconds(5),
        StatsInterval = TimeSpan.FromSeconds(5),
        DeadTimeout = TimeSpan.FromSeconds(10),
    };

    private static HelloMessage MakeHello(string pin, string name = "Test Phone", int protocol = 1, string? link = null) => new()
    {
        Protocol = protocol,
        Role = "android",
        Link = link,
        DeviceId = "android-3f2a9c1b7d4e5f60",
        Name = name,
        Model = "Test Model",
        OsVersion = "13",
        Sdk = 33,
        AppVersion = "1.0.0",
        Pin = pin,
        Capabilities = new ClientCapabilities { Video = new List<string> { "mjpeg" }, Mic = true, Speaker = true },
        Config = new StreamConfigSet
        {
            Video = new VideoConfig { Width = 1280, Height = 720, Fps = 30, Format = "mjpeg" },
            Mic = new AudioConfig { SampleRate = 44100, Channels = 1, Format = "pcm_s16le" },
            Speaker = new AudioConfig { SampleRate = 48000, Channels = 2, Format = "pcm_s16le" },
        },
    };

    private static async Task WaitUntilAsync(Func<bool> condition, int timeoutMs = 3000)
    {
        long deadline = Environment.TickCount64 + timeoutMs;
        while (!condition())
        {
            if (Environment.TickCount64 > deadline)
            {
                throw new TimeoutException("等待条件超时");
            }

            await Task.Delay(20);
        }
    }

    private static async Task DrainInitialStreamStatesAsync(TestClient client)
    {
        for (int i = 0; i < 3; i++)
        {
            StreamStateMessage? state = await client.ReadStreamStateAsync();
            Assert.NotNull(state);
            Assert.Equal("off", state!.State);
        }
    }

    [Fact]
    public async Task Handshake_PinRequired_ThenRetryWithCorrectPin_Succeeds()
    {
        using var server = new PhoneBridgeServer(CreateOptions("1234"));
        var started = new TaskCompletionSource<Session>(TaskCreationOptions.RunContinuationsAsynchronously);
        var ended = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
        server.SessionStarted += s => started.TrySetResult(s);
        server.SessionEnded += (_, reason) => ended.TrySetResult(reason);
        await server.StartAsync();
        Assert.True(server.IsRunning);
        Assert.True(server.BoundPort > 0);

        using var client = new TestClient(server.BoundPort);

        // 1) 空 PIN → pin_required，连接保持可重试
        await client.SendHelloAsync(MakeHello(pin: ""));
        HelloAckMessage? ack1 = await client.ReadHelloAckAsync();
        Assert.NotNull(ack1);
        Assert.Equal(1, ack1!.Protocol);
        Assert.False(ack1.Ok);
        Assert.Equal("pin_required", ack1.Code);
        Assert.False(await client.WaitForCloseAsync(150));
        Assert.Null(server.ActiveSession);

        // 2) 同一连接带正确 PIN 重试 → 成功
        await client.SendHelloAsync(MakeHello(pin: "1234"));
        HelloAckMessage? ack2 = await client.ReadHelloAckAsync();
        Assert.NotNull(ack2);
        Assert.True(ack2!.Ok);
        Assert.Equal("windows-0123456789abcdef", ack2.ServerId);
        Assert.Equal("TEST-PC", ack2.Name);
        Assert.True(ack2.PinRequired);
        Assert.True(ack2.ServerTimeMs > 0);
        Assert.True(Guid.TryParse(ack2.SessionId, out _));
        Assert.NotNull(ack2.Config);
        Assert.Equal(1280, ack2.Config!.Video!.Width);
        Assert.Equal(720, ack2.Config.Video.Height);
        Assert.Equal(30, ack2.Config.Video.Fps);
        Assert.Equal(44100, ack2.Config.Mic!.SampleRate);
        Assert.Equal(1, ack2.Config.Mic.Channels);
        Assert.Equal(48000, ack2.Config.Speaker!.SampleRate);
        Assert.Equal(2, ack2.Config.Speaker.Channels);

        // 3) 进入 ACTIVE 后服务端立即发送三条 STREAM_STATE（默认 off）
        await DrainInitialStreamStatesAsync(client);

        Session session = await started.Task.WaitAsync(TimeSpan.FromSeconds(2));
        Assert.Equal("Test Phone", session.RemoteName);
        Assert.Equal("android-3f2a9c1b7d4e5f60", session.RemoteDeviceId);
        Assert.Equal("android", session.RemoteRole);
        Assert.Equal(ack2.SessionId, session.SessionId);
        Assert.True(session.IsActive);
        Assert.Same(session, server.ActiveSession);

        // 4) 断开后服务端回到 LISTENING
        client.Dispose();
        string reason = await ended.Task.WaitAsync(TimeSpan.FromSeconds(3));
        Assert.False(string.IsNullOrEmpty(reason));
        await WaitUntilAsync(() => !server.HasActiveSession);
        Assert.Null(server.ActiveSession);
    }

    [Fact]
    public async Task Handshake_FiveWrongPins_DisconnectsAfterFifth()
    {
        using var server = new PhoneBridgeServer(CreateOptions("1234"));
        await server.StartAsync();
        using var client = new TestClient(server.BoundPort);

        for (int attempt = 1; attempt <= 5; attempt++)
        {
            await client.SendHelloAsync(MakeHello(pin: "0000"));
            HelloAckMessage? ack = await client.ReadHelloAckAsync();
            Assert.NotNull(ack);
            Assert.False(ack!.Ok);
            Assert.Equal("pin_invalid", ack.Code);
            if (attempt < 5)
            {
                Assert.False(await client.WaitForCloseAsync(100), $"第 {attempt} 次失败后连接不应断开");
            }
        }

        // 第 5 次失败后监听方断开连接
        Assert.True(await client.WaitForCloseAsync(2500));
        Assert.False(server.HasActiveSession);
        Assert.Equal(5, server.RejectedPinCount);
    }

    [Fact]
    public async Task Handshake_NoPinConfigured_AcceptsEmptyPin()
    {
        using var server = new PhoneBridgeServer(CreateOptions(string.Empty));
        await server.StartAsync();
        using var client = new TestClient(server.BoundPort);

        await client.SendHelloAsync(MakeHello(pin: ""));
        HelloAckMessage? ack = await client.ReadHelloAckAsync();

        Assert.NotNull(ack);
        Assert.True(ack!.Ok);
        Assert.False(ack.PinRequired ?? true);
        Assert.True(server.HasActiveSession);
    }

    [Fact]
    public async Task Handshake_SameLinkReplacesOldSession_AndDifferentLinksCoexist()
    {
        using var server = new PhoneBridgeServer(CreateOptions(string.Empty));
        await server.StartAsync();

        // 1) 第一条 Wi-Fi 会话
        using var first = new TestClient(server.BoundPort);
        await first.SendHelloAsync(MakeHello(pin: "", name: "First Phone", link: "wifi"));
        HelloAckMessage? firstAck = await first.ReadHelloAckAsync();
        Assert.NotNull(firstAck);
        Assert.True(firstAck!.Ok);
        Assert.Equal("wifi", firstAck.Link);
        await DrainInitialStreamStatesAsync(first);
        Assert.Single(server.Sessions);

        // 2) 同一链路新连接替换旧会话（不再返回 busy）
        using var second = new TestClient(server.BoundPort);
        await second.SendHelloAsync(MakeHello(pin: "", name: "Second Phone", link: "wifi"));
        HelloAckMessage? secondAck = await second.ReadHelloAckAsync();
        Assert.NotNull(secondAck);
        Assert.True(secondAck!.Ok);
        Assert.Equal("wifi", secondAck.Link);
        await DrainInitialStreamStatesAsync(second);
        Assert.True(await first.WaitForCloseAsync(2000));
        Assert.Single(server.Sessions);
        Assert.Equal("Second Phone", server.ActiveSession!.RemoteName);
        Assert.Equal(0, server.RejectedBusyCount);

        // 3) 不同链路（usb）并行共存，原有 Wi-Fi 不受影响
        using var usb = new TestClient(server.BoundPort);
        await usb.SendHelloAsync(MakeHello(pin: "", name: "Usb Phone", link: "usb"));
        HelloAckMessage? usbAck = await usb.ReadHelloAckAsync();
        Assert.NotNull(usbAck);
        Assert.True(usbAck!.Ok);
        Assert.Equal("usb", usbAck.Link);
        await DrainInitialStreamStatesAsync(usb);
        Assert.Equal(2, server.Sessions.Count);
        Assert.Equal("Second Phone", server.ActiveSession!.RemoteName); // 优先 Wi-Fi
        Assert.Contains(server.Sessions, s => s.Link == "usb" && s.RemoteName == "Usb Phone");

        // 4) 断开 usb 后 Wi-Fi 会话仍在
        usb.Dispose();
        await WaitUntilAsync(() => server.Sessions.Count == 1);
        Assert.True(server.HasActiveSession);
        Assert.Equal("wifi", server.ActiveSession!.Link);

        // 5) 最后一条链路断开后回到无会话状态
        second.Dispose();
        await WaitUntilAsync(() => !server.HasActiveSession);
        Assert.Empty(server.Sessions);
    }

    [Fact]
    public async Task Handshake_ProtocolVersionUnsupported_Rejected()
    {
        using var server = new PhoneBridgeServer(CreateOptions(string.Empty));
        await server.StartAsync();
        using var client = new TestClient(server.BoundPort);

        await client.SendHelloAsync(MakeHello(pin: "", protocol: 2));
        HelloAckMessage? ack = await client.ReadHelloAckAsync();

        Assert.NotNull(ack);
        Assert.False(ack!.Ok);
        Assert.Equal("version_unsupported", ack.Code);
        Assert.True(await client.WaitForCloseAsync(2000));
        Assert.False(server.HasActiveSession);
    }

    [Fact]
    public async Task Handshake_FrameVersionUnsupported_SendsErrorAndCloses()
    {
        using var server = new PhoneBridgeServer(CreateOptions(string.Empty));
        await server.StartAsync();
        using var client = new TestClient(server.BoundPort);

        // 手工构造 version=2 的帧（HELLO JSON "{}"）
        byte[] payload = Encoding.UTF8.GetBytes("{}");
        var header = new byte[24];
        Encoding.ASCII.GetBytes("PBRG").CopyTo(header, 0);
        header[4] = 2; // version
        header[5] = MessageTypes.Hello;
        header[6] = Channels.Control;
        header[7] = FrameFlags.Json;
        BinaryPrimitives.WriteUInt32BigEndian(header.AsSpan(12, 4), (uint)payload.Length);
        await client.SendRawAsync(header.Concat(payload).ToArray());

        Frame? errorFrame = await client.ReadFrameOfTypeAsync(MessageTypes.Error, 2500);
        Assert.NotNull(errorFrame);
        ErrorMessage? error = ProtocolJson.Deserialize<ErrorMessage>(errorFrame!.Payload);
        Assert.Equal("version_unsupported", error!.Code);
        Assert.True(await client.WaitForCloseAsync(2000));
        Assert.False(server.HasActiveSession);
    }

    [Fact]
    public async Task Heartbeat_IsEchoedAsHeartbeatAck()
    {
        using var server = new PhoneBridgeServer(CreateOptions(string.Empty));
        await server.StartAsync();
        using var client = new TestClient(server.BoundPort);
        await client.SendHelloAsync(MakeHello(pin: ""));
        HelloAckMessage? ack = await client.ReadHelloAckAsync();
        Assert.NotNull(ack);
        Assert.True(ack!.Ok);
        await DrainInitialStreamStatesAsync(client);

        byte[] beat = new byte[8];
        BinaryPrimitives.WriteInt64BigEndian(beat, 1798265236000);
        await client.SendHeartbeatAsync(beat);

        Frame? ackFrame = await client.ReadFrameOfTypeAsync(MessageTypes.HeartbeatAck, 2500);
        Assert.NotNull(ackFrame);
        Assert.Equal(Channels.Heartbeat, ackFrame!.Channel);
        Assert.Equal(beat, ackFrame.Payload);
    }

    [Fact]
    public async Task StreamState_IdenticalState_IsNotEchoed_AndChangesAreAppliedOnce()
    {
        using var server = new PhoneBridgeServer(CreateOptions(string.Empty));
        await server.StartAsync();
        using var client = new TestClient(server.BoundPort);
        await client.SendHelloAsync(MakeHello(pin: ""));
        HelloAckMessage? ack = await client.ReadHelloAckAsync();
        Assert.True(ack?.Ok == true);
        await DrainInitialStreamStatesAsync(client);
        Session session = server.ActiveSession!;

        // 1) 对端发 video off，与本地实际 off 一致 → 幂等，不回发
        await client.SendStreamStateAsync(StreamStateMessage.Off(StreamChannelNames.Video));
        Assert.True(await client.ExpectNoStreamStateAsync(450));

        // 2) 对端发 video on（带 rotation/mirror 实际值）→ 应用并回发实际生效 state+config
        var requested = new VideoConfig { Width = 640, Height = 480, Fps = 30, Format = "mjpeg", Rotation = 90, Mirror = true };
        await client.SendStreamStateAsync(StreamStateMessage.VideoOn(requested));
        StreamStateMessage? reply = await client.ReadStreamStateAsync();
        Assert.NotNull(reply);
        Assert.Equal("video", reply!.Channel);
        Assert.Equal("on", reply.State);
        Assert.True(reply.TryGetVideoConfig(out VideoConfig actual));
        Assert.Equal(640, actual.Width);
        Assert.Equal(480, actual.Height);
        Assert.Equal(90, actual.Rotation);
        Assert.True(actual.Mirror);

        ChannelState state = session.GetChannelState(StreamChannel.Video);
        Assert.True(state.IsOn);
        Assert.Equal(requested, state.Video);

        // 3) 对端重复发送完全相同的请求 → 幂等，不回发
        await client.SendStreamStateAsync(StreamStateMessage.VideoOn(requested));
        Assert.True(await client.ExpectNoStreamStateAsync(450));
        Assert.True(session.GetChannelState(StreamChannel.Video).IsOn);

        // 4) 对端发 video off → 应用并回发 off
        await client.SendStreamStateAsync(StreamStateMessage.Off(StreamChannelNames.Video));
        StreamStateMessage? offReply = await client.ReadStreamStateAsync();
        Assert.NotNull(offReply);
        Assert.Equal("video", offReply!.Channel);
        Assert.Equal("off", offReply.State);
        Assert.Null(offReply.Config);
        Assert.False(session.GetChannelState(StreamChannel.Video).IsOn);

        // 5) 重复 off → 不回发
        await client.SendStreamStateAsync(StreamStateMessage.Off(StreamChannelNames.Video));
        Assert.True(await client.ExpectNoStreamStateAsync(450));

        // 6) 麦克风 on/off 同样幂等
        var mic = new AudioConfig { SampleRate = 44100, Channels = 1, Format = "pcm_s16le" };
        await client.SendStreamStateAsync(StreamStateMessage.AudioOn(StreamChannelNames.Microphone, mic));
        StreamStateMessage? micReply = await client.ReadStreamStateAsync();
        Assert.NotNull(micReply);
        Assert.Equal("microphone", micReply!.Channel);
        Assert.Equal("on", micReply.State);
        Assert.True(micReply.TryGetAudioConfig(out AudioConfig micActual));
        Assert.Equal(44100, micActual.SampleRate);
        Assert.Equal(1, micActual.Channels);
        Assert.True(session.GetChannelState(StreamChannel.Microphone).IsOn);

        await client.SendStreamStateAsync(StreamStateMessage.AudioOn(StreamChannelNames.Microphone, mic));
        Assert.True(await client.ExpectNoStreamStateAsync(450));

        await client.SendStreamStateAsync(StreamStateMessage.Off(StreamChannelNames.Microphone));
        StreamStateMessage? micOff = await client.ReadStreamStateAsync();
        Assert.NotNull(micOff);
        Assert.Equal("microphone", micOff!.Channel);
        Assert.Equal("off", micOff.State);
        Assert.False(session.GetChannelState(StreamChannel.Microphone).IsOn);
    }

    [Fact]
    public async Task LocalToggle_SendsStreamState_AndRemoteEchoIsIdempotent()
    {
        using var server = new PhoneBridgeServer(CreateOptions(string.Empty));
        await server.StartAsync();
        using var client = new TestClient(server.BoundPort);
        await client.SendHelloAsync(MakeHello(pin: ""));
        HelloAckMessage? ack = await client.ReadHelloAckAsync();
        Assert.True(ack?.Ok == true);
        await DrainInitialStreamStatesAsync(client);
        Session session = server.ActiveSession!;

        // 本地（PC）切换 video on → 主动发 STREAM_STATE
        var wanted = new VideoConfig { Width = 1280, Height = 720, Fps = 30, Format = "mjpeg" };
        Assert.True(session.SetLocalChannelState(StreamChannel.Video, true, wanted));
        StreamStateMessage? sent = await client.ReadStreamStateAsync();
        Assert.NotNull(sent);
        Assert.Equal("video", sent!.Channel);
        Assert.Equal("on", sent.State);
        Assert.True(sent.TryGetVideoConfig(out VideoConfig sentCfg));
        Assert.Equal(1280, sentCfg.Width);
        Assert.Equal(720, sentCfg.Height);
        Assert.Equal(30, sentCfg.Fps);

        // 手机原样回发同样的 STREAM_STATE → 与本地实际状态一致，不再回复（避免回环风暴）
        await client.SendStreamStateAsync(StreamStateMessage.VideoOn(wanted));
        Assert.True(await client.ExpectNoStreamStateAsync(450));
        Assert.True(session.GetChannelState(StreamChannel.Video).IsOn);

        // 本地再次切换（相同状态/配置）→ 无变化不发送
        Assert.False(session.SetLocalChannelState(StreamChannel.Video, true, wanted));
        Assert.True(await client.ExpectNoStreamStateAsync(350));

        // 本地切换 off → 发 off；手机回发 off → 幂等不回复
        Assert.True(session.SetLocalChannelState(StreamChannel.Video, false));
        StreamStateMessage? offSent = await client.ReadStreamStateAsync();
        Assert.NotNull(offSent);
        Assert.Equal("video", offSent!.Channel);
        Assert.Equal("off", offSent.State);
        Assert.False(session.GetChannelState(StreamChannel.Video).IsOn);

        await client.SendStreamStateAsync(StreamStateMessage.Off(StreamChannelNames.Video));
        Assert.True(await client.ExpectNoStreamStateAsync(450));
    }

    [Fact]
    public async Task Speaker_SetSpeakerConfigAndRemoteStreamState_UpdateActualConfig()
    {
        using var server = new PhoneBridgeServer(CreateOptions(string.Empty));
        await server.StartAsync();
        using var client = new TestClient(server.BoundPort);
        await client.SendHelloAsync(MakeHello(pin: ""));
        HelloAckMessage? ack = await client.ReadHelloAckAsync();
        Assert.True(ack?.Ok == true);
        await DrainInitialStreamStatesAsync(client);
        Session session = server.ActiveSession!;

        var channelChanges = new List<(StreamChannel Channel, bool On, AudioConfig? Audio)>();
        session.ChannelChanged += (_, channel, state, _) =>
        {
            if (channel == StreamChannel.Speaker)
            {
                lock (channelChanges)
                {
                    channelChanges.Add((channel, state.IsOn, state.Audio));
                }
            }
        };

        // 扬声器 off 时收到 set_speaker_config → 更新期望配置并回发 STREAM_STATE speaker off 确认
        await client.SendControlAsync(new ControlMessage { Command = "set_speaker_config", SampleRate = 44100, Channels = 2 });
        StreamStateMessage? confirm = await client.ReadStreamStateAsync();
        Assert.NotNull(confirm);
        Assert.Equal("speaker", confirm!.Channel);
        Assert.Equal("off", confirm.State);
        ChannelState speakerState = session.GetChannelState(StreamChannel.Speaker);
        Assert.False(speakerState.IsOn);
        Assert.Equal(44100, speakerState.Audio!.SampleRate);
        Assert.Equal(2, speakerState.Audio.Channels);

        // 本地开启扬声器（使用当前期望配置 44100/2）→ 发 on{44100/2}
        Assert.True(session.SetLocalChannelState(StreamChannel.Speaker, true));
        StreamStateMessage? onSent = await client.ReadStreamStateAsync();
        Assert.NotNull(onSent);
        Assert.Equal("speaker", onSent!.Channel);
        Assert.Equal("on", onSent.State);
        Assert.True(onSent.TryGetAudioConfig(out AudioConfig onCfg));
        Assert.Equal(44100, onCfg.SampleRate);
        Assert.Equal(2, onCfg.Channels);
        Assert.True(session.GetChannelState(StreamChannel.Speaker).IsOn);

        // 手机在 on 状态请求切换回传格式 16000/1 → PC 应用新配置并回发实际 STREAM_STATE on{16000/1}
        await client.SendControlAsync(new ControlMessage { Command = "set_speaker_config", SampleRate = 16000, Channels = 1 });
        StreamStateMessage? changed = await client.ReadStreamStateAsync();
        Assert.NotNull(changed);
        Assert.Equal("speaker", changed!.Channel);
        Assert.Equal("on", changed.State);
        Assert.True(changed.TryGetAudioConfig(out AudioConfig changedCfg));
        Assert.Equal(16000, changedCfg.SampleRate);
        Assert.Equal(1, changedCfg.Channels);

        speakerState = session.GetChannelState(StreamChannel.Speaker);
        Assert.True(speakerState.IsOn);
        Assert.Equal(16000, speakerState.Audio!.SampleRate);
        Assert.Equal(1, speakerState.Audio.Channels);
        // ChannelChanged 在 STREAM_STATE 入队之后才触发，可能晚于客户端读到帧：等待事件到达再断言。
        await WaitUntilAsync(() =>
        {
            lock (channelChanges)
            {
                return channelChanges.Any(c => c.On && c.Audio != null && c.Audio.SampleRate == 16000 && c.Audio.Channels == 1);
            }
        });
        lock (channelChanges)
        {
            Assert.Contains(channelChanges, c => c.On && c.Audio != null && c.Audio.SampleRate == 16000 && c.Audio.Channels == 1);
        }

        // 对端 STREAM_STATE speaker on{48000/2} 与当前 16000/1 不一致 → 应用并回发 on{48000/2}
        var remoteRequest = new AudioConfig { SampleRate = 48000, Channels = 2, Format = "pcm_s16le" };
        await client.SendStreamStateAsync(StreamStateMessage.AudioOn(StreamChannelNames.Speaker, remoteRequest));
        StreamStateMessage? applied = await client.ReadStreamStateAsync();
        Assert.NotNull(applied);
        Assert.Equal("on", applied!.State);
        Assert.True(applied.TryGetAudioConfig(out AudioConfig appliedCfg));
        Assert.Equal(48000, appliedCfg.SampleRate);
        Assert.Equal(2, appliedCfg.Channels);
        Assert.Equal(48000, session.GetChannelState(StreamChannel.Speaker).Audio!.SampleRate);

        // 对端重复相同请求 → 幂等不回复
        await client.SendStreamStateAsync(StreamStateMessage.AudioOn(StreamChannelNames.Speaker, remoteRequest));
        Assert.True(await client.ExpectNoStreamStateAsync(450));

        // 非法 set_speaker_config 参数 → ERROR bad_command
        await client.SendControlAsync(new ControlMessage { Command = "set_speaker_config", SampleRate = 12345, Channels = 9 });
        Frame? errorFrame = await client.ReadFrameOfTypeAsync(MessageTypes.Error, 2000);
        Assert.NotNull(errorFrame);
        ErrorMessage? error = ProtocolJson.Deserialize<ErrorMessage>(errorFrame!.Payload);
        Assert.Equal("bad_command", error!.Code);

        // 未知命令被忽略且会话保持可用
        await client.SendControlAsync(new ControlMessage { Command = "some_future_command" });
        Assert.True(session.SetLocalChannelState(StreamChannel.Speaker, false));
        StreamStateMessage? offSent = await client.ReadStreamStateAsync();
        Assert.NotNull(offSent);
        Assert.Equal("speaker", offSent!.Channel);
        Assert.Equal("off", offSent.State);
    }

    [Fact]
    public async Task DialAsync_ConnectsToListener_CompletesHandshake_AndReportsFailures()
    {
        using var server = new PhoneBridgeServer(CreateOptions("4321"));
        await server.StartAsync();

        var dialerOptions = new ServerOptions
        {
            ServerId = "windows-fedcba9876543210",
            ServerName = "DIALER-PC",
            Pin = "4321",
            HandshakeTimeout = TimeSpan.FromSeconds(3),
            HeartbeatInterval = TimeSpan.FromSeconds(5),
            StatsInterval = TimeSpan.FromSeconds(5),
        };

        // 错误 PIN → HandshakeException(pin_invalid)
        HandshakeException wrongPin = await Assert.ThrowsAsync<HandshakeException>(() =>
            Session.DialAsync("127.0.0.1", server.BoundPort, "0000", dialerOptions));
        Assert.Equal("pin_invalid", wrongPin.Code);
        Assert.False(server.HasActiveSession);

        // 空 PIN → pin_required
        HandshakeException emptyPin = await Assert.ThrowsAsync<HandshakeException>(() =>
            Session.DialAsync("127.0.0.1", server.BoundPort, "", dialerOptions));
        Assert.Equal("pin_required", emptyPin.Code);

        // 正确 PIN → 会话建立，双方共用同一 sessionId
        Session dialer = await Session.DialAsync("127.0.0.1", server.BoundPort, "4321", dialerOptions);
        try
        {
            Assert.True(dialer.IsDialer);
            Assert.True(dialer.IsActive);
            Assert.Equal("TEST-PC", dialer.RemoteName);
            Assert.Equal("windows-0123456789abcdef", dialer.RemoteDeviceId);
            await WaitUntilAsync(() => server.ActiveSession != null);
            Session listener = server.ActiveSession!;
            Assert.Equal(listener.SessionId, dialer.SessionId);
            Assert.Equal("DIALER-PC", listener.RemoteName);
            Assert.Equal("windows-fedcba9876543210", listener.RemoteDeviceId);
            Assert.Equal("windows", listener.RemoteRole);
            Assert.True(dialer.GetMetrics().RttMs >= 0);
        }
        finally
        {
            await dialer.CloseAsync("test_done", sendBye: true);
        }

        await WaitUntilAsync(() => !server.HasActiveSession);

        // 连接不存在的端口 → connect_failed
        int unusedPort;
        {
            var probe = new TcpListener(IPAddress.Loopback, 0);
            probe.Start();
            unusedPort = ((IPEndPoint)probe.LocalEndpoint).Port;
            probe.Stop();
        }

        // 连接被拒绝在 Windows 回环上通常约 2s 返回，超时给足 6s 以免先触发客户端取消
        var shortTimeoutOptions = new ServerOptions
        {
            ServerId = "windows-fedcba9876543210",
            ServerName = "DIALER-PC",
            HandshakeTimeout = TimeSpan.FromSeconds(6),
        };
        HandshakeException refused = await Assert.ThrowsAsync<HandshakeException>(() =>
            Session.DialAsync("127.0.0.1", unusedPort, "4321", shortTimeoutOptions));
        Assert.Equal("connect_failed", refused.Code);
    }
}

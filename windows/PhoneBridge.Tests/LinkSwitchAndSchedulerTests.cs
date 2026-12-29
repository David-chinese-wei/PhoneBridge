using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Session;
using Xunit;

namespace PhoneBridge.Tests;

/// <summary>
/// 回归测试（对应 1.2.2 修复）：
/// 1) 新链路会话在 SessionStarted 触发时已完成通道槽位继承，且 Run() 首发 STREAM_STATE 不把对端已开启通道广播成 off；
/// 2) 分流计划白名单只包含不在线链路时自动回退到在线链路，不再静默丢弃所有视频帧；
/// 3) HELLO.link 与远端地址交叉校验：loopback 连接声明 wifi 时按 wifi 建会话，不会挤占 USB 槽位。
/// </summary>
public class LinkSwitchAndSchedulerTests
{
    private sealed class RawClient : IDisposable
    {
        private readonly TcpClient _tcp;
        private readonly NetworkStream _stream;
        private uint _seq;

        public ConcurrentQueue<StreamStateMessage> States { get; } = new();
        public TaskCompletionSource<HelloAckMessage> AckTcs { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource<bool> ClosedTcs { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

        public RawClient(int port)
        {
            _tcp = new TcpClient { NoDelay = true };
            _tcp.Connect(IPAddress.Loopback, port);
            _stream = _tcp.GetStream();
            _ = Task.Run(ReadLoopAsync);
        }

        private async Task ReadLoopAsync()
        {
            try
            {
                while (true)
                {
                    Frame? f = await FrameCodec.ReadFrameAsync(_stream);
                    if (f == null) break;
                    if (f.Type == MessageTypes.HelloAck)
                    {
                        var ack = ProtocolJson.Deserialize<HelloAckMessage>(f.Payload);
                        if (ack != null) AckTcs.TrySetResult(ack);
                    }
                    else if (f.Type == MessageTypes.StreamState)
                    {
                        var st = ProtocolJson.Deserialize<StreamStateMessage>(f.Payload);
                        if (st != null) States.Enqueue(st);
                    }
                    else if (f.Type == MessageTypes.Bye)
                    {
                        ClosedTcs.TrySetResult(true);
                    }
                }
            }
            catch
            {
                // 连接关闭
            }
            finally
            {
                ClosedTcs.TrySetResult(true);
            }
        }

        public Task SendHelloAsync(string link)
        {
            return SendJsonAsync(MessageTypes.Hello, new HelloMessage
            {
                Role = "android",
                DeviceId = "test-phone",
                Name = "TestPhone",
                Link = link,
                Capabilities = new ClientCapabilities { Video = new List<string> { "h264", "mjpeg" }, Mic = true, Speaker = true },
            });
        }

        public Task SendStreamStateAsync(StreamStateMessage s) => SendJsonAsync(MessageTypes.StreamState, s);

        public Task SendJsonAsync<T>(byte type, T payload)
        {
            var frame = new Frame
            {
                Type = type,
                Channel = Channels.Control,
                Flags = FrameFlags.Json,
                Seq = _seq++,
                Payload = ProtocolJson.SerializeToUtf8Bytes(payload),
            };
            return FrameCodec.WriteFrameAsync(_stream, frame);
        }

        public void Dispose()
        {
            try { _tcp.Close(); } catch { }
        }
    }

    private static int FreePort()
    {
        var l = new TcpListener(IPAddress.Loopback, 0);
        l.Start();
        int p = ((IPEndPoint)l.LocalEndpoint).Port;
        l.Stop();
        return p;
    }

    private static async Task<bool> WaitUntilAsync(Func<bool> cond, int timeoutMs = 4000)
    {
        long end = Environment.TickCount64 + timeoutMs;
        while (Environment.TickCount64 < end)
        {
            if (cond()) return true;
            await Task.Delay(30);
        }
        return cond();
    }

    [Fact]
    public async Task Secondary_link_inherits_on_states_and_never_broadcasts_default_off()
    {
        int port = FreePort();
        using var server = new PhoneBridgeServer(new ServerOptions { Port = port, Pin = "", HeartbeatInterval = TimeSpan.FromSeconds(5) });
        var startedStates = new ConcurrentQueue<ChannelState[]>();
        server.SessionStarted += s =>
        {
            // 事件触发瞬间槽位必须已经继承完成（BridgeEngine 在 SessionStarted 里切主会话）
            startedStates.Enqueue(s.GetAllChannelStates());
        };
        await server.StartAsync();

        try
        {
            using var usbClient = new RawClient(port);
            await usbClient.SendHelloAsync("usb");
            HelloAckMessage usbAck = await usbClient.AckTcs.Task.WaitAsync(TimeSpan.FromSeconds(3));
            Assert.True(usbAck.Ok);
            Assert.Equal("usb", usbAck.Link);

            await usbClient.SendStreamStateAsync(StreamStateMessage.VideoOn(new VideoConfig { Width = 1280, Height = 720, Fps = 30, Format = "h264" }));
            await usbClient.SendStreamStateAsync(new StreamStateMessage
            {
                Channel = StreamChannelNames.Microphone,
                State = "on",
                Config = System.Text.Json.JsonSerializer.SerializeToElement(
                    new AudioConfig { SampleRate = 48000, Channels = 1 }, ProtocolJson.Options),
            });
            Assert.True(await WaitUntilAsync(() =>
                server.Sessions.FirstOrDefault()?.GetAllChannelStates().Count(c => c.IsOn) == 2));

            using var wifiClient = new RawClient(port);
            await wifiClient.SendHelloAsync("wifi");
            HelloAckMessage wifiAck = await wifiClient.AckTcs.Task.WaitAsync(TimeSpan.FromSeconds(3));
            Assert.True(wifiAck.Ok);
            Assert.Equal("wifi", wifiAck.Link);

            Assert.True(await WaitUntilAsync(() => startedStates.Count >= 2));
            Assert.True(startedStates.TryDequeue(out ChannelState[]? s1));
            Assert.True(startedStates.TryDequeue(out ChannelState[]? s2));
            // s1 是首条 USB 连接（当时手机尚未下发任何开启状态，槽位应为全 off）；s2 是后接入的 Wi-Fi（应继承 2 个 on）
            Assert.Equal(0, s1.Count(c => c.IsOn));
            Assert.Equal(2, s2.Count(c => c.IsOn));

            // wifi 会话启动阶段不应向手机发送任何 video/microphone 的 off（speaker 初始 off 允许）
            await Task.Delay(300);
            foreach (StreamStateMessage st in wifiClient.States.ToArray())
            {
                if (st.Channel is StreamChannelNames.Video or StreamChannelNames.Microphone)
                {
                    Assert.Equal("on", st.State);
                }
            }

            // 副链路（wifi）槽位同样已继承为 on
            Session wifiSession = server.Sessions.First(s => s.Link == LinkKinds.Wifi);
            Assert.Equal(2, wifiSession.GetAllChannelStates().Count(c => c.IsOn));
        }
        finally
        {
            await server.StopAsync();
        }
    }

    [Fact]
    public async Task Whitelist_with_only_offline_links_falls_back_to_online_session()
    {
        int port = FreePort();
        using var server = new PhoneBridgeServer(new ServerOptions { Port = port, Pin = "" });
        await server.StartAsync();
        try
        {
            using var usbClient = new RawClient(port);
            await usbClient.SendHelloAsync("usb");
            await usbClient.AckTcs.Task.WaitAsync(TimeSpan.FromSeconds(3));
            Assert.True(await WaitUntilAsync(() => server.Sessions.Count == 1));

            Session usbSession = server.Sessions.Single();
            var scheduler = new ChannelScheduler();
            scheduler.Register(usbSession);
            // 白名单只放行 bt（蓝牙未连接）
            scheduler.ApplyPlanJson("""{"routes":{"video":{"links":["bt"],"quota":90}}}""");

            Assert.True(scheduler.SendVideoFrame(new byte[] { 0, 0, 0, 1, 0x65, 0x01 }, 12345));
        }
        finally
        {
            await server.StopAsync();
        }
    }
}

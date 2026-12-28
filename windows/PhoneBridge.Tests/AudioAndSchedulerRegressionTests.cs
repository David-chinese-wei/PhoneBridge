using System;
using System.IO;
using System.Threading;
using System.Threading.Tasks;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using Xunit;
using PhoneBridge.Core.Audio;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Session;

namespace PhoneBridge.Tests;

/// <summary>
/// 音频与多链路回归测试：
/// 1) Opus 对 44.1kHz（Opus 原生不支持）自动重采样编码/解码，避免蓝牙链路 Opus 静默失效；
/// 2) 新链路会话继承主会话通道状态，不再以默认 off 误关手机麦克风/扬声器；
/// 3) 单写者泵使用的 TryDequeue 不破坏队列信号量一致性。
/// </summary>
public class AudioAndSchedulerRegressionTests
{
    private static byte[] MakeSinePcm(int rate, int channels, int ms)
    {
        int frames = rate * ms / 1000;
        byte[] pcm = new byte[frames * channels * 2];
        for (int i = 0; i < frames; i++)
        {
            short v = (short)(Math.Sin(2 * Math.PI * 440 * i / rate) * 12000);
            for (int c = 0; c < channels; c++)
            {
                int off = (i * channels + c) * 2;
                pcm[off] = (byte)(v & 0xFF);
                pcm[off + 1] = (byte)((v >> 8) & 0xFF);
            }
        }
        return pcm;
    }

    [Fact]
    public void Opus_44100HzStereo_EncodesAndDecodesToTargetFormat()
    {
        using var codec = new OpusAudioCodec();
        byte[] pcm44k = MakeSinePcm(44100, 2, 20);

        byte[]? packet = codec.Encode(pcm44k, 44100, 2, 2);
        Assert.NotNull(packet);
        Assert.True(packet!.Length > 0 && packet.Length < pcm44k.Length / 4,
            $"Opus 包体应远小于裸 PCM，实际 {packet.Length} vs {pcm44k.Length}");

        byte[]? decoded = codec.Decode(packet, 48000, 2, 2);
        Assert.NotNull(decoded);
        // 20ms 48kHz 双声道 = 3840 字节
        Assert.Equal(3840, decoded!.Length);
    }

    [Fact]
    public void Opus_Mic16kMono_DecodesBackToConfiguredRate()
    {
        using var codec = new OpusAudioCodec();
        byte[] pcm16k = MakeSinePcm(16000, 1, 20);
        byte[]? packet = codec.Encode(pcm16k, 16000, 1, 1);
        Assert.NotNull(packet);

        byte[]? decoded16k = codec.Decode(packet!, 16000, 1, 1);
        Assert.NotNull(decoded16k);
        Assert.Equal(640, decoded16k!.Length);
    }

    [Fact]
    public async Task NewSession_InheritsSlotsAndDoesNotBroadcastDefaultOff()
    {
        var options = new ServerOptions();
        var primary = new Session(null, Stream.Null, isDialer: false, options, Guid.NewGuid().ToString(), DateTimeOffset.UtcNow, "a");
        var secondary = new Session(null, Stream.Null, isDialer: false, options, Guid.NewGuid().ToString(), DateTimeOffset.UtcNow, "b");
        try
        {
            primary.SetLocalChannelState(StreamChannel.Microphone, true, audio: new AudioConfig { SampleRate = 48000, Channels = 1 });
            primary.SetLocalChannelState(StreamChannel.Speaker, true, audio: new AudioConfig { SampleRate = 48000, Channels = 2 });
            primary.SetLocalChannelState(StreamChannel.Video, true);

            secondary.SyncChannelSlotsFrom(primary);

            Assert.True(secondary.GetChannelState(StreamChannel.Microphone).IsOn);
            Assert.True(secondary.GetChannelState(StreamChannel.Speaker).IsOn);
            Assert.True(secondary.GetChannelState(StreamChannel.Video).IsOn);
            Assert.Equal(48000, secondary.GetChannelState(StreamChannel.Microphone).Audio?.SampleRate);
        }
        finally
        {
            await primary.CloseAsync("test", sendBye: false);
            await secondary.CloseAsync("test", sendBye: false);
        }
    }

    [Fact]
    public async Task BoundedQueue_TryDequeue_KeepsSemaphoreCountExact()
    {
        var q = new BoundedQueue<int>(4);
        for (int i = 0; i < 4; i++) q.Enqueue(i, out _);
        Assert.True(q.TryDequeue(out int a));
        Assert.True(q.TryDequeue(out int b));
        Assert.Equal(0, a);
        Assert.Equal(1, b);

        // 剩余 2 个元素应恰好对应 2 次 DequeueAsync，第 3 次必须阻塞（信号未泄漏）
        Assert.Equal(2, await q.DequeueAsync(CancellationToken.None));
        Assert.Equal(3, await q.DequeueAsync(CancellationToken.None));
        Task<int> extra = q.DequeueAsync(CancellationToken.None);
        bool completedEarly = await Task.WhenAny(extra, Task.Delay(80)) == extra;
        Assert.False(completedEarly);
    }

    [Fact]
    public async Task BoundedQueue_FullDropOld_SignalMatchesNewItems()
    {
        var q = new BoundedQueue<int>(3);
        for (int i = 0; i < 10; i++) q.Enqueue(i, out _);
        Assert.Equal(3, q.Count);
        // TryDequeue 清空后再入队一个，DequeueAsync 应立即拿到新元素且不抛 Queue empty
        while (q.TryDequeue(out _)) { }
        q.Enqueue(99, out _);
        Assert.Equal(99, await q.DequeueAsync(CancellationToken.None));
    }

    private static async Task WriteJsonAsync(System.Net.Sockets.NetworkStream s, byte type, object payload)
    {
        var f = new Frame
        {
            Type = type,
            Channel = Channels.Control,
            Flags = FrameFlags.Json,
            Seq = (uint)Random.Shared.Next(),
            Timestamp = 0,
            Payload = ProtocolJson.SerializeToUtf8Bytes(payload),
        };
        await FrameCodec.WriteFrameAsync(s, f);
    }

    private static async Task<Frame?> ReadTypeAsync(System.Net.Sockets.NetworkStream s, byte wantedType, int timeoutMs)
    {
        using var cts = new CancellationTokenSource(timeoutMs);
        while (true)
        {
            Frame? f = await FrameCodec.ReadFrameAsync(s, cts.Token);
            if (f == null) return null;
            if (f.Type == wantedType) return f;
        }
    }

    [Fact]
    public async Task MultiLink_Integration_SecondLinkDoesNotTurnOffRunningMic()
    {
        int port;
        using (var probe = new System.Net.Sockets.TcpListener(System.Net.IPAddress.Loopback, 0))
        {
            probe.Start();
            port = ((System.Net.IPEndPoint)probe.LocalEndpoint).Port;
            probe.Stop();
        }

        var opts = new ServerOptions { Port = port, Pin = string.Empty };
        var server = new PhoneBridgeServer(opts);
        Session? mainSession = null;
        server.SessionStarted += s => { if (mainSession == null) mainSession = s; };
        server.SyncSourceProvider = _ => mainSession;
        await server.StartAsync();
        try
        {
            using var c1 = new System.Net.Sockets.TcpClient { NoDelay = true };
            await c1.ConnectAsync("127.0.0.1", port);
            var st1 = c1.GetStream();
            await WriteJsonAsync(st1, MessageTypes.Hello, new HelloMessage
            {
                Pin = string.Empty,
                Link = "wifi",
                Capabilities = new ClientCapabilities { Mic = true, Speaker = true, OpusAudio = true },
            });
            Assert.NotNull(await ReadTypeAsync(st1, MessageTypes.HelloAck, 3000));

            // 客户端 1 开启麦克风（与服务端 slot 同步）
            await WriteJsonAsync(st1, MessageTypes.StreamState, StreamStateMessage.AudioOn(
                StreamChannelNames.Microphone, new AudioConfig { SampleRate = 48000, Channels = 1 }));
            Session? srv1 = null;
            for (int i = 0; i < 40; i++)
            {
                srv1 = server.Sessions.FirstOrDefault(s => s.Link == "wifi");
                if (srv1 != null && srv1.GetChannelState(StreamChannel.Microphone).IsOn) break;
                await Task.Delay(25);
            }
            Assert.NotNull(srv1);
            Assert.True(srv1!.GetChannelState(StreamChannel.Microphone).IsOn);

            // 客户端 2（第二条物理链路 usb）接入
            using var c2 = new System.Net.Sockets.TcpClient { NoDelay = true };
            await c2.ConnectAsync("127.0.0.1", port);
            var st2 = c2.GetStream();
            await WriteJsonAsync(st2, MessageTypes.Hello, new HelloMessage
            {
                Pin = string.Empty,
                Link = "usb",
                Capabilities = new ClientCapabilities { Mic = true, Speaker = true, OpusAudio = true },
            });
            Assert.NotNull(await ReadTypeAsync(st2, MessageTypes.HelloAck, 3000));

            // 检查第二条链路收到的所有初始 STREAM_STATE：microphone 绝不应被发成 off
            var seen = new List<StreamStateMessage>();
            using var readCts = new CancellationTokenSource(800);
            try
            {
                while (seen.Count < 3)
                {
                    Frame? f = await FrameCodec.ReadFrameAsync(st2, readCts.Token);
                    if (f == null) break;
                    if (f.Type == MessageTypes.StreamState)
                    {
                        var msg = ProtocolJson.Deserialize<StreamStateMessage>(f.Payload);
                        if (msg != null) seen.Add(msg);
                    }
                }
            }
            catch (OperationCanceledException) { }

            Assert.NotEmpty(seen);
            StreamStateMessage? micState = seen.FirstOrDefault(m => m.Channel == StreamChannelNames.Microphone);
            Assert.NotNull(micState);
            Assert.Equal("on", micState!.State);
        }
        finally
        {
            await server.StopAsync();
        }
    }
}

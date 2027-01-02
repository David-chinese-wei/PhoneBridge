using System.Buffers.Binary;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using PhoneBridge.Core.Audio;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;

namespace PhoneBridge.Core.Session;

/// <summary>
/// 有界 FIFO 发送队列：满时丢弃最旧项。
/// 关键不变量：_signal 计数始终等于 _queue 元素数；
/// 满队列丢最旧再入新时元素数不变，绝不能额外 Release，否则信号泄漏，
/// 待队列排空后 DequeueAsync 会抛 "Queue empty." 并误杀整个会话。
/// </summary>
internal sealed class BoundedQueue<T>
{
    private readonly object _lock = new();
    private readonly Queue<T> _queue;
    private readonly int _capacity;
    private readonly SemaphoreSlim _signal = new(0);
    private readonly Action? _onItemAdded;

    public BoundedQueue(int capacity, Action? onItemAdded = null)
    {
        _capacity = Math.Max(1, capacity);
        _queue = new Queue<T>(_capacity);
        _onItemAdded = onItemAdded;
    }

    public int Count
    {
        get
        {
            lock (_lock)
            {
                return _queue.Count;
            }
        }
    }

    /// <summary>入队；队列已满时丢弃最旧项并通过 dropped 返回。</summary>
    public bool Enqueue(T item, out T dropped)
    {
        lock (_lock)
        {
            if (_queue.Count >= _capacity)
            {
                dropped = _queue.Dequeue();
                _queue.Enqueue(item);
                return true;
            }

            dropped = default!;
            _queue.Enqueue(item);
            _signal.Release();
            _onItemAdded?.Invoke();
            return false;
        }
    }

    /// <summary>非阻塞出队；供单写者泵配合统一唤醒信号使用。</summary>
    public bool TryDequeue(out T item)
    {
        lock (_lock)
        {
            if (_queue.Count == 0)
            {
                item = default!;
                return false;
            }

            item = _queue.Dequeue();
            // 同步消费一个计数信号，保持 _signal 与元素数一致
            if (_signal.CurrentCount > 0) _signal.Wait(0);
            return true;
        }
    }

    public async Task<T> DequeueAsync(CancellationToken ct)
    {
        await _signal.WaitAsync(ct).ConfigureAwait(false);
        lock (_lock)
        {
            return _queue.Dequeue();
        }
    }
}

/// <summary>
/// 一条已建立的活动会话（TCP 单连接复用全部通道）。
/// 负责：帧收发与每通道 seq、有界发送队列、心跳/统计/看门狗、STREAM_STATE 状态机（幂等）。
/// 媒体帧通过事件交给上层（Desktop / TestHost）解码、输出或采集。
/// </summary>
public sealed class Session
{
    private const int VideoQueueCapacity = 8;
    private const int AudioQueueCapacity = 16;
    private const int ControlQueueCapacity = 64;
    private const int HeartbeatQueueCapacity = 16;
    /// <summary>投屏队列上限 2 帧：解码端来不及消费时丢最旧帧，绝不堆积。</summary>
    private const int ScreenQueueCapacity = 2;

    private sealed class ChannelSlot
    {
        public bool IsOn;
        public VideoConfig? Video;
        public AudioConfig? Audio;
    }

    private readonly struct OutboundFrame
    {
        public byte Type { get; init; }
        public byte Channel { get; init; }
        public byte Flags { get; init; }
        public long Timestamp { get; init; }
        public byte[] Payload { get; init; }
    }

    private readonly TcpClient? _client;
    private readonly Stream _stream;
    private readonly ServerOptions _options;
    private readonly bool _isDialer;
    private readonly CancellationTokenSource _cts = new();
    private readonly TaskCompletionSource _closedTcs = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly SemaphoreSlim _writeLock = new(1, 1);
    private readonly SemaphoreSlim _sendSignal = new(0);
    private readonly int[] _seq = new int[6];

    private readonly BoundedQueue<OutboundFrame> _controlQueue;
    private readonly BoundedQueue<OutboundFrame> _videoQueue;
    private readonly BoundedQueue<OutboundFrame> _micQueue;
    private readonly BoundedQueue<OutboundFrame> _speakerQueue;
    private readonly BoundedQueue<OutboundFrame> _heartbeatQueue;
    private readonly BoundedQueue<OutboundFrame> _screenQueue;
    private long _totalBytesSent;

    private readonly object _stateLock = new();
    private readonly ChannelSlot[] _slots = new ChannelSlot[3];

    private readonly object _metricsLock = new();
    private readonly SessionMetrics _metrics = new();

    private long _rxVideoFrames;
    private long _rxVideoBytes;
    private long _rxMicFrames;
    private long _rxMicBytes;
    private long _txAudioFrames;
    private long _txAudioBytes;
    private long _droppedVideo;
    private long _droppedAudio;
    private long _pendingControl;
    private double _rttMs;
    private long _lastReceiveTick;
    private long _lastEventErrorLogTick;
    private int _closeStarted;
    private int _started;
    private string _closeReason = string.Empty;
    private string _sessionId;
    private string _remoteName = string.Empty;
    private string _remoteDeviceId = string.Empty;
    private string _remoteRole = "android";
    private HelloMessage? _remoteHello;
    private readonly OpusAudioCodec _opusCodec = new();

    /// <summary>蓝牙链路双方协商启用 Opus 音频压缩（1.2Mbps 承载不了 48kHz/2ch 裸 PCM）。</summary>
    public bool OpusAudioEnabled { get; internal set; }

    private static (int Rate, int Channels) AudioFormatOf(ChannelState state)
        => (state.Audio?.SampleRate is int r && r > 0 ? r : 48000,
            state.Audio?.Channels is int c && c > 0 ? c : 2);

    internal Session(TcpClient client, NetworkStream stream, bool isDialer, ServerOptions options, string sessionId, DateTimeOffset connectedAt, string remoteEndPoint)
        : this(client, (Stream)stream, isDialer, options, sessionId, connectedAt, remoteEndPoint)
    {
    }

    /// <summary>通用流构造：TCP / 蓝牙 RFCOMM 等任意全双工字节流均可承载 PBCP 会话。</summary>
    internal Session(TcpClient? client, Stream stream, bool isDialer, ServerOptions options, string sessionId, DateTimeOffset connectedAt, string remoteEndPoint)
    {
        _client = client;
        _stream = stream;
        _isDialer = isDialer;
        _options = options;
        _sessionId = sessionId;
        ConnectedAt = connectedAt;
        RemoteEndPoint = remoteEndPoint;

        _controlQueue = new BoundedQueue<OutboundFrame>(ControlQueueCapacity, SignalSender);
        _videoQueue = new BoundedQueue<OutboundFrame>(VideoQueueCapacity, SignalSender);
        _micQueue = new BoundedQueue<OutboundFrame>(AudioQueueCapacity, SignalSender);
        _speakerQueue = new BoundedQueue<OutboundFrame>(AudioQueueCapacity, SignalSender);
        _heartbeatQueue = new BoundedQueue<OutboundFrame>(HeartbeatQueueCapacity, SignalSender);
        _screenQueue = new BoundedQueue<OutboundFrame>(ScreenQueueCapacity, SignalSender);

        _slots[(int)StreamChannel.Video] = new ChannelSlot { Video = (options.VideoConfig ?? new VideoConfig()).Normalized() };
        _slots[(int)StreamChannel.Microphone] = new ChannelSlot { Audio = NormalizeMic(options.MicConfig ?? new AudioConfig { SampleRate = 44100, Channels = 1 }) };
        _slots[(int)StreamChannel.Speaker] = new ChannelSlot { Audio = NormalizeSpeaker(options.SpeakerConfig ?? new AudioConfig { SampleRate = 48000, Channels = 2 }) };
    }

    public string SessionId => _sessionId;
    public bool IsDialer => _isDialer;
    public DateTimeOffset ConnectedAt { get; }
    public string RemoteEndPoint { get; }
    public string RemoteName => _remoteName;
    public string RemoteDeviceId => _remoteDeviceId;
    public string RemoteRole => _remoteRole;
    public HelloMessage? RemoteHello => _remoteHello;
    /// <summary>本会话承载的物理链路（wifi / usb / bt），由 HELLO 或服务端按远端地址识别。</summary>
    public string Link { get; internal set; } = LinkKinds.Wifi;
    public ServerOptions Options => _options;
    public bool IsClosed => Volatile.Read(ref _closeStarted) != 0;
    public bool IsActive => Volatile.Read(ref _started) == 1 && !IsClosed;
    public string CloseReason => Volatile.Read(ref _closeReason);
    public CancellationToken Token => _cts.Token;
    public double RttMs => Volatile.Read(ref _rttMs);

    public string SessionShortId => _sessionId.Length >= 8 ? _sessionId[..8] : _sessionId;

    /// <summary>收到一帧视频（JPEG）。</summary>
    public event Action<Session, Frame>? VideoFrameReceived;

    /// <summary>收到一块手机麦克风 PCM16LE。</summary>
    public event Action<Session, Frame>? MicrophoneFrameReceived;

    /// <summary>通道实际生效状态变化（本地切换或应用对端 STREAM_STATE）。fromRemote=true 表示由对端请求触发。</summary>
    public event Action<Session, StreamChannel, ChannelState, bool>? ChannelChanged;

    public event Action<Session, StatsMessage>? RemoteStatsReceived;

    public event Action<Session, ControlMessage>? ControlReceived;
    /// <summary>
    /// 手机请求开启/停止电脑画面投屏（CONTROL screen_start / screen_stop）。
    /// 会话层只做分发，抓屏与编码由宿主（Desktop BridgeEngine + ScreenStreamer）负责。
    /// </summary>
    public event Action<Session, ControlMessage>? ScreenStreamRequested;
    /// <summary>手机触控板原始触点帧（MessageTypes.Touchpad = 0x61），在读帧线程上同步分发以保证触点顺序。</summary>
    public event Action<Session, byte[]>? TouchpadFrameReceived;
    /// <summary>手机键盘输入帧（MessageTypes.Keyboard = 0x62），在读帧线程上同步分发以保证按键顺序。</summary>
    public event Action<Session, byte[]>? KeyboardFrameReceived;

    public event Action<Session, ErrorMessage>? ErrorReceived;

    /// <summary>会话彻底关闭（仅触发一次）。</summary>
    public event Action<Session, string>? Closed;

    /// <summary>会话彻底关闭后完成；蓝牙 RFCOMM 的调用方据此才知道何时可以释放底层流。</summary>
    public Task WaitForClosedAsync() => _closedTcs.Task;

    internal void ApplyRemoteHello(HelloMessage hello)
    {
        _remoteHello = hello;
        _remoteName = string.IsNullOrWhiteSpace(hello.Name) ? (hello.DeviceId ?? "Android") : hello.Name;
        _remoteDeviceId = hello.DeviceId ?? string.Empty;
        _remoteRole = string.IsNullOrWhiteSpace(hello.Role) ? "android" : hello.Role;
        // 服务端链路类型由 PhoneBridgeServer 按 forcedLink / 端口推断确定，不能被对端 HELLO 覆盖；
        // 仅拨号方（Windows 主动连手机）才参考对端声明的链路名。
        if (_isDialer && !string.IsNullOrWhiteSpace(hello.Link))
        {
            Link = LinkKinds.Normalize(hello.Link);
        }
        // 服务端在 PhoneBridgeServer 中已按链路协商；此处仅处理 Windows 作为拨号方连 Android 监听的场景
        if (_isDialer)
        {
            OpusAudioEnabled = hello.Capabilities.OpusAudio && Link == LinkKinds.Bt;
        }
    }

    internal void ApplyRemoteAck(HelloAckMessage ack, string host)
    {
        if (!string.IsNullOrEmpty(ack.SessionId))
        {
            _sessionId = ack.SessionId!;
        }

        _remoteName = string.IsNullOrWhiteSpace(ack.Name) ? host : ack.Name!;
        _remoteDeviceId = ack.ServerId ?? string.Empty;
        _remoteRole = "android";
        if (!string.IsNullOrWhiteSpace(ack.Link))
        {
            Link = LinkKinds.Normalize(ack.Link);
        }
        if (Link == LinkKinds.Bt)
        {
            OpusAudioEnabled = ack.OpusAudio == true;
        }
    }

    /// <summary>
    /// 多链路新增会话时继承已有会话的通道开关与配置（深拷贝）。
    /// 防止新 Session 默认全 off，在 Run() 时向手机广播 microphone/speaker/video off 把已开启设备误关。
    /// </summary>
    public void SyncChannelSlotsFrom(Session source)
    {
        if (source == null || ReferenceEquals(source, this)) return;
        ChannelSlot[] copied;
        lock (source._stateLock)
        {
            copied = new ChannelSlot[3];
            for (int i = 0; i < 3; i++)
            {
                copied[i] = new ChannelSlot
                {
                    IsOn = source._slots[i].IsOn,
                    Video = source._slots[i].Video?.Clone(),
                    Audio = source._slots[i].Audio?.Clone(),
                };
            }
        }

        lock (_stateLock)
        {
            for (int i = 0; i < 3; i++)
            {
                _slots[i].IsOn = copied[i].IsOn;
                if (copied[i].Video != null) _slots[i].Video = copied[i].Video;
                if (copied[i].Audio != null) _slots[i].Audio = copied[i].Audio;
            }
        }
    }

    internal async Task WriteHandshakeJsonAsync(byte type, byte[] payload)
    {
        var frame = new Frame
        {
            Type = type,
            Channel = Channels.Control,
            Flags = FrameFlags.Json,
            Seq = NextSeq(Channels.Control),
            Timestamp = 0,
            Payload = payload,
        };
        await _writeLock.WaitAsync(_cts.Token).ConfigureAwait(false);
        try
        {
            await FrameCodec.WriteFrameAsync(_stream, frame, _cts.Token).ConfigureAwait(false);
        }
        finally
        {
            _writeLock.Release();
        }
    }

    internal uint NextSeq(byte channel)
    {
        int idx = channel < _seq.Length ? channel : 0;
        return unchecked((uint)(Interlocked.Increment(ref _seq[idx]) - 1));
    }

    /// <summary>进入 ACTIVE：启动发送/心跳/统计/看门狗/接收循环，并立即发送三条 STREAM_STATE。</summary>
    internal void Run()
    {
        if (Interlocked.Exchange(ref _started, 1) != 0)
        {
            return;
        }

        Volatile.Write(ref _lastReceiveTick, Environment.TickCount64);
        // 单写者发送泵：严格按优先级出队并独占 socket 写入，杜绝多线程抢 _writeLock 导致音频被大视频帧阻塞
        _ = Task.Run(SenderLoopAsync);

        ChannelState[] initial;
        lock (_stateLock)
        {
            initial = new[]
            {
                SnapshotLocked(StreamChannel.Video),
                SnapshotLocked(StreamChannel.Microphone),
                SnapshotLocked(StreamChannel.Speaker),
            };
        }

        foreach (var state in initial)
        {
            EnqueueStreamState(state);
        }

        _ = Task.Run(HeartbeatLoopAsync);
        _ = Task.Run(StatsLoopAsync);
        _ = Task.Run(WatchdogLoopAsync);
        _ = Task.Run(ReceiveLoopAsync);

        AppLog.Info($"[会话 {SessionShortId}] 已激活（{(_isDialer ? "拨号方" : "监听方")}），对端 {_remoteName}");
    }

    // ------------------------------------------------------------------
    // 发送 API
    // ------------------------------------------------------------------

    /// <summary>发送控制命令（type=0x40 CONTROL）。</summary>
    public bool SendControl(ControlMessage message)
    {
        ArgumentNullException.ThrowIfNull(message);
        if (_closeStarted != 0) return false;
        return EnqueueControlFrame(MessageTypes.Control, ProtocolJson.SerializeToUtf8Bytes(message));
    }

    /// <summary>发送原始控制类 JSON 帧（供多链路调度器使用）。</summary>
    public bool SendRawControlFrame(byte type, byte[] payload)
    {
        if (_closeStarted != 0 || payload == null || payload.Length == 0) return false;
        return EnqueueControlFrame(type, payload);
    }

    public bool SendSetVideoConfig(int width, int height, int fps) => SendControl(new ControlMessage
    {
        Command = "set_video_config",
        Width = width,
        Height = height,
        Fps = fps,
    });

    /// <summary>请求手机立即输出 H.264 IDR 关键帧（用于丢帧/换链路/解码器复位后恢复参考链）。</summary>
    public bool SendRequestKeyFrame() => SendControl(new ControlMessage
    {
        Command = "request_keyframe",
    });

    public bool SendSetMicConfig(int sampleRate) => SendControl(new ControlMessage
    {
        Command = "set_mic_config",
        SampleRate = sampleRate,
    });

    public bool SendSwitchCamera() => SendControl(new ControlMessage { Command = "switch_camera" });

    public bool SendSetTorch(bool on) => SendControl(new ControlMessage { Command = "set_torch", On = on });

    public bool SendErrorMessage(string code, string? message = null)
    {
        if (_closeStarted != 0) return false;
        return EnqueueControlFrame(MessageTypes.Error, ProtocolJson.SerializeToUtf8Bytes(new ErrorMessage { Code = code, Message = message }));
    }

    /// <summary>发送视频帧（手机 → 电脑方向；PC 端通常不使用）。队列上限 2，满丢最旧并计入 droppedVideo。</summary>
    public bool SendVideoFrame(byte[] jpeg, long timestampUs, byte flags = FrameFlags.Keyframe)
    {
        if (_closeStarted != 0 || jpeg == null || jpeg.Length == 0 || jpeg.Length > ProtocolConstants.MaxPayloadLength) return false;
        var item = new OutboundFrame
        {
            Type = MessageTypes.VideoFrame,
            Channel = Channels.Video,
            Flags = flags,
            Timestamp = timestampUs,
            Payload = jpeg,
        };
        if (_videoQueue.Enqueue(item, out _))
        {
            Interlocked.Increment(ref _droppedVideo);
        }

        return true;
    }

    /// <summary>发送电脑画面投屏帧（JPEG，电脑 → 手机）。队列上限 2，满丢最旧，绝不堆积。</summary>
    public bool SendScreenFrame(byte[] jpeg)
    {
        if (_closeStarted != 0 || jpeg == null || jpeg.Length == 0 || jpeg.Length > ProtocolConstants.MaxPayloadLength) return false;
        var item = new OutboundFrame
        {
            Type = MessageTypes.ScreenFrame,
            Channel = Channels.Screen,
            Flags = FrameFlags.None,
            Timestamp = unchecked(Environment.TickCount64 * 1000L),
            Payload = jpeg,
        };
        _screenQueue.Enqueue(item, out _);
        return true;
    }

    /// <summary>发送音频块（PCM16LE，20ms）。队列上限 6，满丢最旧并计入 droppedAudio。</summary>
    public bool SendAudioFrame(StreamChannel channel, byte[] pcm, long timestampUs)
    {
        if (_closeStarted != 0 || pcm == null || pcm.Length == 0 || pcm.Length > ProtocolConstants.MaxPayloadLength) return false;
        byte wireChannel;
        BoundedQueue<OutboundFrame> queue;
        switch (channel)
        {
            case StreamChannel.Speaker:
                wireChannel = Channels.Speaker;
                queue = _speakerQueue;
                break;
            case StreamChannel.Microphone:
                wireChannel = Channels.Microphone;
                queue = _micQueue;
                break;
            default:
                return false;
        }

        byte[] payload = pcm;
        byte flags = FrameFlags.None;
        if (OpusAudioEnabled && channel == StreamChannel.Speaker)
        {
            (int rate, int channels) = AudioFormatOf(GetChannelState(StreamChannel.Speaker));
            // 扬声器线上固定 2ch Opus，编码器内部重采样输入
            byte[]? encoded = _opusCodec.Encode(pcm, rate, channels, 2);
            if (encoded != null)
            {
                payload = encoded;
                flags = FrameFlags.OpusAudio;
            }
        }

        var item = new OutboundFrame
        {
            Type = MessageTypes.AudioFrame,
            Channel = wireChannel,
            Flags = flags,
            Timestamp = timestampUs,
            Payload = payload,
        };
        bool dropped = queue.Enqueue(item, out _);
        if (dropped)
        {
            Interlocked.Increment(ref _droppedAudio);
        }

        if (wireChannel == Channels.Speaker)
        {
            Interlocked.Increment(ref _txAudioFrames);
            Interlocked.Add(ref _txAudioBytes, pcm.Length);
        }

        return true;
    }

    private bool EnqueueControlFrame(byte type, byte[] payload)
    {
        var item = new OutboundFrame
        {
            Type = type,
            Channel = Channels.Control,
            Flags = FrameFlags.Json,
            Timestamp = 0,
            Payload = payload ?? Array.Empty<byte>(),
        };
        Interlocked.Increment(ref _pendingControl);
        if (_controlQueue.Enqueue(item, out _))
        {
            // 被挤掉的最旧控制帧不会再写出
            Interlocked.Decrement(ref _pendingControl);
        }

        return true;
    }

    private void EnqueueHeartbeat(byte type, byte[] payload)
    {
        if (_closeStarted != 0) return;
        var item = new OutboundFrame
        {
            Type = type,
            Channel = Channels.Heartbeat,
            Flags = FrameFlags.None,
            Timestamp = 0,
            Payload = payload,
        };
        _heartbeatQueue.Enqueue(item, out _);
    }

    private void SignalSender()
    {
        try
        {
            _sendSignal.Release();
        }
        catch (ObjectDisposedException)
        {
            // 会话已释放
        }
    }

    /// <summary>待发送音频/视频队列计数（供 ChannelScheduler 选路评分直接读取真实积压）。</summary>
    public int PendingAudioCount => _micQueue.Count + _speakerQueue.Count;
    public int PendingVideoCount => _videoQueue.Count;
    public int PendingControlCount => _controlQueue.Count;
    public int PendingScreenCount => _screenQueue.Count;
    public long TotalBytesSent => Interlocked.Read(ref _totalBytesSent);

    private bool TryDequeueNext(out OutboundFrame item)
    {
        // 严格优先级：心跳/心跳ACK（防看门狗误断） > 控制帧 > 麦克风/扬声器音频 > 投屏 > 视频
        if (_heartbeatQueue.TryDequeue(out item)) return true;
        if (_controlQueue.TryDequeue(out item))
        {
            Interlocked.Decrement(ref _pendingControl);
            return true;
        }
        if (_micQueue.TryDequeue(out item)) return true;
        if (_speakerQueue.TryDequeue(out item)) return true;
        if (_screenQueue.TryDequeue(out item)) return true;
        if (_videoQueue.TryDequeue(out item)) return true;
        item = default;
        return false;
    }

    private async Task SenderLoopAsync()
    {
        var ct = _cts.Token;
        try
        {
            while (!ct.IsCancellationRequested)
            {
                bool wroteAny = false;
                while (!ct.IsCancellationRequested && TryDequeueNext(out OutboundFrame item))
                {
                    await WriteOutboundAsync(item, ct).ConfigureAwait(false);
                    Interlocked.Add(ref _totalBytesSent, ProtocolConstants.HeaderSize + item.Payload.Length);
                    wroteAny = true;
                    if (ct.IsCancellationRequested) break;
                }

                if (!wroteAny)
                {
                    await _sendSignal.WaitAsync(ct).ConfigureAwait(false);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // 正常关闭
        }
        catch (Exception ex)
        {
            if (_closeStarted == 0)
            {
                AppLog.Warn($"[会话 {SessionShortId}] 发送失败: {ex.Message}");
                _ = CloseAsync("send_failed", sendBye: false);
            }
        }
    }

    private async Task WriteOutboundAsync(OutboundFrame item, CancellationToken ct)
    {
        await _writeLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var frame = new Frame
            {
                Type = item.Type,
                Channel = item.Channel,
                Flags = item.Flags,
                Seq = NextSeq(item.Channel),
                Timestamp = item.Timestamp,
                Payload = item.Payload,
            };
            await FrameCodec.WriteFrameAsync(_stream, frame, ct).ConfigureAwait(false);
        }
        finally
        {
            _writeLock.Release();
        }
    }

    private async Task TrySendErrorDirectAsync(string code, string message)
    {
        try
        {
            byte[] payload = ProtocolJson.SerializeToUtf8Bytes(new ErrorMessage { Code = code, Message = message });
            if (await _writeLock.WaitAsync(500).ConfigureAwait(false))
            {
                try
                {
                    var frame = new Frame
                    {
                        Type = MessageTypes.Error,
                        Channel = Channels.Control,
                        Flags = FrameFlags.Json,
                        Seq = NextSeq(Channels.Control),
                        Timestamp = 0,
                        Payload = payload,
                    };
                    await FrameCodec.WriteFrameAsync(_stream, frame, _cts.Token).ConfigureAwait(false);
                }
                finally
                {
                    _writeLock.Release();
                }
            }
        }
        catch
        {
            // 尽力而为
        }
    }

    // ------------------------------------------------------------------
    // STREAM_STATE 状态机
    // ------------------------------------------------------------------

    private ChannelState SnapshotLocked(StreamChannel channel)
    {
        var slot = _slots[(int)channel];
        return new ChannelState
        {
            Channel = channel,
            IsOn = slot.IsOn,
            Video = channel == StreamChannel.Video ? slot.Video?.Clone() : null,
            Audio = channel != StreamChannel.Video ? slot.Audio?.Clone() : null,
        };
    }

    public ChannelState GetChannelState(StreamChannel channel)
    {
        lock (_stateLock)
        {
            return SnapshotLocked(channel);
        }
    }

    public ChannelState[] GetAllChannelStates()
    {
        lock (_stateLock)
        {
            return new[]
            {
                SnapshotLocked(StreamChannel.Video),
                SnapshotLocked(StreamChannel.Microphone),
                SnapshotLocked(StreamChannel.Speaker),
            };
        }
    }

    /// <summary>本端 UI/设置主动切换通道：应用并发送实际生效的 STREAM_STATE。状态与配置未变化时返回 false。</summary>
    public bool SetLocalChannelState(StreamChannel channel, bool on, VideoConfig? video = null, AudioConfig? audio = null)
    {
        if (_closeStarted != 0) return false;
        ChannelState? applied;
        lock (_stateLock)
        {
            var slot = _slots[(int)channel];
            if (on)
            {
                if (channel == StreamChannel.Video)
                {
                    var cfg = (video ?? slot.Video ?? _options.VideoConfig).Normalized();
                    if (slot.IsOn && slot.Video != null && slot.Video.Equals(cfg))
                    {
                        return false;
                    }

                    slot.Video = cfg;
                    slot.IsOn = true;
                }
                else
                {
                    AudioConfig cfg = channel == StreamChannel.Microphone
                        ? NormalizeMic(audio ?? slot.Audio ?? _options.MicConfig)
                        : NormalizeSpeaker(audio ?? slot.Audio ?? _options.SpeakerConfig);
                    if (slot.IsOn && slot.Audio != null && slot.Audio.Equals(cfg))
                    {
                        return false;
                    }

                    slot.Audio = cfg;
                    slot.IsOn = true;
                }
            }
            else
            {
                if (!slot.IsOn)
                {
                    return false;
                }

                slot.IsOn = false;
            }

            applied = SnapshotLocked(channel);
            EnqueueStreamState(applied);
        }

        AppLog.Info($"[会话 {SessionShortId}] 本地切换 {channel.ToProtocolName()} -> {(applied.IsOn ? "on" : "off")}" + (applied.IsOn ? $" {applied.DescribeConfig()}" : string.Empty));
        RaiseChannelChanged(channel, applied, fromRemote: false);
        return true;
    }

    /// <summary>
    /// 更新本机扬声器回传配置（set_speaker_config / 设置页）。
    /// notifyPeer=true 时回发 STREAM_STATE（on 时带新 config；off 时回发 off 确认）。
    /// 返回是否因配置变化而需要重启采集。
    /// </summary>
    public bool UpdateSpeakerConfigLocal(AudioConfig config, bool notifyPeer = true)
    {
        if (_closeStarted != 0) return false;
        AudioConfig newCfg = NormalizeSpeaker(config);
        ChannelState? applied = null;
        lock (_stateLock)
        {
            var slot = _slots[(int)StreamChannel.Speaker];
            bool sameCfg = slot.Audio != null && slot.Audio.Equals(newCfg);
            slot.Audio = newCfg.Clone();
            if (slot.IsOn)
            {
                if (!sameCfg)
                {
                    applied = SnapshotLocked(StreamChannel.Speaker);
                }

                if (notifyPeer)
                {
                    EnqueueStreamState(SnapshotLocked(StreamChannel.Speaker));
                }
            }
            else if (notifyPeer)
            {
                EnqueueStreamStateMessage(StreamStateMessage.Off(StreamChannelNames.Speaker));
            }
        }

        if (applied != null)
        {
            AppLog.Info($"[会话 {SessionShortId}] 本地更新 speaker 配置 -> {applied.DescribeConfig()}");
            RaiseChannelChanged(StreamChannel.Speaker, applied, fromRemote: false);
        }

        return applied != null;
    }

    private void HandleStreamState(StreamStateMessage msg)
    {
        if (msg == null || string.IsNullOrEmpty(msg.Channel))
        {
            return;
        }

        if (!StreamChannels.TryParse(msg.Channel, out StreamChannel channel))
        {
            AppLog.Warn($"[会话 {SessionShortId}] 忽略未知通道 STREAM_STATE: {msg.Channel}");
            return;
        }

        bool wantOn;
        if (string.Equals(msg.State, "on", StringComparison.OrdinalIgnoreCase))
        {
            wantOn = true;
        }
        else if (string.Equals(msg.State, "off", StringComparison.OrdinalIgnoreCase))
        {
            wantOn = false;
        }
        else
        {
            AppLog.Warn($"[会话 {SessionShortId}] 忽略非法 STREAM_STATE state: {msg.State}");
            return;
        }

        ChannelState? applied = null;
        lock (_stateLock)
        {
            var slot = _slots[(int)channel];
            VideoConfig? reqVideo = null;
            AudioConfig? reqAudio = null;
            if (wantOn)
            {
                switch (channel)
                {
                    case StreamChannel.Video:
                        reqVideo = msg.TryGetVideoConfig(out var vc)
                            ? vc
                            : (slot.Video?.Clone() ?? _options.VideoConfig).Normalized();
                        reqVideo = reqVideo.Normalized();
                        break;
                    case StreamChannel.Microphone:
                        reqAudio = msg.TryGetAudioConfig(out var mc)
                            ? NormalizeMic(mc)
                            : NormalizeMic(slot.Audio ?? _options.MicConfig);
                        break;
                    case StreamChannel.Speaker:
                        reqAudio = msg.TryGetAudioConfig(out var sc)
                            ? NormalizeSpeaker(sc)
                            : NormalizeSpeaker(slot.Audio ?? _options.SpeakerConfig);
                        break;
                }
            }

            bool same = slot.IsOn == wantOn;
            if (same && wantOn)
            {
                same = channel == StreamChannel.Video
                    ? (slot.Video != null && slot.Video.Equals(reqVideo))
                    : (slot.Audio != null && slot.Audio.Equals(reqAudio));
            }

            if (same)
            {
                // 幂等：与本地实际状态完全一致，不回复
                return;
            }

            slot.IsOn = wantOn;
            if (wantOn)
            {
                if (channel == StreamChannel.Video)
                {
                    slot.Video = reqVideo;
                }
                else
                {
                    slot.Audio = reqAudio;
                }
            }

            applied = SnapshotLocked(channel);
            // 对端发来的 STREAM_STATE 已经表达了它的最终意图，这里只应用本地槽位，
            // 不再把同一状态回发给对端。多链路下每条连接都有独立的收发时序，
            // 回发会让“对端 on / 本端 off”的迟到帧在几条链路之间来回翻转，
            // 表现为扬声器/WASAPI 每秒被启停几十次。
        }

        AppLog.Info($"[会话 {SessionShortId}] 应用对端 STREAM_STATE: {channel.ToProtocolName()} -> {(applied.IsOn ? "on" : "off")}" + (applied.IsOn ? $" {applied.DescribeConfig()}" : string.Empty));
        RaiseChannelChanged(channel, applied, fromRemote: true);
    }

    private void EnqueueStreamState(ChannelState state) => EnqueueStreamStateMessage(state.ToMessage());

    private void EnqueueStreamStateMessage(StreamStateMessage message)
    {
        if (_closeStarted != 0) return;
        EnqueueControlFrame(MessageTypes.StreamState, ProtocolJson.SerializeToUtf8Bytes(message));
    }

    /// <summary>手机端投屏启停命令（screen_start / screen_stop）。</summary>
    private static bool IsScreenStreamCommand(ControlMessage msg)
        => string.Equals(msg.Command, "screen_start", StringComparison.Ordinal)
           || string.Equals(msg.Command, "screen_stop", StringComparison.Ordinal);

    private void HandleSetSpeakerConfig(ControlMessage msg)
    {
        if (msg.SampleRate is not int sr || msg.Channels is not int ch ||
            (sr != 16000 && sr != 44100 && sr != 48000) || (ch != 1 && ch != 2))
        {
            AppLog.Warn($"[会话 {SessionShortId}] set_speaker_config 参数不合法: sampleRate={msg.SampleRate} channels={msg.Channels}");
            SendErrorMessage("bad_command", "set_speaker_config 参数不合法");
            return;
        }

        AppLog.Info($"[会话 {SessionShortId}] 收到 set_speaker_config: {sr}Hz/{ch}ch");
        UpdateSpeakerConfigLocal(new AudioConfig { SampleRate = sr, Channels = ch, Format = "pcm_s16le" }, notifyPeer: true);
    }

    private static AudioConfig NormalizeMic(AudioConfig c)
    {
        var r = c.Clone();
        if (r.SampleRate != 16000 && r.SampleRate != 44100 && r.SampleRate != 48000)
        {
            r.SampleRate = 44100;
        }

        r.Channels = 1;
        r.Format = "pcm_s16le";
        return r;
    }

    private static AudioConfig NormalizeSpeaker(AudioConfig c)
    {
        var r = c.Clone();
        if (r.SampleRate != 16000 && r.SampleRate != 44100 && r.SampleRate != 48000)
        {
            r.SampleRate = 48000;
        }

        if (r.Channels != 1 && r.Channels != 2)
        {
            r.Channels = 2;
        }

        r.Format = "pcm_s16le";
        return r;
    }

    private void RaiseChannelChanged(StreamChannel channel, ChannelState state, bool fromRemote)
    {
        try
        {
            ChannelChanged?.Invoke(this, channel, state, fromRemote);
        }
        catch (Exception ex)
        {
            AppLog.Error($"[会话 {SessionShortId}] ChannelChanged 处理异常", ex);
        }
    }

    // ------------------------------------------------------------------
    // 接收循环与帧分发
    // ------------------------------------------------------------------

    private async Task ReceiveLoopAsync()
    {
        var ct = _cts.Token;
        while (!ct.IsCancellationRequested)
        {
            Frame? frame;
            try
            {
                frame = await FrameCodec.ReadFrameAsync(_stream, ct).ConfigureAwait(false);
            }
            catch (ProtocolException pe)
            {
                AppLog.Warn($"[会话 {SessionShortId}] 协议错误: {pe.Message}");
                if (pe.Code == "version_unsupported")
                {
                    await TrySendErrorDirectAsync("version_unsupported", "协议版本不支持").ConfigureAwait(false);
                }

                await CloseAsync(pe.Code == "version_unsupported" ? "version_unsupported" : "protocol_error", sendBye: false).ConfigureAwait(false);
                return;
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (Exception ex)
            {
                if (_closeStarted == 0)
                {
                    AppLog.Info($"[会话 {SessionShortId}] 连接读取结束: {ex.Message}");
                    _ = CloseAsync("connection_lost", sendBye: false);
                }

                return;
            }

            if (frame == null)
            {
                _ = CloseAsync("remote_closed", sendBye: false);
                return;
            }

            Volatile.Write(ref _lastReceiveTick, Environment.TickCount64);
            try
            {
                HandleFrame(frame);
            }
            catch (Exception ex)
            {
                AppLog.Error($"[会话 {SessionShortId}] 处理帧异常 (type=0x{frame.Type:X2})", ex);
            }
        }
    }

    private void HandleFrame(Frame frame)
    {
        switch (frame.Type)
        {
            case MessageTypes.Hello:
            case MessageTypes.HelloAck:
                AppLog.Warn($"[会话 {SessionShortId}] 活动会话中收到握手消息，忽略");
                break;
            case MessageTypes.StreamStart:
            case MessageTypes.StreamStop:
                // v1 保留，不处理
                break;
            case MessageTypes.StreamState:
                if (ProtocolJson.TryDeserialize<StreamStateMessage>(frame.Payload, out var streamState) && streamState != null)
                {
                    HandleStreamState(streamState);
                }
                else
                {
                    AppLog.Warn($"[会话 {SessionShortId}] STREAM_STATE JSON 解析失败");
                }

                break;
            case MessageTypes.VideoFrame:
                OnVideoFrame(frame);
                break;
            case MessageTypes.AudioFrame:
                OnAudioFrame(frame);
                break;
            case MessageTypes.Stats:
                if (ProtocolJson.TryDeserialize<StatsMessage>(frame.Payload, out var stats) && stats != null)
                {
                    lock (_metricsLock)
                    {
                        _metrics.RemoteStats = stats;
                    }

                    try
                    {
                        RemoteStatsReceived?.Invoke(this, stats);
                    }
                    catch (Exception ex)
                    {
                        AppLog.Error($"[会话 {SessionShortId}] RemoteStatsReceived 处理异常", ex);
                    }
                }

                break;
            case MessageTypes.Control:
                if (ProtocolJson.TryDeserialize<ControlMessage>(frame.Payload, out var control) && control != null)
                {
                    if (string.Equals(control.Command, "set_speaker_config", StringComparison.Ordinal))
                    {
                        HandleSetSpeakerConfig(control);
                    }
                    else if (IsScreenStreamCommand(control))
                    {
                        // 投屏启停交给宿主（Desktop BridgeEngine）处理：会话层不抓屏、不编码
                        try
                        {
                            ScreenStreamRequested?.Invoke(this, control);
                        }
                        catch (Exception ex)
                        {
                            AppLog.Error($"[会话 {SessionShortId}] ScreenStreamRequested 处理异常", ex);
                        }

                        break;
                    }
                    else
                    {
                        AppLog.Info($"[会话 {SessionShortId}] 收到控制命令 {control.Command}（PC 端无处理，忽略）");
                    }

                    try
                    {
                        ControlReceived?.Invoke(this, control);
                    }
                    catch (Exception ex)
                    {
                        AppLog.Error($"[会话 {SessionShortId}] ControlReceived 处理异常", ex);
                    }
                }
                else
                {
                    AppLog.Warn($"[会话 {SessionShortId}] CONTROL JSON 解析失败");
                }

                break;
            case MessageTypes.Touchpad:
                try
                {
                    TouchpadFrameReceived?.Invoke(this, frame.Payload);
                }
                catch (Exception ex)
                {
                    AppLog.Warn($"[会话 {SessionShortId}] 触控板帧处理异常: {ex.Message}");
                }

                break;
            case MessageTypes.Keyboard:
                try
                {
                    KeyboardFrameReceived?.Invoke(this, frame.Payload);
                }
                catch (Exception ex)
                {
                    AppLog.Warn($"[会话 {SessionShortId}] 键盘帧处理异常: {ex.Message}");
                }

                break;
            case MessageTypes.Heartbeat:
                EnqueueHeartbeat(MessageTypes.HeartbeatAck, frame.Payload);
                break;
            case MessageTypes.HeartbeatAck:
                OnHeartbeatAck(frame.Payload);
                break;
            case MessageTypes.Error:
                if (ProtocolJson.TryDeserialize<ErrorMessage>(frame.Payload, out var error) && error != null)
                {
                    AppLog.Warn($"[会话 {SessionShortId}] 收到 ERROR: {error.Code} {error.Message}");
                    try
                    {
                        ErrorReceived?.Invoke(this, error);
                    }
                    catch (Exception ex)
                    {
                        AppLog.Error($"[会话 {SessionShortId}] ErrorReceived 处理异常", ex);
                    }
                }

                break;
            case MessageTypes.Bye:
                {
                    string reason = "remote_bye";
                    try
                    {
                        var bye = ProtocolJson.Deserialize<ByeMessage>(frame.Payload);
                        if (!string.IsNullOrEmpty(bye?.Reason))
                        {
                            reason = $"remote_bye:{bye!.Reason}";
                        }
                    }
                    catch (JsonException)
                    {
                        // 使用默认原因
                    }

                    AppLog.Info($"[会话 {SessionShortId}] 收到 BYE（{reason}），关闭会话");
                    _ = CloseAsync(reason, sendBye: false);
                    break;
                }
            default:
                AppLog.Debug($"[会话 {SessionShortId}] 忽略未知消息类型 0x{frame.Type:X2}（{frame.Payload.Length} 字节）");
                break;
        }
    }

    private void OnVideoFrame(Frame frame)
    {
        if (frame.Channel != Channels.Video)
        {
            AppLog.Debug($"[会话 {SessionShortId}] VIDEO_FRAME 通道非法: {frame.Channel}");
            return;
        }

        Interlocked.Increment(ref _rxVideoFrames);
        Interlocked.Add(ref _rxVideoBytes, frame.Payload.Length);
        try
        {
            VideoFrameReceived?.Invoke(this, frame);
        }
        catch (Exception ex)
        {
            LogEventError("VideoFrameReceived", ex);
        }
    }

    private void OnAudioFrame(Frame frame)
    {
        if (frame.Channel != Channels.Microphone)
        {
            AppLog.Debug($"[会话 {SessionShortId}] 忽略非 MICROPHONE 通道的 AUDIO_FRAME: {frame.Channel}");
            return;
        }

        Interlocked.Increment(ref _rxMicFrames);
        Interlocked.Add(ref _rxMicBytes, frame.Payload.Length);
        try
        {
            var payload = frame.Payload;
            if ((frame.Flags & FrameFlags.OpusAudio) != 0)
            {
                (int rate, int channels) = AudioFormatOf(GetChannelState(StreamChannel.Microphone));
                // 麦克风线上固定 1ch Opus，解码后重采样回本通道配置的 rate
                byte[]? decoded = _opusCodec.Decode(frame.Payload, rate, channels, 1);
                if (decoded == null) return;
                payload = decoded;
            }
            var pcmFrame = ReferenceEquals(payload, frame.Payload) ? frame : new Frame
            {
                Version = frame.Version,
                Type = frame.Type,
                Channel = frame.Channel,
                Flags = frame.Flags,
                Seq = frame.Seq,
                Timestamp = frame.Timestamp,
                Payload = payload,
            };
            MicrophoneFrameReceived?.Invoke(this, pcmFrame);
        }
        catch (Exception ex)
        {
            LogEventError("MicrophoneFrameReceived", ex);
        }
    }

    private void OnHeartbeatAck(byte[] payload)
    {
        if (payload.Length < 8)
        {
            return;
        }

        long sentMs = BinaryPrimitives.ReadInt64BigEndian(payload.AsSpan(0, 8));
        long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        double rtt = nowMs - sentMs;
        if (rtt >= 0 && rtt < 60_000)
        {
            lock (_metricsLock)
            {
                _rttMs = rtt;
                _metrics.RttMs = rtt;
            }
        }
    }

    private void LogEventError(string source, Exception ex)
    {
        long now = Environment.TickCount64;
        long last = Volatile.Read(ref _lastEventErrorLogTick);
        if (now - last < 1000 || Interlocked.CompareExchange(ref _lastEventErrorLogTick, now, last) != last)
        {
            return;
        }

        AppLog.Error($"[会话 {SessionShortId}] {source} 处理异常", ex);
    }

    // ------------------------------------------------------------------
    // 心跳 / 统计 / 看门狗
    // ------------------------------------------------------------------

    private async Task HeartbeatLoopAsync()
    {
        var ct = _cts.Token;
        try
        {
            while (!ct.IsCancellationRequested)
            {
                await Task.Delay(_options.HeartbeatInterval, ct).ConfigureAwait(false);
                if (_closeStarted != 0) break;
                var payload = new byte[8];
                BinaryPrimitives.WriteInt64BigEndian(payload, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
                EnqueueHeartbeat(MessageTypes.Heartbeat, payload);
            }
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception ex)
        {
            AppLog.Warn($"[会话 {SessionShortId}] 心跳循环异常: {ex.Message}");
        }
    }

    private async Task WatchdogLoopAsync()
    {
        var ct = _cts.Token;
        try
        {
            while (!ct.IsCancellationRequested)
            {
                await Task.Delay(500, ct).ConfigureAwait(false);
                long last = Volatile.Read(ref _lastReceiveTick);
                if (Environment.TickCount64 - last > _options.DeadTimeout.TotalMilliseconds)
                {
                    AppLog.Warn($"[会话 {SessionShortId}] 超过 {_options.DeadTimeout.TotalSeconds:0} 秒未收到对端任何帧，判定断线");
                    _ = CloseAsync("timeout", sendBye: false);
                    return;
                }
            }
        }
        catch (OperationCanceledException)
        {
        }
    }

    private double EstimateMediaQueueMs()
    {
        int fps = 30;
        lock (_stateLock)
        {
            fps = Math.Max(1, _slots[(int)StreamChannel.Video].Video?.Fps ?? 30);
        }

        int videoQueued = _videoQueue.Count;
        int audioQueued = _micQueue.Count + _speakerQueue.Count;
        return videoQueued * (1000.0 / fps) + audioQueued * 20.0;
    }

    private async Task StatsLoopAsync()
    {
        var ct = _cts.Token;
        var sw = Stopwatch.StartNew();
        long lastMs = 0;
        long prevVideoFrames = 0, prevVideoBytes = 0, prevMicFrames = 0, prevMicBytes = 0, prevTxAudioFrames = 0, prevTxAudioBytes = 0;
        try
        {
            while (!ct.IsCancellationRequested)
            {
                await Task.Delay(_options.StatsInterval, ct).ConfigureAwait(false);
                long nowMs = sw.ElapsedMilliseconds;
                double dt = Math.Max(0.001, (nowMs - lastMs) / 1000.0);
                lastMs = nowMs;

                long vf = Interlocked.Read(ref _rxVideoFrames);
                long vb = Interlocked.Read(ref _rxVideoBytes);
                long mf = Interlocked.Read(ref _rxMicFrames);
                long mb = Interlocked.Read(ref _rxMicBytes);
                long af = Interlocked.Read(ref _txAudioFrames);
                long ab = Interlocked.Read(ref _txAudioBytes);

                double rxFps = (vf - prevVideoFrames) / dt;
                double rxVideoKbps = (vb - prevVideoBytes) * 8.0 / 1000.0 / dt;
                double rxAudioKbps = (mb - prevMicBytes) * 8.0 / 1000.0 / dt;
                double txAudioKbps = (ab - prevTxAudioBytes) * 8.0 / 1000.0 / dt;
                prevVideoFrames = vf;
                prevVideoBytes = vb;
                prevMicFrames = mf;
                prevMicBytes = mb;
                prevTxAudioFrames = af;
                prevTxAudioBytes = ab;

                long droppedV = Interlocked.Read(ref _droppedVideo);
                long droppedA = Interlocked.Read(ref _droppedAudio);
                double queueMs = EstimateMediaQueueMs();

                double rtt;
                lock (_metricsLock)
                {
                    _metrics.RxFps = rxFps;
                    _metrics.RxVideoKbps = rxVideoKbps;
                    _metrics.RxAudioKbps = rxAudioKbps;
                    _metrics.TxAudioKbps = txAudioKbps;
                    _metrics.TotalVideoFrames = vf;
                    _metrics.TotalVideoBytes = vb;
                    _metrics.TotalMicFrames = mf;
                    _metrics.TotalMicBytes = mb;
                    _metrics.TotalTxAudioFrames = af;
                    _metrics.TotalTxAudioBytes = ab;
                    _metrics.DroppedVideo = droppedV;
                    _metrics.DroppedAudio = droppedA;
                    _metrics.MediaQueueMs = queueMs;
                    _metrics.QueueVideo = _videoQueue.Count;
                    _metrics.QueueMic = _micQueue.Count;
                    _metrics.QueueSpeaker = _speakerQueue.Count;
                    _metrics.QueueControl = _controlQueue.Count;
                    rtt = _rttMs;
                }

                if (_closeStarted == 0)
                {
                    var stats = new StatsMessage
                    {
                        Fps = 0,
                        VideoKbps = 0,
                        AudioKbps = Math.Round(txAudioKbps, 2),
                        DroppedVideo = droppedV,
                        DroppedAudio = droppedA,
                        RttMs = Math.Round(rtt, 2),
                        MediaQueueMs = Math.Round(queueMs, 1),
                    };
                    EnqueueControlFrame(MessageTypes.Stats, ProtocolJson.SerializeToUtf8Bytes(stats));
                }
            }
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception ex)
        {
            AppLog.Warn($"[会话 {SessionShortId}] 统计循环异常: {ex.Message}");
        }
    }

    /// <summary>获取当前指标快照（线程安全）。</summary>
    public SessionMetrics GetMetrics()
    {
        lock (_metricsLock)
        {
            var copy = _metrics.Clone();
            copy.QueueVideo = _videoQueue.Count;
            copy.QueueMic = _micQueue.Count;
            copy.QueueSpeaker = _speakerQueue.Count;
            copy.QueueControl = _controlQueue.Count;
            copy.RttMs = _rttMs;
            return copy;
        }
    }

    // ------------------------------------------------------------------
    // 关闭
    // ------------------------------------------------------------------

    /// <summary>
    /// 关闭会话（幂等）。sendBye=true 时先排队发送 BYE 并等待最多 500ms 落盘，再断开。
    /// 收到对端 BYE / 断线 / 协议错误时 sendBye=false。
    /// </summary>
    public async Task CloseAsync(string reason, bool sendBye = true, string? byeReason = null)
    {
        if (Interlocked.CompareExchange(ref _closeStarted, 1, 0) != 0)
        {
            await _closedTcs.Task.ConfigureAwait(false);
            return;
        }

        Volatile.Write(ref _closeReason, reason ?? string.Empty);
        if (Volatile.Read(ref _started) == 1)
        {
            AppLog.Info($"[会话 {SessionShortId}] 关闭: {reason}");
        }

        try
        {
            if (sendBye && Volatile.Read(ref _started) == 1)
            {
                EnqueueControlFrame(MessageTypes.Bye, ProtocolJson.SerializeToUtf8Bytes(new ByeMessage { Reason = byeReason ?? reason }));
                var sw = Stopwatch.StartNew();
                while (Volatile.Read(ref _pendingControl) > 0 && sw.ElapsedMilliseconds < 500)
                {
                    await Task.Delay(10).ConfigureAwait(false);
                }
            }
        }
        catch
        {
            // 忽略发送 BYE 失败
        }

        try
        {
            _cts.Cancel();
        }
        catch
        {
            // ignore
        }

        try
        {
            _client?.Client.Shutdown(SocketShutdown.Both);
        }
        catch
        {
            // ignore
        }

        try
        {
            _stream.Dispose();
        }
        catch
        {
            // ignore
        }

        try
        {
            _client?.Dispose();
        }
        catch
        {
            // ignore
        }

        try
        {
            Closed?.Invoke(this, Volatile.Read(ref _closeReason));
        }
        catch (Exception ex)
        {
            AppLog.Error($"[会话 {SessionShortId}] Closed 处理异常", ex);
        }

        _closedTcs.TrySetResult();
    }

    // ------------------------------------------------------------------
    // 拨号（Windows 作为 dialer，连接处于监听模式的手机）
    // ------------------------------------------------------------------

    /// <summary>
    /// 以拨号方身份连接 host:port，发送 HELLO（role=windows）并等待 HELLO_ACK。
    /// 成功返回已进入 ACTIVE 的 Session；失败抛 HandshakeException（Code 为协议 code / connect_failed / timeout）。
    /// </summary>
    public static async Task<Session> DialAsync(string host, int port, string? pin, ServerOptions options, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(options);
        if (string.IsNullOrWhiteSpace(host))
        {
            throw new HandshakeException("connect_failed", "主机地址为空");
        }

        var client = new TcpClient { NoDelay = true };
        using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        timeoutCts.CancelAfter(options.HandshakeTimeout);
        try
        {
            await client.ConnectAsync(host, port, timeoutCts.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            client.Dispose();
            throw new HandshakeException("timeout", $"连接 {host}:{port} 超时");
        }
        catch (Exception ex) when (ex is SocketException or IOException)
        {
            client.Dispose();
            throw new HandshakeException("connect_failed", $"无法连接 {host}:{port}: {ex.Message}");
        }

        NetworkStream stream;
        try
        {
            stream = client.GetStream();
        }
        catch (Exception ex)
        {
            client.Dispose();
            throw new HandshakeException("connect_failed", ex.Message);
        }

        string remote = $"{host}:{port}";
        var session = new Session(client, stream, isDialer: true, options, Guid.NewGuid().ToString(), DateTimeOffset.UtcNow, remote);

        HelloMessage hello = options.BuildHello(pin, role: "windows", model: "Windows PC", osVersion: Environment.OSVersion.VersionString);
        if (System.Net.IPAddress.TryParse(host, out var targetIp) &&
            (System.Net.IPAddress.IsLoopback(targetIp) ||
             (targetIp.GetAddressBytes()[0] == 192 && targetIp.GetAddressBytes()[1] == 168 && (targetIp.GetAddressBytes()[2] == 42 || targetIp.GetAddressBytes()[2] == 137))))
        {
            hello.Link = LinkKinds.Usb;
        }
        else
        {
            hello.Link = LinkKinds.Wifi;
        }
        try
        {
            await session.WriteHandshakeJsonAsync(MessageTypes.Hello, ProtocolJson.SerializeToUtf8Bytes(hello)).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            client.Dispose();
            throw new HandshakeException("connect_failed", $"发送 HELLO 失败: {ex.Message}");
        }

        try
        {
            while (true)
            {
                Frame? frame;
                try
                {
                    frame = await FrameCodec.ReadFrameAsync(stream, timeoutCts.Token).ConfigureAwait(false);
                }
                catch (ProtocolException pe)
                {
                    throw new HandshakeException(pe.Code, pe.Message);
                }
                catch (OperationCanceledException)
                {
                    throw new HandshakeException("timeout", "等待 HELLO_ACK 超时");
                }
                catch (EndOfStreamException ex)
                {
                    throw new HandshakeException("rejected", ex.Message);
                }

                if (frame == null)
                {
                    throw new HandshakeException("rejected", "对端关闭了连接");
                }

                if (frame.Type == MessageTypes.Error)
                {
                    var err = ProtocolJson.TryDeserialize<ErrorMessage>(frame.Payload, out ErrorMessage? parsed) ? parsed : null;
                    throw new HandshakeException(err?.Code ?? "rejected", err?.Message ?? "对端返回 ERROR");
                }

                if (frame.Type != MessageTypes.HelloAck)
                {
                    continue;
                }

                HelloAckMessage? ack;
                try
                {
                    ack = ProtocolJson.Deserialize<HelloAckMessage>(frame.Payload);
                }
                catch (JsonException)
                {
                    ack = null;
                }

                if (ack == null)
                {
                    throw new HandshakeException("rejected", "HELLO_ACK 负载无效");
                }

                if (ack.Protocol != ProtocolConstants.ProtocolVersion)
                {
                    throw new HandshakeException("version_unsupported", $"协议版本不支持: {ack.Protocol}");
                }

                if (!ack.Ok)
                {
                    throw new HandshakeException(ack.Code ?? "rejected", ack.Message ?? "对端拒绝了连接");
                }

                session.ApplyRemoteAck(ack, host);
                session.Run();
                return session;
            }
        }
        catch (HandshakeException)
        {
            try
            {
                await session.CloseAsync("handshake_failed", sendBye: false).ConfigureAwait(false);
            }
            catch
            {
                // ignore
            }

            throw;
        }
        catch (Exception ex)
        {
            try
            {
                await session.CloseAsync("handshake_failed", sendBye: false).ConfigureAwait(false);
            }
            catch
            {
                // ignore
            }

            throw new HandshakeException("connect_failed", ex.Message);
        }
    }
}

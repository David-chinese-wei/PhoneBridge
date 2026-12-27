using System.Diagnostics;
using System.Text.Json;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;

namespace PhoneBridge.Core.Session;

/// <summary>一条通道的链路分配策略：允许多链路并行，Quota 表示该通道可占用的带宽权重（0..100）。</summary>
public sealed class ChannelRoute
{
    /// <summary>允许使用的链路集合（wifi / usb / bt）；空集合表示自动使用全部在线链路。</summary>
    public List<string> Links { get; set; } = new();

    /// <summary>该通道的带宽权重（0..100）。相机可调高以占用更多链路额度。</summary>
    public int Quota { get; set; } = 100;

    public ChannelRoute Clone() => new()
    {
        Links = new List<string>(Links),
        Quota = Quota,
    };
}

/// <summary>多链路分流计划（由手机端通过 CONTROL link_plan 下发，也可在 PC 端本地设置）。</summary>
public sealed class LinkPlan
{
    public bool AudioPriority { get; set; } = true;

    /// <summary>video / microphone / speaker → 路由策略。</summary>
    public Dictionary<string, ChannelRoute> Routes { get; set; } = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>每条链路的带宽上限（Mbps），用于估算链路压力。</summary>
    public Dictionary<string, double> LinkMbps { get; set; } = new(StringComparer.OrdinalIgnoreCase);

    public static LinkPlan Default()
    {
        var plan = new LinkPlan { AudioPriority = true };
        foreach (string ch in new[] { "video", "microphone", "speaker" })
        {
            plan.Routes[ch] = new ChannelRoute { Quota = ch == "video" ? 85 : 15 };
        }

        foreach (string link in LinkKinds.All)
        {
            plan.LinkMbps[link] = LinkKinds.ReferenceMbps(link);
        }

        return plan;
    }

    public LinkPlan Clone()
    {
        var copy = new LinkPlan { AudioPriority = AudioPriority };
        foreach (var kv in Routes) copy.Routes[kv.Key] = kv.Value.Clone();
        foreach (var kv in LinkMbps) copy.LinkMbps[kv.Key] = kv.Value;
        return copy;
    }

    public static LinkPlan FromJson(JsonElement? element)
    {
        LinkPlan plan = Default();
        if (element == null || element.Value.ValueKind != JsonValueKind.Object) return plan;
        JsonElement root = element.Value;

        if (root.TryGetProperty("audio_priority", out JsonElement ap) && (ap.ValueKind == JsonValueKind.True || ap.ValueKind == JsonValueKind.False))
        {
            plan.AudioPriority = ap.GetBoolean();
        }

        if (root.TryGetProperty("routes", out JsonElement routes) && routes.ValueKind == JsonValueKind.Object)
        {
            foreach (JsonProperty prop in routes.EnumerateObject())
            {
                string ch = prop.Name.ToLowerInvariant();
                if (ch is not ("video" or "microphone" or "speaker")) continue;
                var route = new ChannelRoute();
                if (prop.Value.TryGetProperty("links", out JsonElement links) && links.ValueKind == JsonValueKind.Array)
                {
                    foreach (JsonElement item in links.EnumerateArray())
                    {
                        if (item.ValueKind != JsonValueKind.String) continue;
                        string link = LinkKinds.Normalize(item.GetString());
                        if (!route.Links.Contains(link, StringComparer.OrdinalIgnoreCase)) route.Links.Add(link);
                    }
                }

                if (prop.Value.TryGetProperty("quota", out JsonElement quota) && quota.TryGetDouble(out double q))
                {
                    route.Quota = (int)Math.Clamp(Math.Round(q), 0, 100);
                }

                plan.Routes[ch] = route;
            }
        }

        if (root.TryGetProperty("link_mbps", out JsonElement mbps) && mbps.ValueKind == JsonValueKind.Object)
        {
            foreach (JsonProperty prop in mbps.EnumerateObject())
            {
                string link = LinkKinds.Normalize(prop.Name);
                if (prop.Value.TryGetDouble(out double v) && v > 0)
                {
                    plan.LinkMbps[link] = Math.Clamp(v, 0.1, 1000);
                }
            }
        }

        return plan;
    }

    public string ToJson() => System.Text.Json.JsonSerializer.Serialize(new
    {
        audio_priority = AudioPriority,
        routes = Routes.ToDictionary(kv => kv.Key, kv => new { links = kv.Value.Links, quota = kv.Value.Quota }),
        link_mbps = LinkMbps,
    });
}

/// <summary>单条链路实时快照。</summary>
public sealed class LinkSnapshot
{
    public string Link { get; init; } = string.Empty;
    public string DisplayName { get; init; } = string.Empty;
    public string RemoteEndPoint { get; init; } = string.Empty;
    public bool Active { get; init; }
    public double TxKbps { get; init; }
    public double MaxMbps { get; init; }
    public long TotalBytes { get; init; }
    public int PendingControl { get; init; }
    public int PendingAudio { get; init; }
    public int PendingVideo { get; init; }
    public long DroppedVideo { get; init; }
    public long DroppedAudio { get; init; }
    public double RttMs { get; init; }
}

/// <summary>通道分流统计快照。</summary>
public sealed class ChannelSnapshot
{
    public string Channel { get; init; } = string.Empty;
    public string[] AllowedLinks { get; init; } = Array.Empty<string>();
    public int Quota { get; init; }
    public long SentFrames { get; init; }
    public long SentBytes { get; init; }
    public long Dropped { get; init; }
    public string[] UsedLinks { get; init; } = Array.Empty<string>();
}

/// <summary>
/// 多链路并行调度器：把 3 个业务通道（video / microphone / speaker）动态分配到任意在线链路
/// （wifi / usb / bt），不是一一对应。相机可同时占用多条链路额度；过载时严格优先保障音频。
/// </summary>
public sealed class ChannelScheduler
{
    private const int ControlQueueCapacity = 64;
    private const int AudioQueueCapacity = 8;
    private const int VideoQueueCapacity = 4;

    private readonly struct PendingFrame
    {
        public byte Type { get; init; }
        public byte Channel { get; init; }
        public byte Flags { get; init; }
        public long Timestamp { get; init; }
        public byte[] Payload { get; init; }
    }

    private sealed class LinkState
    {
        public required Session Session { get; init; }
        public required string Link { get; init; }
        public BoundedQueue<PendingFrame> Control { get; } = new(ControlQueueCapacity);
        public BoundedQueue<PendingFrame> Audio { get; } = new(AudioQueueCapacity);
        public BoundedQueue<PendingFrame> Video { get; } = new(VideoQueueCapacity);
        public long TotalBytes;
        public long DroppedVideo;
        public long DroppedAudio;
        public long WindowBytes;
        public long WindowStart = Environment.TickCount64;
        public double TxKbps;
        public Task? Pump;
    }

    private readonly object _gate = new();
    private readonly Dictionary<string, LinkState> _links = new(StringComparer.OrdinalIgnoreCase);
    private LinkPlan _plan = LinkPlan.Default();
    private readonly Dictionary<string, long[]> _channelStats = new(StringComparer.OrdinalIgnoreCase)
    {
        ["video"] = new long[3],       // frames, bytes, dropped
        ["microphone"] = new long[3],
        ["speaker"] = new long[3],
    };
    private readonly Dictionary<string, HashSet<string>> _channelUsedLinks = new(StringComparer.OrdinalIgnoreCase)
    {
        ["video"] = new(StringComparer.OrdinalIgnoreCase),
        ["microphone"] = new(StringComparer.OrdinalIgnoreCase),
        ["speaker"] = new(StringComparer.OrdinalIgnoreCase),
    };
    // 音频（麦克风/扬声器）粘性链路：同一通道的音频帧固定走同一条链路，
    // 否则不同 TCP 连接之间会乱序到达 → 手机扬声器声音断断续续/卡顿。
    private readonly Dictionary<string, string> _audioSticky = new(StringComparer.OrdinalIgnoreCase);

    public LinkPlan Plan
    {
        get { lock (_gate) return _plan.Clone(); }
    }

    public void ApplyPlan(LinkPlan plan)
    {
        lock (_gate)
        {
            _plan = plan?.Clone() ?? LinkPlan.Default();
        }
    }

    public void ApplyPlan(ControlMessage control)
    {
        if (control == null || control.Extra == null || control.Extra.Count == 0) return;
        if (control.Extra.TryGetValue("routes", out JsonElement routes) && routes.ValueKind == JsonValueKind.Object)
        {
            var json = JsonSerializer.Serialize(new
            {
                audio_priority = control.Extra.TryGetValue("audio_priority", out JsonElement ap) ? ap : (object?)null,
                routes,
                link_mbps = control.Extra.TryGetValue("link_mbps", out JsonElement mbps) ? mbps : (object?)null,
            });
            ApplyPlanJson(json);
        }
    }

    public void ApplyPlanJson(string json)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            ApplyPlan(LinkPlan.FromJson(doc.RootElement));
        }
        catch (Exception ex)
        {
            AppLog.Warn($"link_plan 解析失败: {ex.Message}");
        }
    }

    public void Register(Session session)
    {
        if (session == null || session.IsClosed) return;
        LinkState? state = null;
        lock (_gate)
        {
            if (_links.ContainsKey(session.Link)) return;
            state = new LinkState { Session = session, Link = session.Link };
            _links[session.Link] = state;
        }

        session.Closed += OnSessionClosed;
        state.Pump = Task.Run(() => PumpLoopAsync(state));
        AppLog.Info($"链路调度器接入 {state.Link}: {session.RemoteEndPoint}");
    }

    public void Unregister(Session session)
    {
        if (session == null) return;
        LinkState? state;
        lock (_gate)
        {
            if (!_links.TryGetValue(session.Link, out state) || !ReferenceEquals(state.Session, session)) return;
            _links.Remove(session.Link);
        }

        session.Closed -= OnSessionClosed;
        AppLog.Info($"链路调度器移除 {session.Link}");
    }

    private void OnSessionClosed(Session session, string reason) => Unregister(session);

    public void Clear()
    {
        LinkState[] all;
        lock (_gate)
        {
            all = _links.Values.ToArray();
            _links.Clear();
        }

        foreach (var s in all) s.Session.Closed -= OnSessionClosed;
    }

    public bool SendControl(ControlMessage message)
    {
        if (message == null) return false;
        return Enqueue("control", MessageTypes.Control, Channels.Control, FrameFlags.Json, 0,
            ProtocolJson.SerializeToUtf8Bytes(message));
    }

    public bool SendControlJson(string json)
    {
        if (string.IsNullOrEmpty(json)) return false;
        return Enqueue("control", MessageTypes.Control, Channels.Control, FrameFlags.Json, 0,
            System.Text.Encoding.UTF8.GetBytes(json));
    }

    public bool SendVideoFrame(byte[] jpeg, long timestampUs, byte flags = FrameFlags.Keyframe)
    {
        if (jpeg == null || jpeg.Length == 0) return false;
        return Enqueue("video", MessageTypes.VideoFrame, Channels.Video, flags, timestampUs, jpeg);
    }

    public bool SendAudioFrame(StreamChannel channel, byte[] pcm, long timestampUs)
    {
        if (pcm == null || pcm.Length == 0) return false;
        string ch = channel == StreamChannel.Speaker ? "speaker" : "microphone";
        byte wire = channel == StreamChannel.Speaker ? Channels.Speaker : Channels.Microphone;
        return Enqueue(ch, MessageTypes.AudioFrame, wire, FrameFlags.None, timestampUs, pcm);
    }

    private bool Enqueue(string channel, byte type, byte wireChannel, byte flags, long timestampUs, byte[] payload)
    {
        LinkState? target;
        bool dropped = false;
        lock (_gate)
        {
            target = PickLinkLocked(channel);
            if (target == null) return false;

            var item = new PendingFrame
            {
                Type = type,
                Channel = wireChannel,
                Flags = flags,
                Timestamp = timestampUs,
                Payload = payload,
            };

            BoundedQueue<PendingFrame> q = channel == "control" ? target.Control
                : channel == "video" ? target.Video : target.Audio;
            if (q.Enqueue(item, out _))
            {
                dropped = true;
                if (channel == "video") target.DroppedVideo++;
                else target.DroppedAudio++;
            }

            if (_channelStats.TryGetValue(channel, out long[]? stats))
            {
                stats[2] += dropped ? 1 : 0;
            }
            else if (dropped)
            {
                // 控制帧丢包不统计到业务通道
            }

            if (!dropped && _channelUsedLinks.TryGetValue(channel, out HashSet<string>? used))
            {
                used.Add(target.Link);
            }
        }

        return true;
    }

    /// <summary>
    /// 按策略与链路实时压力选路：控制帧走最空闲链路；音频优先低延迟/最少排队链路；
    /// 视频按各允许链路的可用带宽权重与积压程度综合评分，从而把多条链路的额度都吃满。
    /// </summary>
    private LinkState? PickLinkLocked(string channel)
    {
        if (_links.Count == 0) return null;

        bool audio = channel == "microphone" || channel == "speaker";
        bool control = channel == "control";
        ChannelRoute? route = control ? null : (_plan.Routes.TryGetValue(channel, out ChannelRoute? r) ? r : null);
        HashSet<string>? allowed = route != null && route.Links.Count > 0
            ? new HashSet<string>(route.Links, StringComparer.OrdinalIgnoreCase)
            : null;
        double quota = control ? 100 : (route?.Quota ?? 100);

        if (audio && _audioSticky.TryGetValue(channel, out string? stickyLink))
        {
            foreach (LinkState state in _links.Values)
            {
                if (state.Session.IsClosed) continue;
                if (!string.Equals(state.Link, stickyLink, StringComparison.OrdinalIgnoreCase)) continue;
                if (allowed != null && !allowed.Contains(state.Link)) continue;
                return state;
            }
        }

        LinkState? best = null;
        double bestScore = double.MaxValue;
        foreach (var state in _links.Values)
        {
            if (state.Session.IsClosed) continue;
            if (allowed != null && !allowed.Contains(state.Link)) continue;

            double mbps = _plan.LinkMbps.TryGetValue(state.Link, out double m) ? m : LinkKinds.ReferenceMbps(state.Link);
            int pending = state.Control.Count + state.Audio.Count * 2 + state.Video.Count;
            int pendingBytes = state.Video.Count * 100000 + state.Audio.Count * 1800;
            double load = pendingBytes / Math.Max(1.0, mbps * 125000.0); // 队列字节 / 单帧时间窗容量
            double score = control
                ? pending * 0.1 + state.TxKbps / 1000.0
                : audio
                    ? pending * 2.0 + state.TxKbps / 1000.0 + (state.Link == LinkKinds.Bt ? 0.6 : 0)
                    : (load * 10.0 + pending * 0.35) / Math.Max(0.05, quota / 100.0);

            // 轻微偏好已有实际数据的链路，避免音频在多条链路间来回抖动
            if (audio && _channelUsedLinks.TryGetValue(channel, out HashSet<string>? used) && used.Contains(state.Link))
            {
                score *= 0.85;
            }

            if (score < bestScore)
            {
                bestScore = score;
                best = state;
            }
        }

        if (audio && best != null) _audioSticky[channel] = best.Link;
        return best;
    }

    private async Task PumpLoopAsync(LinkState state)
    {
        Session session = state.Session;
        try
        {
            while (!session.IsClosed)
            {
                PendingFrame frame;
                // 严格优先级：控制 > 音频 > 视频；音频优先开启时音频非空就不发视频。
                // 每个链路只有一个 Pump 消费自身队列，因此无需额外加锁即可直接 DequeueAsync。
                if (state.Control.Count > 0)
                {
                    frame = await state.Control.DequeueAsync(session.Token).ConfigureAwait(false);
                }
                else if (state.Audio.Count > 0)
                {
                    frame = await state.Audio.DequeueAsync(session.Token).ConfigureAwait(false);
                }
                else if (state.Video.Count > 0)
                {
                    bool audioPriority;
                    lock (_gate) audioPriority = _plan.AudioPriority;
                    if (audioPriority && state.Audio.Count > 0)
                    {
                        await Task.Delay(1, session.Token).ConfigureAwait(false);
                        continue;
                    }

                    frame = await state.Video.DequeueAsync(session.Token).ConfigureAwait(false);
                }
                else
                {
                    await Task.Delay(5, session.Token).ConfigureAwait(false);
                    continue;
                }

                bool ok = WriteFrame(session, frame);
                if (!ok)
                {
                    await Task.Delay(10, session.Token).ConfigureAwait(false);
                    continue;
                }

                int bytes = 24 + frame.Payload.Length;
                Interlocked.Add(ref state.TotalBytes, bytes);
                Interlocked.Add(ref state.WindowBytes, bytes);
                long now = Environment.TickCount64;
                long dt = now - state.WindowStart;
                if (dt >= 500)
                {
                    state.TxKbps = state.WindowBytes * 8.0 / 1000.0 / (dt / 1000.0);
                    state.WindowBytes = 0;
                    state.WindowStart = now;
                }

                string ch = frame.Channel switch
                {
                    Channels.Video => "video",
                    Channels.Microphone => "microphone",
                    Channels.Speaker => "speaker",
                    _ => "control",
                };
                if (_channelStats.TryGetValue(ch, out long[]? stats) && stats != null)
                {
                    Interlocked.Increment(ref stats[0]);
                    Interlocked.Add(ref stats[1], bytes);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // 会话关闭
        }
        catch (Exception ex)
        {
            AppLog.Warn($"链路 {state.Link} 发送泵异常: {ex.Message}");
        }
    }

    private static bool WriteFrame(Session session, PendingFrame frame)
    {
        try
        {
            if (frame.Type == MessageTypes.VideoFrame) return session.SendVideoFrame(frame.Payload, frame.Timestamp);
            if (frame.Type == MessageTypes.AudioFrame)
            {
                StreamChannel ch = frame.Channel == Channels.Speaker ? StreamChannel.Speaker : StreamChannel.Microphone;
                return session.SendAudioFrame(ch, frame.Payload, frame.Timestamp);
            }

            return session.SendRawControlFrame(frame.Type, frame.Payload);
        }
        catch
        {
            return false;
        }
    }

    public IReadOnlyList<LinkSnapshot> GetLinkSnapshots()
    {
        lock (_gate)
        {
            return _links.Values.Select(s => new LinkSnapshot
            {
                Link = s.Link,
                DisplayName = LinkKinds.DisplayName(s.Link),
                RemoteEndPoint = s.Session.RemoteEndPoint,
                Active = !s.Session.IsClosed,
                TxKbps = Math.Round(s.TxKbps, 1),
                MaxMbps = _plan.LinkMbps.TryGetValue(s.Link, out double m) ? m : LinkKinds.ReferenceMbps(s.Link),
                TotalBytes = Interlocked.Read(ref s.TotalBytes),
                PendingControl = s.Control.Count,
                PendingAudio = s.Audio.Count,
                PendingVideo = s.Video.Count,
                DroppedVideo = Interlocked.Read(ref s.DroppedVideo),
                DroppedAudio = Interlocked.Read(ref s.DroppedAudio),
                RttMs = Math.Round(s.Session.RttMs, 1),
            }).ToArray();
        }
    }

    public IReadOnlyList<ChannelSnapshot> GetChannelSnapshots()
    {
        lock (_gate)
        {
            return new[] { "video", "microphone", "speaker" }.Select(ch =>
            {
                ChannelRoute? route = _plan.Routes.TryGetValue(ch, out ChannelRoute? r) ? r : null;
                long[] stats = _channelStats[ch];
                return new ChannelSnapshot
                {
                    Channel = ch,
                    AllowedLinks = route == null || route.Links.Count == 0
                        ? LinkKinds.All.ToArray()
                        : route.Links.Where(l => _links.ContainsKey(l)).ToArray(),
                    Quota = route?.Quota ?? 100,
                    SentFrames = Interlocked.Read(ref stats[0]),
                    SentBytes = Interlocked.Read(ref stats[1]),
                    Dropped = Interlocked.Read(ref stats[2]),
                    UsedLinks = _channelUsedLinks[ch].Where(l => _links.ContainsKey(l)).ToArray(),
                };
            }).ToArray();
        }
    }
}

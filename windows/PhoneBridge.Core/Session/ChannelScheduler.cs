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

    public string ToJson() => JsonSerializer.Serialize(new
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
/// 多链路并行调度器：负责“选路”，选中后直接投递到目标 Session 的一级有界优先级队列。
/// 不在调度器内再建二级发送队列/发送线程——避免二次排队、二次丢最旧和跨队列优先级失效。
/// 音频（麦克风/扬声器）采用带拥塞逃逸的粘性链路，避免跨 TCP 乱序；过载时严格优先音频。
/// </summary>
public sealed class ChannelScheduler
{
    private sealed class LinkState
    {
        public required Session Session { get; init; }
        public required string Link { get; init; }
        public long DroppedVideo;
        public long DroppedAudio;
        public long LastSampleBytes;
        public long LastSampleTick = Environment.TickCount64;
        public double TxKbps;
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
    // 音频粘性链路：保证同一通道连续帧走同一物理链路（TCP 内有序）；仅在该链路拥塞/高 RTT 时允许逃逸切换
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
            foreach (string ch in _audioSticky.Keys.ToArray())
            {
                if (_plan.Routes.TryGetValue(ch, out ChannelRoute? r) && r.Links.Count > 0 &&
                    !r.Links.Contains(_audioSticky[ch], StringComparer.OrdinalIgnoreCase))
                {
                    _audioSticky.Remove(ch);
                }
            }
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
        lock (_gate)
        {
            // 同一物理链路只允许一个会话；同会话重复注册幂等忽略，不同会话替换（以服务端同链路替换策略为准）
            if (_links.TryGetValue(session.Link, out LinkState? existing) && !existing.Session.IsClosed
                && !ReferenceEquals(existing.Session, session))
            {
                existing.Session.Closed -= OnSessionClosed;
            }
            _links[session.Link] = new LinkState { Session = session, Link = session.Link };
            session.Closed -= OnSessionClosed;
            session.Closed += OnSessionClosed;
        }
        AppLog.Info($"链路调度器接入 {session.Link}: {session.RemoteEndPoint}");
    }

    public void Unregister(Session session)
    {
        if (session == null) return;
        bool removed = false;
        lock (_gate)
        {
            if (_links.TryGetValue(session.Link, out LinkState? state) && ReferenceEquals(state.Session, session))
            {
                _links.Remove(session.Link);
                removed = true;
            }
        }

        if (removed)
        {
            session.Closed -= OnSessionClosed;
            AppLog.Info($"链路调度器移除 {session.Link}");
        }
    }

    private void OnSessionClosed(Session session, string reason) => Unregister(session);

    public void Clear()
    {
        List<Session> sessions;
        lock (_gate)
        {
            sessions = _links.Values.Select(s => s.Session).Distinct().ToList();
            _links.Clear();
        }

        foreach (Session s in sessions) s.Closed -= OnSessionClosed;
    }

    public bool SendControl(ControlMessage message)
    {
        if (message == null) return false;
        Session? s = PickSession("control");
        return s != null && s.SendControl(message);
    }

    public bool SendControlJson(string json)
    {
        if (string.IsNullOrEmpty(json)) return false;
        Session? s = PickSession("control");
        return s != null && s.SendRawControlFrame(MessageTypes.Control, System.Text.Encoding.UTF8.GetBytes(json));
    }

    public bool SendVideoFrame(byte[] jpeg, long timestampUs, byte flags = FrameFlags.Keyframe)
    {
        if (jpeg == null || jpeg.Length == 0) return false;
        Session? s = PickSession("video");
        if (s == null) return false;
        bool ok = s.SendVideoFrame(jpeg, timestampUs, flags);
        RecordEnqueue("video", LinkKindsOf(s), ok, jpeg.Length);
        if (!ok)
        {
            lock (_gate)
            {
                if (_links.TryGetValue(LinkKindsOf(s), out LinkState? st)) st.DroppedVideo++;
            }
        }
        return ok;
    }

    public bool SendAudioFrame(StreamChannel channel, byte[] pcm, long timestampUs)
    {
        if (pcm == null || pcm.Length == 0) return false;
        string ch = channel == StreamChannel.Speaker ? "speaker" : "microphone";
        Session? s = PickSession(ch);
        if (s == null) return false;
        bool ok = s.SendAudioFrame(channel, pcm, timestampUs);
        RecordEnqueue(ch, LinkKindsOf(s), ok, pcm.Length);
        if (!ok)
        {
            lock (_gate)
            {
                if (_links.TryGetValue(LinkKindsOf(s), out LinkState? st)) st.DroppedAudio++;
            }
        }
        return ok;
    }

    private static string LinkKindsOf(Session s) => s.Link;

    private void RecordEnqueue(string channel, string link, bool ok, int bytes)
    {
        lock (_gate)
        {
            if (_channelStats.TryGetValue(channel, out long[]? stats))
            {
                if (ok)
                {
                    stats[0]++;
                    stats[1] += bytes;
                    if (_channelUsedLinks.TryGetValue(channel, out HashSet<string>? used)) used.Add(link);
                }
                else
                {
                    stats[2]++;
                }
            }
        }
    }

    private Session? PickSession(string channel)
    {
        lock (_gate)
        {
            LinkState? st = PickLinkLocked(channel);
            return st?.Session;
        }
    }

    /// <summary>
    /// 选路算法：结合链路物理带宽、当前真实待发包数、RTT 评分。
    /// 音频使用粘性链路保证有序，但粘性链路拥塞（音频积压 ≥ 8 块）或高 RTT（&gt; 450ms）时允许逃逸切换。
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

        // 链路优先级：USB 在线时只用 USB；没有 USB 才轮到 Wi-Fi / 蓝牙（同级次优先）。
        bool usbActiveAllowed = false;
        foreach (LinkState usbState in _links.Values)
        {
            if (usbState.Session.IsClosed) continue;
            if (!string.Equals(usbState.Link, LinkKinds.Usb, StringComparison.OrdinalIgnoreCase)) continue;
            if (allowed != null && !allowed.Contains(usbState.Link)) continue;
            usbActiveAllowed = true;
            break;
        }

        if (audio && _audioSticky.TryGetValue(channel, out string? stickyLink)
            && (!usbActiveAllowed || string.Equals(stickyLink, LinkKinds.Usb, StringComparison.OrdinalIgnoreCase)))
        {
            foreach (LinkState state in _links.Values)
            {
                if (state.Session.IsClosed || !string.Equals(state.Link, stickyLink, StringComparison.OrdinalIgnoreCase)) continue;
                if (allowed != null && !allowed.Contains(state.Link)) break;

                bool congested = state.Session.PendingAudioCount >= 8 || state.Session.RttMs > 450;
                if (!congested) return state;
                break; // 拥塞逃逸：跳出 sticky，走下面的重新评分
            }
        }

        // 视频未显式配置链路列表时，若存在其它非蓝牙链路则避开 1.2Mbps 蓝牙（防止视频挤死同链路音频）
        bool avoidBt = channel == "video" && (allowed == null || !allowed.Contains(LinkKinds.Bt))
            && _links.Values.Any(l => !l.Session.IsClosed && l.Link != LinkKinds.Bt);

        LinkState? best = PickScoredLocked(channel, allowed, avoidBt, audio, control, quota, usbActiveAllowed);
        if (best == null && allowed != null)
        {
            // 分流白名单兜底：指定链路全部不在线时，回退到任意在线链路，绝不静默丢光所有数据
            best = PickScoredLocked(channel, null, false, audio, control, quota);
        }

        if (audio && best != null)
        {
            string? prev = _audioSticky.TryGetValue(channel, out string? old) ? old : null;
            _audioSticky[channel] = best.Link;
            if (prev != null && !string.Equals(prev, best.Link, StringComparison.OrdinalIgnoreCase))
            {
                AppLog.Info($"音频通道 {channel} 拥塞/重选切换链路: {prev} → {best.Link}");
            }
        }
        return best;
    }

    private LinkState? PickScoredLocked(string channel, HashSet<string>? allowed, bool avoidBt, bool audio, bool control, double quota, bool usbOnly = false)
    {
        LinkState? best = null;
        double bestScore = double.MaxValue;
        foreach (var state in _links.Values)
        {
            if (state.Session.IsClosed) continue;
            if (allowed != null && !allowed.Contains(state.Link)) continue;
            if (usbOnly && state.Link != LinkKinds.Usb) continue;
            if (avoidBt && state.Link == LinkKinds.Bt) continue;

            double mbps = _plan.LinkMbps.TryGetValue(state.Link, out double m) ? m : LinkKinds.ReferenceMbps(state.Link);
            int pendingAudio = state.Session.PendingAudioCount;
            int pendingVideo = state.Session.PendingVideoCount;
            int pendingControl = state.Session.PendingControlCount;
            double rtt = state.Session.RttMs;
            double load = (pendingVideo * 100000.0 + pendingAudio * 2400.0) / Math.Max(1.0, mbps * 125000.0);

            double score;
            if (control)
            {
                score = (pendingControl + pendingAudio) * 0.1 + pendingVideo * 0.05 + state.TxKbps / 1000.0 + 30.0 / Math.Max(1.0, mbps);
            }
            else if (audio)
            {
                score = pendingAudio * 2.0 + pendingVideo * 0.6 + Math.Min(25.0, rtt / 20.0) + 30.0 / Math.Max(1.0, mbps);
                if (_channelUsedLinks.TryGetValue(channel, out HashSet<string>? used) && used.Contains(state.Link))
                {
                    score *= 0.9; // 同链路轻微偏好，减少无谓切换
                }
            }
            else
            {
                score = (load * 10.0 + pendingVideo * 0.35) / Math.Max(0.05, quota / 100.0)
                    + 600.0 / Math.Max(1.0, mbps) + rtt * 0.02;
            }

            if (score < bestScore)
            {
                bestScore = score;
                best = state;
            }
        }
        return best;
    }

    public IReadOnlyList<LinkSnapshot> GetLinkSnapshots()
    {
        long now = Environment.TickCount64;
        lock (_gate)
        {
            return _links.Values.Select(s =>
            {
                long totalSent = s.Session.TotalBytesSent;
                long dt = now - s.LastSampleTick;
                if (dt >= 100)
                {
                    double instantKbps = Math.Max(0, totalSent - s.LastSampleBytes) * 8.0 / 1000.0 / (dt / 1000.0);
                    s.TxKbps = s.TxKbps <= 0 ? instantKbps : s.TxKbps * 0.4 + instantKbps * 0.6;
                    s.LastSampleBytes = totalSent;
                    s.LastSampleTick = now;
                }

                return new LinkSnapshot
                {
                    Link = s.Link,
                    DisplayName = LinkKinds.DisplayName(s.Link),
                    RemoteEndPoint = s.Session.RemoteEndPoint,
                    Active = !s.Session.IsClosed,
                    TxKbps = Math.Round(s.TxKbps, 1),
                    MaxMbps = _plan.LinkMbps.TryGetValue(s.Link, out double m) ? m : LinkKinds.ReferenceMbps(s.Link),
                    TotalBytes = totalSent,
                    PendingControl = s.Session.PendingControlCount,
                    PendingAudio = s.Session.PendingAudioCount,
                    PendingVideo = s.Session.PendingVideoCount,
                    DroppedVideo = Interlocked.Read(ref s.DroppedVideo),
                    DroppedAudio = Interlocked.Read(ref s.DroppedAudio),
                    RttMs = Math.Round(s.Session.RttMs, 1),
                };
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

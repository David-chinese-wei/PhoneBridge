package com.dianxing.phonebridge.net;

import com.dianxing.phonebridge.protocol.Frame;
import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.protocol.Protocol;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 手机端多链路通道调度器：把视频/麦克风/控制帧按策略分发到任意在线链路（wifi / usb / bt），
 * 与 PC 端 ChannelScheduler 对称。相机可同时占用多条链路额度；过载时优先保障麦克风与扬声器。
 */
public class ChannelScheduler {
    public static final String LINK_WIFI = "wifi";
    public static final String LINK_USB = "usb";
    public static final String LINK_BT = "bt";
    public static final String[] ALL_LINKS = { LINK_WIFI, LINK_USB, LINK_BT };

    public static final String CH_VIDEO = "video";
    public static final String CH_MIC = "microphone";
    public static final String CH_SPEAKER = "speaker";

    public static class LinkSnapshot {
        public String link;
        public boolean active;
        public int state = -1; // BridgeConnection.STATE_*，供 UI 精确区分在线/连接中/监听/空闲
        public double txKbps;
        public double maxMbps;
        public long totalBytes;
        public long droppedVideo;
        public long droppedAudio;
        public double rttMs;
    }

    public static class ChannelSnapshot {
        public String channel;
        public List<String> allowedLinks = new ArrayList<String>();
        public List<String> usedLinks = new ArrayList<String>();
        public int quota;
        public long sentFrames;
        public long sentBytes;
        public long dropped;
    }

    private static class LinkState {
        BridgeConnection conn;
        String link;
        long totalBytes;
        long windowBytes;
        long windowStartMs = System.currentTimeMillis();
        double txKbps;
        long droppedVideo;
        long droppedAudio;
        boolean latencyDropping; // 每条链路独立的 RTT 滞回状态，避免蓝牙高 RTT 污染 WiFi/USB 视频
    }

    private static class ChannelState {
        Set<String> allowed = new HashSet<String>();
        Set<String> used = new HashSet<String>();
        int quota = 100;
        long sentFrames;
        long sentBytes;
        long dropped;
    }

    private final Object lock = new Object();
    private final Map<String, LinkState> links = new LinkedHashMap<String, LinkState>();
    private final Map<String, ChannelState> channels = new HashMap<String, ChannelState>();
    private boolean audioPriority = true;
    // 延迟保护：按链路独立滞回（见 LinkState.latencyDropping）
    // 音频（麦克风/扬声器）粘性链路：同一通道音频帧必须走同一条链路，否则跨 TCP 连接会乱序 → 声音卡顿。
    private final Map<String, String> audioSticky = new HashMap<String, String>();

    public ChannelScheduler() {
        channels.put(CH_VIDEO, new ChannelState());
        channels.put(CH_MIC, new ChannelState());
        channels.put(CH_SPEAKER, new ChannelState());
        channels.get(CH_VIDEO).quota = 85;
        channels.get(CH_MIC).quota = 15;
        channels.get(CH_SPEAKER).quota = 15;
    }

    public static double referenceMbps(String link) {
        if (LINK_USB.equals(link)) return 200.0;
        if (LINK_BT.equals(link)) return 2.0;
        return 80.0;
    }

    /** H.264 切换视频输出链路时请求编码器立即产出关键帧（IDR），防止跨链路参考帧断裂花屏。 */
    public interface VideoRouteListener {
        void onVideoRouteChanged();
    }

    private VideoRouteListener videoRouteListener;
    public void setVideoRouteListener(VideoRouteListener l) { this.videoRouteListener = l; }
    private String videoStickyLink;
    private boolean videoNeedKeyframe;

    public static String normalize(String link) {
        if (link == null) return LINK_WIFI;
        String s = link.trim().toLowerCase();
        if ("adb".equals(s) || "wire".equals(s) || "usb".equals(s)) return LINK_USB;
        if ("bluetooth".equals(s) || "rfcomm".equals(s) || "bt".equals(s)) return LINK_BT;
        return LINK_WIFI;
    }

    public static String displayName(String link) {
        if (LINK_USB.equals(normalize(link))) return "有线 USB";
        if (LINK_BT.equals(normalize(link))) return "蓝牙 RFCOMM";
        return "局域网 Wi-Fi";
    }

    public void register(String link, BridgeConnection conn) {
        String key = normalize(link);
        synchronized (lock) {
            LinkState st = new LinkState();
            st.link = key;
            st.conn = conn;
            links.put(key, st);
        }
    }

    public void unregister(String link) {
        synchronized (lock) {
            links.remove(normalize(link));
        }
    }

    public void unregister(BridgeConnection conn) {
        synchronized (lock) {
            for (Map.Entry<String, LinkState> e : links.entrySet()) {
                if (e.getValue().conn == conn) {
                    links.remove(e.getKey());
                    if (e.getKey().equals(videoStickyLink)) videoStickyLink = null;
                    break;
                }
            }
        }
    }

    public void clear() {
        synchronized (lock) {
            links.clear();
        }
    }

    public int activeLinkCount() {
        synchronized (lock) {
            return links.size();
        }
    }

    /** 解析 PC 下发的 link_plan 或 UI 本地策略。 */
    public void applyPlan(JSONObject plan) {
        if (plan == null) return;
        synchronized (lock) {
            if (plan.has("audio_priority")) {
                audioPriority = plan.optBoolean("audio_priority", true);
            }
            JSONObject routes = plan.optJSONObject("routes");
            if (routes != null) {
                for (String ch : new String[] { CH_VIDEO, CH_MIC, CH_SPEAKER }) {
                    JSONObject r = routes.optJSONObject(ch);
                    if (r == null) continue;
                    ChannelState cs = channels.get(ch);
                    cs.allowed.clear();
                    JSONArray arr = r.optJSONArray("links");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            cs.allowed.add(normalize(arr.optString(i)));
                        }
                    }
                    cs.quota = (int) Math.max(0, Math.min(100, Math.round((float) r.optDouble("quota", cs.quota))));
                }
            }
        }
    }

    /** 以 JSON 形式导出当前本地策略，供手机发往 PC 端同步。 */
    public JSONObject planJson() {
        JSONObject root = new JSONObject();
        try {
            root.put("command", Messages.CMD_LINK_PLAN);
            root.put("audio_priority", audioPriority);
            JSONObject routes = new JSONObject();
            synchronized (lock) {
                for (Map.Entry<String, ChannelState> e : channels.entrySet()) {
                    JSONObject r = new JSONObject();
                    r.put("quota", e.getValue().quota);
                    JSONArray arr = new JSONArray();
                    if (e.getValue().allowed.isEmpty()) {
                        for (String l : ALL_LINKS) arr.put(l);
                    } else {
                        for (String l : e.getValue().allowed) arr.put(l);
                    }
                    r.put("links", arr);
                    routes.put(e.getKey(), r);
                }
            }
            root.put("routes", routes);
        } catch (Exception ignore) {
            // JSON 构造不会失败
        }
        return root;
    }

    public void setChannelLinks(String channel, Set<String> links, int quota) {
        synchronized (lock) {
            ChannelState cs = channels.get(channel);
            if (cs == null) return;
            cs.allowed.clear();
            if (links != null) {
                for (String l : links) cs.allowed.add(normalize(l));
            }
            cs.quota = Math.max(0, Math.min(100, quota));
        }
    }

    public void setAudioPriority(boolean on) {
        synchronized (lock) {
            audioPriority = on;
        }
    }

    public boolean isAudioPriority() {
        synchronized (lock) {
            return audioPriority;
        }
    }

    public boolean sendControl(JSONObject json) {
        if (json == null) return false;
        LinkState st;
        synchronized (lock) {
            st = pickLocked("control");
            if (st == null) return false;
        }
        return st.conn.sendControl(json);
    }

    public boolean sendVideoFrame(byte[] jpeg, long timestampUs) {
        return sendVideoFrame(jpeg, timestampUs, (byte) Protocol.FLAG_KEYFRAME);
    }

    public boolean sendVideoFrame(byte[] jpeg, long timestampUs, byte flags) {
        if (jpeg == null || jpeg.length == 0) return false;
        boolean isH264 = (flags & Protocol.FLAG_VIDEO_H264) != 0;
        boolean keyframe = (flags & Protocol.FLAG_KEYFRAME) != 0;
        LinkState st = null;
        boolean dropped = false;
        boolean routeChanged = false;
        synchronized (lock) {
            if (isH264) {
                // H.264 P 帧依赖参考链：必须固定在同一条链路发送；仅在拥塞/断线时切换并请求 IDR
                LinkState sticky = null;
                if (videoStickyLink != null) {
                    LinkState cand = links.get(videoStickyLink);
                    if (cand != null && cand.conn.getState() == BridgeConnection.STATE_ACTIVE
                            && cand.conn.pendingVideo() < 4 && cand.conn.currentRttMs() < 600) {
                        sticky = cand;
                    }
                }
                if (sticky != null) {
                    st = sticky;
                } else {
                    String prev = videoStickyLink;
                    st = pickLocked(CH_VIDEO);
                    videoStickyLink = st != null ? st.link : null;
                    if (st != null && !st.link.equals(prev)) {
                        routeChanged = true;
                        videoNeedKeyframe = true;
                    }
                }
            } else {
                st = pickLocked(CH_VIDEO);
            }
            if (st == null) return false;

            // 音频优先只针对“所选中的这条链路”，且只在音频已明显积压(>=8块)时暂停新视频帧
            if (audioPriority && st.conn.getState() == BridgeConnection.STATE_ACTIVE
                    && st.conn.pendingAudio() >= 8) {
                if (!isH264 || keyframe) {
                    if (isH264) { videoNeedKeyframe = true; requestVideoKeyframeLocked(); }
                    st.droppedVideo++;
                    channels.get(CH_VIDEO).dropped++;
                    return true;
                }
            }

            double rtt = st.conn.currentRttMs();
            if (st.latencyDropping) {
                if (rtt < 450) st.latencyDropping = false;
            } else if (rtt > 700) {
                st.latencyDropping = true;
            }
            if (st.latencyDropping) {
                if (isH264 && keyframe) {
                    // 关键帧尽量保活，但已在滞回中则仍需等恢复
                }
                st.droppedVideo++;
                channels.get(CH_VIDEO).dropped++;
                if (isH264) { videoNeedKeyframe = true; requestVideoKeyframeLocked(); }
                return true;
            }

            if (isH264) {
                // 队列积压时只丢非关键帧，关键帧放行；一旦丢了 P 帧就必须等下一个 IDR 才能继续发，避免花屏
                if (videoNeedKeyframe && !keyframe) {
                    st.droppedVideo++;
                    channels.get(CH_VIDEO).dropped++;
                    return true;
                }
                if (!keyframe && isCongestedLocked(st, CH_VIDEO)) {
                    videoNeedKeyframe = true;
                    st.droppedVideo++;
                    channels.get(CH_VIDEO).dropped++;
                    requestVideoKeyframeLocked();
                    return true;
                }
                if (keyframe) videoNeedKeyframe = false;
            } else {
                dropped = isCongestedLocked(st, CH_VIDEO);
                if (dropped) {
                    st.droppedVideo++;
                    channels.get(CH_VIDEO).dropped++;
                }
            }
        }
        if (routeChanged) requestVideoKeyframeLocked();
        Frame f = new Frame(Protocol.TYPE_VIDEO_FRAME, Protocol.CH_VIDEO, flags, timestampUs, jpeg);
        boolean ok = !dropped && st.conn.sendVideoFrameDirectToLink(st.link, f);
        synchronized (lock) {
            ChannelState cs = channels.get(CH_VIDEO);
            if (ok && cs != null) {
                cs.used.add(st.link);
                cs.sentFrames++;
                cs.sentBytes += jpeg.length;
            } else if (!ok) {
                st.droppedVideo++;
                if (cs != null) cs.dropped++;
                if (isH264) {
                    videoNeedKeyframe = true;
                    videoStickyLink = null;
                }
            }
        }
        return true;
    }

    private void requestVideoKeyframeLocked() {
        final VideoRouteListener l = videoRouteListener;
        if (l != null) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try { l.onVideoRouteChanged(); } catch (Throwable ignore) { }
                }
            }, "h264-keyframe-req").start();
        }
    }

    public boolean sendMicAudio(byte[] pcm, long timestampUs) {
        if (pcm == null || pcm.length == 0) return false;
        LinkState st;
        synchronized (lock) {
            st = pickLocked(CH_MIC);
            if (st == null) return false;
        }
        Frame f = new Frame(Protocol.TYPE_AUDIO_FRAME, Protocol.CH_MICROPHONE, 0, timestampUs, pcm);
        boolean ok = st.conn.sendMicAudioDirectToLink(st.link, f);
        synchronized (lock) {
            ChannelState cs = channels.get(CH_MIC);
            if (cs != null) {
                if (ok) {
                    cs.used.add(st.link);
                    cs.sentFrames++;
                    cs.sentBytes += pcm.length;
                } else {
                    cs.dropped++;
                }
            }
            if (!ok) st.droppedAudio++;
        }
        return ok;
    }

    private boolean isCongestedLocked(LinkState st, String channel) {
        if (CH_VIDEO.equals(channel)) return st.conn.pendingVideo() >= 6;
        return st.conn.pendingAudio() >= 6;
    }

    private LinkState pickLocked(String channel) {
        if (links.isEmpty()) return null;
        ChannelState cs = "control".equals(channel) ? null : channels.get(channel);
        boolean audio = CH_MIC.equals(channel) || CH_SPEAKER.equals(channel);
        int quota = cs == null ? 100 : cs.quota;
        Set<String> allowed = cs == null || cs.allowed.isEmpty() ? null : cs.allowed;

        if (audio) {
            String sticky = audioSticky.get(channel);
            if (sticky != null) {
                for (LinkState st : links.values()) {
                    if (!sticky.equals(st.link)) continue;
                    if (st.conn.getState() != BridgeConnection.STATE_ACTIVE) continue;
                    if (allowed != null && !allowed.contains(st.link)) break;
                    // 拥塞逃逸：粘性链路音频积压或 RTT 过高时不再死磕，允许重选其它链路
                    boolean congested = st.conn.pendingAudio() >= 8 || st.conn.currentRttMs() > 450;
                    if (!congested) return st;
                    break;
                }
            }
        }

        // 视频未显式指定蓝牙时，若存在其它可用链路则避开 1.2Mbps 蓝牙（防视频挤死同链路音频）
        boolean avoidBt = CH_VIDEO.equals(channel) && (allowed == null || !allowed.contains(LINK_BT));
        if (avoidBt) {
            avoidBt = false;
            for (LinkState st : links.values()) {
                if (!LINK_BT.equals(st.link) && st.conn.getState() == BridgeConnection.STATE_ACTIVE) {
                    avoidBt = true;
                    break;
                }
            }
        }

        LinkState best = null;
        double bestScore = Double.MAX_VALUE;
        for (LinkState st : links.values()) {
            if (st.conn.getState() != BridgeConnection.STATE_ACTIVE) continue;
            if (allowed != null && !allowed.contains(st.link)) continue;
            if (avoidBt && LINK_BT.equals(st.link)) continue;
            double mbps = referenceMbps(st.link);
            int pending = st.conn.pendingTotal();
            double load = (st.conn.pendingVideo() * 20000.0 + st.conn.pendingAudio() * 1800.0)
                    / Math.max(1.0, mbps * 125000.0);
            // 速度基罚：空闲时不会随机挑中 1.2Mbps 的蓝牙来发 720p 视频（以前 pending=0 时所有链路 score=0，
            // HashMap 遍历先遇到蓝牙就把视频塞进蓝牙 → 整个发送队列卡死）。速度越快基罚越小。
            double score = "control".equals(channel)
                    ? pending * 0.1 + st.txKbps / 1000.0
                    : audio
                        ? pending * 2.0 + (LINK_BT.equals(st.link) ? 0.6 : 0) + 30.0 / Math.max(1.0, mbps)
                        : (load * 10.0 + pending * 0.35) / Math.max(0.05, quota / 100.0) + 600.0 / Math.max(1.0, mbps);
            if (audio && cs != null && cs.used.contains(st.link)) score *= 0.85;
            if (score < bestScore) {
                bestScore = score;
                best = st;
            }
        }
        if (audio && best != null) audioSticky.put(channel, best.link);
        return best;
    }

    /** 每 500ms 由上层 tick 调用，刷新各链路真实速率统计。 */
    public void tick() {
        long now = System.currentTimeMillis();
        synchronized (lock) {
            for (LinkState st : links.values()) {
                long dt = now - st.windowStartMs;
                if (dt >= 500) {
                    st.txKbps = st.windowBytes * 8.0 / 1000.0 / (dt / 1000.0);
                    st.windowBytes = 0;
                    st.windowStartMs = now;
                }
            }
        }
    }

    public void recordSent(String link, int bytes) {
        synchronized (lock) {
            LinkState st = links.get(normalize(link));
            if (st != null) {
                st.totalBytes += bytes;
                st.windowBytes += bytes;
            }
        }
    }

    public List<LinkSnapshot> linkSnapshots() {
        List<LinkSnapshot> out = new ArrayList<LinkSnapshot>();
        synchronized (lock) {
            for (LinkState st : links.values()) {
                LinkSnapshot s = new LinkSnapshot();
                s.link = st.link;
                s.state = st.conn.getState();
                s.active = s.state == BridgeConnection.STATE_ACTIVE;
                s.txKbps = Math.round(st.txKbps * 10) / 10.0;
                s.maxMbps = referenceMbps(st.link);
                s.totalBytes = st.totalBytes;
                s.droppedVideo = st.droppedVideo;
                s.droppedAudio = st.droppedAudio;
                s.rttMs = Math.round(st.conn.getStats().rttMs * 10) / 10.0;
                out.add(s);
            }
        }
        return out;
    }

    public List<ChannelSnapshot> channelSnapshots() {
        List<ChannelSnapshot> out = new ArrayList<ChannelSnapshot>();
        synchronized (lock) {
            for (String ch : new String[] { CH_VIDEO, CH_MIC, CH_SPEAKER }) {
                ChannelState cs = channels.get(ch);
                ChannelSnapshot s = new ChannelSnapshot();
                s.channel = ch;
                s.quota = cs.quota;
                s.sentFrames = cs.sentFrames;
                s.sentBytes = cs.sentBytes;
                s.dropped = cs.dropped;
                if (cs.allowed.isEmpty()) {
                    for (String l : ALL_LINKS) s.allowedLinks.add(l);
                } else {
                    s.allowedLinks.addAll(cs.allowed);
                }
                for (String l : cs.used) {
                    if (links.containsKey(l)) s.usedLinks.add(l);
                }
                out.add(s);
            }
        }
        return out;
    }
}

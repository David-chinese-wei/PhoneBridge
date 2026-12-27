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
    // 延迟保护：RTT 过高时暂时跳过视频帧，让心跳/音频先走（丢帧可接受，延迟必须 <0.5s）
    private boolean latencyDropping = false;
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
        if (LINK_USB.equals(link)) return 30.0;
        if (LINK_BT.equals(link)) return 1.2;
        return 20.0;
    }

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
        if (jpeg == null || jpeg.length == 0) return false;
        LinkState st;
        boolean dropped = false;
        synchronized (lock) {
            // 过载保护：视频队列已积压时丢新帧，绝不让视频占满链路阻塞麦克风
            if (audioPriority && anyAudioCongestedLocked()) {
                channels.get(CH_VIDEO).dropped++;
                return true;
            }
            st = pickLocked(CH_VIDEO);
            if (st == null) return false;
            // 延迟保护：所选视频链路 RTT > 600ms 时跳过视频排空队列；< 450ms 再恢复（滞回）。
            // 只看 pickLocked 实际选中的链路（之前看全部允许链路的 max → 空闲链路 RTT 卡住会永远 0fps）。
            double rtt = st.conn.getStats().rttMs;
            if (latencyDropping) {
                if (rtt < 450) latencyDropping = false;
            } else if (rtt > 600) {
                latencyDropping = true;
            }
            if (latencyDropping) {
                st.droppedVideo++;
                channels.get(CH_VIDEO).dropped++;
                return true;
            }
            dropped = isCongestedLocked(st, CH_VIDEO);
            if (dropped) {
                st.droppedVideo++;
                channels.get(CH_VIDEO).dropped++;
            } else {
                channels.get(CH_VIDEO).used.add(st.link);
            }
        }
        Frame f = new Frame(Protocol.TYPE_VIDEO_FRAME, Protocol.CH_VIDEO, Protocol.FLAG_KEYFRAME, timestampUs, jpeg);
        st.conn.sendVideoFrameDirect(f);
        synchronized (lock) {
            ChannelState cs = channels.get(CH_VIDEO);
            if (cs != null && !dropped) {
                cs.sentFrames++;
                cs.sentBytes += jpeg.length;
            }
        }
        return true;
    }

    public boolean sendMicAudio(byte[] pcm, long timestampUs) {
        if (pcm == null || pcm.length == 0) return false;
        LinkState st;
        synchronized (lock) {
            st = pickLocked(CH_MIC);
            if (st == null) return false;
            channels.get(CH_MIC).used.add(st.link);
        }
        Frame f = new Frame(Protocol.TYPE_AUDIO_FRAME, Protocol.CH_MICROPHONE, 0, timestampUs, pcm);
        st.conn.sendMicAudioDirect(f);
        synchronized (lock) {
            ChannelState cs = channels.get(CH_MIC);
            if (cs != null) {
                cs.sentFrames++;
                cs.sentBytes += pcm.length;
            }
        }
        return true;
    }

    private boolean anyAudioCongestedLocked() {
        for (LinkState st : links.values()) {
            if (st.conn.getState() == BridgeConnection.STATE_ACTIVE && st.conn.pendingAudio() >= 4) {
                return true;
            }
        }
        return false;
    }

    private boolean isCongestedLocked(LinkState st, String channel) {
        if (CH_VIDEO.equals(channel)) return st.conn.pendingVideo() >= 2;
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
                    if (allowed != null && !allowed.contains(st.link)) continue;
                    return st;
                }
            }
        }

        LinkState best = null;
        double bestScore = Double.MAX_VALUE;
        for (LinkState st : links.values()) {
            if (st.conn.getState() != BridgeConnection.STATE_ACTIVE) continue;
            if (allowed != null && !allowed.contains(st.link)) continue;
            double mbps = referenceMbps(st.link);
            int pending = st.conn.pendingTotal();
            double load = (st.conn.pendingVideo() * 100000.0 + st.conn.pendingAudio() * 1800.0)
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
                s.active = st.conn.getState() == BridgeConnection.STATE_ACTIVE;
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

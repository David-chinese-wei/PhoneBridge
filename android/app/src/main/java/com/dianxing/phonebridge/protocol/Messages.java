package com.dianxing.phonebridge.protocol;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/** PBCP v1 各消息的 JSON 构造与解析。未知字段一律忽略。 */
public final class Messages {
    private Messages() {
    }

    public static final Charset UTF8 = Charset.forName("UTF-8");

    public static final String STREAM_VIDEO = "video";
    public static final String STREAM_MIC = "microphone";
    public static final String STREAM_SPEAKER = "speaker";

    public static final String CMD_SET_VIDEO_CONFIG = "set_video_config";
    public static final String CMD_SWITCH_CAMERA = "switch_camera";
    public static final String CMD_SET_CAMERA = "set_camera";
    public static final String CMD_SET_TORCH = "set_torch";
    public static final String CMD_SET_MIC_CONFIG = "set_mic_config";
    public static final String CMD_SET_SPEAKER_CONFIG = "set_speaker_config";
    public static final String CMD_SET_SPEAKER_VOLUME = "set_speaker_volume";
    public static final String CMD_REQUEST_KEYFRAME = "request_keyframe";
    /** 手机 → 电脑：反控电脑音量（0.0~1.0，绝对音量）。 */
    public static final String CMD_SET_PC_VOLUME = "set_pc_volume";
    /** 手机 → 电脑：媒体键（play_pause / next / prev / stop / mute）。 */
    public static final String CMD_MEDIA_KEY = "media_key";
    /** 手机 → 电脑：快捷操作（lock / show_desktop / task_manager）。 */
    public static final String CMD_PC_ACTION = "pc_action";
    /** 电脑 → 手机：电脑播放状态与系统音量（供音乐播放器模块显示）。 */
    public static final String CMD_MEDIA_STATE = "media_state";
    /** 手机 → 电脑：拖动媒体播放进度（毫秒）。 */
    public static final String CMD_MEDIA_SEEK = "media_seek";
    /** 电脑 → 手机：电脑运行状态（CPU / 内存 / 运行时长）。 */
    public static final String CMD_PC_STATS = "pc_stats";
    /** 手机 → 电脑：多链路分流计划（routes / link_mbps / audio_priority）。 */
    public static final String CMD_LINK_PLAN = "link_plan";
    /** 电脑 → 手机：多链路实时分流状态。 */
    public static final String CMD_LINK_STATUS = "link_status";
    /** 手机 → 电脑：键盘音量键映射事件（up / down / mute）。 */
    public static final String CMD_VOLUME_KEY = "volume_key";
    /** 手机 → 电脑：请求电脑全屏截图并回传（回传数据保存到手机相册）。 */
    public static final String CMD_PC_SCREENSHOT = "pc_screenshot";
    /** 电脑 → 手机：电脑截图数据（base64 编码的 JPEG）。 */
    public static final String CMD_SCREENSHOT_DATA = "screenshot_data";
    /** 双向：剪贴板文本同步（text 字段）。 */
    public static final String CMD_CLIPBOARD = "clipboard";
    /** 双向：进程列表（手机按需请求 sort/limit，电脑回传 processes 数组）。 */
    public static final String CMD_PROCESS_LIST = "process_list";
    /** 双向：结束进程（手机发 pid，电脑回 ok/error/target）。 */
    public static final String CMD_PROCESS_KILL = "process_kill";
    /** 双向：拉取剪贴板历史；电脑 → 手机：返回 items 数组。 */
    public static final String CMD_CLIPBOARD_HISTORY = "clipboard_history";
    /** 手机 → 电脑：查询米家登录状态；电脑 → 手机：loggedIn / expireMs。 */
    public static final String CMD_MIJIA_STATUS = "mijia_status";
    /** 手机 → 电脑：请求米家扫码登录（电脑回 mijia_qr 带二维码 PNG）。 */
    public static final String CMD_MIJIA_LOGIN = "mijia_login";
    /** 电脑 → 手机：米家登录二维码（qrPng base64 / loginUrl）。 */
    public static final String CMD_MIJIA_QR = "mijia_qr";
    /** 手机 → 电脑：轮询扫码结果；电脑 → 手机：status = pending/ok/expired/error。 */
    public static final String CMD_MIJIA_POLL = "mijia_poll";
    /** 手机 → 电脑：拉取米家设备列表；电脑 → 手机：devices 数组。 */
    public static final String CMD_MIJIA_DEVICES = "mijia_devices";
    /** 手机 → 电脑：读取米家设备属性（did / siid / piid）。 */
    public static final String CMD_MIJIA_GET = "mijia_get";
    /** 手机 → 电脑：设置米家设备属性（did / siid / piid / value）。 */
    public static final String CMD_MIJIA_SET = "mijia_set";
    /** 电脑 → 手机：米家属性回读结果（value / ok / error）。 */
    public static final String CMD_MIJIA_PROP = "mijia_prop";
    /** 手机 → 电脑：退出米家登录（清除电脑端凭证）。 */
    public static final String CMD_MIJIA_LOGOUT = "mijia_logout";

    // ---------------------------------------------------------------------
    // 通用辅助
    // ---------------------------------------------------------------------

    private static JSONObject put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    public static byte[] toBytes(JSONObject o) {
        return o.toString().getBytes(UTF8);
    }

    public static JSONObject toJsonObject(byte[] payload) throws JSONException {
        return new JSONObject(new String(payload, UTF8));
    }

    /** 安全解析 JSON 对象，失败返回 null。 */
    public static JSONObject parseQuietly(byte[] payload) {
        try {
            return new JSONObject(new String(payload, UTF8));
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONObject optObject(JSONObject o, String key) {
        if (o == null || !o.has(key) || o.isNull(key)) {
            return null;
        }
        JSONObject v = o.optJSONObject(key);
        return v;
    }

    // ---------------------------------------------------------------------
    // 配置模型
    // ---------------------------------------------------------------------

    public static class VideoConfig {
        public int width = 1280;
        public int height = 720;
        public int fps = 30;
        public String format = "mjpeg";
        public int rotation = 0;
        public boolean mirror = false;

        public VideoConfig() {
        }

        public VideoConfig(int width, int height, int fps, int rotation, boolean mirror) {
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.rotation = rotation & 0xFF;
            this.mirror = mirror;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            put(o, "width", width);
            put(o, "height", height);
            put(o, "fps", fps);
            put(o, "format", format == null ? "mjpeg" : format);
            put(o, "rotation", rotation);
            put(o, "mirror", mirror);
            return o;
        }

        public static VideoConfig fromJson(JSONObject o) {
            VideoConfig c = new VideoConfig();
            if (o == null) {
                return c;
            }
            c.width = o.optInt("width", c.width);
            c.height = o.optInt("height", c.height);
            c.fps = o.optInt("fps", c.fps);
            String f = o.optString("format", "mjpeg");
            c.format = (f == null || f.length() == 0) ? "mjpeg" : f;
            c.rotation = o.optInt("rotation", 0);
            c.mirror = o.optBoolean("mirror", false);
            return c;
        }

        /** 比较宽高/帧率/格式（用于 STREAM_STATE 幂等判断）。 */
        public boolean sameStream(VideoConfig other) {
            if (other == null) {
                return false;
            }
            return width == other.width && height == other.height && fps == other.fps
                    && (format == null ? "mjpeg" : format).equals(other.format == null ? "mjpeg" : other.format);
        }

        /** 比较显示属性（rotation / mirror）。 */
        public boolean sameDisplay(VideoConfig other) {
            return other != null && rotation == other.rotation && mirror == other.mirror;
        }

        public boolean equalsAll(VideoConfig other) {
            return sameStream(other) && sameDisplay(other);
        }

        public VideoConfig copy() {
            VideoConfig c = new VideoConfig(width, height, fps, rotation, mirror);
            c.format = this.format == null ? "mjpeg" : this.format;
            return c;
        }

        @Override
        public String toString() {
            return width + "x" + height + "@" + fps + " fmt=" + format + " rot=" + rotation + " mirror=" + mirror;
        }
    }

    public static class AudioConfig {
        public int sampleRate = 44100;
        public int channels = 1;
        public String format = "pcm_s16le";

        public AudioConfig() {
        }

        public AudioConfig(int sampleRate, int channels) {
            this.sampleRate = sampleRate;
            this.channels = channels;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            put(o, "sampleRate", sampleRate);
            put(o, "channels", channels);
            put(o, "format", format == null ? "pcm_s16le" : format);
            return o;
        }

        public static AudioConfig fromJson(JSONObject o, int defaultRate, int defaultChannels) {
            AudioConfig c = new AudioConfig(defaultRate, defaultChannels);
            if (o == null) {
                return c;
            }
            c.sampleRate = o.optInt("sampleRate", defaultRate);
            c.channels = o.optInt("channels", defaultChannels);
            String f = o.optString("format", "pcm_s16le");
            c.format = (f == null || f.length() == 0) ? "pcm_s16le" : f;
            return c;
        }

        public boolean sameStream(AudioConfig other) {
            if (other == null) {
                return false;
            }
            return sampleRate == other.sampleRate && channels == other.channels
                    && (format == null ? "pcm_s16le" : format).equals(other.format == null ? "pcm_s16le" : other.format);
        }

        public AudioConfig copy() {
            return new AudioConfig(sampleRate, channels);
        }

        @Override
        public String toString() {
            return sampleRate + "Hz/" + channels + "ch";
        }
    }

    public static class StreamConfigSet {
        public VideoConfig video;
        public AudioConfig mic;
        public AudioConfig speaker;

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            if (video != null) {
                put(o, "video", video.toJson());
            }
            if (mic != null) {
                put(o, "mic", mic.toJson());
            }
            if (speaker != null) {
                put(o, "speaker", speaker.toJson());
            }
            return o;
        }

        public static StreamConfigSet fromJson(JSONObject o) {
            StreamConfigSet s = new StreamConfigSet();
            if (o == null) {
                return s;
            }
            JSONObject v = optObject(o, "video");
            if (v != null) {
                s.video = VideoConfig.fromJson(v);
            }
            JSONObject m = optObject(o, "mic");
            if (m != null) {
                s.mic = AudioConfig.fromJson(m, 44100, 1);
            }
            JSONObject sp = optObject(o, "speaker");
            if (sp != null) {
                s.speaker = AudioConfig.fromJson(sp, 48000, 2);
            }
            return s;
        }
    }

    // ---------------------------------------------------------------------
    // HELLO / HELLO_ACK
    // ---------------------------------------------------------------------

    /**
     * 蓝牙 4.2–5.4 能力协商（可选字段，旧端自动忽略）：
     * 基线兼容 Bluetooth 4.2 BR/EDR + SPP RFCOMM；5.x 设备声明更高版本，
     * 实际按双方 min(spec) 保守执行。
     */
    public static class BluetoothInfo {
        public String minSpec = "4.2";
        public String spec = "4.2";
        public String transport = "br-edr";
        public String profile = "spp";
        public String uuid = "";
        public int maxFrameBytes = 1013;
        public boolean encrypted = false;

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            put(o, "minSpec", minSpec == null ? "4.2" : minSpec);
            put(o, "spec", spec == null ? "4.2" : spec);
            put(o, "transport", transport == null ? "br-edr" : transport);
            put(o, "profile", profile == null ? "spp" : profile);
            put(o, "uuid", uuid == null ? "" : uuid);
            put(o, "maxFrameBytes", maxFrameBytes > 0 ? maxFrameBytes : 1013);
            put(o, "encrypted", encrypted);
            return o;
        }

        public static BluetoothInfo fromJson(JSONObject o) {
            BluetoothInfo b = new BluetoothInfo();
            if (o == null) return b;
            b.minSpec = o.optString("minSpec", "4.2");
            b.spec = o.optString("spec", "4.2");
            b.transport = o.optString("transport", "br-edr");
            b.profile = o.optString("profile", "spp");
            b.uuid = o.optString("uuid", "");
            b.maxFrameBytes = o.optInt("maxFrameBytes", 1013);
            b.encrypted = o.optBoolean("encrypted", false);
            return b;
        }
    }

    public static class Hello {
        public int protocol = Protocol.VERSION;
        public String role = Protocol.ROLE_ANDROID;
        public String deviceId = "";
        public String name = "";
        public String model = "";
        public String osVersion = "";
        public int sdk = 0;
        public String appVersion = "1.2.37";
        public String pin = "";
        /** 本连接使用的物理链路：wifi / usb / bt。 */
        public String link = "wifi";
        public List<String> videoFormats = new ArrayList<String>();
        public boolean mic = true;
        public boolean speaker = true;
        /** 是否支持 Opus 音频压缩（蓝牙链路用，双方协商启用）。 */
        public boolean opusAudio = true;
        /** 蓝牙 4.2–5.4 能力声明（仅 bt 链路填充）。 */
        public BluetoothInfo bluetooth = null;
        public StreamConfigSet config = new StreamConfigSet();

        public Hello() {
            videoFormats.add("mjpeg");
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            put(o, "protocol", protocol);
            put(o, "role", role);
            put(o, "deviceId", deviceId);
            put(o, "name", name);
            put(o, "model", model);
            put(o, "osVersion", osVersion);
            put(o, "sdk", sdk);
            put(o, "appVersion", appVersion);
            put(o, "pin", pin == null ? "" : pin);
            put(o, "link", link == null ? "wifi" : link);
            JSONObject caps = new JSONObject();
            JSONArray arr = new JSONArray();
            if (videoFormats != null) {
                for (int i = 0; i < videoFormats.size(); i++) {
                    arr.put(videoFormats.get(i));
                }
            }
            put(caps, "video", arr);
            put(caps, "mic", mic);
            put(caps, "speaker", speaker);
            put(caps, "opusAudio", opusAudio);
            put(o, "capabilities", caps);
            if (bluetooth != null) {
                put(o, "bluetooth", bluetooth.toJson());
            }
            put(o, "config", config == null ? new StreamConfigSet().toJson() : config.toJson());
            return o;
        }

        public static Hello fromJson(JSONObject o) {
            Hello h = new Hello();
            if (o == null) {
                return h;
            }
            h.protocol = o.optInt("protocol", 0);
            h.role = o.optString("role", "");
            h.deviceId = o.optString("deviceId", "");
            h.name = o.optString("name", "");
            h.model = o.optString("model", "");
            h.osVersion = o.optString("osVersion", "");
            h.sdk = o.optInt("sdk", 0);
            h.appVersion = o.optString("appVersion", "");
            h.pin = o.optString("pin", "");
            JSONObject caps = optObject(o, "capabilities");
            if (caps != null) {
                JSONArray arr = caps.optJSONArray("video");
                List<String> list = new ArrayList<String>();
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String s = arr.optString(i, "");
                        if (s != null && s.length() > 0) {
                            list.add(s);
                        }
                    }
                }
                h.videoFormats = list;
                h.mic = caps.optBoolean("mic", true);
                h.speaker = caps.optBoolean("speaker", true);
                h.opusAudio = caps.optBoolean("opusAudio", caps.optBoolean("opus_audio", true));
            }
            JSONObject bt = optObject(o, "bluetooth");
            if (bt != null) {
                h.bluetooth = BluetoothInfo.fromJson(bt);
            }
            JSONObject cfg = optObject(o, "config");
            if (cfg != null) {
                StreamConfigSet set = StreamConfigSet.fromJson(cfg);
                if (set.video != null) {
                    h.config.video = set.video;
                }
                if (set.mic != null) {
                    h.config.mic = set.mic;
                }
                if (set.speaker != null) {
                    h.config.speaker = set.speaker;
                }
            }
            return h;
        }
    }

    public static class HelloAck {
        public int protocol = Protocol.VERSION;
        public boolean ok = false;
        public String code = "";
        public String message = "";
        public String serverId = "";
        public String name = "";
        public String sessionId = "";
        public boolean pinRequired = false;
        public long serverTimeMs = 0;
        /** 服务端声明支持 Opus 蓝牙音频压缩；旧服务端为 false，保持 PCM 兼容。 */
        public boolean opusAudio = false;
        public String link = "";
        /** 服务端蓝牙 4.2–5.4 能力声明（可选，旧服务端为 null）。 */
        public BluetoothInfo bluetooth = null;
        public StreamConfigSet config = new StreamConfigSet();

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            put(o, "protocol", protocol);
            put(o, "ok", ok);
            if (!ok) {
                put(o, "code", code == null ? "" : code);
                if (message != null && message.length() > 0) {
                    put(o, "message", message);
                }
                return o;
            }
            put(o, "serverId", serverId == null ? "" : serverId);
            put(o, "name", name == null ? "" : name);
            put(o, "sessionId", sessionId == null ? "" : sessionId);
            put(o, "pinRequired", pinRequired);
            put(o, "serverTimeMs", serverTimeMs);
            put(o, "opusAudio", opusAudio);
            if (link != null && link.length() > 0) {
                put(o, "link", link);
            }
            if (bluetooth != null) {
                put(o, "bluetooth", bluetooth.toJson());
            }
            if (config != null) {
                put(o, "config", config.toJson());
            }
            return o;
        }

        public static HelloAck fromJson(JSONObject o) {
            HelloAck a = new HelloAck();
            if (o == null) {
                return a;
            }
            a.protocol = o.optInt("protocol", 0);
            a.ok = o.optBoolean("ok", false);
            a.code = o.optString("code", "");
            a.message = o.optString("message", "");
            a.serverId = o.optString("serverId", "");
            a.name = o.optString("name", "");
            a.sessionId = o.optString("sessionId", "");
            a.pinRequired = o.optBoolean("pinRequired", false);
            a.serverTimeMs = o.optLong("serverTimeMs", 0L);
            a.opusAudio = o.optBoolean("opusAudio", o.optBoolean("opus_audio", false));
            a.link = o.optString("link", "");
            JSONObject bt = optObject(o, "bluetooth");
            if (bt != null) {
                a.bluetooth = BluetoothInfo.fromJson(bt);
            }
            JSONObject cfg = optObject(o, "config");
            if (cfg != null) {
                StreamConfigSet set = StreamConfigSet.fromJson(cfg);
                if (set.video != null) {
                    a.config.video = set.video;
                }
                if (set.mic != null) {
                    a.config.mic = set.mic;
                }
                if (set.speaker != null) {
                    a.config.speaker = set.speaker;
                }
            }
            return a;
        }
    }

    // ---------------------------------------------------------------------
    // STREAM_STATE
    // ---------------------------------------------------------------------

    public static class StreamState {
        public String channel = STREAM_VIDEO;
        public boolean on = false;
        public JSONObject configJson; // 原始 config（可能为 null）
        public VideoConfig videoConfig;
        public AudioConfig audioConfig;
        public String reason;

        public StreamState() {
        }

        public static StreamState video(VideoConfig cfg) {
            StreamState s = new StreamState();
            s.channel = STREAM_VIDEO;
            s.on = true;
            s.videoConfig = cfg == null ? new VideoConfig() : cfg.copy();
            s.configJson = s.videoConfig.toJson();
            return s;
        }

        public static StreamState videoOff(String reason) {
            StreamState s = new StreamState();
            s.channel = STREAM_VIDEO;
            s.on = false;
            s.reason = reason;
            return s;
        }

        public static StreamState mic(AudioConfig cfg) {
            StreamState s = new StreamState();
            s.channel = STREAM_MIC;
            s.on = true;
            s.audioConfig = cfg == null ? new AudioConfig(44100, 1) : cfg.copy();
            s.configJson = s.audioConfig.toJson();
            return s;
        }

        public static StreamState micOff(String reason) {
            StreamState s = new StreamState();
            s.channel = STREAM_MIC;
            s.on = false;
            s.reason = reason;
            return s;
        }

        public static StreamState speaker(AudioConfig cfg) {
            StreamState s = new StreamState();
            s.channel = STREAM_SPEAKER;
            s.on = true;
            s.audioConfig = cfg == null ? new AudioConfig(48000, 2) : cfg.copy();
            s.configJson = s.audioConfig.toJson();
            return s;
        }

        public static StreamState speakerOff(String reason) {
            StreamState s = new StreamState();
            s.channel = STREAM_SPEAKER;
            s.on = false;
            s.reason = reason;
            return s;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            put(o, "channel", channel);
            put(o, "state", on ? "on" : "off");
            if (on) {
                JSONObject cfg = configJson;
                if (cfg == null) {
                    if (STREAM_VIDEO.equals(channel)) {
                        cfg = (videoConfig == null ? new VideoConfig() : videoConfig).toJson();
                    } else if (STREAM_MIC.equals(channel)) {
                        cfg = (audioConfig == null ? new AudioConfig(44100, 1) : audioConfig).toJson();
                    } else {
                        cfg = (audioConfig == null ? new AudioConfig(48000, 2) : audioConfig).toJson();
                    }
                }
                put(o, "config", cfg);
            }
            if (reason != null && reason.length() > 0) {
                put(o, "reason", reason);
            }
            return o;
        }

        public static StreamState fromJson(JSONObject o) {
            StreamState s = new StreamState();
            if (o == null) {
                return s;
            }
            s.channel = o.optString("channel", "");
            s.on = "on".equals(o.optString("state", "off"));
            s.reason = o.optString("reason", "");
            JSONObject cfg = optObject(o, "config");
            s.configJson = cfg;
            if (cfg != null) {
                if (STREAM_VIDEO.equals(s.channel)) {
                    s.videoConfig = VideoConfig.fromJson(cfg);
                } else if (STREAM_MIC.equals(s.channel)) {
                    s.audioConfig = AudioConfig.fromJson(cfg, 44100, 1);
                } else if (STREAM_SPEAKER.equals(s.channel)) {
                    s.audioConfig = AudioConfig.fromJson(cfg, 48000, 2);
                }
            }
            return s;
        }
    }

    // ---------------------------------------------------------------------
    // STATS
    // ---------------------------------------------------------------------

    public static JSONObject buildStats(double fps, double videoKbps, double audioKbps, long droppedVideo,
                                        long droppedAudio, double rttMs, double mediaQueueMs) {
        JSONObject o = new JSONObject();
        put(o, "fps", round3(fps));
        put(o, "videoKbps", round3(videoKbps));
        put(o, "audioKbps", round3(audioKbps));
        put(o, "droppedVideo", droppedVideo);
        put(o, "droppedAudio", droppedAudio);
        put(o, "rttMs", round3(rttMs));
        put(o, "mediaQueueMs", round3(mediaQueueMs));
        return o;
    }

    private static double round3(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0;
        }
        return Math.round(v * 1000.0) / 1000.0;
    }

    // ---------------------------------------------------------------------
    // CONTROL
    // ---------------------------------------------------------------------

    public static JSONObject controlSetVideoConfig(int width, int height, int fps) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_SET_VIDEO_CONFIG);
        put(o, "width", width);
        put(o, "height", height);
        put(o, "fps", fps);
        return o;
    }

    public static JSONObject controlSwitchCamera() {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_SWITCH_CAMERA);
        return o;
    }

    /** 手机 → 电脑：设置电脑系统音量（0.0~1.0）。 */
    public static JSONObject controlSetPcVolume(double volume) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_SET_PC_VOLUME);
        put(o, "volume", Math.round(Math.max(0, Math.min(1, volume)) * 1000.0) / 1000.0);
        return o;
    }

    /** 手机 → 电脑：发送媒体键。key ∈ play_pause / next / prev / stop / mute。 */
    public static JSONObject controlMediaKey(String key) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_MEDIA_KEY);
        put(o, "key", key == null ? "" : key);
        return o;
    }

    /** 手机 → 电脑：快捷操作。action ∈ lock / show_desktop / task_manager / sleep / shutdown / restart / screenshot / explorer / settings / alt_tab / run / launch。 */
    public static JSONObject controlPcAction(String action) {
        return controlPcAction(action, null);
    }

    /** 手机 → 电脑：快捷操作（带目标，如 action=launch 时 target=browser/vscode/blender/terminal/explorer/settings）。 */
    public static JSONObject controlPcAction(String action, String target) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_PC_ACTION);
        put(o, "action", action == null ? "" : action);
        if (target != null && target.length() > 0) {
            put(o, "target", target);
        }
        return o;
    }

    /** 手机 → 电脑：拖动播放进度（毫秒）。 */
    public static JSONObject controlMediaSeek(long positionMs) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_MEDIA_SEEK);
        put(o, "positionMs", Math.max(0, positionMs));
        return o;
    }

    /** 手机 → 电脑：请求电脑全屏截图，电脑以 screenshot_data 回传。 */
    public static JSONObject controlPcScreenshot() {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_PC_SCREENSHOT);
        return o;
    }

    /** 剪贴板历史：手机向电脑拉取最近 20 条（请求无参数，响应见 {@link ClipboardHistory}）。 */
    public static JSONObject controlClipboardHistory() {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_CLIPBOARD_HISTORY);
        return o;
    }

    /** 双向剪贴板同步：text 为纯文本内容。 */
    public static JSONObject controlClipboard(String text) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_CLIPBOARD);
        put(o, "text", text == null ? "" : text);
        return o;
    }

    /** 电脑 → 手机：电脑截图数据（screenshot_data）。data 为 base64 编码的图片字节。 */
    public static class ScreenshotData {
        public String id = "";
        public String mime = "image/jpeg";
        public int width = 0;
        public int height = 0;
        public String data = "";
        public String error = "";

        public static ScreenshotData fromJson(JSONObject c) {
            ScreenshotData s = new ScreenshotData();
            if (c == null) {
                return s;
            }
            String i = c.optString("id", "");
            String m = c.optString("mime", "image/jpeg");
            String d = c.optString("data", "");
            String e = c.optString("error", "");
            s.id = i == null ? "" : i;
            s.mime = (m == null || m.length() == 0) ? "image/jpeg" : m;
            s.data = d == null ? "" : d;
            s.error = e == null ? "" : e;
            s.width = Math.max(0, c.optInt("width", 0));
            s.height = Math.max(0, c.optInt("height", 0));
            return s;
        }
    }

    /** 电脑 → 手机：播放状态（media_state）。含系统媒体会话的曲名/艺术家/进度/时长。 */
    public static class MediaState {
        public double volume = 0;       // 电脑系统音量 0..1
        public boolean playing = false; // 电脑是否正在输出声音
        public double level = 0;        // 系统输出电平 RMS 0..1（用于可视化）
        public double micLevel = 0;     // 手机麦克风输入到电脑后的电平 RMS 0..1（用于分贝显示）
        public boolean hasSession = false; // 是否存在系统媒体会话（可显示曲名/进度）
        public String title = "";       // 曲名
        public String artist = "";      // 艺术家
        public long positionMs = 0;     // 播放位置（毫秒）
        public long durationMs = 0;     // 总时长（毫秒）
        public String coverBase64 = "";  // 专辑封面 JPEG 的 base64（可能为空）
        public String coverHash = "";    // 封面哈希（none 表示无封面；用于避免重复解码）
        public boolean valid = false;   // 是否收到过 media_state
        public long updatedAtMs = 0;    // 本地接收时刻（SystemClock.elapsedRealtime）

        public static MediaState fromJson(JSONObject c) {
            return fromJson(c, null);
        }

        public static MediaState fromJson(JSONObject c, MediaState previous) {
            MediaState m = new MediaState();
            if (c == null) {
                return m;
            }
            double v = c.optDouble("volume", 0);
            double l = c.optDouble("level", 0);
            m.volume = Double.isNaN(v) ? 0 : Math.max(0, Math.min(1, v));
            m.level = Double.isNaN(l) ? 0 : Math.max(0, Math.min(1, l));
            double ml = c.optDouble("micLevel", 0);
            m.micLevel = Double.isNaN(ml) ? 0 : Math.max(0, Math.min(1, ml));
            m.playing = c.optBoolean("playing", false);
            m.hasSession = c.optBoolean("hasSession", false);
            String t = c.optString("title", "");
            String a = c.optString("artist", "");
            m.title = t == null ? "" : t;
            m.artist = a == null ? "" : a;
            m.positionMs = Math.max(0, c.optLong("positionMs", 0));
            m.durationMs = Math.max(0, c.optLong("durationMs", 0));
            String newHash = c.optString("coverHash", "");
            m.coverHash = newHash == null ? "" : newHash;
            if (c.has("cover")) {
                String cover = c.optString("cover", "");
                m.coverBase64 = cover == null ? "" : cover;
            } else if (previous != null) {
                m.coverBase64 = previous.coverBase64 == null ? "" : previous.coverBase64;
                if (m.coverHash.length() == 0) {
                    m.coverHash = previous.coverHash == null ? "" : previous.coverHash;
                }
            }
            m.valid = true;
            return m;
        }
    }

    /** 电脑 → 手机：电脑运行状态（pc_stats，全部为真实系统数据）。 */
    public static class PcStats {
        public double cpuPercent = 0;
        public int memUsedMb = 0;
        public int memTotalMb = 0;
        public long uptimeSec = 0;
        public double netDownKbps = 0;
        public double netUpKbps = 0;
        public double diskFreeGb = 0;
        public double diskTotalGb = 0;
        public int cpuFreqMhz = 0;
        public int cpuLogical = 0;
        public String pcName = "";
        public String osCaption = "";
        public double gpuPercent = 0;
        public double diskActivePercent = 0;
        public double diskReadKbps = 0;
        public double diskWriteKbps = 0;
        public String activeNicName = "";
        public double memCommitMb = 0;
        public double memCommitLimitMb = 0;
        public String statsSource = "";
        public boolean valid = false;
        public long updatedAtMs = 0;

        public static PcStats fromJson(JSONObject c) {
            PcStats s = new PcStats();
            if (c == null) {
                return s;
            }
            double cpu = c.optDouble("cpuPercent", 0);
            s.cpuPercent = Double.isNaN(cpu) ? 0 : Math.max(0, Math.min(100, cpu));
            s.memUsedMb = Math.max(0, c.optInt("memUsedMb", 0));
            s.memTotalMb = Math.max(0, c.optInt("memTotalMb", 0));
            s.uptimeSec = Math.max(0, c.optLong("uptimeSec", 0));
            double down = c.optDouble("netDownKbps", 0);
            double up = c.optDouble("netUpKbps", 0);
            s.netDownKbps = Double.isNaN(down) ? 0 : Math.max(0, down);
            s.netUpKbps = Double.isNaN(up) ? 0 : Math.max(0, up);
            double df = c.optDouble("diskFreeGb", 0);
            double dt = c.optDouble("diskTotalGb", 0);
            s.diskFreeGb = Double.isNaN(df) ? 0 : Math.max(0, df);
            s.diskTotalGb = Double.isNaN(dt) ? 0 : Math.max(0, dt);
            s.cpuFreqMhz = Math.max(0, c.optInt("cpuFreqMhz", 0));
            s.cpuLogical = Math.max(0, c.optInt("cpuLogical", 0));
            String nm = c.optString("pcName", "");
            String os = c.optString("osCaption", "");
            s.pcName = nm == null ? "" : nm;
            s.osCaption = os == null ? "" : os;
            double gpu = c.optDouble("gpuPercent", 0);
            double da = c.optDouble("diskActivePercent", 0);
            double dr = c.optDouble("diskReadKbps", 0);
            double dw = c.optDouble("diskWriteKbps", 0);
            s.gpuPercent = Double.isNaN(gpu) ? 0 : Math.max(0, Math.min(100, gpu));
            s.diskActivePercent = Double.isNaN(da) ? 0 : Math.max(0, Math.min(100, da));
            s.diskReadKbps = Double.isNaN(dr) ? 0 : Math.max(0, dr);
            s.diskWriteKbps = Double.isNaN(dw) ? 0 : Math.max(0, dw);
            String nic = c.optString("activeNicName", "");
            String src = c.optString("statsSource", "");
            s.activeNicName = nic == null ? "" : nic;
            s.statsSource = src == null ? "" : src;
            double mc = c.optDouble("memCommitMb", 0);
            double mcl = c.optDouble("memCommitLimitMb", 0);
            s.memCommitMb = Double.isNaN(mc) ? 0 : Math.max(0, mc);
            s.memCommitLimitMb = Double.isNaN(mcl) ? 0 : Math.max(0, mcl);
            s.valid = true;
            return s;
        }
    }

    /** 进程列表中的单条进程（全部来自电脑真实采样）。 */
    public static class ProcessInfo {
        public int pid = 0;
        public String name = "";
        public String app = "";
        public double cpu = 0;
        public double memMb = 0;
        public long startedAt = 0;
        public String window = "";
        public boolean prot = false;

        public static ProcessInfo fromJson(JSONObject o) {
            ProcessInfo p = new ProcessInfo();
            if (o == null) {
                return p;
            }
            p.pid = Math.max(0, o.optInt("pid", 0));
            String nm = o.optString("name", "");
            String ap = o.optString("app", "");
            String wd = o.optString("window", "");
            p.name = nm == null ? "" : nm;
            p.app = ap == null || ap.length() == 0 ? p.name : ap;
            p.window = wd == null ? "" : wd;
            double cpu = o.optDouble("cpu", 0);
            double mem = o.optDouble("memMb", 0);
            p.cpu = Double.isNaN(cpu) ? 0 : Math.max(0, Math.min(100, cpu));
            p.memMb = Double.isNaN(mem) ? 0 : Math.max(0, mem);
            p.startedAt = Math.max(0, o.optLong("startedAt", 0));
            p.prot = o.optBoolean("protected", false);
            return p;
        }
    }

    /** 电脑 → 手机：进程列表快照。 */
    public static class ProcessList {
        public final java.util.List<ProcessInfo> items = new java.util.ArrayList<ProcessInfo>();
        public int total = 0;
        public String sort = "cpu";
        public long updatedAtMs = 0;
        public boolean valid = false;

        public static ProcessList fromJson(JSONObject c) {
            ProcessList l = new ProcessList();
            if (c == null) {
                return l;
            }
            JSONArray arr = c.optJSONArray("processes");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) {
                        l.items.add(ProcessInfo.fromJson(o));
                    }
                }
            }
            l.total = Math.max(0, c.optInt("total", l.items.size()));
            String s = c.optString("sort", "cpu");
            l.sort = s == null || s.length() == 0 ? "cpu" : s;
            l.updatedAtMs = System.currentTimeMillis();
            l.valid = true;
            return l;
        }
    }

    // ---------------------------------------------------------------------
    // 米家智能家居模型（电脑端读取小米云端后的真实数据）
    // ---------------------------------------------------------------------

    /** 电脑 → 手机：米家登录状态。 */
    public static class MiJiaStatus {
        public boolean loggedIn = false;
        /** 凭证过期时间（Unix 毫秒，0 表示未登录）。 */
        public long expireMs = 0;
        public String error = "";
        public boolean valid = false;
        public long updatedAtMs = 0;

        public static MiJiaStatus fromJson(JSONObject c) {
            MiJiaStatus s = new MiJiaStatus();
            s.updatedAtMs = System.currentTimeMillis();
            if (c == null) {
                return s;
            }
            s.loggedIn = c.optBoolean("loggedIn", false);
            s.expireMs = Math.max(0, c.optLong("expireMs", 0));
            String e = c.optString("error", "");
            s.error = e == null ? "" : e;
            s.valid = true;
            return s;
        }
    }

    /** 电脑 → 手机：米家登录二维码（qrPng 为 base64 编码的 PNG）。 */
    public static class MiJiaQr {
        public boolean ok = false;
        public boolean loggedIn = false;
        public String loginUrl = "";
        public String qrPng = "";
        public String error = "";

        public static MiJiaQr fromJson(JSONObject c) {
            MiJiaQr q = new MiJiaQr();
            if (c == null) {
                return q;
            }
            q.ok = c.optBoolean("ok", false);
            q.loggedIn = c.optBoolean("loggedIn", false);
            String u = c.optString("loginUrl", "");
            String p = c.optString("qrPng", "");
            String e = c.optString("error", "");
            q.loginUrl = u == null ? "" : u;
            q.qrPng = p == null ? "" : p;
            q.error = e == null ? "" : e;
            return q;
        }
    }

    /** 电脑 → 手机：扫码轮询状态（pending / ok / expired / error）。 */
    public static class MiJiaPoll {
        public String status = "pending";
        public String error = "";

        public static MiJiaPoll fromJson(JSONObject c) {
            MiJiaPoll p = new MiJiaPoll();
            if (c == null) {
                return p;
            }
            String s = c.optString("status", "pending");
            p.status = s == null || s.length() == 0 ? "pending" : s;
            String e = c.optString("error", "");
            p.error = e == null ? "" : e;
            return p;
        }
    }

    /** 米家设备单条（did 为小米云端唯一标识，siid/piid 为默认开关属性）。 */
    public static class MiJiaDevice {
        public String did = "";
        public String name = "";
        public String model = "";
        public boolean online = true;
        public String localip = "";
        public int siid = 2;
        public int piid = 1;
        /** 最近一次从云端回读到的开关值（hasPower=false 表示尚未读到，界面不做猜测）。 */
        public boolean hasPower = false;
        public boolean power = false;

        public static MiJiaDevice fromJson(JSONObject o) {
            MiJiaDevice d = new MiJiaDevice();
            if (o == null) {
                return d;
            }
            String did = o.optString("did", "");
            String nm = o.optString("name", "");
            String md = o.optString("model", "");
            String ip = o.optString("localip", "");
            d.did = did == null ? "" : did;
            d.name = nm == null || nm.length() == 0 ? d.did : nm;
            d.model = md == null ? "" : md;
            d.localip = ip == null ? "" : ip;
            d.online = o.optBoolean("online", true);
            int siid = o.optInt("siid", 2);
            int piid = o.optInt("piid", 1);
            d.siid = siid <= 0 ? 2 : siid;
            d.piid = piid <= 0 ? 1 : piid;
            // 电脑端随设备列表批量回读的开关状态（1.2.38 起，云端一次往返带回）
            d.hasPower = o.optBoolean("hasPower", false);
            d.power = o.optBoolean("power", false);
            return d;
        }
    }

    /** 电脑 → 手机：米家设备列表快照。 */
    public static class MiJiaDevices {
        public final java.util.List<MiJiaDevice> items = new java.util.ArrayList<MiJiaDevice>();
        public int total = 0;
        public String error = "";
        public boolean valid = false;
        public long updatedAtMs = 0;

        public static MiJiaDevices fromJson(JSONObject c) {
            MiJiaDevices l = new MiJiaDevices();
            l.updatedAtMs = System.currentTimeMillis();
            if (c == null) {
                return l;
            }
            JSONArray arr = c.optJSONArray("devices");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) {
                        l.items.add(MiJiaDevice.fromJson(o));
                    }
                }
            }
            l.total = Math.max(0, c.optInt("total", l.items.size()));
            String e = c.optString("error", "");
            l.error = e == null ? "" : e;
            l.valid = true;
            return l;
        }

        /** 按 did 查找设备（找不到返回 null）。 */
        public MiJiaDevice find(String did) {
            if (did == null) {
                return null;
            }
            for (MiJiaDevice d : items) {
                if (did.equals(d.did)) {
                    return d;
                }
            }
            return null;
        }
    }

    /** 电脑 → 手机：米家属性回读结果（value 为云端原样返回的布尔/数值/字符串）。 */
    public static class MiJiaProp {
        public String did = "";
        public int siid = 2;
        public int piid = 1;
        public boolean ok = false;
        public boolean hasValue = false;
        public Object value = null;
        public String error = "";

        public static MiJiaProp fromJson(JSONObject c) {
            MiJiaProp p = new MiJiaProp();
            if (c == null) {
                return p;
            }
            String did = c.optString("did", "");
            p.did = did == null ? "" : did;
            int siid = c.optInt("siid", 2);
            int piid = c.optInt("piid", 1);
            p.siid = siid <= 0 ? 2 : siid;
            p.piid = piid <= 0 ? 1 : piid;
            p.ok = c.optBoolean("ok", false);
            Object v = c.opt("value");
            if (v != null && v != JSONObject.NULL) {
                p.value = v;
                p.hasValue = true;
            }
            String e = c.optString("error", "");
            p.error = e == null ? "" : e;
            return p;
        }

        /** 属性值按开关语义解释：布尔原样，数值 >0 / 字符串 "true" 视为开。 */
        public boolean boolValue(boolean fallback) {
            if (!hasValue) {
                return fallback;
            }
            if (value instanceof Boolean) {
                return (Boolean) value;
            }
            if (value instanceof Number) {
                return ((Number) value).doubleValue() > 0.5;
            }
            return "true".equalsIgnoreCase(String.valueOf(value));
        }
    }

    /** 电脑 → 手机：剪贴板历史快照（纯文本，最新在前，已去重）。 */
    public static class ClipboardHistory {
        public final java.util.List<Entry> items = new java.util.ArrayList<Entry>();
        public long updatedAtMs = 0;

        public static ClipboardHistory fromJson(JSONObject c) {
            ClipboardHistory h = new ClipboardHistory();
            if (c == null) {
                return h;
            }
            JSONArray arr = c.optJSONArray("items");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) {
                        continue;
                    }
                    String text = o.optString("text", "");
                    if (text == null || text.length() == 0) {
                        continue;
                    }
                    Entry e = new Entry();
                    e.text = text;
                    e.ts = o.optLong("ts", 0);
                    String src = o.optString("source", "pc");
                    e.source = src == null || src.length() == 0 ? "pc" : src;
                    h.items.add(e);
                }
            }
            h.updatedAtMs = System.currentTimeMillis();
            return h;
        }

        /** 单条剪贴板历史（source：pc = 电脑复制，phone = 手机复制）。 */
        public static class Entry {
            public String text = "";
            public long ts = 0;
            public String source = "pc";
        }
    }

    public static JSONObject controlSetCamera(String facing) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_SET_CAMERA);
        put(o, "facing", facing);
        return o;
    }

    public static JSONObject controlSetTorch(boolean on) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_SET_TORCH);
        put(o, "on", on);
        return o;
    }

    public static JSONObject controlSetMicConfig(int sampleRate) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_SET_MIC_CONFIG);
        put(o, "sampleRate", sampleRate);
        return o;
    }

    public static JSONObject controlSetSpeakerConfig(int sampleRate, int channels) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_SET_SPEAKER_CONFIG);
        put(o, "sampleRate", sampleRate);
        put(o, "channels", channels);
        return o;
    }

    public static JSONObject controlSetSpeakerVolume(double volume) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_SET_SPEAKER_VOLUME);
        put(o, "volume", volume);
        return o;
    }

    public static JSONObject controlRequestKeyframe() {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_REQUEST_KEYFRAME);
        return o;
    }

    /** 手机请求电脑进程列表：sort ∈ cpu/mem/name/pid，limit 为条数上限。 */
    public static JSONObject controlProcessList(String sort, int limit) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_PROCESS_LIST);
        put(o, "sort", sort == null || sort.length() == 0 ? "cpu" : sort);
        put(o, "limit", limit);
        return o;
    }

    /** 手机请求结束电脑上的某个进程。 */
    public static JSONObject controlProcessKill(int pid) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_PROCESS_KILL);
        put(o, "pid", pid);
        return o;
    }

    // ---------------------------------------------------------------------
    // 米家智能家居（电脑端访问小米云端，手机端只做遥控）
    // ---------------------------------------------------------------------

    /** 手机 → 电脑：查询米家登录状态。 */
    public static JSONObject controlMijiaStatus() {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_MIJIA_STATUS);
        return o;
    }

    /** 手机 → 电脑：请求扫码登录（电脑回 mijia_qr，带二维码 PNG）。 */
    public static JSONObject controlMijiaLogin() {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_MIJIA_LOGIN);
        return o;
    }

    /** 手机 → 电脑：轮询一次扫码结果。 */
    public static JSONObject controlMijiaPoll() {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_MIJIA_POLL);
        return o;
    }

    /** 手机 → 电脑：拉取米家设备列表。 */
    public static JSONObject controlMijiaDevices() {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_MIJIA_DEVICES);
        return o;
    }

    /** 手机 → 电脑：读取米家设备属性（默认开关属性 siid=2 / piid=1）。 */
    public static JSONObject controlMijiaGet(String did, int siid, int piid) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_MIJIA_GET);
        put(o, "did", did == null ? "" : did);
        put(o, "siid", siid <= 0 ? 2 : siid);
        put(o, "piid", piid <= 0 ? 1 : piid);
        return o;
    }

    /** 手机 → 电脑：设置米家设备属性（value 可为 Boolean / 数值）。 */
    public static JSONObject controlMijiaSet(String did, int siid, int piid, Object value) {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_MIJIA_SET);
        put(o, "did", did == null ? "" : did);
        put(o, "siid", siid <= 0 ? 2 : siid);
        put(o, "piid", piid <= 0 ? 1 : piid);
        if (value != null) {
            put(o, "value", value);
        }
        return o;
    }

    /** 手机 → 电脑：退出米家登录（清除电脑端本地凭证）。 */
    public static JSONObject controlMijiaLogout() {
        JSONObject o = new JSONObject();
        put(o, "command", CMD_MIJIA_LOGOUT);
        return o;
    }

    // ---------------------------------------------------------------------
    // ERROR / BYE
    // ---------------------------------------------------------------------

    public static JSONObject buildError(String code, String message) {
        JSONObject o = new JSONObject();
        put(o, "code", code == null ? "" : code);
        if (message != null) {
            put(o, "message", message);
        }
        return o;
    }

    public static JSONObject buildBye(String reason) {
        JSONObject o = new JSONObject();
        put(o, "reason", reason == null ? "" : reason);
        return o;
    }

    public static String parseByeReason(JSONObject o) {
        return o == null ? "" : o.optString("reason", "");
    }

    // ---------------------------------------------------------------------
    // 发现（UDP）
    // ---------------------------------------------------------------------

    public static JSONObject buildProbe(String role, String deviceId) {
        JSONObject o = new JSONObject();
        put(o, "pb", Protocol.DISCOVER_PB);
        put(o, "protocol", Protocol.VERSION);
        put(o, "kind", "probe");
        put(o, "role", role == null ? Protocol.ROLE_ANDROID : role);
        put(o, "deviceId", deviceId == null ? "" : deviceId);
        return o;
    }

    public static JSONObject buildAnnounce(String listenerRole, String serverId, String name, String ip, int tcpPort,
                                           boolean pinRequired, String appVersion) {
        JSONObject o = new JSONObject();
        put(o, "pb", Protocol.DISCOVER_PB);
        put(o, "protocol", Protocol.VERSION);
        put(o, "kind", "announce");
        put(o, "listenerRole", listenerRole == null ? Protocol.ROLE_WINDOWS : listenerRole);
        put(o, "serverId", serverId == null ? "" : serverId);
        put(o, "name", name == null ? "" : name);
        put(o, "ip", ip == null ? "" : ip);
        put(o, "tcpPort", tcpPort);
        put(o, "pinRequired", pinRequired);
        put(o, "appVersion", appVersion == null ? "" : appVersion);
        return o;
    }

    public static class Announce {
        public String listenerRole = "";
        public String serverId = "";
        public String name = "";
        public String ip = "";
        public int tcpPort = Protocol.TCP_PORT;
        public boolean pinRequired = false;
        public String appVersion = "";

        public JSONObject toJson() {
            return buildAnnounce(listenerRole, serverId, name, ip, tcpPort, pinRequired, appVersion);
        }

        /** 解析 announce；pb/protocol/kind 不匹配返回 null。 */
        public static Announce fromJson(JSONObject o) {
            if (o == null) {
                return null;
            }
            if (!Protocol.DISCOVER_PB.equals(o.optString("pb", ""))) {
                return null;
            }
            if (o.optInt("protocol", 0) != Protocol.VERSION) {
                return null;
            }
            if (!"announce".equals(o.optString("kind", ""))) {
                return null;
            }
            Announce a = new Announce();
            a.listenerRole = o.optString("listenerRole", "");
            a.serverId = o.optString("serverId", "");
            a.name = o.optString("name", "");
            a.ip = o.optString("ip", "");
            a.tcpPort = o.optInt("tcpPort", Protocol.TCP_PORT);
            a.pinRequired = o.optBoolean("pinRequired", false);
            a.appVersion = o.optString("appVersion", "");
            return a;
        }
    }

    public static class Probe {
        public String role = "";
        public String deviceId = "";

        public JSONObject toJson() {
            return buildProbe(role, deviceId);
        }

        /** 解析 probe；不是 probe 返回 null。 */
        public static Probe fromJson(JSONObject o) {
            if (o == null) {
                return null;
            }
            if (!Protocol.DISCOVER_PB.equals(o.optString("pb", ""))) {
                return null;
            }
            if (o.optInt("protocol", 0) != Protocol.VERSION) {
                return null;
            }
            if (!"probe".equals(o.optString("kind", ""))) {
                return null;
            }
            Probe p = new Probe();
            p.role = o.optString("role", "");
            p.deviceId = o.optString("deviceId", "");
            return p;
        }
    }

    /**
     * 解析二维码配对 URI：phonebridge://pair?ip=..&port=..&pin=..&id=..&name=..[&bt=..&btn=..]。
     * 同时支持 Wi-Fi 局域网（ip/port）与蓝牙（bt=电脑蓝牙 MAC，btn=电脑蓝牙名称）两种链路：
     * 只要带 ip 或 bt 任一即可；两者都带时由界面让用户选择连接方式。非法返回 null。
     */
    public static PairUri parsePairUri(String uri) {
        if (uri == null) {
            return null;
        }
        String s = uri.trim();
        String prefix = "phonebridge://pair";
        if (!s.startsWith(prefix)) {
            return null;
        }
        String query = "";
        int q = s.indexOf('?');
        if (q >= 0) {
            query = s.substring(q + 1);
        }
        String ip = "", pin = "", id = "", name = "", bt = "", btName = "";
        int port = Protocol.TCP_PORT;
        boolean portInvalid = false;
        String[] parts = query.split("&");
        for (int i = 0; i < parts.length; i++) {
            String kv = parts[i];
            if (kv.length() == 0) {
                continue;
            }
            int eq = kv.indexOf('=');
            String k = eq >= 0 ? kv.substring(0, eq) : kv;
            String v = eq >= 0 ? kv.substring(eq + 1) : "";
            try {
                if ("ip".equals(k)) {
                    ip = urlDecode(v);
                } else if ("port".equals(k)) {
                    try {
                        port = Integer.parseInt(urlDecode(v));
                    } catch (NumberFormatException nfe) {
                        portInvalid = true;
                    }
                } else if ("pin".equals(k)) {
                    pin = urlDecode(v);
                } else if ("id".equals(k)) {
                    id = urlDecode(v);
                } else if ("name".equals(k)) {
                    name = urlDecode(v);
                } else if ("bt".equals(k)) {
                    bt = normalizeBtMac(urlDecode(v));
                } else if ("btn".equals(k)) {
                    btName = urlDecode(v);
                }
            } catch (Exception ignore) {
                // 单个字段非法时忽略该字段
            }
        }
        if (portInvalid || (ip.length() == 0 && bt.length() == 0) || port <= 0 || port > 65535) {
            return null;
        }
        PairUri p = new PairUri();
        p.ip = ip;
        p.port = port;
        p.pin = pin;
        p.id = id;
        p.name = name;
        p.bt = bt;
        p.btName = btName;
        return p;
    }

    /** 规范化蓝牙 MAC：接受 AA:BB:CC:DD:EE:FF / aa-bb-... / 12 位无分隔十六进制；非法返回空串。 */
    public static String normalizeBtMac(String raw) {
        if (raw == null) {
            return "";
        }
        String hex = raw.replace(":", "").replace("-", "").replace(" ", "").trim().toUpperCase(java.util.Locale.US);
        if (hex.length() != 12) {
            return "";
        }
        for (int i = 0; i < 12; i++) {
            char c = hex.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'))) {
                return "";
            }
        }
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) sb.append(':');
            sb.append(hex.charAt(i)).append(hex.charAt(i + 1));
        }
        return sb.toString();
    }

    public static class PairUri {
        public String ip = "";
        public int port = Protocol.TCP_PORT;
        public String pin = "";
        public String id = "";
        public String name = "";
        /** 电脑蓝牙适配器 MAC（AA:BB:CC:DD:EE:FF），空串表示二维码未包含蓝牙信息。 */
        public String bt = "";
        /** 电脑蓝牙名称（可选，用于选择连接方式时展示）。 */
        public String btName = "";
    }

    /** 仅解码 %XX 与 '+'（application/x-www-form-urlencoded）。 */
    private static String urlDecode(String s) {
        if (s.indexOf('%') < 0 && s.indexOf('+') < 0) {
            return s;
        }
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '+') {
                bos.write(' ');
            } else if (c == '%' && i + 2 < s.length()) {
                try {
                    bos.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                } catch (NumberFormatException e) {
                    bos.write('%');
                }
            } else {
                try {
                    bos.write(String.valueOf(c).getBytes(UTF8));
                } catch (Exception e) {
                    bos.write('?');
                }
            }
        }
        try {
            return new String(bos.toByteArray(), UTF8);
        } catch (Exception e) {
            return s;
        }
    }
}

package com.dianxing.phonebridge.protocol;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 消息 JSON 构造/解析往返测试，以及未知字段忽略、发现包与配对 URI 解析。 */
public class MessagesTest {

    @Test
    public void helloRoundTrip() throws Exception {
        Messages.Hello h = new Messages.Hello();
        h.role = Protocol.ROLE_ANDROID;
        h.deviceId = "android-3f2a9c1b7d4e5f60";
        h.name = "Redmi Note 9";
        h.model = "Redmi Note 9";
        h.osVersion = "6.0.1";
        h.sdk = 23;
        h.appVersion = "1.0.0";
        h.pin = "1234";
        h.mic = true;
        h.speaker = true;
        h.config.video = new Messages.VideoConfig(1280, 720, 30, 90, false);
        h.config.mic = new Messages.AudioConfig(44100, 1);
        h.config.speaker = new Messages.AudioConfig(48000, 2);

        byte[] bytes = Messages.toBytes(h.toJson());
        JSONObject raw = Messages.toJsonObject(bytes);
        assertEquals(1, raw.getInt("protocol"));
        assertEquals("android", raw.getString("role"));
        assertEquals("mjpeg", raw.getJSONObject("capabilities").getJSONArray("video").getString(0));

        Messages.Hello back = Messages.Hello.fromJson(Messages.parseQuietly(bytes));
        assertEquals(Protocol.VERSION, back.protocol);
        assertEquals("android", back.role);
        assertEquals("android-3f2a9c1b7d4e5f60", back.deviceId);
        assertEquals("Redmi Note 9", back.name);
        assertEquals("6.0.1", back.osVersion);
        assertEquals(23, back.sdk);
        assertEquals("1234", back.pin);
        assertEquals(1, back.videoFormats.size());
        assertEquals("mjpeg", back.videoFormats.get(0));
        assertTrue(back.mic);
        assertTrue(back.speaker);
        assertEquals(1280, back.config.video.width);
        assertEquals(720, back.config.video.height);
        assertEquals(30, back.config.video.fps);
        assertEquals("mjpeg", back.config.video.format);
        assertEquals(44100, back.config.mic.sampleRate);
        assertEquals(1, back.config.mic.channels);
        assertEquals("pcm_s16le", back.config.mic.format);
        assertEquals(48000, back.config.speaker.sampleRate);
        assertEquals(2, back.config.speaker.channels);
    }

    @Test
    public void helloIgnoresUnknownFields() throws Exception {
        JSONObject o = new JSONObject();
        o.put("protocol", 1);
        o.put("role", "windows");
        o.put("deviceId", "windows-a1b2c3d4e5f60718");
        o.put("name", "DESKTOP-ABC");
        o.put("appVersion", "1.0.0");
        o.put("futureField", "should-be-ignored");
        JSONObject caps = new JSONObject();
        caps.put("video", new JSONArray().put("mjpeg"));
        caps.put("mic", true);
        caps.put("speaker", false);
        caps.put("futureCap", 123);
        o.put("capabilities", caps);
        JSONObject cfg = new JSONObject();
        cfg.put("video", new JSONObject().put("width", 640).put("height", 480).put("fps", 15).put("format", "mjpeg").put("rotation", 90).put("mirror", true).put("unknown", 1));
        cfg.put("mic", new JSONObject().put("sampleRate", 16000).put("channels", 1).put("format", "pcm_s16le"));
        cfg.put("speaker", new JSONObject().put("sampleRate", 48000).put("channels", 2).put("format", "pcm_s16le"));
        cfg.put("extra", "x");
        o.put("config", cfg);

        Messages.Hello h = Messages.Hello.fromJson(o);
        assertEquals("windows", h.role);
        assertEquals("DESKTOP-ABC", h.name);
        assertEquals("", h.pin); // 缺省为空串
        assertFalse(h.speaker);
        assertEquals(640, h.config.video.width);
        assertEquals(15, h.config.video.fps);
        assertEquals(90, h.config.video.rotation);
        assertTrue(h.config.video.mirror);
        assertEquals(16000, h.config.mic.sampleRate);
    }

    @Test
    public void helloAckSuccessRoundTrip() throws Exception {
        Messages.HelloAck a = new Messages.HelloAck();
        a.ok = true;
        a.serverId = "windows-a1b2c3d4e5f60718";
        a.name = "DESKTOP-ABC";
        a.sessionId = "6f1c2a3e-5b7d-4a90-9e21-0c3d4e5f6071";
        a.pinRequired = true;
        a.serverTimeMs = 1798265236000L;
        a.config.video = new Messages.VideoConfig(1280, 720, 30, 0, false);
        a.config.speaker = new Messages.AudioConfig(48000, 2);
        a.config.mic = new Messages.AudioConfig(44100, 1);

        byte[] bytes = Messages.toBytes(a.toJson());
        Messages.HelloAck back = Messages.HelloAck.fromJson(Messages.toJsonObject(bytes));
        assertEquals(1, back.protocol);
        assertTrue(back.ok);
        assertEquals("windows-a1b2c3d4e5f60718", back.serverId);
        assertEquals("DESKTOP-ABC", back.name);
        assertEquals("6f1c2a3e-5b7d-4a90-9e21-0c3d4e5f6071", back.sessionId);
        assertTrue(back.pinRequired);
        assertEquals(1798265236000L, back.serverTimeMs);
        assertEquals(1280, back.config.video.width);
        assertEquals(48000, back.config.speaker.sampleRate);
        assertEquals(2, back.config.speaker.channels);
    }

    @Test
    public void helloAckFailureRoundTrip() throws Exception {
        Messages.HelloAck a = new Messages.HelloAck();
        a.ok = false;
        a.code = "pin_invalid";
        a.message = "PIN 不正确";
        JSONObject raw = Messages.toJsonObject(Messages.toBytes(a.toJson()));
        assertEquals(1, raw.getInt("protocol"));
        assertFalse(raw.getBoolean("ok"));
        assertEquals("pin_invalid", raw.getString("code"));
        assertEquals("PIN 不正确", raw.getString("message"));
        assertFalse(raw.has("serverId"));

        Messages.HelloAck back = Messages.HelloAck.fromJson(raw);
        assertFalse(back.ok);
        assertEquals("pin_invalid", back.code);
        assertEquals("PIN 不正确", back.message);
    }

    @Test
    public void streamStateVideoRoundTrip() throws Exception {
        Messages.VideoConfig vc = new Messages.VideoConfig(1280, 720, 30, 90, true);
        Messages.StreamState s = Messages.StreamState.video(vc);
        JSONObject raw = Messages.toJsonObject(Messages.toBytes(s.toJson()));
        assertEquals("video", raw.getString("channel"));
        assertEquals("on", raw.getString("state"));
        JSONObject cfg = raw.getJSONObject("config");
        assertEquals(1280, cfg.getInt("width"));
        assertEquals(720, cfg.getInt("height"));
        assertEquals(30, cfg.getInt("fps"));
        assertEquals("mjpeg", cfg.getString("format"));
        assertEquals(90, cfg.getInt("rotation"));
        assertTrue(cfg.getBoolean("mirror"));

        Messages.StreamState back = Messages.StreamState.fromJson(raw);
        assertEquals("video", back.channel);
        assertTrue(back.on);
        assertNotNull(back.videoConfig);
        assertNull(back.audioConfig);
        assertEquals(1280, back.videoConfig.width);
        assertEquals(720, back.videoConfig.height);
        assertEquals(30, back.videoConfig.fps);
        assertEquals(90, back.videoConfig.rotation);
        assertTrue(back.videoConfig.mirror);
    }

    @Test
    public void streamStateOffOmitsConfig() throws Exception {
        Messages.StreamState s = Messages.StreamState.videoOff("camera_in_use");
        JSONObject raw = Messages.toJsonObject(Messages.toBytes(s.toJson()));
        assertEquals("video", raw.getString("channel"));
        assertEquals("off", raw.getString("state"));
        assertFalse(raw.has("config"));
        assertEquals("camera_in_use", raw.getString("reason"));

        Messages.StreamState back = Messages.StreamState.fromJson(raw);
        assertFalse(back.on);
        assertEquals("camera_in_use", back.reason);
        assertNull(back.videoConfig);
    }

    @Test
    public void streamStateAudioRoundTrip() throws Exception {
        Messages.StreamState mic = Messages.StreamState.mic(new Messages.AudioConfig(48000, 1));
        JSONObject rawMic = Messages.toJsonObject(Messages.toBytes(mic.toJson()));
        assertEquals("microphone", rawMic.getString("channel"));
        assertEquals("on", rawMic.getString("state"));
        assertEquals(48000, rawMic.getJSONObject("config").getInt("sampleRate"));
        assertEquals(1, rawMic.getJSONObject("config").getInt("channels"));
        assertEquals("pcm_s16le", rawMic.getJSONObject("config").getString("format"));
        Messages.StreamState micBack = Messages.StreamState.fromJson(rawMic);
        assertNotNull(micBack.audioConfig);
        assertEquals(48000, micBack.audioConfig.sampleRate);
        assertEquals(1, micBack.audioConfig.channels);

        Messages.StreamState spk = Messages.StreamState.speaker(new Messages.AudioConfig(44100, 2));
        JSONObject rawSpk = Messages.toJsonObject(Messages.toBytes(spk.toJson()));
        assertEquals("speaker", rawSpk.getString("channel"));
        Messages.StreamState spkBack = Messages.StreamState.fromJson(rawSpk);
        assertEquals(44100, spkBack.audioConfig.sampleRate);
        assertEquals(2, spkBack.audioConfig.channels);
        assertNull(spkBack.videoConfig);

        JSONObject micOff = Messages.toJsonObject(Messages.toBytes(Messages.StreamState.micOff(null).toJson()));
        assertEquals("off", micOff.getString("state"));
        assertFalse(micOff.has("config"));
        assertFalse(micOff.has("reason"));
    }

    @Test
    public void statsBuildAndParse() throws Exception {
        JSONObject o = Messages.buildStats(29.44, 2310.55, 705.62, 3, 7, 8.24, 40.0);
        JSONObject back = Messages.toJsonObject(Messages.toBytes(o));
        assertEquals(29.44, back.getDouble("fps"), 1e-9);
        assertEquals(2310.55, back.getDouble("videoKbps"), 1e-9);
        assertEquals(705.62, back.getDouble("audioKbps"), 1e-9);
        assertEquals(3, back.getInt("droppedVideo"));
        assertEquals(7, back.getInt("droppedAudio"));
        assertEquals(8.24, back.getDouble("rttMs"), 1e-9);
        assertEquals(40.0, back.getDouble("mediaQueueMs"), 1e-9);
    }

    @Test
    public void mediaStateCarriesCoverWhenOmittedAndClearsWhenEmpty() throws Exception {
        JSONObject withCover = new JSONObject();
        withCover.put("command", "media_state");
        withCover.put("title", "和解");
        withCover.put("artist", "刀酱");
        withCover.put("coverHash", "abc123");
        withCover.put("cover", "aGVsbG8=");
        withCover.put("durationMs", 210000L);

        Messages.MediaState first = Messages.MediaState.fromJson(withCover);
        assertEquals("和解", first.title);
        assertEquals("abc123", first.coverHash);
        assertEquals("aGVsbG8=", first.coverBase64);
        assertEquals(210000L, first.durationMs);

        // 后续 400ms 的 media_state 不再带 cover 时沿用上一张封面，避免反复解码/闪烁
        JSONObject noCover = new JSONObject();
        noCover.put("command", "media_state");
        noCover.put("title", "和解");
        noCover.put("coverHash", "abc123");
        noCover.put("positionMs", 1000L);
        Messages.MediaState second = Messages.MediaState.fromJson(noCover, first);
        assertEquals("aGVsbG8=", second.coverBase64);
        assertEquals("abc123", second.coverHash);
        assertEquals(1000L, second.positionMs);

        // 切到无封面曲目时 PC 会显式发空 cover，此时必须清掉旧封面
        JSONObject cleared = new JSONObject();
        cleared.put("command", "media_state");
        cleared.put("title", "另一首");
        cleared.put("coverHash", "none");
        cleared.put("cover", "");
        Messages.MediaState third = Messages.MediaState.fromJson(cleared, second);
        assertEquals("", third.coverBase64);
        assertEquals("none", third.coverHash);
    }

    @Test
    public void controlBuilders() throws Exception {
        JSONObject c1 = Messages.controlSetVideoConfig(640, 480, 30);
        assertEquals("set_video_config", c1.getString("command"));
        assertEquals(640, c1.getInt("width"));
        assertEquals(480, c1.getInt("height"));
        assertEquals(30, c1.getInt("fps"));

        JSONObject c2 = Messages.controlSwitchCamera();
        assertEquals("switch_camera", c2.getString("command"));

        JSONObject c3 = Messages.controlSetCamera("front");
        assertEquals("set_camera", c3.getString("command"));
        assertEquals("front", c3.getString("facing"));

        JSONObject c4 = Messages.controlSetTorch(true);
        assertEquals("set_torch", c4.getString("command"));
        assertTrue(c4.getBoolean("on"));

        JSONObject c5 = Messages.controlSetMicConfig(16000);
        assertEquals("set_mic_config", c5.getString("command"));
        assertEquals(16000, c5.getInt("sampleRate"));

        JSONObject c6 = Messages.controlSetSpeakerConfig(44100, 2);
        assertEquals("set_speaker_config", c6.getString("command"));
        assertEquals(44100, c6.getInt("sampleRate"));
        assertEquals(2, c6.getInt("channels"));

        JSONObject c7 = Messages.controlSetSpeakerVolume(0.35);
        assertEquals("set_speaker_volume", c7.getString("command"));
        assertEquals(0.35, c7.getDouble("volume"), 1e-9);

        JSONObject c8 = Messages.controlRequestKeyframe();
        assertEquals("request_keyframe", c8.getString("command"));
    }

    @Test
    public void errorAndByeRoundTrip() throws Exception {
        JSONObject err = Messages.buildError("camera_in_use", "摄像头被其他应用占用");
        JSONObject errBack = Messages.toJsonObject(Messages.toBytes(err));
        assertEquals("camera_in_use", errBack.getString("code"));
        assertEquals("摄像头被其他应用占用", errBack.getString("message"));

        JSONObject bye = Messages.buildBye("user_disconnect");
        JSONObject byeBack = Messages.toJsonObject(Messages.toBytes(bye));
        assertEquals("user_disconnect", Messages.parseByeReason(byeBack));
        assertEquals("", Messages.parseByeReason(null));
    }

    @Test
    public void discoveryProbeRoundTrip() throws Exception {
        JSONObject probe = Messages.buildProbe(Protocol.ROLE_ANDROID, "android-3f2a9c1b7d4e5f60");
        JSONObject raw = Messages.toJsonObject(Messages.toBytes(probe));
        assertEquals("discover", raw.getString("pb"));
        assertEquals(1, raw.getInt("protocol"));
        assertEquals("probe", raw.getString("kind"));
        assertEquals("android", raw.getString("role"));
        assertEquals("android-3f2a9c1b7d4e5f60", raw.getString("deviceId"));

        Messages.Probe p = Messages.Probe.fromJson(raw);
        assertNotNull(p);
        assertEquals("android", p.role);
        assertEquals("android-3f2a9c1b7d4e5f60", p.deviceId);
    }

    @Test
    public void discoveryAnnounceRoundTrip() throws Exception {
        JSONObject ann = Messages.buildAnnounce("windows", "windows-a1b2c3d4e5f60718", "DESKTOP-ABC", "192.168.1.20",
                47811, true, "1.0.0");
        JSONObject raw = Messages.toJsonObject(Messages.toBytes(ann));
        assertEquals("discover", raw.getString("pb"));
        assertEquals(1, raw.getInt("protocol"));
        assertEquals("announce", raw.getString("kind"));
        assertEquals("windows", raw.getString("listenerRole"));
        assertEquals("windows-a1b2c3d4e5f60718", raw.getString("serverId"));
        assertEquals("DESKTOP-ABC", raw.getString("name"));
        assertEquals("192.168.1.20", raw.getString("ip"));
        assertEquals(47811, raw.getInt("tcpPort"));
        assertTrue(raw.getBoolean("pinRequired"));
        assertEquals("1.0.0", raw.getString("appVersion"));

        Messages.Announce a = Messages.Announce.fromJson(raw);
        assertNotNull(a);
        assertEquals("windows", a.listenerRole);
        assertEquals("windows-a1b2c3d4e5f60718", a.serverId);
        assertEquals("DESKTOP-ABC", a.name);
        assertEquals("192.168.1.20", a.ip);
        assertEquals(47811, a.tcpPort);
        assertTrue(a.pinRequired);
        assertEquals("1.0.0", a.appVersion);
        assertFalse(a.toJson().has("unknown"));
    }

    @Test
    public void discoveryParsersRejectMismatchedOrUnknownType() throws Exception {
        // 未知 kind
        JSONObject other = new JSONObject();
        other.put("pb", "discover");
        other.put("protocol", 1);
        other.put("kind", "something");
        assertNull(Messages.Probe.fromJson(other));
        assertNull(Messages.Announce.fromJson(other));

        // pb 不匹配
        JSONObject badPb = new JSONObject();
        badPb.put("pb", "other");
        badPb.put("protocol", 1);
        badPb.put("kind", "announce");
        assertNull(Messages.Announce.fromJson(badPb));

        // protocol 不匹配
        JSONObject badProto = new JSONObject();
        badProto.put("pb", "discover");
        badProto.put("protocol", 2);
        badProto.put("kind", "probe");
        assertNull(Messages.Probe.fromJson(badProto));

        // announce 容忍未知字段与缺失可选字段
        JSONObject ann = new JSONObject();
        ann.put("pb", "discover");
        ann.put("protocol", 1);
        ann.put("kind", "announce");
        ann.put("serverId", "windows-0000000000000001");
        ann.put("name", "PC");
        ann.put("extraField", "ignored");
        Messages.Announce a = Messages.Announce.fromJson(ann);
        assertNotNull(a);
        assertEquals("windows-0000000000000001", a.serverId);
        assertFalse(a.pinRequired);
        assertEquals(Protocol.TCP_PORT, a.tcpPort);
        assertNull(Messages.Announce.fromJson(null));
    }

    @Test
    public void videoConfigCompareHelpers() {
        Messages.VideoConfig a = new Messages.VideoConfig(1280, 720, 30, 90, false);
        Messages.VideoConfig b = new Messages.VideoConfig(1280, 720, 30, 90, false);
        Messages.VideoConfig c = new Messages.VideoConfig(1280, 720, 24, 90, false);
        assertTrue(a.sameStream(b));
        assertTrue(a.sameDisplay(b));
        assertTrue(a.equalsAll(b));
        assertFalse(a.sameStream(c));
        b.rotation = 270;
        assertTrue(a.sameStream(b));
        assertFalse(a.sameDisplay(b));
        assertFalse(a.equalsAll(b));
    }

    @Test
    public void pairUriParsing() {
        Messages.PairUri u = Messages.parsePairUri(
                "phonebridge://pair?ip=192.168.1.20&port=47811&pin=1234&id=windows-a1b2c3d4e5f60718&name=DESKTOP-ABC");
        assertNotNull(u);
        assertEquals("192.168.1.20", u.ip);
        assertEquals(47811, u.port);
        assertEquals("1234", u.pin);
        assertEquals("windows-a1b2c3d4e5f60718", u.id);
        assertEquals("DESKTOP-ABC", u.name);

        // pin 省略 + name 含 URL 编码（中文/空格）
        Messages.PairUri u2 = Messages.parsePairUri(
                "phonebridge://pair?ip=10.0.0.5&port=48000&name=%E7%82%B9%E6%98%9F%20PC");
        assertNotNull(u2);
        assertEquals("10.0.0.5", u2.ip);
        assertEquals(48000, u2.port);
        assertEquals("", u2.pin);
        assertEquals("点星 PC", u2.name);
        assertEquals(Protocol.TCP_PORT, u2.port == 48000 ? Protocol.TCP_PORT : 0);

        // 非法输入
        assertNull(Messages.parsePairUri(null));
        assertNull(Messages.parsePairUri("https://example.com/?ip=1.2.3.4"));
        assertNull(Messages.parsePairUri("phonebridge://pair?port=47811"));
        assertNull(Messages.parsePairUri("phonebridge://pair?ip=1.2.3.4&port=99999"));
        assertNull(Messages.parsePairUri("phonebridge://pair?ip=1.2.3.4&port=abc"));
        // 没有 ip 且蓝牙地址非法 → 仍非法
        assertNull(Messages.parsePairUri("phonebridge://pair?port=47811&bt=not-a-mac"));
    }

    @Test
    public void pairUriSupportsWifiAndBluetooth() {
        // 同时包含 Wi-Fi 与蓝牙（PC 生成的二维码格式）
        Messages.PairUri both = Messages.parsePairUri(
                "phonebridge://pair?ip=192.168.1.20&port=47811&pin=1234&id=windows-1&name=DESKTOP-ABC"
                        + "&bt=aa:bb:cc:dd:ee:ff&btn=DESKTOP-ABC-BT");
        assertNotNull(both);
        assertEquals("192.168.1.20", both.ip);
        assertEquals(47811, both.port);
        assertEquals("AA:BB:CC:DD:EE:FF", both.bt);
        assertEquals("DESKTOP-ABC-BT", both.btName);

        // 只有蓝牙（无 ip/port）：默认端口，仍可解析
        Messages.PairUri btOnly = Messages.parsePairUri(
                "phonebridge://pair?pin=4321&name=PC&bt=a4-b8-0a-11-22-33");
        assertNotNull(btOnly);
        assertEquals("", btOnly.ip);
        assertEquals(Protocol.TCP_PORT, btOnly.port);
        assertEquals("A4:B8:0A:11:22:33", btOnly.bt);
        assertEquals("4321", btOnly.pin);

        // 无分隔 12 位十六进制也接受
        Messages.PairUri compact = Messages.parsePairUri(
                "phonebridge://pair?bt=a4b80a112233");
        assertNotNull(compact);
        assertEquals("A4:B8:0A:11:22:33", compact.bt);

        // 蓝牙字段非法时忽略该字段，但不影响 Wi-Fi 解析
        Messages.PairUri badBt = Messages.parsePairUri(
                "phonebridge://pair?ip=10.0.0.5&port=47811&bt=zzzz");
        assertNotNull(badBt);
        assertEquals("10.0.0.5", badBt.ip);
        assertEquals("", badBt.bt);
    }

    @Test
    public void parseQuietlyOnGarbageReturnsNull() {
        assertNull(Messages.parseQuietly("not json".getBytes(Messages.UTF8)));
        assertNull(Messages.parseQuietly(new byte[0]));
        assertNotNull(Messages.parseQuietly("{\"a\":1}".getBytes(Messages.UTF8)));
    }

    @Test
    public void screenshotAndClipboardControlMessages() throws Exception {
        JSONObject shot = Messages.controlPcScreenshot();
        assertEquals("pc_screenshot", shot.getString("command"));

        JSONObject clip = Messages.controlClipboard("你好 PhoneBridge");
        assertEquals("clipboard", clip.getString("command"));
        assertEquals("你好 PhoneBridge", clip.getString("text"));
        assertEquals("", Messages.controlClipboard(null).getString("text"));

        JSONObject data = new JSONObject();
        data.put("command", "screenshot_data");
        data.put("id", "abc123");
        data.put("mime", "image/jpeg");
        data.put("width", 1920);
        data.put("height", 1080);
        data.put("data", "QUJD");
        Messages.ScreenshotData sd = Messages.ScreenshotData.fromJson(data);
        assertEquals("abc123", sd.id);
        assertEquals("image/jpeg", sd.mime);
        assertEquals(1920, sd.width);
        assertEquals(1080, sd.height);
        assertEquals("QUJD", sd.data);
        assertEquals("", sd.error);

        JSONObject fail = new JSONObject();
        fail.put("command", "screenshot_data");
        fail.put("error", "抓屏失败");
        Messages.ScreenshotData sdFail = Messages.ScreenshotData.fromJson(fail);
        assertEquals("抓屏失败", sdFail.error);
        assertEquals("image/jpeg", sdFail.mime);
        assertEquals("", sdFail.data);

        Messages.ScreenshotData sdNull = Messages.ScreenshotData.fromJson(null);
        assertEquals("", sdNull.error);
        assertEquals(0, sdNull.width);
    }
}

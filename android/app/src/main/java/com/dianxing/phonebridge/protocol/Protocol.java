package com.dianxing.phonebridge.protocol;

/** PhoneBridge Core Protocol v1 常量定义（与 protocol/protocol.md 保持一致）。 */
public final class Protocol {
    private Protocol() {
    }

    public static final byte[] MAGIC = {0x50, 0x42, 0x52, 0x47}; // "PBRG"
    public static final int VERSION = 1;
    public static final int HEADER_SIZE = 24;
    public static final int MAX_PAYLOAD = 8388608; // 8 MiB

    // flags
    public static final int FLAG_KEYFRAME = 0x01;
    public static final int FLAG_JSON = 0x02;
    /** AUDIO_FRAME 负载为 Opus 包（而非裸 PCM16LE），仅用于蓝牙低带宽链路。 */
    public static final int FLAG_AUDIO_OPUS = 0x04;
    public static final int FLAG_VIDEO_H264 = 0x08;
    /** WiFi 低延迟 UDP 音频端口（双端同端口互发 Opus 小包）。 */
    public static final int UDP_AUDIO_PORT = 47812;

    // channels
    public static final int CH_CONTROL = 0;
    public static final int CH_VIDEO = 1;
    public static final int CH_MICROPHONE = 2;
    public static final int CH_SPEAKER = 3;
    public static final int CH_HEARTBEAT = 4;
    /** 电脑画面投屏通道（电脑 → 手机，负载为单帧 JPEG）。 */
    public static final int CH_SCREEN = 5;
    public static final int CHANNEL_COUNT = 6;

    // message types
    public static final int TYPE_HELLO = 0x01;
    public static final int TYPE_HELLO_ACK = 0x02;
    public static final int TYPE_STREAM_START = 0x10;
    public static final int TYPE_STREAM_STOP = 0x11;
    public static final int TYPE_STREAM_STATE = 0x12;
    public static final int TYPE_VIDEO_FRAME = 0x20;
    public static final int TYPE_AUDIO_FRAME = 0x21;
    /** 电脑画面投屏帧（电脑 → 手机，负载为单帧 JPEG）。 */
    public static final int TYPE_SCREEN_FRAME = 0x22;
    public static final int TYPE_STATS = 0x30;
    public static final int TYPE_CONTROL = 0x40;
    public static final int TYPE_HEARTBEAT = 0x50;
    public static final int TYPE_HEARTBEAT_ACK = 0x51;
    public static final int TYPE_ERROR = 0x60;
    public static final int TYPE_TOUCHPAD = 0x61;
    public static final int TYPE_KEYBOARD = 0x62;
    public static final int TYPE_BYE = 0x7F;

    // ports
    public static final int TCP_PORT = 47811;
    public static final int UDP_PORT = 47810;

    // roles
    public static final String ROLE_ANDROID = "android";
    public static final String ROLE_WINDOWS = "windows";

    // heartbeat
    public static final int HEARTBEAT_INTERVAL_MS = 2000;
    public static final int HEARTBEAT_TIMEOUT_MS = 10000;
    public static final int HANDSHAKE_TIMEOUT_MS = 6000;
    public static final int MAX_PIN_RETRIES = 5;

    // discovery
    public static final String DISCOVER_PB = "discover";
    public static final long DISCOVERY_PEER_TTL_MS = 6000;
    public static final int DISCOVERY_PROBE_INTERVAL_MS = 1500;
    public static final int DISCOVERY_ANNOUNCE_INTERVAL_MS = 2000;

    public static String typeName(int type) {
        switch (type) {
            case TYPE_HELLO: return "HELLO";
            case TYPE_HELLO_ACK: return "HELLO_ACK";
            case TYPE_STREAM_START: return "STREAM_START";
            case TYPE_STREAM_STOP: return "STREAM_STOP";
            case TYPE_STREAM_STATE: return "STREAM_STATE";
            case TYPE_VIDEO_FRAME: return "VIDEO_FRAME";
            case TYPE_AUDIO_FRAME: return "AUDIO_FRAME";
            case TYPE_SCREEN_FRAME: return "SCREEN_FRAME";
            case TYPE_STATS: return "STATS";
            case TYPE_CONTROL: return "CONTROL";
            case TYPE_HEARTBEAT: return "HEARTBEAT";
            case TYPE_HEARTBEAT_ACK: return "HEARTBEAT_ACK";
            case TYPE_ERROR: return "ERROR";
            case TYPE_TOUCHPAD: return "TOUCHPAD";
            case TYPE_KEYBOARD: return "KEYBOARD";
            case TYPE_BYE: return "BYE";
            default: return "0x" + Integer.toHexString(type);
        }
    }

    public static String channelName(int channel) {
        switch (channel) {
            case CH_CONTROL: return "CONTROL";
            case CH_VIDEO: return "VIDEO";
            case CH_MICROPHONE: return "MICROPHONE";
            case CH_SPEAKER: return "SPEAKER";
            case CH_HEARTBEAT: return "HEARTBEAT";
            case CH_SCREEN: return "SCREEN";
            default: return "CH" + channel;
        }
    }
}

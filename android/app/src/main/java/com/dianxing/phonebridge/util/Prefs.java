package com.dianxing.phonebridge.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;

/** 本地持久化偏好设置。 */
public class Prefs {
    private static final String NAME = "phonebridge_prefs";

    private static final String K_HOST = "host";
    /** Wi-Fi 电脑地址单独保存，避免 USB 模式把 127.0.0.1 写进 K_HOST 后污染无线连接。 */
    private static final String K_WIFI_HOST = "wifi_host";
    private static final String K_PORT = "port";
    private static final String K_PIN = "pin";
    private static final String K_VIDEO_W = "video_width";
    private static final String K_VIDEO_H = "video_height";
    private static final String K_VIDEO_FPS = "video_fps";
    private static final String K_MIC_RATE = "mic_sample_rate";
    private static final String K_ENGINE = "camera_engine";
    private static final String K_VOLUME = "speaker_volume";
    private static final String K_AUTO_RECONNECT = "auto_reconnect";
    private static final String K_DEVICE_ID = "device_id";
    private static final String K_FACING = "camera_facing";
    private static final String K_MODE = "conn_mode";
    private static final String K_ENABLED_LINKS = "enabled_links";
    private static final String K_BT_MAC = "bt_mac";
    /** USB 传输方式：false=adb reverse（需 USB 调试授权），true=USB 网络共享直连（免 ADB）。 */
    private static final String K_USB_DIRECT_MODE = "usb_direct_mode";
    private static final String K_USB_DIRECT_HOST = "usb_direct_host";
    /** 音乐播放器样式：0 = 磨砂渐变，1 = 黑胶唱片。 */
    private static final String K_PLAYER_STYLE = "player_style";

    public static final int DEFAULT_PORT = 47811;

    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public String getHost() {
        String h = sp.getString(K_WIFI_HOST, "");
        if (h == null || h.trim().length() == 0) {
            h = sp.getString(K_HOST, "");
            // 旧版本在 USB 模式下把 K_HOST 覆盖为 127.0.0.1；环回地址不能当作 Wi-Fi 电脑地址
            if ("127.0.0.1".equals(h) || "localhost".equals(h)) {
                h = "";
            }
        }
        return h == null ? "" : h.trim();
    }

    public void setHost(String host) {
        String v = host == null ? "" : host.trim();
        sp.edit().putString(K_WIFI_HOST, v).putString(K_HOST, v).apply();
    }

    public int getPort() {
        return sp.getInt(K_PORT, DEFAULT_PORT);
    }

    public void setPort(int port) {
        sp.edit().putInt(K_PORT, port > 0 && port <= 65535 ? port : DEFAULT_PORT).apply();
    }

    public String getPin() {
        return sp.getString(K_PIN, "");
    }

    public void setPin(String pin) {
        sp.edit().putString(K_PIN, pin == null ? "" : pin.trim()).apply();
    }

    public int getVideoWidth() {
        int v = sp.getInt(K_VIDEO_W, 1280);
        return (v < 160 || v > 2560) ? 1280 : v;
    }

    public int getVideoHeight() {
        int v = sp.getInt(K_VIDEO_H, 720);
        return (v < 120 || v > 1440) ? 720 : v;
    }

    public int getVideoFps() {
        // 兜底：历史版本可能把相机回退后的异常值（如 1fps）写进偏好，读取时纠正为 30fps
        int v = sp.getInt(K_VIDEO_FPS, 30);
        return (v < 5 || v > 60) ? 30 : v;
    }

    public void setVideoConfig(int w, int h, int fps) {
        sp.edit().putInt(K_VIDEO_W, w).putInt(K_VIDEO_H, h).putInt(K_VIDEO_FPS, fps).apply();
    }

    public int getMicRate() {
        return sp.getInt(K_MIC_RATE, 44100);
    }

    public void setMicRate(int rate) {
        sp.edit().putInt(K_MIC_RATE, rate).apply();
    }

    /** 0 自动 / 1 Camera1 / 2 Camera2 */
    public int getEnginePref() {
        return sp.getInt(K_ENGINE, 0);
    }

    public void setEnginePref(int pref) {
        sp.edit().putInt(K_ENGINE, pref).apply();
    }

    /** 0.0 ~ 1.0 */
    public float getSpeakerVolume() {
        float v = sp.getFloat(K_VOLUME, 0.8f);
        if (v < 0f) {
            v = 0f;
        }
        if (v > 1f) {
            v = 1f;
        }
        return v;
    }

    public void setSpeakerVolume(float v) {
        if (v < 0f) {
            v = 0f;
        }
        if (v > 1f) {
            v = 1f;
        }
        sp.edit().putFloat(K_VOLUME, v).apply();
    }

    public boolean isAutoReconnect() {
        return sp.getBoolean(K_AUTO_RECONNECT, true);
    }

    /** 剪贴板双向同步（默认开启）。 */
    public boolean isClipboardSync() {
        return sp.getBoolean("clipboard_sync", true);
    }

    public void setClipboardSync(boolean on) {
        sp.edit().putBoolean("clipboard_sync", on).apply();
    }

    public void setAutoReconnect(boolean on) {
        sp.edit().putBoolean(K_AUTO_RECONNECT, on).apply();
    }

    public String getFacing() {
        String f = sp.getString(K_FACING, "back");
        return "front".equals(f) ? "front" : "back";
    }

    public void setFacing(String facing) {
        sp.edit().putString(K_FACING, "front".equals(facing) ? "front" : "back").apply();
    }

    /** 0 Wi-Fi / 1 USB / 2 监听 */
    public int getMode() {
        return sp.getInt(K_MODE, 0);
    }

    public void setMode(int mode) {
        sp.edit().putInt(K_MODE, mode).apply();
    }

    /** 持久化设备唯一 ID：android-<16位hex>，首次访问时生成。 */
    public String getDeviceId() {
        String id = sp.getString(K_DEVICE_ID, "");
        if (id != null && id.startsWith("android-") && id.length() == 24) {
            return id;
        }
        byte[] rnd = new byte[8];
        new SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder("android-");
        for (int i = 0; i < rnd.length; i++) {
            sb.append(String.format("%02x", rnd[i] & 0xFF));
        }
        id = sb.toString();
        sp.edit().putString(K_DEVICE_ID, id).apply();
        return id;
    }

    /** 已启用的物理链路组合；默认仅 Wi-Fi 单链路，避免首次安装就同时拨号两条链路互相抢主。 */
    public Set<String> getEnabledLinks() {
        String raw = sp.getString(K_ENABLED_LINKS, "wifi");
        Set<String> out = new HashSet<String>();
        if (raw == null || raw.trim().length() == 0) {
            out.add("wifi");
            out.add("usb");
            return out;
        }
        for (String part : raw.split(",")) {
            String k = part.trim().toLowerCase(java.util.Locale.ROOT);
            if ("wifi".equals(k) || "usb".equals(k) || "bt".equals(k)) out.add(k);
        }
        if (out.isEmpty()) out.add("wifi");
        return out;
    }

    public void setEnabledLinks(Set<String> links) {
        StringBuilder sb = new StringBuilder();
        if (links != null) {
            for (String k : links) {
                if (sb.length() > 0) sb.append(',');
                sb.append(k);
            }
        }
        sp.edit().putString(K_ENABLED_LINKS, sb.toString()).apply();
    }

    public String getBtDeviceAddress() {
        return sp.getString(K_BT_MAC, "");
    }

    public void setBtDeviceAddress(String address) {
        sp.edit().putString(K_BT_MAC, address == null ? "" : address.trim()).apply();
    }

    public boolean isUsbDirectMode() {
        return sp.getBoolean(K_USB_DIRECT_MODE, false);
    }

    public void setUsbDirectMode(boolean on) {
        sp.edit().putBoolean(K_USB_DIRECT_MODE, on).apply();
    }

    public String getUsbDirectHost() {
        return sp.getString(K_USB_DIRECT_HOST, "");
    }

    public void setUsbDirectHost(String host) {
        sp.edit().putString(K_USB_DIRECT_HOST, host == null ? "" : host.trim()).apply();
    }

    public int getPlayerStyle() {
        return sp.getInt(K_PLAYER_STYLE, 0) == 1 ? 1 : 0;
    }

    public void setPlayerStyle(int style) {
        sp.edit().putInt(K_PLAYER_STYLE, style == 1 ? 1 : 0).apply();
    }

    /** 界面模块显隐（key：cpu / gpu / tools / proc / links），默认全部显示。 */
    public boolean isModuleVisible(String key) {
        return sp.getBoolean("ui_mod_" + key, true);
    }

    public void setModuleVisible(String key, boolean on) {
        sp.edit().putBoolean("ui_mod_" + key, on).apply();
    }

    /** 总览左列顺序：true = CPU 卡在上，false = GPU 卡在上。 */
    public boolean isCpuCardFirst() {
        return sp.getBoolean("ui_home_cpu_first", true);
    }

    public void setCpuCardFirst(boolean on) {
        sp.edit().putBoolean("ui_home_cpu_first", on).apply();
    }

    /** 通用字符串读写（自定义快捷槽位等扩展数据用）。 */
    public String getString(String key, String def) {
        return sp.getString(key, def);
    }

    public void setString(String key, String value) {
        sp.edit().putString(key, value == null ? "" : value).apply();
    }

    /** 设备显示名（用户可见名称。使用机型名）。 */
    public static String deviceName() {
        String model = Build.MODEL;
        if (model == null || model.length() == 0) {
            model = "Android";
        }
        return model;
    }
}

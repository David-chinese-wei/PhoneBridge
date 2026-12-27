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

    public static final int DEFAULT_PORT = 47811;

    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public String getHost() {
        return sp.getString(K_HOST, "");
    }

    public void setHost(String host) {
        sp.edit().putString(K_HOST, host == null ? "" : host.trim()).apply();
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
        return sp.getInt(K_VIDEO_W, 1280);
    }

    public int getVideoHeight() {
        return sp.getInt(K_VIDEO_H, 720);
    }

    public int getVideoFps() {
        return sp.getInt(K_VIDEO_FPS, 30);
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

    /** 已启用的物理链路组合，默认 Wi-Fi + USB 并行。 */
    public Set<String> getEnabledLinks() {
        String raw = sp.getString(K_ENABLED_LINKS, "wifi,usb");
        Set<String> out = new HashSet<String>();
        if (raw == null || raw.trim().length() == 0) {
            out.add("wifi");
            out.add("usb");
            return out;
        }
        for (String part : raw.split(",")) {
            String k = part.trim().toLowerCase();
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

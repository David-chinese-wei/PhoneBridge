package com.dianxing.phonebridge.util;

import com.dianxing.phonebridge.engine.BridgeEngine;
import com.dianxing.phonebridge.net.BridgeConnection;

import java.util.Locale;

/**
 * 多链路状态卡展示模型（纯 Java，便于单元测试）：
 * 统一语义——在线只看真实连接 ACTIVE；只有真的在拨号/握手中才显示「连接中」，
 * 不再因为勾选了链路开关就在空闲/断开状态下误报「○ 连接中」，也不重复累加远端速率。
 */
public final class LinkStatusPresenter {
    public static final int TONE_ONLINE = 0;    // 绿（lime）
    public static final int TONE_BUSY = 1;      // 琥珀黄
    public static final int TONE_IDLE = 2;      // 灰（已启用未连接）
    public static final int TONE_DISABLED = 3;  // 暗灰（未勾选启用）

    public static final class Model {
        public String dotText;
        public String statusText;
        public int tone;
        public String rateLabel;
        public String rateText;
        public String metaText;
    }

    private LinkStatusPresenter() { }

    public static Model build(boolean enabled, int engineState, int connState, boolean schedulerActive,
                              double txKbps, double rttMs, long droppedVideo, boolean otherLinkActive) {
        Model m = new Model();
        boolean active = schedulerActive || connState == BridgeConnection.STATE_ACTIVE;
        if (active) {
            m.tone = TONE_ONLINE;
            m.dotText = "●";
            m.statusText = "已连接";
            m.rateLabel = "发送速率";
            m.rateText = fmtRate(txKbps);
            if (rttMs > 0.05) {
                m.metaText = "延迟 " + String.format(Locale.US, "%.0f", rttMs) + " ms";
                if (droppedVideo > 0) m.metaText += " · 丢帧 " + droppedVideo;
            } else if (droppedVideo > 0) {
                m.metaText = "丢帧 " + droppedVideo;
            } else {
                m.metaText = "链路运行正常";
            }
            return m;
        }

        if (!enabled) {
            m.tone = TONE_DISABLED;
            m.dotText = "○";
            m.statusText = "未启用";
            m.rateLabel = "未加入链路组合";
            m.rateText = "—";
            m.metaText = "下方勾选并保存后启用";
            return m;
        }

        m.rateLabel = "发送速率";
        m.rateText = "—";
        if (connState == BridgeConnection.STATE_RECONNECT_WAIT || engineState == BridgeEngine.STATE_RECONNECT_WAIT) {
            m.tone = TONE_BUSY;
            m.dotText = "◌";
            m.statusText = "重连中…";
            m.metaText = "链路断开后自动重连中";
        } else if (connState == BridgeConnection.STATE_CONNECTING
                || connState == BridgeConnection.STATE_HANDSHAKING
                || (connState < 0 && engineState == BridgeEngine.STATE_CONNECTING)) {
            m.tone = TONE_BUSY;
            m.dotText = "◌";
            m.statusText = "连接中…";
            m.metaText = "正在建立连接与握手";
        } else if (connState == BridgeConnection.STATE_LISTENING || engineState == BridgeEngine.STATE_LISTENING) {
            m.tone = TONE_BUSY;
            m.dotText = "◌";
            m.statusText = "等待接入";
            m.metaText = "监听端口，等待电脑接入";
        } else {
            m.tone = TONE_IDLE;
            m.dotText = "○";
            m.statusText = "未连接";
            m.metaText = otherLinkActive ? "其他链路在线，本链路未连接" : "已勾选，尚未建立连接";
        }
        return m;
    }

    public static String fmtRate(double kbps) {
        if (kbps < 0 || Double.isNaN(kbps) || Double.isInfinite(kbps)) kbps = 0;
        if (kbps >= 10240) return String.format(Locale.US, "%.1f Mbps", kbps / 1024.0);
        if (kbps >= 1024) return String.format(Locale.US, "%.2f Mbps", kbps / 1024.0);
        if (kbps >= 10) return String.format(Locale.US, "%.0f Kbps", kbps);
        return String.format(Locale.US, "%.1f Kbps", kbps);
    }
}

package com.dianxing.phonebridge.net;

import java.net.InetSocketAddress;
import java.net.Socket;

import com.dianxing.phonebridge.util.NetworkUtils;

/**
 * USB 连接可用性诊断（纯 Java，便于单元测试）：
 * 手机端无法直接读取电脑 adb 状态，但可以通过探测 127.0.0.1:47811 判断 adb reverse 隧道是否已建立，
 * 并通过本机 RNDIS 网卡判断「USB 网络共享」是否可用，从而给出明确的 UI 引导而不是无声重试。
 */
public final class UsbLinkDiagnostics {
    public static final int DEFAULT_TCP_PORT = 47811;

    private UsbLinkDiagnostics() { }

    /** ADB reverse 隧道是否已建立（127.0.0.1:port 可完成 TCP 连接）。 */
    public static boolean isAdbTunnelReady(int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", port > 0 ? port : DEFAULT_TCP_PORT),
                    timeoutMs > 0 ? timeoutMs : 300);
            return true;
        } catch (Throwable ignore) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    /** 由手机 RNDIS 网卡 IPv4 推导电脑网关 IP（192.168.42.2 → 192.168.42.1）。 */
    public static String inferGatewayFromUsbIp(String usbIp) {
        if (!NetworkUtils.isUsbIpv4(usbIp)) return "";
        int dot = usbIp.lastIndexOf('.');
        return dot > 0 ? usbIp.substring(0, dot + 1) + "1" : "";
    }
}

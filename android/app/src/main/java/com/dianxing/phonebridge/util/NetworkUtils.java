package com.dianxing.phonebridge.util;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/** 网络地址工具：本机 IPv4、广播地址、Wi-Fi 状态。 */
public final class NetworkUtils {
    private NetworkUtils() {
    }

    private static class Iface {
        String name;
        Inet4Address addr;
        List<String> broadcasts = new ArrayList<String>();
    }

    private static List<Iface> collectInterfaces() {
        List<Iface> result = new ArrayList<Iface>();
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            if (en == null) {
                return result;
            }
            while (en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                try {
                    if (ni.isLoopback() || !ni.isUp()) {
                        continue;
                    }
                } catch (Exception e) {
                    continue;
                }
                List<InterfaceAddress> ias = ni.getInterfaceAddresses();
                Iface target = null;
                for (InterfaceAddress ia : ias) {
                    InetAddress a = ia.getAddress();
                    if (a instanceof Inet4Address) {
                        if (target == null) {
                            target = new Iface();
                            target.name = ni.getName();
                            target.addr = (Inet4Address) a;
                        }
                        InetAddress bc = ia.getBroadcast();
                        if (bc != null) {
                            target.broadcasts.add(bc.getHostAddress());
                        }
                    }
                }
                if (target != null) {
                    result.add(target);
                }
            }
        } catch (Exception ignore) {
            // 某些 ROM 会限制网络接口枚举
        }
        return result;
    }

    /** 返回所有非回环 IPv4 地址（wlan 优先）。 */
    public static List<String> getLocalIpv4Addresses() {
        List<Iface> ifaces = collectInterfaces();
        List<String> out = new ArrayList<String>();
        for (Iface i : ifaces) {
            if (i.name != null && i.name.startsWith("wlan")) {
                out.add(i.addr.getHostAddress());
            }
        }
        for (Iface i : ifaces) {
            if (i.name == null || !i.name.startsWith("wlan")) {
                out.add(i.addr.getHostAddress());
            }
        }
        return out;
    }

    /** 本机首选局域网 IPv4；无网络返回空串。 */
    public static String getPrimaryIpv4() {
        List<String> list = getLocalIpv4Addresses();
        return list.isEmpty() ? "" : list.get(0);
    }

    /** 所有网卡的子网广播地址，末尾附加 255.255.255.255。 */
    public static List<String> getBroadcastAddresses() {
        List<String> out = new ArrayList<String>();
        for (Iface i : collectInterfaces()) {
            for (String b : i.broadcasts) {
                if (!out.contains(b)) {
                    out.add(b);
                }
            }
        }
        if (!out.contains("255.255.255.255")) {
            out.add("255.255.255.255");
        }
        return out;
    }

    /** 是否 USB 网络共享 / RNDIS / NCM 网卡名。 */
    public static boolean isUsbInterfaceName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.US);
        return n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("ncm") || n.startsWith("asix");
    }

    /** 是否常见 USB 网络共享子网（Android 默认 192.168.42.x，Windows ICS 192.168.137.x）。 */
    public static boolean isUsbIpv4(String ip) {
        if (ip == null) return false;
        return ip.startsWith("192.168.42.") || ip.startsWith("192.168.137.");
    }

    /** 本机 USB 网络共享网卡 IPv4（若开启 USB 网络共享则非空）。 */
    public static String getUsbInterfaceIpv4() {
        for (Iface i : collectInterfaces()) {
            if (isUsbInterfaceName(i.name)) {
                return i.addr.getHostAddress();
            }
        }
        return "";
    }

    /** Wi-Fi 是否已连接。 */
    @SuppressWarnings("deprecation")
    public static boolean isWifiConnected(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return false;
            }
            NetworkInfo info = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
            return info != null && info.isConnected();
        } catch (Throwable t) {
            return false;
        }
    }

    public static List<String> emptyIfNull(List<String> l) {
        return l == null ? Collections.<String>emptyList() : l;
    }
}

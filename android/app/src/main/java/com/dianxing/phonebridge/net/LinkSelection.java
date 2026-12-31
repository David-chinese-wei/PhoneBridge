package com.dianxing.phonebridge.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 链路选择策略（纯 Java，便于单元测试）：
 * - 用户显式勾选的 enabledLinks 是唯一权威来源；连接过程绝不隐式往里添加链路
 *   （修复「只点 USB，WiFi 却被强制拉起并无限闪断」的问题）；
 * - 总览页三张卡是单选互斥：点哪条就只启用哪条、只连哪条；
 * - 多链路并行仅在「多链路」配置页中显式勾选组合后才生效。
 */
public final class LinkSelection {
    private LinkSelection() { }

    /** 总览点选单条链路：互斥，只保留这一条。 */
    public static Set<String> single(String link) {
        Set<String> out = new HashSet<String>();
        out.add(ChannelScheduler.normalize(link));
        return out;
    }

    /** 目标连接方式 → 主链路标识（与 BridgeEngine.MODE_* 一致：0=Wi-Fi，1=USB，2=监听，3=蓝牙）。 */
    public static String primaryOf(int mode) {
        if (mode == 1) return ChannelScheduler.LINK_USB;
        if (mode == 3) return ChannelScheduler.LINK_BT;
        return ChannelScheduler.LINK_WIFI;
    }

    /** 主链路标识 → 目标连接方式。 */
    public static int modeOf(String link) {
        String l = ChannelScheduler.normalize(link);
        if (ChannelScheduler.LINK_USB.equals(l)) return 1;
        if (ChannelScheduler.LINK_BT.equals(l)) return 3;
        return 0;
    }

    /**
     * 解析本次 connect() 要实际建立的链路：
     * - 主链路永远排首位并保证被建立；
     * - 附加链路只从 enabledLinks 中显式勾选的项产生，绝不因 USB 有可用 Wi-Fi 地址就自动追加 Wi-Fi。
     */
    public static List<String> resolveTargets(String primary, Set<String> enabled) {
        String p = ChannelScheduler.normalize(primary);
        LinkedHashSet<String> out = new LinkedHashSet<String>();
        out.add(p);
        if (enabled != null) {
            for (String candidate : ChannelScheduler.ALL_LINKS) {
                String c = ChannelScheduler.normalize(candidate);
                if (c.equals(p)) continue;
                if (enabled.contains(c)) out.add(c);
            }
        }
        return new ArrayList<String>(out);
    }

    /** 只读副本，避免 UI 与引擎共享同一可变集合。 */
    public static Set<String> copyOf(Set<String> links) {
        Set<String> out = new HashSet<String>();
        if (links != null) {
            for (String l : links) out.add(ChannelScheduler.normalize(l));
        }
        return Collections.unmodifiableSet(out);
    }
}

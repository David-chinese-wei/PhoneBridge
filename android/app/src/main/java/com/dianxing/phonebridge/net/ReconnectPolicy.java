package com.dianxing.phonebridge.net;

/**
 * 自动重连退避与闪断熔断策略（纯 Java，便于单元测试）：
 * 修复「握手成功后几十毫秒就被关闭，但每次握手成功都把失败计数清零，
 * 于是永远以 1000ms 固定间隔无限闪断」的问题。
 */
public final class ReconnectPolicy {
    /** 活跃不足该时长就断开，视为闪断。 */
    public static final long FAST_DROP_WINDOW_MS = 3000L;
    /** 连续闪断达到该次数后暂停自动重连，避免后台无限刷屏与抢主链路。 */
    public static final int MAX_FAST_DROPS = 6;
    /** 稳定在线超过该时长才把闪断计数与退避复位。 */
    public static final long STABLE_ACTIVITY_MS = 10000L;

    private ReconnectPolicy() { }

    public static boolean isFastDrop(long activeDurationMs) {
        return activeDurationMs >= 0 && activeDurationMs < FAST_DROP_WINDOW_MS;
    }

    public static boolean shouldPause(int fastDropStreak) {
        return fastDropStreak >= MAX_FAST_DROPS;
    }

    /** 按连续闪断次数指数退避，并加入最多 400ms 抖动，避免多条链路同步重连互抢。 */
    public static long nextDelayMs(int fastDropStreak, boolean bluetooth, long jitterMs) {
        long base;
        if (bluetooth) {
            // 蓝牙一次拨号会依次尝试 8 种候选通道，退避需更长
            base = fastDropStreak <= 1 ? 3000L : 8000L;
        } else if (fastDropStreak <= 0) {
            base = 1000L;
        } else if (fastDropStreak == 1) {
            base = 2000L;
        } else if (fastDropStreak == 2) {
            base = 4000L;
        } else if (fastDropStreak == 3) {
            base = 8000L;
        } else {
            base = 15000L;
        }
        long j = jitterMs <= 0 ? 0L : (Math.abs(jitterMs) % 401L);
        return base + j;
    }
}

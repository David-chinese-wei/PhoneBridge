package com.dianxing.phonebridge.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ReconnectPolicyTest {
    @Test
    public void handshakeThenInstantDropCountsAsFastDrop() {
        assertTrue(ReconnectPolicy.isFastDrop(0));
        assertTrue(ReconnectPolicy.isFastDrop(19));
        assertTrue(ReconnectPolicy.isFastDrop(2999));
        assertFalse(ReconnectPolicy.isFastDrop(3000));
        assertFalse(ReconnectPolicy.isFastDrop(-1));
    }

    @Test
    public void backoffGrowsWithFastDropStreak() {
        long d0 = ReconnectPolicy.nextDelayMs(0, false, 0);
        long d1 = ReconnectPolicy.nextDelayMs(1, false, 0);
        long d2 = ReconnectPolicy.nextDelayMs(2, false, 0);
        long d3 = ReconnectPolicy.nextDelayMs(3, false, 0);
        long d4 = ReconnectPolicy.nextDelayMs(4, false, 0);
        assertEquals(1000L, d0);
        assertEquals(2000L, d1);
        assertEquals(4000L, d2);
        assertEquals(8000L, d3);
        assertEquals(15000L, d4);
        assertTrue(d0 < d1 && d1 < d2 && d2 < d3 && d3 < d4);
    }

    @Test
    public void jitterIsBounded() {
        long d = ReconnectPolicy.nextDelayMs(1, false, 123456789L);
        assertTrue(d >= 2000L && d <= 2400L);
    }

    @Test
    public void bluetoothUsesLongerBackoff() {
        assertEquals(3000L, ReconnectPolicy.nextDelayMs(0, true, 0));
        assertEquals(8000L, ReconnectPolicy.nextDelayMs(2, true, 0));
    }

    @Test
    public void repeatedFastDropsPauseAutoReconnect() {
        assertFalse(ReconnectPolicy.shouldPause(ReconnectPolicy.MAX_FAST_DROPS - 1));
        assertTrue(ReconnectPolicy.shouldPause(ReconnectPolicy.MAX_FAST_DROPS));
        assertTrue(ReconnectPolicy.shouldPause(ReconnectPolicy.MAX_FAST_DROPS + 3));
    }
}

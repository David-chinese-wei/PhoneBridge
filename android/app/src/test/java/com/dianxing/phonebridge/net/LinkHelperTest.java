package com.dianxing.phonebridge.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.dianxing.phonebridge.util.NetworkUtils;

import org.junit.Test;

public class LinkHelperTest {
    @Test
    public void usbRndisAddressDetection() {
        assertTrue(NetworkUtils.isUsbIpv4("192.168.42.1"));
        assertTrue(NetworkUtils.isUsbIpv4("192.168.137.1"));
        assertFalse(NetworkUtils.isUsbIpv4("192.168.1.10"));
        assertTrue(NetworkUtils.isUsbInterfaceName("rndis0"));
        assertTrue(NetworkUtils.isUsbInterfaceName("usb0"));
        assertFalse(NetworkUtils.isUsbInterfaceName("wlan0"));
    }

    @Test
    public void referenceBandwidthPrefersUsbThenWifiThenBt() {
        assertEquals(200.0, ChannelScheduler.referenceMbps(ChannelScheduler.LINK_USB), 0.01);
        assertEquals(80.0, ChannelScheduler.referenceMbps(ChannelScheduler.LINK_WIFI), 0.01);
        assertEquals(2.0, ChannelScheduler.referenceMbps(ChannelScheduler.LINK_BT), 0.01);
    }
}

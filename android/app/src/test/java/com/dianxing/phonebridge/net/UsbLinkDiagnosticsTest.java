package com.dianxing.phonebridge.net;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class UsbLinkDiagnosticsTest {
    @Test
    public void inferGatewayFromRndisIp() {
        assertEquals("192.168.42.1", UsbLinkDiagnostics.inferGatewayFromUsbIp("192.168.42.2"));
        assertEquals("192.168.137.1", UsbLinkDiagnostics.inferGatewayFromUsbIp("192.168.137.10"));
        assertEquals("", UsbLinkDiagnostics.inferGatewayFromUsbIp("192.168.1.10"));
        assertEquals("", UsbLinkDiagnostics.inferGatewayFromUsbIp("127.0.0.1"));
        assertEquals("", UsbLinkDiagnostics.inferGatewayFromUsbIp(null));
    }
}

package com.dianxing.phonebridge.util;

import com.dianxing.phonebridge.engine.BridgeEngine;
import com.dianxing.phonebridge.net.BridgeConnection;
import org.junit.Assert;
import org.junit.Test;

public class LinkStatusPresenterTest {
    @Test
    public void idleEngine_enabledLink_mustShowNotConnected_notConnecting() {
        LinkStatusPresenter.Model m = LinkStatusPresenter.build(
                true, BridgeEngine.STATE_IDLE, -1, false, 0, 0, 0, false);
        Assert.assertEquals("未连接", m.statusText);
        Assert.assertEquals(LinkStatusPresenter.TONE_IDLE, m.tone);
        Assert.assertEquals("—", m.rateText);
    }

    @Test
    public void connectingLink_showsConnectingOnlyWhenActuallyConnecting() {
        LinkStatusPresenter.Model m = LinkStatusPresenter.build(
                true, BridgeEngine.STATE_CONNECTING, BridgeConnection.STATE_CONNECTING,
                false, 0, 0, 0, false);
        Assert.assertEquals("连接中…", m.statusText);
        Assert.assertEquals(LinkStatusPresenter.TONE_BUSY, m.tone);

        LinkStatusPresenter.Model hs = LinkStatusPresenter.build(
                true, BridgeEngine.STATE_CONNECTING, BridgeConnection.STATE_HANDSHAKING,
                false, 0, 0, 0, false);
        Assert.assertEquals("连接中…", hs.statusText);
    }

    @Test
    public void oneActiveOtherIdle_otherLinkDoesNotClaimActiveOrConnecting() {
        LinkStatusPresenter.Model active = LinkStatusPresenter.build(
                true, BridgeEngine.STATE_CONNECTED, BridgeConnection.STATE_ACTIVE,
                true, 2560, 12.4, 0, false);
        Assert.assertEquals("已连接", active.statusText);
        Assert.assertEquals("2.50 Mbps", active.rateText);
        Assert.assertEquals("延迟 12 ms", active.metaText);
        Assert.assertEquals(LinkStatusPresenter.TONE_ONLINE, active.tone);

        LinkStatusPresenter.Model idle = LinkStatusPresenter.build(
                true, BridgeEngine.STATE_CONNECTED, -1, false, 0, 0, 0, true);
        Assert.assertEquals("未连接", idle.statusText);
        Assert.assertEquals("其他链路在线，本链路未连接", idle.metaText);
    }

    @Test
    public void disabledListenReconnectAndRateFormats() {
        Assert.assertEquals("未启用", LinkStatusPresenter.build(
                false, BridgeEngine.STATE_IDLE, -1, false, 0, 0, 0, false).statusText);
        Assert.assertEquals("等待接入", LinkStatusPresenter.build(
                true, BridgeEngine.STATE_LISTENING, BridgeConnection.STATE_LISTENING,
                false, 0, 0, 0, false).statusText);
        Assert.assertEquals("重连中…", LinkStatusPresenter.build(
                true, BridgeEngine.STATE_RECONNECT_WAIT, BridgeConnection.STATE_RECONNECT_WAIT,
                false, 0, 0, 0, false).statusText);
        Assert.assertEquals("0.0 Kbps", LinkStatusPresenter.fmtRate(0));
        Assert.assertEquals("320 Kbps", LinkStatusPresenter.fmtRate(320));
        Assert.assertEquals("20.0 Mbps", LinkStatusPresenter.fmtRate(20480));
    }
}

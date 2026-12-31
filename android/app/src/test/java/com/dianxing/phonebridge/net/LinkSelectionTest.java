package com.dianxing.phonebridge.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

public class LinkSelectionTest {
    @Test
    public void usbSingleSelectionNeverAddsWifi() {
        Set<String> enabled = LinkSelection.single(ChannelScheduler.LINK_USB);
        List<String> targets = LinkSelection.resolveTargets(ChannelScheduler.LINK_USB, enabled);
        assertEquals(Collections.singletonList(ChannelScheduler.LINK_USB), targets);
        assertFalse(targets.contains(ChannelScheduler.LINK_WIFI));
        assertEquals(1, enabled.size());
    }

    @Test
    public void wifiSingleSelectionNeverAddsUsb() {
        Set<String> enabled = LinkSelection.single(ChannelScheduler.LINK_WIFI);
        List<String> targets = LinkSelection.resolveTargets(ChannelScheduler.LINK_WIFI, enabled);
        assertEquals(Collections.singletonList(ChannelScheduler.LINK_WIFI), targets);
    }

    @Test
    public void btSingleSelectionNeverAddsWifiOrUsb() {
        Set<String> enabled = LinkSelection.single(ChannelScheduler.LINK_BT);
        List<String> targets = LinkSelection.resolveTargets(ChannelScheduler.LINK_BT, enabled);
        assertEquals(Collections.singletonList(ChannelScheduler.LINK_BT), targets);
    }

    @Test
    public void explicitMultiLinkComboIsPreserved() {
        Set<String> enabled = new HashSet<String>(Arrays.asList(
                ChannelScheduler.LINK_USB, ChannelScheduler.LINK_WIFI, ChannelScheduler.LINK_BT));
        List<String> targets = LinkSelection.resolveTargets(ChannelScheduler.LINK_USB, enabled);
        assertEquals(3, targets.size());
        assertEquals(ChannelScheduler.LINK_USB, targets.get(0));
        assertTrue(targets.contains(ChannelScheduler.LINK_WIFI));
        assertTrue(targets.contains(ChannelScheduler.LINK_BT));
    }

    @Test
    public void emptyEnabledDoesNotMutateCallerSet() {
        Set<String> enabled = new HashSet<String>();
        List<String> targets = LinkSelection.resolveTargets(ChannelScheduler.LINK_USB, enabled);
        assertEquals(Collections.singletonList(ChannelScheduler.LINK_USB), targets);
        assertTrue(enabled.isEmpty());
    }

    @Test
    public void modeMappingMatchesEngineConstants() {
        assertEquals(ChannelScheduler.LINK_WIFI, LinkSelection.primaryOf(0));
        assertEquals(ChannelScheduler.LINK_USB, LinkSelection.primaryOf(1));
        assertEquals(ChannelScheduler.LINK_BT, LinkSelection.primaryOf(3));
        assertEquals(0, LinkSelection.modeOf(ChannelScheduler.LINK_WIFI));
        assertEquals(1, LinkSelection.modeOf(ChannelScheduler.LINK_USB));
        assertEquals(3, LinkSelection.modeOf(ChannelScheduler.LINK_BT));
    }
}

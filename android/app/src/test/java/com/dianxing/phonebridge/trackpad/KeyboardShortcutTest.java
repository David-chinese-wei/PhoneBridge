package com.dianxing.phonebridge.trackpad;

import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/** 自定义快捷键槽位：预置组合键、标签格式化与持久化编解码。 */
public class KeyboardShortcutTest {

    @Test
    public void defaultSlotsContainCommonShortcutsAndEmptySlots() {
        List<KeyboardShortcut.Slot> slots = KeyboardShortcut.defaultSlots();
        Assert.assertEquals(KeyboardShortcut.SLOT_COUNT, slots.size());
        Assert.assertEquals("Ctrl+A", slots.get(0).label());
        Assert.assertEquals("Ctrl+C", slots.get(1).label());
        Assert.assertEquals("Ctrl+V", slots.get(2).label());
        Assert.assertEquals("Ctrl+Shift+Esc", slots.get(5).label());
        Assert.assertEquals("Shift+Win+S", slots.get(6).label());
        Assert.assertEquals("Alt+F4", slots.get(7).label());
        for (int i = KeyboardShortcut.PRESET_COUNT; i < KeyboardShortcut.SLOT_COUNT; i++) {
            Assert.assertTrue(slots.get(i).isEmpty());
        }
    }

    @Test
    public void labelFormattingOrdersModifiersConsistently() {
        Assert.assertEquals("Ctrl+Shift+Alt+Win+A",
                KeyboardShortcut.formatLabel(KeyboardPacket.MOD_CTRL | KeyboardPacket.MOD_SHIFT
                        | KeyboardPacket.MOD_ALT | KeyboardPacket.MOD_WIN, 'A'));
        Assert.assertEquals("F12", KeyboardShortcut.formatLabel(0, 0x7B));
        Assert.assertEquals("Ctrl+←",
                KeyboardShortcut.formatLabel(KeyboardPacket.MOD_CTRL, KeyboardPacket.VK_LEFT));
        Assert.assertEquals("", KeyboardShortcut.formatLabel(0, 0));
    }

    @Test
    public void serializeAndDeserializeRoundTrip() {
        List<KeyboardShortcut.Slot> slots = KeyboardShortcut.defaultSlots();
        slots.set(8, new KeyboardShortcut.Slot(KeyboardPacket.MOD_CTRL | KeyboardPacket.MOD_ALT, 'D'));
        String encoded = KeyboardShortcut.serialize(slots);
        List<KeyboardShortcut.Slot> decoded = KeyboardShortcut.deserialize(encoded);
        Assert.assertEquals(slots.size(), decoded.size());
        for (int i = 0; i < slots.size(); i++) {
            Assert.assertEquals(slots.get(i).mods, decoded.get(i).mods);
            Assert.assertEquals(slots.get(i).vk, decoded.get(i).vk);
        }
        Assert.assertEquals("Ctrl+Alt+D", decoded.get(8).label());
    }

    @Test
    public void deserializeIsTolerantOfCorruptOrPartialData() {
        List<KeyboardShortcut.Slot> partial = KeyboardShortcut.deserialize("1:67|bad|99:999");
        Assert.assertEquals(KeyboardShortcut.SLOT_COUNT, partial.size());
        Assert.assertEquals("Ctrl+C", partial.get(0).label());
        Assert.assertTrue(partial.get(1).isEmpty());
        Assert.assertTrue(partial.get(2).isEmpty());
        Assert.assertTrue(partial.get(13).isEmpty());
        Assert.assertEquals(KeyboardShortcut.SLOT_COUNT, KeyboardShortcut.deserialize(null).size());
    }

    @Test
    public void keyOptionsAreAllValidVkCodes() {
        List<KeyboardShortcut.KeyOption> opts = KeyboardShortcut.keyOptions();
        Assert.assertTrue(opts.size() >= 60);
        for (KeyboardShortcut.KeyOption o : opts) {
            Assert.assertTrue("invalid vk for " + o.name, KeyboardShortcut.isValid(0, o.vk));
            Assert.assertEquals(o.name, KeyboardShortcut.keyName(o.vk));
        }
    }
}

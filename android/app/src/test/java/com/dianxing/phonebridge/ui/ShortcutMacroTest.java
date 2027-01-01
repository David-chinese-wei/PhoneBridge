package com.dianxing.phonebridge.ui;

import com.dianxing.phonebridge.trackpad.KeyboardPacket;

import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/** 快捷键 / 宏模型：默认示例、编解码、旧版槽位迁移与摘要。 */
public class ShortcutMacroTest {

    @Test
    public void defaultsContainKeyboardActionsAndMultiStepMacro() {
        List<ShortcutMacro> slots = ShortcutMacro.defaults();
        Assert.assertTrue(slots.size() >= 10);
        Assert.assertEquals("复制", slots.get(0).name);
        Assert.assertEquals("Ctrl+C", KeyboardShortcutLabel.of(slots.get(0)));
        boolean hasMultiStep = false;
        for (ShortcutMacro m : slots) {
            if (m.steps.size() > 1) hasMultiStep = true;
            Assert.assertFalse(m.steps.isEmpty());
        }
        Assert.assertTrue(hasMultiStep);
    }

    @Test
    public void serializeAndDeserializeRoundTrip() {
        ShortcutMacro m = new ShortcutMacro("一键记事本");
        m.intervalMs = 450;
        m.add(ShortcutMacro.Step.key(KeyboardPacket.MOD_WIN, 'R'));
        m.add(ShortcutMacro.Step.text("notepad"));
        m.add(ShortcutMacro.Step.key(0, KeyboardPacket.VK_RETURN));
        m.add(ShortcutMacro.Step.pc("screenshot"));
        m.add(ShortcutMacro.Step.media("mute"));
        m.add(ShortcutMacro.Step.app("vscode"));

        String raw = ShortcutMacro.serialize(java.util.Collections.singletonList(m));
        List<ShortcutMacro> back = ShortcutMacro.deserialize(raw);
        Assert.assertEquals(1, back.size());
        ShortcutMacro b = back.get(0);
        Assert.assertEquals("一键记事本", b.name);
        Assert.assertEquals(450, b.intervalMs);
        Assert.assertEquals(6, b.steps.size());
        Assert.assertEquals(ShortcutMacro.TYPE_KEY, b.steps.get(0).type);
        Assert.assertEquals(KeyboardPacket.MOD_WIN, b.steps.get(0).mods);
        Assert.assertEquals('R', b.steps.get(0).vk);
        Assert.assertEquals("notepad", b.steps.get(1).value);
        Assert.assertEquals("screenshot", b.steps.get(3).value);
        Assert.assertEquals("vscode", b.steps.get(5).value);
    }

    @Test
    public void legacyShortcutsMigratePreservingNamesAndActions() {
        String legacy = "[{\"label\":\"截图\",\"action\":\"screenshot\",\"target\":\"\"},"
                + "{\"label\":\"静音切换\",\"action\":\"media_mute\",\"target\":\"\"},"
                + "{\"label\":\"打开浏览器\",\"action\":\"launch\",\"target\":\"browser\"},"
                + "{\"label\":\"文件管理\",\"action\":\"explorer\",\"target\":\"\"}]";
        List<ShortcutMacro> out = ShortcutMacro.fromLegacy(legacy);
        Assert.assertEquals(4, out.size());
        Assert.assertEquals("截图", out.get(0).name);
        Assert.assertEquals(ShortcutMacro.TYPE_PC, out.get(0).steps.get(0).type);
        Assert.assertEquals("screenshot", out.get(0).steps.get(0).value);
        Assert.assertEquals(ShortcutMacro.TYPE_MEDIA, out.get(1).steps.get(0).type);
        Assert.assertEquals("mute", out.get(1).steps.get(0).value);
        Assert.assertEquals(ShortcutMacro.TYPE_APP, out.get(2).steps.get(0).type);
        Assert.assertEquals("browser", out.get(2).steps.get(0).value);
        Assert.assertEquals(ShortcutMacro.TYPE_APP, out.get(3).steps.get(0).type);
        Assert.assertEquals("explorer", out.get(3).steps.get(0).value);
    }

    @Test
    public void corruptOrInvalidDataIsIgnored() {
        Assert.assertTrue(ShortcutMacro.deserialize("not-json").isEmpty());
        List<ShortcutMacro> slots = ShortcutMacro.deserialize(
                "[{\"name\":\"空槽\",\"steps\":[{\"type\":\"key\",\"mods\":0,\"vk\":0}]},"
                        + "{\"name\":\"\",\"intervalMs\":99999,\"steps\":[{\"type\":\"text\",\"value\":\"hi\"}]}]");
        Assert.assertEquals(1, slots.size());
        Assert.assertEquals("输入「hi」", slots.get(0).name);
        Assert.assertEquals(ShortcutMacro.MAX_INTERVAL_MS, slots.get(0).intervalMs);
    }

    @Test
    public void summaryDistinguishesShortcutFromMacro() {
        ShortcutMacro shortcut = new ShortcutMacro("复制").add(ShortcutMacro.Step.key(KeyboardPacket.MOD_CTRL, 'C'));
        Assert.assertEquals("键盘 Ctrl+C", shortcut.summary());
        ShortcutMacro macro = new ShortcutMacro("宏").add(ShortcutMacro.Step.key(KeyboardPacket.MOD_WIN, 'R'))
                .add(ShortcutMacro.Step.text("cmd"));
        Assert.assertEquals("宏 · 2 步", macro.summary());
        Assert.assertEquals(0, ShortcutMacro.clampInterval(-5));
        Assert.assertEquals(ShortcutMacro.MAX_INTERVAL_MS, ShortcutMacro.clampInterval(99999));
    }

    /** 小工具：把单步骤键盘槽位格式化为与键盘页一致的标签（不依赖 Android）。 */
    private static final class KeyboardShortcutLabel {
        static String of(ShortcutMacro m) {
            ShortcutMacro.Step s = m.steps.get(0);
            return com.dianxing.phonebridge.trackpad.KeyboardShortcut.formatLabel(s.mods, s.vk);
        }
    }
}

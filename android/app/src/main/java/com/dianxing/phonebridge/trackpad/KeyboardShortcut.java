package com.dianxing.phonebridge.trackpad;

import java.util.ArrayList;
import java.util.List;

/**
 * 自定义键盘快捷键槽位模型（纯 Java，与 KeyboardPacket 线协议修饰键位一致）：
 * - 共 14 个槽位：前 8 个预置常用组合键（一键发送，无需先点亮修饰键再打字），
 *   后 6 个为空白槽位，供用户自己录制/编辑组合键；
 * - 槽位以 "mods:vk|..." 形式持久化到 SharedPreferences，空槽记为 "-"。
 */
public final class KeyboardShortcut {
    public static final int SLOT_COUNT = 14;
    public static final int PRESET_COUNT = 8;
    private static final String SEP = "|";

    public static final class Slot {
        public final int mods;
        public final int vk;

        public Slot(int mods, int vk) {
            this.mods = mods;
            this.vk = vk;
        }

        public boolean isEmpty() {
            return mods == 0 && vk == 0;
        }

        public String label() {
            return formatLabel(mods, vk);
        }
    }

    public static final class KeyOption {
        public final String name;
        public final int vk;

        public KeyOption(String name, int vk) {
            this.name = name;
            this.vk = vk;
        }
    }

    private KeyboardShortcut() {
    }

    /** 默认槽位：参考「自定义键盘(可定义组合键)」布局，预置常用组合键 + 空白自定义槽。 */
    public static List<Slot> defaultSlots() {
        List<Slot> out = new ArrayList<Slot>(SLOT_COUNT);
        out.add(new Slot(KeyboardPacket.MOD_CTRL, 'A'));
        out.add(new Slot(KeyboardPacket.MOD_CTRL, 'C'));
        out.add(new Slot(KeyboardPacket.MOD_CTRL, 'V'));
        out.add(new Slot(KeyboardPacket.MOD_CTRL, 'X'));
        out.add(new Slot(KeyboardPacket.MOD_CTRL, 'Z'));
        out.add(new Slot(KeyboardPacket.MOD_CTRL | KeyboardPacket.MOD_SHIFT, KeyboardPacket.VK_ESCAPE));
        out.add(new Slot(KeyboardPacket.MOD_SHIFT | KeyboardPacket.MOD_WIN, 'S'));
        out.add(new Slot(KeyboardPacket.MOD_ALT, 0x73)); // Alt+F4
        for (int i = PRESET_COUNT; i < SLOT_COUNT; i++) {
            out.add(new Slot(0, 0));
        }
        return out;
    }

    public static boolean isValid(int mods, int vk) {
        return mods >= 0 && mods <= 0x0F && vk >= 1 && vk <= 0xFE;
    }

    public static String formatLabel(int mods, int vk) {
        if (!isValid(mods, vk)) return "";
        StringBuilder sb = new StringBuilder();
        if ((mods & KeyboardPacket.MOD_CTRL) != 0) sb.append("Ctrl+");
        if ((mods & KeyboardPacket.MOD_SHIFT) != 0) sb.append("Shift+");
        if ((mods & KeyboardPacket.MOD_ALT) != 0) sb.append("Alt+");
        if ((mods & KeyboardPacket.MOD_WIN) != 0) sb.append("Win+");
        sb.append(keyName(vk));
        return sb.toString();
    }

    public static String keyName(int vk) {
        if (vk >= 'A' && vk <= 'Z') return String.valueOf((char) vk);
        if (vk >= '0' && vk <= '9') return String.valueOf((char) vk);
        if (vk >= 0x70 && vk <= 0x7B) return "F" + (vk - 0x70 + 1);
        switch (vk) {
            case KeyboardPacket.VK_ESCAPE: return "Esc";
            case KeyboardPacket.VK_TAB: return "Tab";
            case KeyboardPacket.VK_RETURN: return "Enter";
            case KeyboardPacket.VK_SPACE: return "Space";
            case KeyboardPacket.VK_BACK: return "Back";
            case KeyboardPacket.VK_DELETE: return "Del";
            case KeyboardPacket.VK_LEFT: return "←";
            case KeyboardPacket.VK_UP: return "↑";
            case KeyboardPacket.VK_RIGHT: return "→";
            case KeyboardPacket.VK_DOWN: return "↓";
            case KeyboardPacket.VK_HOME: return "Home";
            case KeyboardPacket.VK_END: return "End";
            case KeyboardPacket.VK_PRIOR: return "PgUp";
            case KeyboardPacket.VK_NEXT: return "PgDn";
            case KeyboardPacket.VK_LWIN: return "Win";
            case 0x14: return "Caps";
            case 0x2C: return "PrtSc";
            default: return "";
        }
    }

    /** 自定义编辑器可选主键列表。 */
    public static List<KeyOption> keyOptions() {
        List<KeyOption> out = new ArrayList<KeyOption>();
        for (char c = 'A'; c <= 'Z'; c++) out.add(new KeyOption(String.valueOf(c), c));
        for (char c = '0'; c <= '9'; c++) out.add(new KeyOption(String.valueOf(c), c));
        for (int f = 1; f <= 12; f++) out.add(new KeyOption("F" + f, 0x6F + f));
        String[] names = {"Esc", "Tab", "Enter", "Space", "Back", "Del",
                "←", "↑", "→", "↓", "Home", "End", "PgUp", "PgDn", "Caps", "PrtSc"};
        int[] vks = {KeyboardPacket.VK_ESCAPE, KeyboardPacket.VK_TAB, KeyboardPacket.VK_RETURN,
                KeyboardPacket.VK_SPACE, KeyboardPacket.VK_BACK, KeyboardPacket.VK_DELETE,
                KeyboardPacket.VK_LEFT, KeyboardPacket.VK_UP, KeyboardPacket.VK_RIGHT, KeyboardPacket.VK_DOWN,
                KeyboardPacket.VK_HOME, KeyboardPacket.VK_END, KeyboardPacket.VK_PRIOR, KeyboardPacket.VK_NEXT,
                0x14, 0x2C};
        for (int i = 0; i < names.length; i++) out.add(new KeyOption(names[i], vks[i]));
        return out;
    }

    public static String serialize(List<Slot> slots) {
        if (slots == null) return "";
        StringBuilder sb = new StringBuilder();
        int n = Math.min(SLOT_COUNT, slots.size());
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(SEP);
            Slot s = slots.get(i);
            if (s == null || s.isEmpty()) sb.append('-');
            else sb.append(s.mods & 0x0F).append(':').append(s.vk);
        }
        return sb.toString();
    }

    /** 容错解析：非法项/空槽补为空槽，不足补空槽，多余截断。 */
    public static List<Slot> deserialize(String raw) {
        List<Slot> out = new ArrayList<Slot>(SLOT_COUNT);
        if (raw != null && raw.trim().length() > 0) {
            String[] parts = raw.trim().split("\\" + SEP, -1);
            for (int i = 0; i < Math.min(SLOT_COUNT, parts.length); i++) {
                String p = parts[i].trim();
                Slot slot = new Slot(0, 0);
                if (!p.isEmpty() && !"-".equals(p)) {
                    int colon = p.indexOf(':');
                    if (colon > 0) {
                        try {
                            int mods = Integer.parseInt(p.substring(0, colon).trim());
                            int vk = Integer.parseInt(p.substring(colon + 1).trim());
                            if (isValid(mods, vk)) slot = new Slot(mods, vk);
                        } catch (NumberFormatException ignore) { }
                    }
                }
                out.add(slot);
            }
        }
        while (out.size() < SLOT_COUNT) out.add(new Slot(0, 0));
        return out;
    }
}

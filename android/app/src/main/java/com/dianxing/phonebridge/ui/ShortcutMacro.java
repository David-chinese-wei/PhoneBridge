package com.dianxing.phonebridge.ui;

import com.dianxing.phonebridge.trackpad.KeyboardPacket;
import com.dianxing.phonebridge.trackpad.KeyboardShortcut;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 快捷键 / 宏的数据模型（纯 Java，可做 JVM 单元测试）。
 *
 * <p>一个槽位由自定义名称 + 若干步骤组成：只有一个步骤时就是普通快捷键，
 * 多个步骤按顺序执行就是宏。步骤类型复用触控板/键盘页的键值定义：
 * 键盘组合键（修饰键 + 主键）、输入文本、电脑动作、媒体键、打开应用。</p>
 */
public final class ShortcutMacro {
    public static final int MAX_SLOTS = 24;
    public static final int MAX_STEPS = 8;
    public static final int DEFAULT_INTERVAL_MS = 300;
    public static final int MIN_INTERVAL_MS = 0;
    public static final int MAX_INTERVAL_MS = 3000;

    public static final String TYPE_KEY = "key";
    public static final String TYPE_TEXT = "text";
    public static final String TYPE_PC = "pc";
    public static final String TYPE_APP = "app";
    public static final String TYPE_MEDIA = "media";

    public static final class Step {
        public final String type;
        public final int mods;
        public final int vk;
        public final String value;

        public Step(String type, int mods, int vk, String value) {
            this.type = type == null ? "" : type;
            this.mods = mods;
            this.vk = vk;
            this.value = value == null ? "" : value;
        }

        public static Step key(int mods, int vk) {
            return new Step(TYPE_KEY, mods, vk, "");
        }

        public static Step text(String text) {
            return new Step(TYPE_TEXT, 0, 0, text);
        }

        public static Step pc(String action) {
            return new Step(TYPE_PC, 0, 0, action);
        }

        public static Step app(String target) {
            return new Step(TYPE_APP, 0, 0, target);
        }

        public static Step media(String key) {
            return new Step(TYPE_MEDIA, 0, 0, key);
        }

        public boolean isValid() {
            if (TYPE_KEY.equals(type)) {
                return KeyboardShortcut.isValid(mods, vk);
            }
            if (TYPE_TEXT.equals(type) || TYPE_PC.equals(type) || TYPE_APP.equals(type) || TYPE_MEDIA.equals(type)) {
                return value != null && value.length() > 0;
            }
            return false;
        }

        /** 槽位和步骤列表中显示的一行摘要。 */
        public String summary() {
            if (TYPE_KEY.equals(type)) {
                String label = KeyboardShortcut.formatLabel(mods, vk);
                return label.length() > 0 ? "键盘 " + label : "键盘快捷键";
            }
            if (TYPE_TEXT.equals(type)) {
                return "输入「" + clip(value, 12) + "」";
            }
            if (TYPE_PC.equals(type)) {
                return "电脑 " + pcLabel(value);
            }
            if (TYPE_APP.equals(type)) {
                return "打开 " + appLabel(value);
            }
            if (TYPE_MEDIA.equals(type)) {
                return "媒体 " + mediaLabel(value);
            }
            return "未知步骤";
        }

        public JSONObject toJson() {
            try {
                JSONObject o = new JSONObject();
                o.put("type", type);
                o.put("mods", mods);
                o.put("vk", vk);
                o.put("value", value == null ? "" : value);
                return o;
            } catch (Exception e) {
                return new JSONObject();
            }
        }

        public static Step fromJson(JSONObject o) {
            if (o == null) return null;
            String type = o.optString("type", "");
            int mods = o.optInt("mods", 0);
            int vk = o.optInt("vk", 0);
            String value = o.optString("value", "");
            Step s = new Step(type, mods, vk, value);
            return s.isValid() ? s : null;
        }
    }

    public String name;
    public final List<Step> steps = new ArrayList<Step>();
    public int intervalMs = DEFAULT_INTERVAL_MS;

    public ShortcutMacro(String name) {
        this.name = name == null ? "" : name;
    }

    public ShortcutMacro add(Step step) {
        if (step != null && step.isValid() && steps.size() < MAX_STEPS) {
            steps.add(step);
        }
        return this;
    }

    /** 槽位摘要：单步骤显示该步骤（如 Ctrl+C / 截图 / 打开 浏览器），多步骤显示「宏 · N 步」。 */
    public String summary() {
        if (steps.isEmpty()) return "未设置步骤";
        if (steps.size() == 1) return steps.get(0).summary();
        return "宏 · " + steps.size() + " 步";
    }

    public JSONObject toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("name", name == null ? "" : name);
            o.put("intervalMs", intervalMs);
            JSONArray arr = new JSONArray();
            for (Step s : steps) {
                if (s != null && s.isValid()) arr.put(s.toJson());
            }
            o.put("steps", arr);
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public static ShortcutMacro fromJson(JSONObject o) {
        if (o == null) return null;
        String name = o.optString("name", "");
        ShortcutMacro m = new ShortcutMacro(name);
        m.intervalMs = clampInterval(o.optInt("intervalMs", DEFAULT_INTERVAL_MS));
        JSONArray arr = o.optJSONArray("steps");
        if (arr != null) {
            for (int i = 0; i < arr.length() && m.steps.size() < MAX_STEPS; i++) {
                Step s = Step.fromJson(arr.optJSONObject(i));
                if (s != null) m.steps.add(s);
            }
        }
        return m;
    }

    public static String serialize(List<ShortcutMacro> slots) {
        JSONArray arr = new JSONArray();
        if (slots != null) {
            for (int i = 0; i < slots.size() && i < MAX_SLOTS; i++) {
                ShortcutMacro m = slots.get(i);
                if (m != null && !m.steps.isEmpty()) arr.put(m.toJson());
            }
        }
        return arr.toString();
    }

    /** 容错解析：跳过损坏项与空步骤槽位；全部损坏时返回空列表，由调用方回退默认/旧数据。 */
    public static List<ShortcutMacro> deserialize(String raw) {
        List<ShortcutMacro> out = new ArrayList<ShortcutMacro>();
        if (raw == null || raw.trim().length() == 0) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && out.size() < MAX_SLOTS; i++) {
                ShortcutMacro m = fromJson(arr.optJSONObject(i));
                if (m == null || m.steps.isEmpty()) continue;
                if (m.name == null || m.name.trim().length() == 0) m.name = m.summary();
                out.add(m);
            }
        } catch (Exception ignore) {
            out.clear();
        }
        return out;
    }

    /** 默认示例：常用快捷键 + 快捷电脑动作 + 一个多步宏示例。 */
    public static List<ShortcutMacro> defaults() {
        List<ShortcutMacro> out = new ArrayList<ShortcutMacro>();
        out.add(new ShortcutMacro("复制").add(Step.key(KeyboardPacket.MOD_CTRL, 'C')));
        out.add(new ShortcutMacro("粘贴").add(Step.key(KeyboardPacket.MOD_CTRL, 'V')));
        out.add(new ShortcutMacro("撤销").add(Step.key(KeyboardPacket.MOD_CTRL, 'Z')));
        out.add(new ShortcutMacro("切换窗口").add(Step.key(KeyboardPacket.MOD_ALT, KeyboardPacket.VK_TAB)));
        out.add(new ShortcutMacro("截图").add(Step.pc("screenshot")));
        out.add(new ShortcutMacro("显示桌面").add(Step.pc("show_desktop")));
        out.add(new ShortcutMacro("静音切换").add(Step.media("mute")));
        out.add(new ShortcutMacro("打开浏览器").add(Step.app("browser")));
        out.add(new ShortcutMacro("打开终端").add(Step.app("terminal")));
        ShortcutMacro runCmd = new ShortcutMacro("宏示例：运行 cmd");
        runCmd.intervalMs = 600;
        runCmd.add(Step.key(KeyboardPacket.MOD_WIN, 'R'));
        runCmd.add(Step.text("cmd"));
        runCmd.add(Step.key(0, KeyboardPacket.VK_RETURN));
        out.add(runCmd);
        return out;
    }

    /**
     * 把旧版「遥控 → 我的快捷槽位」（shortcuts_v1 JSON）迁移为新的快捷键槽位，保留用户原来的名称和动作。
     * 旧数据格式：[{ "label": "...", "action": "...", "target": "..." }]
     */
    public static List<ShortcutMacro> fromLegacy(String raw) {
        List<ShortcutMacro> out = new ArrayList<ShortcutMacro>();
        if (raw == null || raw.trim().length() == 0) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && out.size() < MAX_SLOTS; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String label = o.optString("label", "").trim();
                String action = o.optString("action", "");
                String target = o.optString("target", "");
                if (label.length() == 0 || action.length() == 0) continue;
                ShortcutMacro m = new ShortcutMacro(label);
                if (action.startsWith("media_")) {
                    String key = action.substring("media_".length());
                    if (key.equals("mute") || key.equals("play_pause") || key.equals("prev") || key.equals("next")) {
                        m.add(Step.media(key));
                    }
                } else if ("launch".equals(action)) {
                    if (target.length() > 0) m.add(Step.app(target));
                } else if ("explorer".equals(action) || "settings".equals(action)) {
                    // 旧版把这些当 pc_action 发；新版统一走「打开应用」动作
                    m.add(Step.app(action));
                } else {
                    m.add(Step.pc(action));
                }
                if (!m.steps.isEmpty()) out.add(m);
            }
        } catch (Exception ignore) {
            out.clear();
        }
        return out;
    }

    public static int clampInterval(int ms) {
        return Math.max(MIN_INTERVAL_MS, Math.min(MAX_INTERVAL_MS, ms));
    }

    public static String pcLabel(String action) {
        if (action == null) return "动作";
        switch (action) {
            case "screenshot": return "截图";
            case "show_desktop": return "显示桌面";
            case "task_manager": return "任务管理器";
            case "lock": return "锁定电脑";
            case "sleep": return "睡眠";
            case "restart": return "重启电脑";
            case "shutdown": return "关机";
            case "explorer": return "文件资源管理器";
            case "settings": return "系统设置";
            case "alt_tab": return "切换窗口";
            case "run": return "运行窗口";
            default: return action;
        }
    }

    public static String appLabel(String target) {
        if (target == null) return "应用";
        switch (target) {
            case "browser": return "浏览器";
            case "vscode": return "VS Code";
            case "blender": return "Blender";
            case "terminal": return "终端";
            case "explorer": return "文件资源管理器";
            case "settings": return "Windows 设置";
            default: return target;
        }
    }

    public static String mediaLabel(String key) {
        if (key == null) return "按键";
        switch (key) {
            case "mute": return "静音切换";
            case "play_pause": return "播放 / 暂停";
            case "prev": return "上一曲";
            case "next": return "下一曲";
            default: return key;
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String one = s.replace('\n', ' ').replace('\r', ' ').trim();
        if (one.length() <= max) return one;
        return one.substring(0, Math.max(0, max - 1)) + "…";
    }
}

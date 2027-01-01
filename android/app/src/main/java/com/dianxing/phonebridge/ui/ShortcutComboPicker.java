package com.dianxing.phonebridge.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.TextView;
import android.widget.Toast;

import com.dianxing.phonebridge.R;
import com.dianxing.phonebridge.trackpad.KeyboardPacket;
import com.dianxing.phonebridge.trackpad.KeyboardShortcut;

import java.util.List;

/**
 * 复用「触控板 / 键盘」页的自定义快捷键编辑器（dialog_shortcut_editor.xml）：
 * 点亮修饰键 + 选择主键 + 实时预览，保存时回调 (mods, vk)。
 * 与键盘页共用 KeyboardShortcut / KeyboardPacket 的键值与标签，避免两套键位逻辑。
 */
public final class ShortcutComboPicker {
    public interface Callback {
        void onPicked(int mods, int vk);
    }

    private ShortcutComboPicker() {
    }

    public static void show(final Context ctx, String title, int initialMods, int initialVk, final Callback cb) {
        final View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_shortcut_editor, null);
        TextView titleView = (TextView) root.findViewById(R.id.tvShortcutTitle);
        if (titleView != null) {
            titleView.setText(title == null ? "选择键盘快捷键" : title);
        }
        // 这个对话框只负责选择组合键：隐藏键盘页专用的「删除槽位 / 恢复默认」按钮
        root.findViewById(R.id.btnShortcutDelete).setVisibility(View.GONE);
        root.findViewById(R.id.btnShortcutReset).setVisibility(View.GONE);

        final TextView editCtrl = (TextView) root.findViewById(R.id.editModCtrl);
        final TextView editShift = (TextView) root.findViewById(R.id.editModShift);
        final TextView editAlt = (TextView) root.findViewById(R.id.editModAlt);
        final TextView editWin = (TextView) root.findViewById(R.id.editModWin);
        final TextView preview = (TextView) root.findViewById(R.id.tvShortcutPreview);
        final GridView keyGrid = (GridView) root.findViewById(R.id.shortcutKeyGrid);
        final int[] modsHolder = new int[] { Math.max(0, Math.min(0x0F, initialMods)) };
        final int[] vkHolder = new int[] { initialVk > 0 ? initialVk : 'A' };
        final List<KeyboardShortcut.KeyOption> options = KeyboardShortcut.keyOptions();

        final Runnable refresh = new Runnable() {
            @Override public void run() {
                int m = modsHolder[0];
                int v = vkHolder[0];
                applyEditMod(editCtrl, KeyboardPacket.MOD_CTRL, m);
                applyEditMod(editShift, KeyboardPacket.MOD_SHIFT, m);
                applyEditMod(editAlt, KeyboardPacket.MOD_ALT, m);
                applyEditMod(editWin, KeyboardPacket.MOD_WIN, m);
                String label = KeyboardShortcut.formatLabel(m, v);
                preview.setText("预览：" + (label.length() > 0 ? label : "请选择主键"));
                ((BaseAdapter) keyGrid.getAdapter()).notifyDataSetChanged();
            }
        };

        View.OnClickListener modToggle = new View.OnClickListener() {
            @Override public void onClick(View v) {
                int bit = 0;
                if (v == editCtrl) bit = KeyboardPacket.MOD_CTRL;
                else if (v == editShift) bit = KeyboardPacket.MOD_SHIFT;
                else if (v == editAlt) bit = KeyboardPacket.MOD_ALT;
                else if (v == editWin) bit = KeyboardPacket.MOD_WIN;
                modsHolder[0] ^= bit;
                refresh.run();
            }
        };
        editCtrl.setOnClickListener(modToggle);
        editShift.setOnClickListener(modToggle);
        editAlt.setOnClickListener(modToggle);
        editWin.setOnClickListener(modToggle);

        keyGrid.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return options.size(); }
            @Override public Object getItem(int position) { return options.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                final KeyboardShortcut.KeyOption opt = options.get(position);
                TextView btn = (TextView) convertView;
                if (btn == null) {
                    btn = new TextView(ctx);
                    btn.setTextSize(12f);
                    btn.setGravity(android.view.Gravity.CENTER);
                    btn.setLayoutParams(new android.widget.AbsListView.LayoutParams(
                            android.widget.AbsListView.LayoutParams.MATCH_PARENT,
                            (int) (30 * ctx.getResources().getDisplayMetrics().density)));
                }
                boolean selected = opt.vk == vkHolder[0];
                btn.setText(opt.name);
                btn.setBackgroundResource(selected ? R.drawable.bg_tp_tool_on : R.drawable.bg_tp_tool);
                btn.setTextColor(selected ? 0xFF10160D : 0xFFEDF3E9);
                btn.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        vkHolder[0] = opt.vk;
                        refresh.run();
                    }
                });
                return btn;
            }
        });

        final AlertDialog dialog = new AlertDialog.Builder(ctx).setView(root).create();
        root.findViewById(R.id.btnShortcutSave).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!KeyboardShortcut.isValid(modsHolder[0], vkHolder[0])) {
                    Toast.makeText(ctx, "请选择主键", Toast.LENGTH_SHORT).show();
                    return;
                }
                cb.onPicked(modsHolder[0], vkHolder[0]);
                dialog.dismiss();
            }
        });
        root.findViewById(R.id.btnShortcutCancel).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dialog.dismiss(); }
        });
        refresh.run();
        dialog.show();
    }

    private static void applyEditMod(TextView view, int bit, int mods) {
        boolean on = (mods & bit) != 0;
        view.setBackgroundResource(on ? R.drawable.bg_tp_tool_on : R.drawable.bg_tp_tool);
        view.setTextColor(on ? 0xFF10160D : 0xFFEDF3E9);
    }
}

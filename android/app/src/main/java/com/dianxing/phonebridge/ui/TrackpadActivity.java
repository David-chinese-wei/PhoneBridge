package com.dianxing.phonebridge.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.dianxing.phonebridge.R;
import com.dianxing.phonebridge.engine.BridgeEngine;
import com.dianxing.phonebridge.service.BridgeService;
import com.dianxing.phonebridge.trackpad.KeyboardPacket;
import com.dianxing.phonebridge.trackpad.KeyboardShortcut;
import com.dianxing.phonebridge.trackpad.TrackpadPacket;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 独立功能模块：电脑触控板 + 电脑键盘。
 * - 触控板分页：深色大面积触控面、左侧竖排工具栏（剪贴板粘贴、剪切、撤销、复制、后退/前进）、
 *   顶部连接状态红/绿点、右上齿轮灵敏度/旋转方向/键盘图标、中央准星方向箭头、底部左键/右键小按钮。
 * - 键盘分页：调用手机默认系统输入法（支持中文候选、英文、符号），另附 Ctrl/Shift/Alt/Win 粘滞修饰键
 *   与 Esc/Tab/方向/F1-F12 等电脑特殊键条。
 */
public class TrackpadActivity extends Activity {
    private static final String SP_NAME = "trackpad_prefs";
    private static final long MOVE_INTERVAL_MS = 14L; // 移动事件最多 ~70Hz，按下/抬起立即发

    private BridgeEngine engine;
    private boolean bound = false;

    private final Map<Integer, float[]> activePointers = new LinkedHashMap<Integer, float[]>();
    private boolean movePending = false;
    private long lastMoveSentMs = 0L;
    private PadView padView;

    private SeekBar sbCursor, sbScroll, sbPinch;
    private TextView tvCursorVal, tvScrollVal, tvPinchVal, tvTrackpadStatus;
    private float cursorSens = 1.5f, scrollSens = 1.0f, pinchSens = 1.0f;
    private boolean suppressSeek = false;

    private View tpPage, kbPage, tpSensPanel;
    private TextView tabTouchpad, tabKeyboard, btnModCtrl, btnModShift, btnModAlt, btnModWin;
    private LinearLayout kbShortcutSlots;
    private List<KeyboardShortcut.Slot> shortcutSlots;
    private ImeEditText imeInput;
    private boolean keyboardPageShown = false;
    private int stickyMods = 0;
    private int rotationStep = 0;
    private long lastComboMs = 0L;
    private int lastComboKey = -1;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            engine = ((BridgeService.LocalBinder) service).getEngine();
            sendConfig();
            if (engine != null) engine.sendKeyboardConfig(true);
            refreshStatus();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            engine = null;
            refreshStatus();
        }
    };

    private final Runnable statusTicker = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            handler.postDelayed(this, 1000L);
        }
    };

    private final Runnable moveFlusher = new Runnable() {
        @Override
        public void run() {
            movePending = false;
            lastMoveSentMs = SystemClock.uptimeMillis();
            sendContacts();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_trackpad);

        SharedPreferences sp = getSharedPreferences(SP_NAME, Context.MODE_PRIVATE);
        cursorSens = clampSens(sp.getFloat("cursor", 1.5f));
        scrollSens = clampSens(sp.getFloat("scroll", 1.0f));
        pinchSens = clampSens(sp.getFloat("pinch", 1.0f));
        rotationStep = sp.getInt("rotation_step", 0);
        String savedSlots = sp.getString("shortcut_slots", "");
        shortcutSlots = (savedSlots == null || savedSlots.trim().length() == 0)
                ? KeyboardShortcut.defaultSlots() : KeyboardShortcut.deserialize(savedSlots);
        applyRotation(false);

        tvCursorVal = (TextView) findViewById(R.id.tvCursorVal);
        tvScrollVal = (TextView) findViewById(R.id.tvScrollVal);
        tvPinchVal = (TextView) findViewById(R.id.tvPinchVal);
        tvTrackpadStatus = (TextView) findViewById(R.id.tvTrackpadStatus);
        sbCursor = (SeekBar) findViewById(R.id.sbCursor);
        sbScroll = (SeekBar) findViewById(R.id.sbScroll);
        sbPinch = (SeekBar) findViewById(R.id.sbPinch);

        tpPage = findViewById(R.id.tpPage);
        kbPage = findViewById(R.id.kbPage);
        tpSensPanel = findViewById(R.id.tpSensPanel);
        tabTouchpad = (TextView) findViewById(R.id.tabTouchpad);
        tabKeyboard = (TextView) findViewById(R.id.tabKeyboard);
        btnModCtrl = (TextView) findViewById(R.id.btnModCtrl);
        btnModShift = (TextView) findViewById(R.id.btnModShift);
        btnModAlt = (TextView) findViewById(R.id.btnModAlt);
        btnModWin = (TextView) findViewById(R.id.btnModWin);
        imeInput = (ImeEditText) findViewById(R.id.imeInput);

        syncSeekUi();
        SeekBar.OnSeekBarChangeListener seekListener = new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (suppressSeek || !fromUser) return;
                float val = Math.round((0.25f + progress / 10f) * 100f) / 100f;
                if (seekBar == sbCursor) cursorSens = val;
                else if (seekBar == sbScroll) scrollSens = val;
                else pinchSens = val;
                updateLabels();
                persistSens();
                sendConfig();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        };
        sbCursor.setOnSeekBarChangeListener(seekListener);
        sbScroll.setOnSeekBarChangeListener(seekListener);
        sbPinch.setOnSeekBarChangeListener(seekListener);

        findViewById(R.id.btnTrackpadBack).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                releaseAllInput();
                finish();
            }
        });

        tabTouchpad.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showTouchpadPage(); }
        });
        tabKeyboard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showKeyboardPage(); }
        });
        findViewById(R.id.btnTpKeyboard).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showKeyboardPage(); }
        });
        findViewById(R.id.btnTpSettings).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (keyboardPageShown) showTouchpadPage();
                tpSensPanel.setVisibility(tpSensPanel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            }
        });
        findViewById(R.id.btnTpRotate).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                releaseTouchpad();
                rotationStep = (rotationStep + 1) % 3;
                getSharedPreferences(SP_NAME, Context.MODE_PRIVATE).edit().putInt("rotation_step", rotationStep).apply();
                applyRotation(true);
            }
        });

        // 触控板左侧快捷工具栏
        findViewById(R.id.btnToolPaste).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pasteFromPhoneClipboard(); }
        });
        findViewById(R.id.btnToolCut).setOnClickListener(shortcutListener('X', KeyboardPacket.MOD_CTRL, "剪切 Ctrl+X"));
        findViewById(R.id.btnToolUndo).setOnClickListener(shortcutListener('Z', KeyboardPacket.MOD_CTRL, "撤销 Ctrl+Z"));
        findViewById(R.id.btnToolCopy).setOnClickListener(shortcutListener('C', KeyboardPacket.MOD_CTRL, "复制 Ctrl+C"));
        findViewById(R.id.btnToolBack).setOnClickListener(shortcutListener(KeyboardPacket.VK_LEFT, KeyboardPacket.MOD_ALT, "后退 Alt+←"));
        findViewById(R.id.btnToolForward).setOnClickListener(shortcutListener(KeyboardPacket.VK_RIGHT, KeyboardPacket.MOD_ALT, "前进 Alt+→"));

        // 底部左键/右键按钮：发送一次标准单指/双指轻点，让电脑端按当前模式合成对应点击
        findViewById(R.id.btnMouseLeft).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { simulateTapGesture(false); }
        });
        findViewById(R.id.btnMouseRight).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { simulateTapGesture(true); }
        });

        setupKeyboardPage();

        FrameLayout container = (FrameLayout) findViewById(R.id.tpPadContainer);
        padView = new PadView(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        container.addView(padView, 0, lp); // 放在左键/右键按钮下方
        refreshStatus();
    }

    // ==================== 分页与键盘逻辑 ====================

    private void setupKeyboardPage() {
        imeInput.setImeListener(new ImeEditText.Listener() {
            @Override
            public void onCommitText(String text) {
                BridgeEngine e = engine;
                if (e == null || !e.isConnected()) {
                    toast("未连接电脑");
                    return;
                }
                int mods = stickyMods;
                // 点亮修饰键 + 输入法打字 → 取首个 ASCII 字母/数字发组合快捷键
                // （中文输入法常一次提交 "c " 或先 finishComposingText 再 commitText，故取首字符并做短时去重）
                if (mods != 0 && text.length() > 0) {
                    char ch = 0;
                    for (int i = 0; i < text.length(); i++) {
                        char c = text.charAt(i);
                        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                                || (c >= '0' && c <= '9')) {
                            ch = c;
                            break;
                        }
                    }
                    if (ch != 0) {
                        int vk = (ch >= 'a' && ch <= 'z') ? Character.toUpperCase(ch) : ch;
                        if (!isDuplicateCombo(mods, vk)) e.sendKeyboardTap(vk, mods);
                        clearStickyMods();
                        return;
                    }
                }
                e.sendKeyboardText(text);
                clearStickyMods();
            }

            @Override
            public void onSpecialKey(int vkCode) {
                sendSpecialKey(vkCode, 0);
            }
        });

        View.OnClickListener modClick = new View.OnClickListener() {
            @Override public void onClick(View v) {
                int bit = 0;
                if (v == btnModCtrl) bit = KeyboardPacket.MOD_CTRL;
                else if (v == btnModShift) bit = KeyboardPacket.MOD_SHIFT;
                else if (v == btnModAlt) bit = KeyboardPacket.MOD_ALT;
                else if (v == btnModWin) bit = KeyboardPacket.MOD_WIN;
                stickyMods ^= bit;
                refreshModButtons();
            }
        };
        btnModCtrl.setOnClickListener(modClick);
        btnModShift.setOnClickListener(modClick);
        btnModAlt.setOnClickListener(modClick);
        btnModWin.setOnClickListener(modClick);

        Object[][] keys = new Object[][] {
            {"Esc", KeyboardPacket.VK_ESCAPE, 0},
            {"Tab", KeyboardPacket.VK_TAB, 0},
            {"Enter", KeyboardPacket.VK_RETURN, 0},
            {"⌫ 退格", KeyboardPacket.VK_BACK, 0},
            {"Del", KeyboardPacket.VK_DELETE, 0},
            {"Space", KeyboardPacket.VK_SPACE, 0},
            {"←", KeyboardPacket.VK_LEFT, 0},
            {"↑", KeyboardPacket.VK_UP, 0},
            {"↓", KeyboardPacket.VK_DOWN, 0},
            {"→", KeyboardPacket.VK_RIGHT, 0},
            {"Home", KeyboardPacket.VK_HOME, 0},
            {"End", KeyboardPacket.VK_END, 0},
            {"PgUp", KeyboardPacket.VK_PRIOR, 0},
            {"PgDn", KeyboardPacket.VK_NEXT, 0},
            {"F1", 0x70, 0}, {"F2", 0x71, 0}, {"F3", 0x72, 0}, {"F4", 0x73, 0},
            {"F5", 0x74, 0}, {"F6", 0x75, 0}, {"F7", 0x76, 0}, {"F8", 0x77, 0},
            {"F9", 0x78, 0}, {"F10", 0x79, 0}, {"F11", 0x7A, 0}, {"F12", 0x7B, 0},
        };
        LinearLayout bar = (LinearLayout) findViewById(R.id.kbSpecialKeys);
        float density = getResources().getDisplayMetrics().density;
        for (final Object[] k : keys) {
            TextView btn = new TextView(this);
            btn.setText((String) k[0]);
            btn.setTextSize(12f);
            btn.setTextColor(0xFFEDF3E9);
            btn.setGravity(android.view.Gravity.CENTER);
            btn.setBackgroundResource(R.drawable.bg_tp_tool);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, (int) (36 * density));
            lp.setMargins((int) (3 * density), 0, (int) (3 * density), 0);
            int padH = (int) (11 * density);
            btn.setPadding(padH, 0, padH, 0);
            final int vk = (Integer) k[1];
            final int fixedMods = (Integer) k[2];
            btn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { sendSpecialKey(vk, fixedMods); }
            });
            bar.addView(btn, lp);
        }

        findViewById(R.id.btnShowIme).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showImeKeyboard(); }
        });
        findViewById(R.id.btnHideIme).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { hideImeKeyboard(); }
        });
        View tapArea = findViewById(R.id.kbImeTapArea);
        if (tapArea != null) {
            tapArea.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showImeKeyboard(); }
            });
        }
        imeInput.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showImeKeyboard(); }
        });
        kbShortcutSlots = (LinearLayout) findViewById(R.id.kbShortcutSlots);
        renderShortcutSlots();
    }

    private boolean isDuplicateCombo(int mods, int vk) {
        long now = System.currentTimeMillis();
        int key = (mods << 8) | vk;
        if (now - lastComboMs < 150L && lastComboKey == key) return true;
        lastComboMs = now;
        lastComboKey = key;
        return false;
    }

    /** 渲染一键快捷键槽位：点击直接发送组合键，长按（或空白槽点击）打开自定义编辑器。 */
    private void renderShortcutSlots() {
        if (kbShortcutSlots == null) return;
        kbShortcutSlots.removeAllViews();
        if (shortcutSlots == null) shortcutSlots = KeyboardShortcut.defaultSlots();
        float density = getResources().getDisplayMetrics().density;
        for (int i = 0; i < shortcutSlots.size(); i++) {
            final int idx = i;
            final KeyboardShortcut.Slot slot = shortcutSlots.get(i);
            TextView btn = new TextView(this);
            boolean empty = slot.isEmpty();
            btn.setText(empty ? "＋ 自定义" : slot.label());
            btn.setTextSize(empty ? 10f : 11f);
            btn.setTextColor(empty ? 0xFFC9F36A : 0xFFEDF3E9);
            btn.setGravity(android.view.Gravity.CENTER);
            btn.setBackgroundResource(R.drawable.bg_tp_tool);
            btn.setSingleLine(false);
            btn.setMaxLines(2);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    (int) (78 * density), (int) (42 * density));
            lp.setMargins((int) (3 * density), 0, (int) (3 * density), 0);
            btn.setLayoutParams(lp);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (slot.isEmpty()) openShortcutEditor(idx);
                    else sendShortcutSlot(slot);
                }
            });
            btn.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    openShortcutEditor(idx);
                    return true;
                }
            });
            kbShortcutSlots.addView(btn);
        }
    }

    private void sendShortcutSlot(KeyboardShortcut.Slot slot) {
        BridgeEngine e = engine;
        if (e == null || !e.isConnected()) {
            toast("未连接电脑");
            return;
        }
        e.sendKeyboardTap(slot.vk, slot.mods);
        clearStickyMods();
    }

    private void persistShortcutSlots() {
        try {
            getSharedPreferences(SP_NAME, Context.MODE_PRIVATE).edit()
                    .putString("shortcut_slots", KeyboardShortcut.serialize(shortcutSlots))
                    .apply();
        } catch (Throwable ignore) { }
    }

    /** 自定义快捷键编辑器：修饰键多选 + 主键网格 + 实时预览 + 保存/删除/恢复默认。 */
    private void openShortcutEditor(final int index) {
        if (shortcutSlots == null) shortcutSlots = KeyboardShortcut.defaultSlots();
        final KeyboardShortcut.Slot current = shortcutSlots.get(index);
        final View root = LayoutInflater.from(this).inflate(R.layout.dialog_shortcut_editor, null);
        final TextView editCtrl = (TextView) root.findViewById(R.id.editModCtrl);
        final TextView editShift = (TextView) root.findViewById(R.id.editModShift);
        final TextView editAlt = (TextView) root.findViewById(R.id.editModAlt);
        final TextView editWin = (TextView) root.findViewById(R.id.editModWin);
        final TextView preview = (TextView) root.findViewById(R.id.tvShortcutPreview);
        final GridView keyGrid = (GridView) root.findViewById(R.id.shortcutKeyGrid);
        final int[] modsHolder = new int[] { current.isEmpty() ? KeyboardPacket.MOD_CTRL : current.mods };
        final int[] vkHolder = new int[] { current.isEmpty() ? 'A' : current.vk };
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
                preview.setText("预览：" + (label.length() > 0 ? label : "请选择修饰键和主键"));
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
                    btn = new TextView(TrackpadActivity.this);
                    btn.setTextSize(12f);
                    btn.setGravity(android.view.Gravity.CENTER);
                    btn.setLayoutParams(new AbsListView.LayoutParams(
                            AbsListView.LayoutParams.MATCH_PARENT, (int) (36 * getResources().getDisplayMetrics().density)));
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

        final AlertDialog dialog = new AlertDialog.Builder(this).setView(root).create();
        root.findViewById(R.id.btnShortcutSave).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!KeyboardShortcut.isValid(modsHolder[0], vkHolder[0])) {
                    toast("请至少选择一个修饰键和主键");
                    return;
                }
                shortcutSlots.set(index, new KeyboardShortcut.Slot(modsHolder[0], vkHolder[0]));
                persistShortcutSlots();
                renderShortcutSlots();
                toast("已保存 " + KeyboardShortcut.formatLabel(modsHolder[0], vkHolder[0]));
                dialog.dismiss();
            }
        });
        root.findViewById(R.id.btnShortcutDelete).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                shortcutSlots.set(index, new KeyboardShortcut.Slot(0, 0));
                persistShortcutSlots();
                renderShortcutSlots();
                toast("已清空槽位");
                dialog.dismiss();
            }
        });
        root.findViewById(R.id.btnShortcutReset).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                shortcutSlots = KeyboardShortcut.defaultSlots();
                persistShortcutSlots();
                renderShortcutSlots();
                toast("已恢复默认快捷键槽位");
                dialog.dismiss();
            }
        });
        root.findViewById(R.id.btnShortcutCancel).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dialog.dismiss(); }
        });
        refresh.run();
        dialog.show();
    }

    private void applyEditMod(TextView btn, int bit, int mods) {
        boolean on = (mods & bit) != 0;
        btn.setBackgroundResource(on ? R.drawable.bg_tp_tool_on : R.drawable.bg_tp_tool);
        btn.setTextColor(on ? 0xFF10160D : 0xFFEDF3E9);
        btn.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
    }

    private void sendSpecialKey(int vk, int extraMods) {
        BridgeEngine e = engine;
        int mods = extraMods | stickyMods;
        if (e == null || !e.isConnected()) {
            toast("未连接电脑");
            clearStickyMods();
            return;
        }
        e.sendKeyboardTap(vk, mods);
        clearStickyMods();
    }

    private void clearStickyMods() {
        stickyMods = 0;
        refreshModButtons();
    }

    private void refreshModButtons() {
        applyModBtn(btnModCtrl, KeyboardPacket.MOD_CTRL);
        applyModBtn(btnModShift, KeyboardPacket.MOD_SHIFT);
        applyModBtn(btnModAlt, KeyboardPacket.MOD_ALT);
        applyModBtn(btnModWin, KeyboardPacket.MOD_WIN);
    }

    private void applyModBtn(TextView btn, int bit) {
        boolean on = (stickyMods & bit) != 0;
        btn.setBackgroundResource(on ? R.drawable.bg_tp_tool_on : R.drawable.bg_tp_tool);
        btn.setTextColor(on ? 0xFF10160D : 0xFFEDF3E9);
        btn.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
    }

    private void showTouchpadPage() {
        keyboardPageShown = false;
        releaseTouchpad();
        hideImeKeyboard();
        clearStickyMods();
        tpPage.setVisibility(View.VISIBLE);
        kbPage.setVisibility(View.GONE);
        tabTouchpad.setBackgroundResource(R.drawable.bg_tp_tab_on);
        tabTouchpad.setTextColor(0xFF10160D);
        tabTouchpad.setTypeface(null, android.graphics.Typeface.BOLD);
        tabKeyboard.setBackgroundResource(android.R.color.transparent);
        tabKeyboard.setTextColor(0xFFEDF3E9);
        tabKeyboard.setTypeface(null, android.graphics.Typeface.NORMAL);
    }

    private void showKeyboardPage() {
        releaseTouchpad();
        keyboardPageShown = true;
        hideImeKeyboard(); // 进入键盘页默认收起软键盘，不一直挂着；点击输入区或「调出键盘」才弹出
        tpPage.setVisibility(View.GONE);
        kbPage.setVisibility(View.VISIBLE);
        tabKeyboard.setBackgroundResource(R.drawable.bg_tp_tab_on);
        tabKeyboard.setTextColor(0xFF10160D);
        tabKeyboard.setTypeface(null, android.graphics.Typeface.BOLD);
        tabTouchpad.setBackgroundResource(android.R.color.transparent);
        tabTouchpad.setTextColor(0xFFEDF3E9);
        tabTouchpad.setTypeface(null, android.graphics.Typeface.NORMAL);
    }

    private void showImeKeyboard() {
        try {
            imeInput.requestFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(imeInput, InputMethodManager.SHOW_FORCED);
        } catch (Throwable ignore) { }
    }

    private void hideImeKeyboard() {
        try {
            // 必须先清掉输入框焦点并清除未提交候选，否则焦点仍在时系统会在窗口变化/切页/旋转后自动重新弹出软键盘
            imeInput.clearFocus();
            imeInput.resetInputState();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(imeInput.getWindowToken(), 0);
        } catch (Throwable ignore) { }
    }

    private void applyRotation(boolean notify) {
        switch (rotationStep) {
            case 1: setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT); break;
            case 2: setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE); break;
            default: setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE); break;
        }
        if (notify) {
            String label = rotationStep == 1 ? "竖屏" : rotationStep == 2 ? "反向横屏" : "横屏";
            toast("屏幕方向：" + label);
        }
    }

    private void pasteFromPhoneClipboard() {
        BridgeEngine e = engine;
        if (e == null || !e.isConnected()) {
            toast("未连接电脑");
            return;
        }
        String clipText = "";
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null
                    && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                if (cs != null) clipText = cs.toString();
            }
        } catch (Throwable ignore) { }

        if (clipText.length() > 0) {
            // 直接把手机剪贴板文本送到电脑光标处（不依赖电脑剪贴板，跨平台更可靠）
            e.sendKeyboardText(clipText);
            toast("已发送剪贴板文本到电脑（" + clipText.length() + " 字）");
        } else {
            // 手机剪贴板为空时尝试 Ctrl+V 让电脑粘贴自身剪贴板内容
            e.sendKeyboardTap('V', KeyboardPacket.MOD_CTRL);
            toast("手机剪贴板为空，已发送电脑 Ctrl+V");
        }
    }

    private View.OnClickListener shortcutListener(final int vkOrAsciiUpper, final int mods, final String label) {
        return new View.OnClickListener() {
            @Override public void onClick(View v) {
                BridgeEngine e = engine;
                if (e == null || !e.isConnected()) {
                    toast("未连接电脑");
                    return;
                }
                e.sendKeyboardTap(vkOrAsciiUpper, mods);
                toast(label);
            }
        };
    }

    /** 模拟单指/双指短轻点（对应电脑端左键点击 / 右键点击），驱动、原生与鼠标模拟三种模式通用。 */
    private void simulateTapGesture(final boolean right) {
        if (!activePointers.isEmpty()) return;
        handler.removeCallbacks(moveFlusher);
        movePending = false;
        activePointers.put(9001, new float[]{right ? 0.44f : 0.50f, 0.78f});
        if (right) activePointers.put(9002, new float[]{0.56f, 0.78f});
        flushTouchNow();
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                activePointers.remove(9001);
                if (right) activePointers.remove(9002);
                flushTouchNow();
            }
        }, 85L);
    }

    private void flushTouchNow() {
        handler.removeCallbacks(moveFlusher);
        movePending = false;
        lastMoveSentMs = SystemClock.uptimeMillis();
        sendContacts();
    }

    // ==================== 通用触控与连接状态 ====================

    private void syncSeekUi() {
        suppressSeek = true;
        sbCursor.setProgress(Math.round((cursorSens - 0.25f) * 10f));
        sbScroll.setProgress(Math.round((scrollSens - 0.25f) * 10f));
        sbPinch.setProgress(Math.round((pinchSens - 0.25f) * 10f));
        suppressSeek = false;
        updateLabels();
    }

    private void updateLabels() {
        tvCursorVal.setText(String.format(Locale.US, "光标灵敏度 %.2fx", cursorSens).replace("0x", "x"));
        tvScrollVal.setText(String.format(Locale.US, "滚动灵敏度 %.2fx", scrollSens).replace("0x", "x"));
        tvPinchVal.setText(String.format(Locale.US, "缩放灵敏度 %.2fx", pinchSens).replace("0x", "x"));
    }

    private static float clampSens(float v) {
        return Math.max(0.25f, Math.min(4.0f, v));
    }

    private void persistSens() {
        getSharedPreferences(SP_NAME, Context.MODE_PRIVATE).edit()
                .putFloat("cursor", cursorSens)
                .putFloat("scroll", scrollSens)
                .putFloat("pinch", pinchSens)
                .apply();
    }

    private void sendConfig() {
        BridgeEngine e = engine;
        if (e != null) e.sendTouchpadConfig(true, cursorSens, scrollSens, pinchSens);
    }

    private void refreshStatus() {
        BridgeEngine e = engine;
        boolean ok = e != null && e.isConnected();
        tvTrackpadStatus.setText(ok ? "● 已连接电脑" : "● 未连接电脑");
        tvTrackpadStatus.setTextColor(ok ? 0xFF7EE0A0 : 0xFFFF7B72);
    }

    private void sendContacts() {
        List<TrackpadPacket.Contact> list = new ArrayList<TrackpadPacket.Contact>(activePointers.size());
        for (Map.Entry<Integer, float[]> entry : activePointers.entrySet()) {
            float[] xy = entry.getValue();
            list.add(new TrackpadPacket.Contact(entry.getKey(), xy[0], xy[1]));
        }
        byte[] data = TrackpadPacket.encode(list);
        BridgeEngine e = engine;
        if (e != null) e.sendTouchpadPacket(data);
        if (padView != null) padView.invalidate();
    }

    private void releaseTouchpad() {
        handler.removeCallbacks(moveFlusher);
        movePending = false;
        boolean hadContacts = !activePointers.isEmpty();
        activePointers.clear();
        if (hadContacts) sendContacts(); // 仅在真有触点时发送零帧，避免多余流量
        else if (padView != null) padView.invalidate();
    }

    private void releaseAllInput() {
        releaseTouchpad();
        clearStickyMods();
        hideImeKeyboard();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onBackPressed() {
        // 返回键优先级：先收起正在弹出的软键盘 → 再切回触控板分页 → 最后退出页面
        if (imeInput.hasFocus()) {
            hideImeKeyboard();
            return;
        }
        if (keyboardPageShown) {
            showTouchpadPage();
            return;
        }
        releaseAllInput();
        super.onBackPressed();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!bound) {
            Intent svc = new Intent(this, BridgeService.class);
            bound = bindService(svc, serviceConn, Context.BIND_AUTO_CREATE);
        }
        sendConfig();
        handler.removeCallbacks(statusTicker);
        handler.post(statusTicker);
    }

    @Override
    protected void onPause() {
        releaseAllInput(); // 防止退到后台后电脑端触点或修饰键未抬起导致卡键
        super.onPause();
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(statusTicker);
        if (bound) {
            try { unbindService(serviceConn); } catch (Throwable ignore) { }
            bound = false;
            engine = null;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        releaseAllInput();
        super.onDestroy();
    }

    /** 触控板触摸面：跟踪最多 5 个触点的归一化坐标，绘制中央准星方向箭头与触点波纹。 */
    private final class PadView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint crossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        PadView(Context ctx) {
            super(ctx);
            setLayerType(View.LAYER_TYPE_HARDWARE, null);
            bgPaint.setColor(0xFF121815);
            linePaint.setColor(0xFF232E27);
            linePaint.setStrokeWidth(2f);
            dotPaint.setColor(0x40C9F36A);
            ringPaint.setColor(0xFFC9F36A);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(3f);
            arrowPaint.setColor(0x55486B55);
            crossPaint.setColor(0x88486B55);
            crossPaint.setStrokeWidth(2f);
            textPaint.setColor(0x665E7365);
            textPaint.setTextSize(26f);
            textPaint.setTextAlign(Paint.Align.CENTER);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            canvas.drawColor(0xFF121815);

            // 淡网格背景线
            for (int i = 1; i < 6; i++) {
                float x = w * i / 6f;
                canvas.drawLine(x, 0, x, h, linePaint);
            }
            for (int i = 1; i < 4; i++) {
                float y = h * i / 4f;
                canvas.drawLine(0, y, w, y, linePaint);
            }

            // 中央准星 + 四向箭头（参考虚拟触控板视觉元素）
            float crossHalf = Math.min(w, h) * 0.16f;
            canvas.drawLine(cx - crossHalf, cy, cx + crossHalf, cy, crossPaint);
            canvas.drawLine(cx, cy - crossHalf, cx, cy + crossHalf, crossPaint);
            canvas.drawCircle(cx, cy, crossHalf * 0.45f, crossPaint);

            drawArrowHead(canvas, cx, cy - crossHalf - 22f, 0);
            drawArrowHead(canvas, cx, cy + crossHalf + 22f, 180);
            drawArrowHead(canvas, cx - crossHalf - 22f, cy, -90);
            drawArrowHead(canvas, cx + crossHalf + 22f, cy, 90);

            canvas.drawText("TOUCHPAD", cx, cy + crossHalf + 62f, textPaint);

            for (Map.Entry<Integer, float[]> e : activePointers.entrySet()) {
                float x = e.getValue()[0] * w;
                float y = e.getValue()[1] * h;
                canvas.drawCircle(x, y, 42f, dotPaint);
                canvas.drawCircle(x, y, 42f, ringPaint);
            }
        }

        private void drawArrowHead(Canvas canvas, float cx, float cy, float rotationDeg) {
            canvas.save();
            canvas.rotate(rotationDeg, cx, cy);
            Path p = new Path();
            p.moveTo(cx, cy - 16f);
            p.lineTo(cx - 14f, cy + 8f);
            p.lineTo(cx + 14f, cy + 8f);
            p.close();
            arrowPaint.setStyle(Paint.Style.FILL);
            canvas.drawPath(p, arrowPaint);
            canvas.restore();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return true;

            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    activePointers.clear();
                case MotionEvent.ACTION_POINTER_DOWN: {
                    int idx = event.getActionIndex();
                    int pid = event.getPointerId(idx);
                    if (activePointers.size() < TrackpadPacket.MAX_CONTACTS || activePointers.containsKey(pid)) {
                        putPointer(event, idx, pid, w, h);
                    }
                    handler.removeCallbacks(moveFlusher);
                    movePending = false;
                    lastMoveSentMs = SystemClock.uptimeMillis();
                    sendContacts();
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    List<Integer> stale = new ArrayList<Integer>();
                    for (Integer id : activePointers.keySet()) {
                        boolean found = false;
                        for (int i = 0; i < event.getPointerCount(); i++) {
                            if (event.getPointerId(i) == id.intValue()) { found = true; break; }
                        }
                        if (!found) stale.add(id);
                    }
                    for (Integer id : stale) activePointers.remove(id);
                    for (int i = 0; i < event.getPointerCount(); i++) {
                        int pid = event.getPointerId(i);
                        if (activePointers.containsKey(pid)) putPointer(event, i, pid, w, h);
                    }
                    long now = SystemClock.uptimeMillis();
                    long dt = now - lastMoveSentMs;
                    if (dt >= MOVE_INTERVAL_MS) {
                        handler.removeCallbacks(moveFlusher);
                        movePending = false;
                        lastMoveSentMs = now;
                        sendContacts();
                    } else if (!movePending) {
                        movePending = true;
                        handler.postDelayed(moveFlusher, MOVE_INTERVAL_MS - dt);
                    }
                    padView.invalidate();
                    break;
                }
                case MotionEvent.ACTION_POINTER_UP: {
                    int pid = event.getPointerId(event.getActionIndex());
                    activePointers.remove(pid);
                    handler.removeCallbacks(moveFlusher);
                    movePending = false;
                    lastMoveSentMs = SystemClock.uptimeMillis();
                    sendContacts();
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    releaseTouchpad();
                    break;
                }
                default:
                    break;
            }
            return true;
        }

        private void putPointer(MotionEvent event, int index, int id, int w, int h) {
            float x = event.getX(index) / (float) w;
            float y = event.getY(index) / (float) h;
            x = Math.max(0f, Math.min(1f, x));
            y = Math.max(0f, Math.min(1f, y));
            activePointers.put(id, new float[]{x, y});
        }
    }
}

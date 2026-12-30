package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.text.Editable;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.widget.EditText;

import com.dianxing.phonebridge.trackpad.KeyboardPacket;

/**
 * 原生输入法桥接输入框（用于把手机的默认输入法变成电脑键盘）：
 * - 拼音/笔画等候选组合过程中仅由 super.setComposingText 显示在本输入框内，绝不发给电脑，避免候选上屏重复或丢字；
 * - IME 确认候选调用 commitText 时，把已提交的 UTF-8 文本发给电脑并清空本地缓冲，供下一组输入使用；
 * - 退格/前向删除/方向键/回车/Esc/Tab 等拦截后转成 VK 键码发给电脑。
 */
public class ImeEditText extends EditText {

    public interface Listener {
        /** 已提交文本（中文候选、英文单词、符号等，可能包含换行 \n，由电脑端转为 VK_RETURN）。 */
        void onCommitText(String text);
        /** 特殊功能键（VK_BACK、VK_RETURN、VK_LEFT 等 Windows 虚拟键码），交由电脑端执行。 */
        void onSpecialKey(int vkCode);
    }

    private Listener listener;

    public ImeEditText(Context context) {
        super(context);
        init();
    }

    public ImeEditText(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public ImeEditText(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        setSingleLine(false);
        setHorizontallyScrolling(false);
        setMaxLines(2);
    }

    public void setImeListener(Listener listener) {
        this.listener = listener;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        final InputConnection base = super.onCreateInputConnection(outAttrs);
        // 保留普通文本类型让中文输入法正常出拼音候选；回车键保持普通回车行为
        outAttrs.inputType = android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_ENTER_ACTION
                | EditorInfo.IME_FLAG_NO_FULLSCREEN;
        return new InputConnectionWrapper(base, true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                String committed = text == null ? "" : text.toString();
                // 先结束当前组合态，再清空本地输入框，避免下一轮候选拼接到旧文本后面
                base.finishComposingText();
                clearLocalBuffer();
                if (committed.length() > 0 && listener != null) {
                    listener.onCommitText(committed);
                }
                return true;
            }

            @Override
            public boolean commitCompletion(CompletionInfo completion) {
                String s = completion != null ? completion.getText().toString() : "";
                base.finishComposingText();
                clearLocalBuffer();
                if (s.length() > 0 && listener != null) listener.onCommitText(s);
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                // 本地缓冲里若有 composing 字符先让 base 删除一部分，其余（或全部，当 IME 仅用来发控制信号时）发给电脑
                int toPcBefore = beforeLength;
                Editable local = getEditableText();
                int len = local != null ? local.length() : 0;
                if (len > 0 && beforeLength > 0 && beforeLength <= len) {
                    // IME 正在删除自己尚未提交的拼音，本地处理即可，不往电脑发退格
                    return super.deleteSurroundingText(beforeLength, afterLength);
                }
                if (toPcBefore > 0) {
                    int n = Math.min(toPcBefore, 50);
                    for (int i = 0; i < n; i++) {
                        if (listener != null) listener.onSpecialKey(KeyboardPacket.VK_BACK);
                    }
                }
                if (afterLength > 0 && listener != null) {
                    int n = Math.min(afterLength, 50);
                    for (int i = 0; i < n; i++) listener.onSpecialKey(KeyboardPacket.VK_DELETE);
                }
                return true;
            }

            @Override
            public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
                return deleteSurroundingText(beforeLength, afterLength);
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                int keyCode = event.getKeyCode();
                if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE) {
                    return false; // 音量键留给系统处理
                }

                int vk = mapAndroidKeyToVk(keyCode);
                if (vk != 0) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        if (listener != null) listener.onSpecialKey(vk);
                    }
                    return true; // 同时吞掉对应 UP 事件，避免重复触发
                }
                return super.sendKeyEvent(event);
            }

            @Override
            public boolean finishComposingText() {
                // 借鉴 KDE Connect KeyInputConnection：部分语音/手写输入法不调用 commitText 而直接结束 composing，
                // 若本地组合区还有未提交文字，把它兜底发给电脑，避免语音结果丢失。
                String leftover = null;
                Editable e = getEditableText();
                if (e != null && e.length() > 0) {
                    int st = android.view.inputmethod.BaseInputConnection.getComposingSpanStart(e);
                    int en = android.view.inputmethod.BaseInputConnection.getComposingSpanEnd(e);
                    if (st >= 0 && en > st && en <= e.length()) {
                        leftover = e.subSequence(Math.min(st, en), Math.max(st, en)).toString();
                    }
                }
                boolean r = super.finishComposingText();
                if (leftover != null && leftover.length() > 0) {
                    clearLocalBuffer();
                    if (listener != null) listener.onCommitText(leftover);
                }
                return r;
            }

            @Override
            public boolean performEditorAction(int actionCode) {
                base.finishComposingText();
                if (listener != null) listener.onSpecialKey(KeyboardPacket.VK_RETURN);
                return true;
            }
        };
    }

    /** 收起软键盘时清空本地未提交候选文本并复位光标，避免下次点开残留半截拼音。 */
    public void resetInputState() {
        try {
            clearLocalBuffer();
        } catch (Throwable ignore) { }
    }

    private void clearLocalBuffer() {
        Editable e = getEditableText();
        if (e != null && e.length() > 0) e.clear();
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            setSelection(0, 0);
        }
    }

    private static int mapAndroidKeyToVk(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DEL: return KeyboardPacket.VK_BACK;
            case KeyEvent.KEYCODE_FORWARD_DEL: return KeyboardPacket.VK_DELETE;
            case KeyEvent.KEYCODE_ENTER: return KeyboardPacket.VK_RETURN;
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return KeyboardPacket.VK_RETURN;
            case KeyEvent.KEYCODE_TAB: return KeyboardPacket.VK_TAB;
            case KeyEvent.KEYCODE_ESCAPE: return KeyboardPacket.VK_ESCAPE;
            case KeyEvent.KEYCODE_DPAD_UP: return KeyboardPacket.VK_UP;
            case KeyEvent.KEYCODE_DPAD_DOWN: return KeyboardPacket.VK_DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT: return KeyboardPacket.VK_LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return KeyboardPacket.VK_RIGHT;
            case KeyEvent.KEYCODE_MOVE_HOME: return KeyboardPacket.VK_HOME;
            case KeyEvent.KEYCODE_MOVE_END: return KeyboardPacket.VK_END;
            case KeyEvent.KEYCODE_PAGE_UP: return KeyboardPacket.VK_PRIOR;
            case KeyEvent.KEYCODE_PAGE_DOWN: return KeyboardPacket.VK_NEXT;
            case KeyEvent.KEYCODE_SPACE: return KeyboardPacket.VK_SPACE;
            default: return 0;
        }
    }
}

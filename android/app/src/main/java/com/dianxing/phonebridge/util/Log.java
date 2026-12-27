package com.dianxing.phonebridge.util;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/** 应用内日志：环形缓冲 + 监听器，供界面日志卡片展示。 */
public final class Log {
    private Log() {
    }

    public interface Listener {
        void onLog(String line);
    }

    private static final int MAX_LINES = 500;
    private static final ArrayDeque<String> LINES = new ArrayDeque<String>();
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<Listener>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    public static void i(String tag, String msg) {
        add("I", tag, msg);
    }

    public static void w(String tag, String msg) {
        add("W", tag, msg);
    }

    public static void e(String tag, String msg) {
        add("E", tag, msg);
    }

    private static void add(String level, String tag, String msg) {
        String line;
        synchronized (FMT) {
            line = FMT.format(new Date()) + " " + level + "/" + tag + ": " + msg;
        }
        synchronized (LINES) {
            while (LINES.size() >= MAX_LINES) {
                LINES.pollFirst();
            }
            LINES.addLast(line);
        }
        try {
            if ("E".equals(level)) {
                android.util.Log.e("PhoneBridge", line);
            } else if ("W".equals(level)) {
                android.util.Log.w("PhoneBridge", line);
            } else {
                android.util.Log.i("PhoneBridge", line);
            }
        } catch (Throwable ignore) {
            // JVM 单元测试环境无 android.util.Log
        }
        for (Listener l : LISTENERS) {
            try {
                l.onLog(line);
            } catch (Throwable ignore) {
                // 监听器异常不影响日志写入
            }
        }
    }

    public static List<String> snapshot() {
        synchronized (LINES) {
            return new ArrayList<String>(LINES);
        }
    }

    public static void clear() {
        synchronized (LINES) {
            LINES.clear();
        }
    }

    public static void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) {
            LISTENERS.add(l);
        }
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }
}

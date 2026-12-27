package com.dianxing.phonebridge.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;

import com.dianxing.phonebridge.R;
import com.dianxing.phonebridge.engine.BridgeEngine;
import com.dianxing.phonebridge.ui.MainActivity;
import com.dianxing.phonebridge.util.Log;

/**
 * PhoneBridge 前台服务：持有 BridgeEngine 并通过 Binder 暴露给 Activity。
 * 启动后立即 startForeground（满足 5 秒限制）：
 * - API >= 29 使用带类型掩码的三参数重载（camera|microphone|mediaPlayback）；
 * - API < 29 使用两参数重载；NotificationChannel 仅在 API >= 26 创建。
 */
public class BridgeService extends Service {
    private static final String TAG = "Service";
    private static final String CHANNEL_ID = "phonebridge_bridge";
    private static final int NOTIFICATION_ID = 1001;
    private static final int REQ_OPEN = 1002;

    public class LocalBinder extends Binder {
        public BridgeService getService() {
            return BridgeService.this;
        }

        public BridgeEngine getEngine() {
            return engine;
        }
    }

    private final LocalBinder binder = new LocalBinder();
    private BridgeEngine engine;
    private boolean foregroundStarted;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "BridgeService onCreate");
        engine = new BridgeEngine(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 必须在启动后 5 秒内进入前台
        ensureForeground();
        return START_STICKY;
    }

    private void ensureForeground() {
        if (foregroundStarted) {
            return;
        }
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
            foregroundStarted = true;
            Log.i(TAG, "已进入前台服务");
        } catch (Throwable t) {
            Log.e(TAG, "startForeground 失败: " + t);
        }
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "PhoneBridge 后台服务",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("保持 PhoneBridge 连接与音视频采集在后台运行");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, REQ_OPEN, open, piFlags);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.drawable.ic_stat_pb)
                .setContentTitle("PhoneBridge · 点星科技")
                .setContentText("服务运行中，点击返回应用")
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_LOW)
                .setCategory(Notification.CATEGORY_SERVICE);
        return b.build();
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "BridgeService onDestroy");
        foregroundStarted = false;
        BridgeEngine e = engine;
        engine = null;
        if (e != null) {
            try {
                e.destroy();
            } catch (Throwable t) {
                Log.w(TAG, "销毁引擎异常: " + t);
            }
        }
        super.onDestroy();
    }
}

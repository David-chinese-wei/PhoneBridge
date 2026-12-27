package com.dianxing.phonebridge.ui;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import com.dianxing.phonebridge.R;
import com.dianxing.phonebridge.engine.BridgeEngine;
import com.dianxing.phonebridge.service.BridgeService;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;

/** 全屏翻页时钟（桌面时钟摆件模式）：显示本机真实时间，轻触任意位置退出；底部显示与电脑的真实连接状态。 */
public class ClockActivity extends Activity {
    private FlipClockView flipClock;
    private TextView tvClockDate;
    private TextView tvClockConn;
    private BridgeEngine engine;
    private boolean bound = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat dateFmt = new SimpleDateFormat("EEEE · MM月dd日", Locale.CHINA);
    private final Calendar calendar = Calendar.getInstance();

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            BridgeService.LocalBinder b = (BridgeService.LocalBinder) service;
            engine = b.getEngine();
            refreshConn();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            engine = null;
            refreshConn();
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            calendar.setTimeInMillis(System.currentTimeMillis());
            flipClock.setTime(calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE), calendar.get(Calendar.SECOND));
            tvClockDate.setText(dateFmt.format(calendar.getTime()));
            refreshConn();
            handler.postDelayed(this, 200);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_clock);

        flipClock = (FlipClockView) findViewById(R.id.flipClock);
        tvClockDate = (TextView) findViewById(R.id.tvClockDate);
        tvClockConn = (TextView) findViewById(R.id.tvClockConn);

        View.OnClickListener exit = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        };
        findViewById(R.id.clockRoot).setOnClickListener(exit);
        findViewById(R.id.btnClockExit).setOnClickListener(exit);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!bound) {
            Intent svc = new Intent(this, BridgeService.class);
            bound = bindService(svc, serviceConn, Context.BIND_AUTO_CREATE);
        }
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(ticker);
        if (bound) {
            try {
                unbindService(serviceConn);
            } catch (Throwable ignore) {
                // ignore
            }
            bound = false;
            engine = null;
        }
        super.onStop();
    }

    private void refreshConn() {
        BridgeEngine e = engine;
        boolean connected = e != null && e.isConnected();
        String text;
        int bgRes;
        int color;
        if (connected) {
            text = "● PC 已连接 · " + e.getPeerName();
            bgRes = R.drawable.bg_pill_ok;
            color = Color.parseColor("#7EE0A0");
        } else if (e != null && (e.getState() == BridgeEngine.STATE_LISTENING || e.getState() == BridgeEngine.STATE_RECONNECT_WAIT)) {
            text = "● " + e.getStateText();
            bgRes = R.drawable.bg_pill_warn;
            color = Color.parseColor("#F5C451");
        } else {
            text = "● 未连接电脑";
            bgRes = R.drawable.bg_pill_idle;
            color = Color.parseColor("#98A69A");
        }
        tvClockConn.setText(text);
        tvClockConn.setTextColor(color);
        tvClockConn.setBackgroundResource(bgRes);
    }
}

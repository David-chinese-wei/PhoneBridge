package com.dianxing.phonebridge.ui;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.widget.SeekBar;
import android.widget.TextView;

import com.dianxing.phonebridge.R;
import com.dianxing.phonebridge.engine.BridgeEngine;
import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.service.BridgeService;

import java.util.Locale;

/**
 * 横屏音乐播放器（参考网易云音乐横版播放页）：
 * - 曲名 / 艺术家 / 进度 / 时长来自电脑端 Windows 媒体会话（CONTROL media_state，真实数据）；
 * - 进度条为真实播放进度，拖动可反控电脑端播放位置（CONTROL media_seek）；
 * - 播放/暂停、上一首、下一首、静音为媒体键（CONTROL media_key）；
 * - 唱片与波形来自电脑系统输出电平（WASAPI 回环 level）。
 */
public class PlayerActivity extends Activity {
    private static final Locale LOCALE = Locale.US;

    private BridgeEngine engine;
    private boolean bound = false;

    private DiscView discView;
    private VisualizerView visualizer;
    private TextView tvTrackTitle;
    private TextView tvTrackSub;
    private TextView tvPlayerPos;
    private SeekBar sbPlayerProgress;
    private TextView btnPlayerPlay;
    private TextView btnPlayerSpeakerOn;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean dragging = false;
    private boolean syncing = false;
    private long durationForSeek = 0;

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            BridgeService.LocalBinder b = (BridgeService.LocalBinder) service;
            engine = b.getEngine();
            refresh();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            engine = null;
            refresh();
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 100);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_player);

        discView = (DiscView) findViewById(R.id.discView);
        visualizer = (VisualizerView) findViewById(R.id.visualizer);
        tvTrackTitle = (TextView) findViewById(R.id.tvTrackTitle);
        tvTrackSub = (TextView) findViewById(R.id.tvTrackSub);
        tvPlayerPos = (TextView) findViewById(R.id.tvPlayerPos);
        sbPlayerProgress = (SeekBar) findViewById(R.id.sbPlayerProgress);
        btnPlayerPlay = (TextView) findViewById(R.id.btnPlayerPlay);
        btnPlayerSpeakerOn = (TextView) findViewById(R.id.btnPlayerSpeakerOn);

        findViewById(R.id.btnPlayerBack).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        findViewById(R.id.btnPlayerPrev).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey("prev");
            }
        });
        btnPlayerPlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey("play_pause");
            }
        });
        findViewById(R.id.btnPlayerNext).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey("next");
            }
        });
        findViewById(R.id.btnPlayerMute).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey("mute");
            }
        });
        btnPlayerSpeakerOn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (engine != null) {
                    engine.setSpeakerEnabled(true);
                }
            }
        });

        sbPlayerProgress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && durationForSeek > 0) {
                    long pos = durationForSeek * progress / 1000L;
                    tvPlayerPos.setText(formatTime(pos) + " / " + formatTime(durationForSeek));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                dragging = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                dragging = false;
                if (engine != null && durationForSeek > 0) {
                    long pos = durationForSeek * seekBar.getProgress() / 1000L;
                    engine.sendMediaSeek(pos);
                }
            }
        });
    }

    private void sendMediaKey(String key) {
        if (engine == null || !engine.isConnected()) {
            return;
        }
        engine.sendMediaKey(key);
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

    private void refresh() {
        BridgeEngine e = engine;
        boolean connected = e != null && e.isConnected();
        boolean speakerOn = connected && e.isSpeakerOn();
        Messages.MediaState ms = e != null ? e.getMediaState() : null;
        long now = android.os.SystemClock.elapsedRealtime();
        boolean fresh = ms != null && ms.valid && (now - ms.updatedAtMs) <= 2500;
        boolean hasSession = speakerOn && fresh && ms.hasSession;
        boolean playing = speakerOn && fresh && ms.playing;
        float level = playing ? (float) Math.min(1.0, ms.level * 4.0) : 0f;

        discView.setPlaying(playing);
        visualizer.setLevel(level);

        if (!connected) {
            tvTrackTitle.setText("未连接电脑");
            tvTrackSub.setText("返回主页连接电脑后，这里会显示电脑播放状态");
        } else if (!speakerOn) {
            tvTrackTitle.setText("电脑未在播放");
            tvTrackSub.setText("请先开启「电脑声音回传」（扬声器模块），才能获取电脑播放状态与进度");
        } else if (hasSession && ms.title != null && ms.title.length() > 0) {
            tvTrackTitle.setText(ms.title);
            String artist = ms.artist == null ? "" : ms.artist.trim();
            tvTrackSub.setText((artist.length() > 0 ? artist + " · " : "") + "来自电脑系统媒体会话（实时进度）");
        } else if (playing) {
            tvTrackTitle.setText("电脑正在播放");
            tvTrackSub.setText("当前应用未向系统提供曲目信息 · 可继续使用媒体键与进度反控");
        } else {
            tvTrackTitle.setText("电脑未在播放");
            tvTrackSub.setText("在电脑上播放音乐 / 视频后，这里会实时显示曲目、进度与波形");
        }

        btnPlayerPlay.setText(playing ? "❚❚" : "▶");
        btnPlayerSpeakerOn.setVisibility(speakerOn ? View.GONE : View.VISIBLE);

        boolean seekable = hasSession && ms.durationMs > 0;
        durationForSeek = seekable ? ms.durationMs : 0;
        sbPlayerProgress.setEnabled(seekable);
        if (seekable) {
            long pos = ms.positionMs;
            if (playing) {
                pos += Math.max(0, now - ms.updatedAtMs);
            }
            if (pos > ms.durationMs) {
                pos = ms.durationMs;
            }
            int permille = (int) Math.max(0, Math.min(1000, pos * 1000L / ms.durationMs));
            if (!dragging && !syncing) {
                syncing = true;
                sbPlayerProgress.setProgress(permille);
                syncing = false;
            }
            if (!dragging) {
                tvPlayerPos.setText(formatTime(pos) + " / " + formatTime(ms.durationMs));
            }
        } else {
            if (!dragging && !syncing) {
                syncing = true;
                sbPlayerProgress.setProgress(0);
                syncing = false;
            }
            tvPlayerPos.setText("--:-- / --:--");
        }
    }

    private static String formatTime(long ms) {
        long totalSec = Math.max(0, ms / 1000);
        long m = totalSec / 60;
        long s = totalSec % 60;
        return String.format(LOCALE, "%02d:%02d", m, s);
    }
}

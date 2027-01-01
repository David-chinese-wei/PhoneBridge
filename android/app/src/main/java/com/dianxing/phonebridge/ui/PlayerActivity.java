package com.dianxing.phonebridge.ui;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;

import com.dianxing.phonebridge.R;
import com.dianxing.phonebridge.engine.BridgeEngine;
import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.service.BridgeService;
import com.dianxing.phonebridge.util.Prefs;

import java.util.Locale;

/**
 * 横屏音乐播放器（两套可切换风格）：
 * - 风格 A「磨砂渐变」：左下大圆角封面 + 封面取色背景 + 右侧曲目/歌词占位/波形/控制；
 * - 风格 B「黑胶唱片」：封面嵌在唱片中心，播放时持续旋转 + 深色取色背景；
 * - 曲名/歌手/进度/时长来自电脑 Windows 媒体会话；封面来自系统媒体会话 Thumbnail（media_state.cover）；
 * - 播放/暂停、上一首、下一首、静音为媒体键；进度条可反控电脑端播放位置；
 * - 右上角切换风格，选择持久化；收藏按钮不做。
 */
public class PlayerActivity extends Activity {
    private static final Locale LOCALE = Locale.US;

    private BridgeEngine engine;
    private boolean bound = false;
    private Prefs prefs;
    private int style = 0;

    private View playerRoot;
    private View playerPanel;
    private ArtworkView artworkView;
    private DiscView discView;
    private VisualizerView visualizer;
    private TextView tvTrackTitle;
    private TextView tvTrackSub;
    private TextView tvLyrics;
    private TextView tvPlayerPos;
    private SeekBar sbPlayerProgress;
    private ImageView btnPlayerPlay;
    private TextView btnPlayerMute;
    private TextView btnPlayerSpeakerOn;
    private TextView btnPlayerStyle;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean dragging = false;
    private boolean syncing = false;
    private long durationForSeek = 0;
    private Bitmap coverBitmap;
    private String appliedCoverHash = "\u0000";
    private CoverColors palette = CoverColors.brand();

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
        prefs = new Prefs(this);
        style = prefs.getPlayerStyle();
        setContentViewForStyle();
    }

    private void setContentViewForStyle() {
        setContentView(style == 1 ? R.layout.activity_player_vinyl : R.layout.activity_player);
        bindViews();
        applyPalette();
        applyArtworkToViews();
    }

    private void bindViews() {
        playerRoot = findViewById(R.id.playerRoot);
        playerPanel = findViewById(R.id.playerPanel);
        artworkView = (ArtworkView) findViewById(R.id.artworkView);
        discView = (DiscView) findViewById(R.id.discView);
        visualizer = (VisualizerView) findViewById(R.id.visualizer);
        tvTrackTitle = (TextView) findViewById(R.id.tvTrackTitle);
        tvTrackSub = (TextView) findViewById(R.id.tvTrackSub);
        tvLyrics = (TextView) findViewById(R.id.tvLyrics);
        tvPlayerPos = (TextView) findViewById(R.id.tvPlayerPos);
        sbPlayerProgress = (SeekBar) findViewById(R.id.sbPlayerProgress);
        btnPlayerPlay = (ImageView) findViewById(R.id.btnPlayerPlay);
        btnPlayerMute = (TextView) findViewById(R.id.btnPlayerMute);
        btnPlayerSpeakerOn = (TextView) findViewById(R.id.btnPlayerSpeakerOn);
        btnPlayerStyle = (TextView) findViewById(R.id.btnPlayerStyle);

        findViewById(R.id.btnPlayerBack).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        findViewById(R.id.btnPlayerPrev).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendMediaKey("prev"); }
        });
        btnPlayerPlay.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendMediaKey("play_pause"); }
        });
        findViewById(R.id.btnPlayerNext).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendMediaKey("next"); }
        });
        btnPlayerMute.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendMediaKey("mute"); }
        });
        btnPlayerSpeakerOn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (engine != null) engine.setSpeakerEnabled(true);
            }
        });
        btnPlayerStyle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                style = style == 1 ? 0 : 1;
                prefs.setPlayerStyle(style);
                setContentViewForStyle();
                refresh();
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

            @Override public void onStartTrackingTouch(SeekBar seekBar) { dragging = true; }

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

    /** 根据封面主色重设背景、面板和控制按钮配色。 */
    private void applyPalette() {
        if (playerRoot == null) return;
        CoverColors p = palette != null ? palette : CoverColors.brand();
        int top = style == 1 ? p.vinylTop() : p.bgTop;
        int bottom = style == 1 ? p.vinylBottom() : p.bgBottom;
        GradientDrawable base = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[] { top, bottom });
        GradientDrawable glow = new GradientDrawable();
        glow.setShape(GradientDrawable.RECTANGLE);
        glow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        glow.setColors(new int[] {
                CoverColors.withAlpha(p.accent, style == 1 ? 30 : 58),
                CoverColors.withAlpha(p.accent, 0)
        });
        glow.setGradientCenter(0.24f, 0.18f);
        glow.setGradientRadius(1200f);
        playerRoot.setBackground(new LayerDrawable(new Drawable[] { base, glow }));

        float d = getResources().getDisplayMetrics().density;
        GradientDrawable panelBg = new GradientDrawable();
        panelBg.setShape(GradientDrawable.RECTANGLE);
        panelBg.setColor(style == 1 ? 0x12000000 : 0x18FFFFFF);
        panelBg.setCornerRadius(28f * d);
        panelBg.setStroke(Math.max(1, Math.round(d)), 0x24FFFFFF);
        playerPanel.setBackground(panelBg);

        btnPlayerStyle.setBackground(pill(0x1FFFFFFF, 0x38FFFFFF, 22f * d));
        btnPlayerMute.setBackground(pill(0x16FFFFFF, 0x20FFFFFF, 20f * d));

        GradientDrawable playBg = new GradientDrawable();
        playBg.setShape(GradientDrawable.OVAL);
        playBg.setColor(p.accent);
        btnPlayerPlay.setBackground(playBg);
        btnPlayerPlay.setColorFilter(0xFF10160D);
        btnPlayerSpeakerOn.setBackground(pill(p.accent, 0x00FFFFFF, 20f * d));
        btnPlayerSpeakerOn.setTextColor(0xFF10160D);

        if (visualizer != null) visualizer.setAccentColor(p.accent);
        if (discView != null) discView.setAccentColor(p.accent);
        sbPlayerProgress.setProgressTintList(ColorStateList.valueOf(p.accent));
        sbPlayerProgress.setThumbTintList(ColorStateList.valueOf(p.accent));
    }

    private static GradientDrawable pill(int color, int strokeColor, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(radius);
        if ((strokeColor >>> 24) != 0) {
            d.setStroke(1, strokeColor);
        }
        return d;
    }

    private void applyArtworkToViews() {
        if (artworkView != null) artworkView.setArtwork(coverBitmap);
        if (discView != null) discView.setArtwork(coverBitmap);
    }

    private void syncArtwork(Messages.MediaState ms) {
        if (ms == null) return;
        String hash = ms.coverHash == null ? "" : ms.coverHash;
        if (hash.length() == 0) hash = "none";
        if (hash.equals(appliedCoverHash)) return;
        appliedCoverHash = hash;
        Bitmap decoded = null;
        if (!"none".equals(hash) && ms.coverBase64 != null && ms.coverBase64.length() > 0) {
            try {
                byte[] bytes = Base64.decode(ms.coverBase64, Base64.DEFAULT);
                decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            } catch (Throwable ignore) {
                decoded = null;
            }
        }
        coverBitmap = decoded;
        palette = CoverColors.from(coverBitmap);
        applyPalette();
        applyArtworkToViews();
    }

    private void sendMediaKey(String key) {
        if (engine == null || !engine.isConnected()) return;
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
        boolean hasSession = fresh && ms.hasSession;
        boolean playing = fresh && ms.playing;
        float level = playing && speakerOn ? (float) Math.min(1.0, ms.level * 4.0) : 0f;

        if (fresh) {
            syncArtwork(ms);
        }

        if (discView != null) discView.setPlaying(playing);
        if (visualizer != null) visualizer.setLevel(level);

        if (!connected) {
            tvTrackTitle.setText("未连接电脑");
            tvTrackSub.setText("返回主页连接电脑后，这里会显示电脑播放状态、专辑封面与歌词占位");
        } else if (hasSession && ms.title != null && ms.title.length() > 0) {
            tvTrackTitle.setText(ms.title);
            String artist = ms.artist == null ? "" : ms.artist.trim();
            tvTrackSub.setText((artist.length() > 0 ? artist + " · " : "")
                    + "来自电脑系统媒体会话" + (speakerOn ? "" : " · 回传未开启"));
        } else if (playing) {
            tvTrackTitle.setText("电脑正在播放");
            tvTrackSub.setText("当前应用未向系统提供曲目信息 · 可继续使用媒体键与进度反控");
        } else {
            tvTrackTitle.setText("电脑未在播放");
            tvTrackSub.setText("在电脑上播放音乐后，这里会实时显示曲目、专辑封面、进度与取色背景");
        }

        if (tvLyrics != null) {
            tvLyrics.setText(connected
                    ? "歌词暂未接入 · 正在同步电脑端专辑封面与播放进度"
                    : "连接电脑后，播放器会自动取色并显示专辑封面");
        }

        btnPlayerPlay.setImageResource(playing ? R.drawable.ic_player_pause : R.drawable.ic_player_play);
        btnPlayerSpeakerOn.setVisibility(speakerOn ? View.GONE : View.VISIBLE);
        // 回传未开启时静音没有意义；隐藏它给「开启回传」让出空间，避免窄面板里被截断。
        btnPlayerMute.setVisibility(speakerOn ? View.VISIBLE : View.GONE);

        boolean seekable = hasSession && ms.durationMs > 0;
        durationForSeek = seekable ? ms.durationMs : 0;
        sbPlayerProgress.setEnabled(seekable);
        if (seekable) {
            long pos = ms.positionMs;
            if (playing) {
                pos += Math.max(0, now - ms.updatedAtMs);
            }
            if (pos > ms.durationMs) pos = ms.durationMs;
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

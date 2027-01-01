package com.dianxing.phonebridge.ui;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.dianxing.phonebridge.R;
import com.dianxing.phonebridge.engine.BridgeEngine;
import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.service.BridgeService;
import com.dianxing.phonebridge.util.Prefs;

import java.util.Locale;

/**
 * 横屏音乐播放器（两套可切换风格，对照用户给出的两张参考图）：
 * - 风格 A「磨砂渐变」：左侧圆角封面 + 下方白色细条波形与极细进度线；右侧大标题（曲名 — 歌手）、
 *   居中歌词区（当前句高亮）、时间与扁平的上/下曲/播放键；背景由封面主色生成通透的蓝/玫红式网状渐变；
 * - 风格 B「黑胶唱片」：左侧带哑光托盘的大黑胶，封面嵌在中心，播放时持续旋转；
 *   右侧曲名、歌手、歌词区与底部进度线/播放键；背景为封面综合色调压暗后的深色哑光渐变；
 * - 无收藏按钮、无卡片面板、无圆底按钮；左上角返回，右上角低干扰的「切换风格」并持久化选择；
 * - 曲名/歌手/进度/时长来自电脑 Windows 媒体会话，封面来自 media_state.cover；
 * - 播放/暂停、上一首、下一首为媒体键；进度条可反控电脑端播放位置。
 * - 歌词源暂未接入：歌词区显示占位样式（A 用封面主色高亮，B 用白色高亮）。
 */
public class PlayerActivity extends Activity {
    private static final Locale LOCALE = Locale.US;

    private BridgeEngine engine;
    private boolean bound = false;
    private Prefs prefs;
    private int style = 0;

    private View playerRoot;
    private ArtworkView artworkView;
    private DiscView discView;
    private VisualizerView visualizer;
    private TextView tvTrackTitle;
    private TextView tvTrackSub;
    private TextView tvLyrics;
    private TextView tvPlayerPos;
    private SeekBar sbPlayerProgress;
    private ImageView btnPlayerPlay;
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
        playerRoot.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                applyMetrics();
            }
        });
        playerRoot.post(new Runnable() {
            @Override
            public void run() {
                applyMetrics();
            }
        });
    }

    private void bindViews() {
        playerRoot = findViewById(R.id.playerRoot);
        artworkView = (ArtworkView) findViewById(R.id.artworkView);
        discView = (DiscView) findViewById(R.id.discView);
        visualizer = (VisualizerView) findViewById(R.id.visualizer);
        tvTrackTitle = (TextView) findViewById(R.id.tvTrackTitle);
        tvTrackSub = (TextView) findViewById(R.id.tvTrackSub);
        tvLyrics = (TextView) findViewById(R.id.tvLyrics);
        tvPlayerPos = (TextView) findViewById(R.id.tvPlayerPos);
        sbPlayerProgress = (SeekBar) findViewById(R.id.sbPlayerProgress);
        btnPlayerPlay = (ImageView) findViewById(R.id.btnPlayerPlay);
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
                    setPosText(formatTime(pos) + " / " + formatTime(durationForSeek));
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

    /**
     * 按屏幕可用尺寸摆放封面/唱片（两种风格的参考图里它们都占可用高度的大约 58% / 79%）。
     * 宽度受左列（48% 屏宽）约束，避免在窄屏或分屏下溢出。
     */
    private void applyMetrics() {
        if (playerRoot == null) return;
        int w = playerRoot.getWidth();
        int h = playerRoot.getHeight();
        if (w <= 0 || h <= 0) return;
        float d = getResources().getDisplayMetrics().density;
        int leftPane = Math.round(w * 0.48f);
        if (style == 0 && artworkView != null) {
            int available = leftPane - Math.round((74 + 26) * d);
            int size = Math.min(Math.round(h * 0.575f), available);
            if (size > 0) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) artworkView.getLayoutParams();
                if (lp.width != size || lp.height != size) {
                    lp.width = size;
                    lp.height = size;
                    artworkView.setLayoutParams(lp);
                }
            }
        } else if (style == 1 && discView != null) {
            int available = leftPane - Math.round(16 * d);
            int size = Math.min(Math.round(h * 0.79f), available);
            if (size > 0) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) discView.getLayoutParams();
                if (lp.width != size || lp.height != size) {
                    lp.width = size;
                    lp.height = size;
                    discView.setLayoutParams(lp);
                }
            }
        }
    }

    /** 根据当前风格与封面调色板重设背景与视图配色。 */
    private void applyPalette() {
        if (playerRoot == null) return;
        CoverColors p = palette != null ? palette : CoverColors.brand();
        int width = Math.max(playerRoot.getWidth(), getResources().getDisplayMetrics().widthPixels);
        if (style == 1) {
            // 黑胶：深色哑光纵向渐变 + 左上角托盘色的柔光
            GradientDrawable base = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[] { p.vinylTop(), p.vinylMid(), p.vinylBottom() });
            GradientDrawable glow = radialGlow(p.platter(), 120, 0.30f, 0.06f, width * 0.75f);
            playerRoot.setBackground(new LayerDrawable(new Drawable[] { base, glow }));
            if (discView != null) discView.setPlatterColor(p.platter());
        } else {
            // 磨砂渐变：左右两组封面主色 + 两个角落柔光 + 中心一点提亮，模拟参考图 1 的柔和网状渐变
            GradientDrawable base = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[] { p.bgLeft, p.bgMid(), p.bgRight });
            GradientDrawable glowLeft = radialGlow(p.bgLeft, 170, 0.04f, 0.86f, width * 0.95f);
            GradientDrawable glowRight = radialGlow(p.bgRight, 170, 0.98f, 0.10f, width * 0.95f);
            GradientDrawable glowCenter = radialGlow(0xFFFFFFFF, 32, 0.55f, 0.42f, width * 0.75f);
            playerRoot.setBackground(new LayerDrawable(new Drawable[] {
                    base, glowLeft, glowRight, glowCenter
            }));
            if (visualizer != null) visualizer.setAccentColor(0xFFFFFFFF);
        }
        if (btnPlayerStyle != null) {
            btnPlayerStyle.setTextColor(0x99FFFFFF);
            btnPlayerStyle.setBackground(null);
        }
    }

    private static GradientDrawable radialGlow(int color, int alpha, float cx, float cy, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        g.setColors(new int[] {
                CoverColors.withAlpha(color, alpha),
                CoverColors.withAlpha(color, 0)
        });
        g.setGradientCenter(cx, cy);
        g.setGradientRadius(radiusPx);
        return g;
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
        Messages.MediaState ms = e != null ? e.getMediaState() : null;
        long now = SystemClock.elapsedRealtime();
        boolean fresh = ms != null && ms.valid && (now - ms.updatedAtMs) <= 2500;
        boolean hasSession = fresh && ms.hasSession;
        boolean playing = fresh && ms.playing;
        // 播放中即使系统电平很低，也保留一点波形在动（参考图 1 的播放状态）
        float level = playing ? Math.max(0.32f, (float) Math.min(1.0, ms.level * 4.0)) : 0f;

        if (fresh) {
            syncArtwork(ms);
        }

        if (discView != null) discView.setPlaying(playing);
        if (visualizer != null) visualizer.setLevel(level);

        if (!connected) {
            tvTrackTitle.setText("未连接电脑");
            if (tvTrackSub != null) {
                if (style == 1) {
                    tvTrackSub.setVisibility(View.VISIBLE);
                    tvTrackSub.setText("返回主页连接电脑后显示播放信息");
                } else {
                    tvTrackSub.setVisibility(View.GONE);
                }
            }
        } else if (hasSession && ms.title != null && ms.title.length() > 0) {
            String artist = ms.artist == null ? "" : ms.artist.trim();
            if (style == 0) {
                // 参考图 1：标题与歌手合并在同一行大字中（曲名 — 歌手）
                tvTrackTitle.setText(artist.length() > 0 ? ms.title + " — " + artist : ms.title);
                if (tvTrackSub != null) tvTrackSub.setVisibility(View.GONE);
            } else {
                // 参考图 2：曲名一行，歌手下一行灰色
                tvTrackTitle.setText(ms.title);
                if (tvTrackSub != null) {
                    if (artist.length() > 0) {
                        tvTrackSub.setVisibility(View.VISIBLE);
                        tvTrackSub.setText(artist);
                    } else {
                        tvTrackSub.setVisibility(View.GONE);
                    }
                }
            }
        } else if (playing) {
            tvTrackTitle.setText("电脑正在播放");
            if (tvTrackSub != null) {
                if (style == 1) {
                    tvTrackSub.setVisibility(View.VISIBLE);
                    tvTrackSub.setText("当前应用未提供曲目信息");
                } else {
                    tvTrackSub.setVisibility(View.GONE);
                }
            }
        } else {
            tvTrackTitle.setText("电脑未在播放");
            if (tvTrackSub != null) {
                if (style == 1) {
                    tvTrackSub.setVisibility(View.VISIBLE);
                    tvTrackSub.setText("在电脑上播放音乐后显示曲目与歌手");
                } else {
                    tvTrackSub.setVisibility(View.GONE);
                }
            }
        }

        renderLyrics(connected, playing);

        btnPlayerPlay.setImageResource(playing ? R.drawable.ic_player_pause : R.drawable.ic_player_play);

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
                setPosText(formatTime(pos) + " / " + formatTime(ms.durationMs));
            }
        } else {
            if (!dragging && !syncing) {
                syncing = true;
                sbPlayerProgress.setProgress(0);
                syncing = false;
            }
            setPosText("--:-- / --:--");
        }
    }

    private void setPosText(String text) {
        if (tvPlayerPos != null) tvPlayerPos.setText(text);
    }

    /**
     * 歌词区占位：当前句（高亮加粗）+ 下一行提示。
     * 参考图 1 用封面主色高亮的蓝色，参考图 2 用白色；歌词源接入后可直接复用此排版显示多行。
     */
    private void renderLyrics(boolean connected, boolean playing) {
        if (tvLyrics == null) return;
        CoverColors p = palette != null ? palette : CoverColors.brand();
        if (!connected) {
            tvLyrics.setText(lyricsBlock("未连接电脑", "连接电脑后显示曲目、歌手与播放进度",
                    0xFFF2F2EE, 21f, 15f));
            return;
        }
        String hint = playing ? "正在同步电脑端播放状态" : "在电脑上播放音乐后自动同步";
        if (style == 0) {
            tvLyrics.setText(lyricsBlock("歌词暂未接入", hint, p.accent, 22f, 15.5f));
        } else {
            tvLyrics.setText(lyricsBlock("歌词暂未接入", hint, 0xFFF5F3EC, 22f, 15.5f));
        }
    }

    private CharSequence lyricsBlock(String current, String secondary, int currentColor,
                                     float currentSizeSp, float secondarySizeSp) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        float sd = getResources().getDisplayMetrics().scaledDensity;
        if (current != null && current.length() > 0) {
            int start = sb.length();
            sb.append(current);
            int end = sb.length();
            sb.setSpan(new ForegroundColorSpan(currentColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new AbsoluteSizeSpan(Math.round(currentSizeSp * sd)), start, end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (secondary != null && secondary.length() > 0) {
            if (sb.length() > 0) sb.append('\n');
            int start = sb.length();
            sb.append(secondary);
            int end = sb.length();
            sb.setSpan(new ForegroundColorSpan(0x8CFFFFFF), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new AbsoluteSizeSpan(Math.round(secondarySizeSp * sd)), start, end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    private static String formatTime(long ms) {
        long totalSec = Math.max(0, ms / 1000);
        long m = totalSec / 60;
        long s = totalSec % 60;
        return String.format(LOCALE, "%02d:%02d", m, s);
    }
}

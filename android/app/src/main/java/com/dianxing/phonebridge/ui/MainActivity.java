package com.dianxing.phonebridge.ui;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.dianxing.phonebridge.R;
import com.dianxing.phonebridge.engine.BridgeEngine;
import com.dianxing.phonebridge.net.BridgeConnection;
import com.dianxing.phonebridge.net.ChannelScheduler;
import com.dianxing.phonebridge.net.Discovery;
import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.service.BridgeService;
import com.dianxing.phonebridge.util.ApkFileProvider;
import com.dianxing.phonebridge.util.GallerySaver;
import com.dianxing.phonebridge.util.LinkStatusPresenter;
import com.dianxing.phonebridge.util.Log;
import com.dianxing.phonebridge.util.Prefs;
import com.dianxing.phonebridge.util.UpdateChecker;

import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * PhoneBridge 横屏主界面（墨绿 + lime，参考 PhoneBridge Dashboard 结构，数据全部来自真实引擎）：
 * 右侧竖向导航 + 左侧横向滑动页面（总览 / 监控 / 预览 / 快捷键 / 设置 / 日志 / 分流）。
 * 另含两个独立模块：翻页时钟 ClockActivity、横版音乐播放器 PlayerActivity。
 */
public class MainActivity extends Activity {
    private static final String TAG = "Main";
    private static final int REQ_PERMISSIONS = 101;
    private static final int REQ_QR = 102;
    private static final int MAX_LOG_LINES = 200;
    private static final int PAGE_COUNT = 9;
    private static final String[] MODE_TEXTS = { "Wi-Fi", "USB", "监听", "蓝牙" };

    private Prefs prefs;
    private BridgeEngine engine;
    private boolean bound = false;
    private boolean previewHolderAttached = false;

    // 顶栏 / 导航
    private TextView tvTopStatus, tvGreeting, tvHeaderDateTime;
    private View btnOpenPlayer, btnClockTop, btnTrackpadTop;
    private PagerView pager;
    private LinearLayout pageDots;
    private final View[] pageDotViews = new View[PAGE_COUNT];
    private final View[] navViews = new View[PAGE_COUNT];
    private final TextView[] navGlyphs = new TextView[PAGE_COUNT];
    private final TextView[] navLabels = new TextView[PAGE_COUNT];
    private int currentPage = 0;

    // 米家页（电脑端持有小米云端凭证，手机端只发控制命令）
    private TextView mjStatusText;
    private TextView mjFooterText;
    private TextView mjBtnLogin;
    private TextView mjBtnRefresh;
    private TextView mjBtnLogout;
    private LinearLayout mjDeviceList;
    /** 已请求二维码、等待电脑回包时置 true（回包到达后按状态弹窗或提示）。 */
    private boolean mijiaWaitingQr = false;
    private int mijiaRenderedSignature = 0;
    /** 二维码约 2 分钟有效，提前 20 秒自动换新并原地替换弹窗图片。 */
    private static final long MIJIA_QR_TTL_MS = 100000L;
    /** 二维码弹窗与扫码轮询任务（每 2 秒一次）。 */
    private AlertDialog mijiaQrDialog;
    private ImageView mijiaQrImage;
    private TextView mijiaQrStatusText;
    private long mijiaQrShownAt = 0;
    private long mijiaQrLastRequestAt = 0;
    private boolean mijiaQrRefreshing = false;
    private Runnable mijiaPollTask;

    // 进程页（按需请求电脑真实进程列表）
    private LinearLayout procList;
    private TextView tvProcSummary;
    private TextView optProcSortCpu;
    private TextView optProcSortMem;
    private TextView optProcSortName;
    private TextView btnProcRefresh;
    private String procSort = "cpu";
    private int procTick = 0;
    private long procLastRequestMs = 0;
    private int procRenderedSignature = 0;

    private View topBar, navRail;

    // 总览
    private TextView tvPcLiveBadge, tvPcCpu, tvPcCpuHint, tvPcMem, tvPcGpu, tvPcGpuHint, tvPcUptime, tvPcMode;
    private SparklineView sparkCpu, sparkGpu;
    private final ArrayDeque<Float> cpuHistory = new ArrayDeque<Float>();
    private final ArrayDeque<Float> gpuHistory = new ArrayDeque<Float>();
    private long lastPcStatsAt = -1;
    private TextView btnModeWifi, btnModeUsb, btnModeBt, btnModeListen, tvConnModeBadge;
    private TextView tvBtStatus, btnBtPick, btnBtPair, tvBtHint;
    private View boxWifi, boxUsb, boxListen, boxBt;
    /** 常驻多链路状态带：0=Wi-Fi, 1=USB, 2=蓝牙；点击卡片多选链路组合，状态与引擎实时同步。 */
    private final View[] homeLinkCards = new View[3];
    private final TextView[] homeLinkTitles = new TextView[3];
    private final TextView[] homeLinkStates = new TextView[3];
    private final int[] homeLinkStyleCache = { -1, -1, -1 };
    /** 总览连接卡片当前展示配置面板：0=Wi-Fi, 1=USB, 2=蓝牙, 3=监听。与链路组合解耦，点击只切面板不重连。 */
    private int homePanel = 0;
    private int lastModeSeen = -1;
    private final int[] homeTabStyleCache = { -1, -1, -1, -1 };
    private LinearLayout peerList;
    private TextView tvPeersEmpty, tvListenHint, tvUsbHint;
    private TextView btnUsbDevSettings, btnUsbModeAdb, btnUsbModeDirect, btnUsbDetect, tvUsbDirectStatus;
    private TextView btnUsbTether, btnUsbRefresh, btnUsbUseWifi;
    private volatile boolean usbAdbReady = false;
    private volatile boolean usbTetherReady = false;
    private EditText etUsbDirectHost;
    private View boxUsbDirect;
    private EditText etHost, etPort, etPin;
    private TextView btnScan, btnConnect, tvSession;
    private View tileClock, tilePlayer;
    private TextView tvClockMini, tvPlayerMini;

    // 监控
    private TextView tvTrendCpu, tvMonCpu, tvMonFreq, tvMonCores, tvMonUptime;
    private TextView tvMonRtt, tvMonVideoKbps, tvMonAudioKbps, tvMonFps, tvMonDropVideo, tvMonDropAudio;
    private TextView tvMonMemUsed, tvMonMemFree, tvMonMemTotal;
    private TextView tvMonNetDown, tvMonNetUp, tvMonDiskFree, tvMonDiskTotal, tvMonSysInfo;
    private TextView tvMonGpu, tvMonDiskActive;
    private SparklineView sparkCpuBig;

    // 预览
    private SurfaceView svPreview;
    private TextView tvPreviewHint, tvChipRes, tvChipFps, tvChipEngine, tvCameraState, tvCameraHint;
    private TextView btnSwitchCam, btnTorch;
    private ProgressBar pbMicLevel, pbSpkLevel;
    private TextView tvMicDb, tvSpkDb;
    private Switch swVideo, swMic, swSpeaker;
    private TextView tvVideoState, tvMicState, tvSpeakerState;

    // 快捷键页（原应用页）：快捷键与宏（复用键盘页的修饰键/主键选择器）
    private LinearLayout macroGrid;
    private TextView tvMacroCount;
    private final List<ShortcutMacro> macroSlots = new ArrayList<ShortcutMacro>();
    private int macroRunToken = 0;
    private static final String K_MACROS = "hotkey_macros_v1";

    // 设置
    private TextView opt480, opt720, opt1080, opt1440, optFps15, optFps24, optFps30, optFps60, tvVideoQualityHint;
    private TextView optEngAuto, optEngCam1, optEngCam2;
    private TextView optRate16, optRate44, optRate48;
    private TextView tvSpeakerVolumeVal;
    private SeekBar sbSpeakerVolume;
    private EditText etSettingsPin;
    private Switch swAutoReconnect;
    private TextView tvAboutInfo;

    // 设置 · 界面模块（显隐 + 总览左列顺序）
    private Switch swModCpu, swModGpu, swModTools, swModProc, swModLinks;
    private TextView optCpuFirst, optGpuFirst;

    // 设置 · 剪贴板历史（拉取电脑最近 20 条，点选回填）
    private TextView tvClipCount, btnClipHistory;
    private boolean clipHistoryPending = false;
    /** 本次拉取请求的时刻（currentTimeMillis），用于过滤其它遥测触发的回调。 */
    private long clipHistoryRequestAtMs = 0;

    // 顶栏「关于」+ 在线更新
    private View btnAboutTop;
    private TextView tvAboutBadge;
    private AlertDialog aboutDialog;
    private TextView tvAboutVersionBadge, tvAboutVersion, tvUpdateStatus, tvUpdateDetail;
    private LinearLayout progressUpdateBox;
    private ProgressBar pbDownload;
    private TextView tvDownloadPct;
    private TextView btnCheckUpdate, btnDownloadUpdate, btnOpenReleasePage, btnViewNotes;
    private UpdateChecker.ReleaseInfo pendingRelease;
    private boolean updateChecking = false;

    // 日志
    private TextView tvLogCount, tvLogs, btnClearLogs;
    private ScrollView logScroll;

    // 多链路分流页（v2 · 摘要 + 链路×通道矩阵 + 参数行）
    private TextView tvLinksHint;
    private LinearLayout linkLaneContainer;
    private final TextView[][] routeButtons = new TextView[3][3]; // 行=wifi/usb/bt, 列=video/mic/speaker
    private final TextView[] laneButtons = new TextView[3]; // 每链路的启用开关芯片
    private TextView tvPrimaryLink, tvEnabledLinks, tvVideoLane;
    private SeekBar seekVideoQuota;
    private TextView tvVideoQuota;
    private Switch swAudioPriority;
    private TextView btnApplyPlan;
    private final TextView[] linkLaneCards = new TextView[3]; // 每链路一行（窄列/宽屏都自适应）
    private TextView tvLaneSummary;
    private final Set<String> enabledLinks = new HashSet<String>();
    private Runnable pendingLinkSwitch;
    private final boolean[][] routeMatrix = new boolean[3][3];
    private boolean seekQuotaGuard = false;

    // v2 三通道激活中心（选择 → 一键激活 → 真实状态回显）
    private final boolean[] channelSelected = { true, true, true };
    private final View[] channelCards = new View[3];
    private final TextView[] channelStateViews = new TextView[3];
    private TextView tvActivationFlow, btnActivateChannels, btnStopChannels;
    private boolean activationRunning = false;

    // 状态
    private final ArrayDeque<String> logRing = new ArrayDeque<String>();
    private final Object logLock = new Object();
    private boolean logDirty = true;
    private boolean syncGuard = false;
    private boolean pinSyncGuard = false;
    private boolean seekSpkGuard = false;

    // 剪贴板双向同步（手机复制 → 电脑剪贴板；电脑复制 → 手机剪贴板）
    private ClipboardManager clipboardManager;
    private String lastSyncedClipboard = "";
    private boolean clipboardApplyGuard = false;
    private boolean clipboardListenerRegistered = false;
    private final ClipboardManager.OnPrimaryClipChangedListener clipboardListener =
            new ClipboardManager.OnPrimaryClipChangedListener() {
                @Override
                public void onPrimaryClipChanged() {
                    if (clipboardApplyGuard) {
                        return;
                    }
                    if (prefs == null || !prefs.isClipboardSync()) {
                        return;
                    }
                    if (engine == null || !engine.isConnected()) {
                        return;
                    }
                    String text = readClipboardText();
                    if (text == null || text.length() == 0) {
                        return;
                    }
                    if (text.equals(lastSyncedClipboard)) {
                        return;
                    }
                    lastSyncedClipboard = text;
                    if (engine.sendClipboard(text)) {
                        Log.i(TAG, "剪贴板同步: 手机 → 电脑（" + text.length() + " 字符）");
                    }
                }
            };

    // PIN 弹窗单实例：避免反复/叠加弹窗
    private AlertDialog pinDialog;
    private EditText pinDialogInput;
    private Button pinDialogOk;
    private String lastPeerSig = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
    private final SimpleDateFormat headerDateTimeFmt = new SimpleDateFormat("HH:mm:ss EEEE · MM月dd日", Locale.CHINA);

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            // 进程页：停留期间每 3 个 tick（约 1.8s）按需刷新一次，离开页面立刻停止，避免无谓采样
            if (currentPage == 7) {
                procTick++;
                if (procTick % 3 == 0) {
                    refreshProcessList(true);
                }
            }
            handler.postDelayed(this, 600);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        setContentView(R.layout.activity_main);
        bindViews();
        setupPager();
        loadPrefsIntoViews();
        setupListeners();
        loadMacros();
        renderMacros();
        requestNeededPermissions();
        startBridgeService();
        applyPage(0);
        refreshUi();
        handler.postDelayed(silentUpdateCheck, 4000);
    }

    private final Runnable silentUpdateCheck = new Runnable() {
        @Override
        public void run() {
            runUpdateCheck(false);
        }
    };

    // ---------------------------------------------------------------------
    // 绑定视图
    // ---------------------------------------------------------------------

    private void bindViews() {
        tvTopStatus = (TextView) findViewById(R.id.tvTopStatus);
        tvGreeting = (TextView) findViewById(R.id.tvGreeting);
        tvHeaderDateTime = (TextView) findViewById(R.id.tvHeaderDateTime);
        btnOpenPlayer = findViewById(R.id.btnOpenPlayer);
        btnClockTop = findViewById(R.id.btnClockTop);
        btnAboutTop = findViewById(R.id.btnAboutTop);
        tvAboutBadge = (TextView) findViewById(R.id.tvAboutBadge);
        ((TextView) findViewById(R.id.tvRailVersion)).setText("v" + currentVersionName());
        pager = (PagerView) findViewById(R.id.pager);
        pageDots = (LinearLayout) findViewById(R.id.pageDots);

        // 导航
        navViews[0] = findViewById(R.id.navHome);
        navViews[1] = findViewById(R.id.navMonitor);
        navViews[2] = findViewById(R.id.navCamera);
        navViews[3] = findViewById(R.id.navApps);
        navViews[4] = findViewById(R.id.navSettings);
        navViews[5] = findViewById(R.id.navLogs);
        navViews[6] = findViewById(R.id.navLinks);
        navViews[7] = findViewById(R.id.navProc);
        navViews[8] = findViewById(R.id.navMijia);
        int[] glyphIds = { R.id.navHomeGlyph, R.id.navMonitorGlyph, R.id.navCameraGlyph,
                R.id.navAppsGlyph, R.id.navSettingsGlyph, R.id.navLogsGlyph, R.id.navLinksGlyph,
                R.id.navProcGlyph, R.id.navMijiaGlyph };
        int[] labelIds = { R.id.navHomeLabel, R.id.navMonitorLabel, R.id.navCameraLabel,
                R.id.navAppsLabel, R.id.navSettingsLabel, R.id.navLogsLabel, R.id.navLinksLabel,
                R.id.navProcLabel, R.id.navMijiaLabel };
        for (int i = 0; i < PAGE_COUNT; i++) {
            navGlyphs[i] = (TextView) findViewById(glyphIds[i]);
            navLabels[i] = (TextView) findViewById(labelIds[i]);
        }

        // 进程页
        procList = (LinearLayout) findViewById(R.id.procList);
        tvProcSummary = (TextView) findViewById(R.id.tvProcSummary);
        optProcSortCpu = (TextView) findViewById(R.id.optProcSortCpu);
        optProcSortMem = (TextView) findViewById(R.id.optProcSortMem);
        optProcSortName = (TextView) findViewById(R.id.optProcSortName);
        btnProcRefresh = (TextView) findViewById(R.id.btnProcRefresh);

        // 米家页
        mjStatusText = (TextView) findViewById(R.id.mjStatusText);
        mjFooterText = (TextView) findViewById(R.id.mjFooterText);
        mjBtnLogin = (TextView) findViewById(R.id.mjBtnLogin);
        mjBtnRefresh = (TextView) findViewById(R.id.mjBtnRefresh);
        mjBtnLogout = (TextView) findViewById(R.id.mjBtnLogout);
        mjDeviceList = (LinearLayout) findViewById(R.id.mjDeviceList);
        mjBtnLogin.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startMijiaLogin();
            }
        });
        mjBtnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestMijiaDevices(true);
            }
        });
        mjBtnLogout.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                logoutMijia();
            }
        });
        styleOption(optProcSortCpu, true);
        styleOption(optProcSortMem, false);
        styleOption(optProcSortName, false);
        View.OnClickListener sortClick = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                procSort = v == optProcSortMem ? "mem" : (v == optProcSortName ? "name" : "cpu");
                styleOption(optProcSortCpu, v == optProcSortCpu);
                styleOption(optProcSortMem, v == optProcSortMem);
                styleOption(optProcSortName, v == optProcSortName);
                procLastRequestMs = 0;
                refreshProcessList(true);
            }
        };
        optProcSortCpu.setOnClickListener(sortClick);
        optProcSortMem.setOnClickListener(sortClick);
        optProcSortName.setOnClickListener(sortClick);
        btnProcRefresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                procLastRequestMs = 0;
                refreshProcessList(true);
            }
        });

        // 总览
        tvPcLiveBadge = (TextView) findViewById(R.id.tvPcLiveBadge);
        tvPcCpu = (TextView) findViewById(R.id.tvPcCpu);
        tvPcCpuHint = (TextView) findViewById(R.id.tvPcCpuHint);
        tvPcMem = (TextView) findViewById(R.id.tvPcMem);
        tvPcGpu = (TextView) findViewById(R.id.tvPcGpu);
        tvPcGpuHint = (TextView) findViewById(R.id.tvPcGpuHint);
        tvPcUptime = (TextView) findViewById(R.id.tvPcUptime);
        tvPcMode = (TextView) findViewById(R.id.tvPcMode);
        sparkCpu = (SparklineView) findViewById(R.id.sparkCpu);
        sparkGpu = (SparklineView) findViewById(R.id.sparkGpu);
        btnModeWifi = (TextView) findViewById(R.id.btnModeWifi);
        btnModeUsb = (TextView) findViewById(R.id.btnModeUsb);
        btnModeBt = (TextView) findViewById(R.id.btnModeBt);
        btnModeListen = (TextView) findViewById(R.id.btnModeListen);
        tvConnModeBadge = (TextView) findViewById(R.id.tvConnModeBadge);
        boxWifi = findViewById(R.id.boxWifi);
        boxUsb = findViewById(R.id.boxUsb);
        boxListen = findViewById(R.id.boxListen);
        boxBt = findViewById(R.id.boxBt);
        homeLinkCards[0] = findViewById(R.id.homeLinkWifi);
        homeLinkCards[1] = findViewById(R.id.homeLinkUsb);
        homeLinkCards[2] = findViewById(R.id.homeLinkBt);
        homeLinkTitles[0] = (TextView) findViewById(R.id.tvHomeLinkWifiTitle);
        homeLinkTitles[1] = (TextView) findViewById(R.id.tvHomeLinkUsbTitle);
        homeLinkTitles[2] = (TextView) findViewById(R.id.tvHomeLinkBtTitle);
        homeLinkStates[0] = (TextView) findViewById(R.id.tvHomeLinkWifiState);
        homeLinkStates[1] = (TextView) findViewById(R.id.tvHomeLinkUsbState);
        homeLinkStates[2] = (TextView) findViewById(R.id.tvHomeLinkBtState);
        tvBtStatus = (TextView) findViewById(R.id.tvBtStatus);
        btnBtPick = (TextView) findViewById(R.id.btnBtPick);
        btnBtPair = (TextView) findViewById(R.id.btnBtPair);
        tvBtHint = (TextView) findViewById(R.id.tvBtHint);
        peerList = (LinearLayout) findViewById(R.id.peerList);
        tvPeersEmpty = (TextView) findViewById(R.id.tvPeersEmpty);
        tvUsbHint = (TextView) findViewById(R.id.tvUsbHint);
        btnUsbDevSettings = (TextView) findViewById(R.id.btnUsbDevSettings);
        btnUsbModeAdb = (TextView) findViewById(R.id.btnUsbModeAdb);
        btnUsbModeDirect = (TextView) findViewById(R.id.btnUsbModeDirect);
        btnUsbDetect = (TextView) findViewById(R.id.btnUsbDetect);
        btnUsbTether = (TextView) findViewById(R.id.btnUsbTether);
        btnUsbRefresh = (TextView) findViewById(R.id.btnUsbRefresh);
        btnUsbUseWifi = (TextView) findViewById(R.id.btnUsbUseWifi);
        tvUsbDirectStatus = (TextView) findViewById(R.id.tvUsbDirectStatus);
        etUsbDirectHost = (EditText) findViewById(R.id.etUsbDirectHost);
        boxUsbDirect = findViewById(R.id.boxUsbDirect);
        tvListenHint = (TextView) findViewById(R.id.tvListenHint);
        etHost = (EditText) findViewById(R.id.etHost);
        etPort = (EditText) findViewById(R.id.etPort);
        etPin = (EditText) findViewById(R.id.etPin);
        btnScan = (TextView) findViewById(R.id.btnScan);
        btnConnect = (TextView) findViewById(R.id.btnConnect);
        tvSession = (TextView) findViewById(R.id.tvSession);
        tileClock = findViewById(R.id.tileClock);
        tilePlayer = findViewById(R.id.tilePlayer);
        tvClockMini = (TextView) findViewById(R.id.tvClockMini);
        tvPlayerMini = (TextView) findViewById(R.id.tvPlayerMini);

        // 监控
        tvTrendCpu = (TextView) findViewById(R.id.tvTrendCpu);
        sparkCpuBig = (SparklineView) findViewById(R.id.sparkCpuBig);
        tvMonCpu = (TextView) findViewById(R.id.tvMonCpu);
        tvMonFreq = (TextView) findViewById(R.id.tvMonFreq);
        tvMonCores = (TextView) findViewById(R.id.tvMonCores);
        tvMonUptime = (TextView) findViewById(R.id.tvMonUptime);
        tvMonRtt = (TextView) findViewById(R.id.tvMonRtt);
        tvMonVideoKbps = (TextView) findViewById(R.id.tvMonVideoKbps);
        tvMonAudioKbps = (TextView) findViewById(R.id.tvMonAudioKbps);
        tvMonFps = (TextView) findViewById(R.id.tvMonFps);
        tvMonDropVideo = (TextView) findViewById(R.id.tvMonDropVideo);
        tvMonDropAudio = (TextView) findViewById(R.id.tvMonDropAudio);
        tvMonMemUsed = (TextView) findViewById(R.id.tvMonMemUsed);
        tvMonMemFree = (TextView) findViewById(R.id.tvMonMemFree);
        tvMonMemTotal = (TextView) findViewById(R.id.tvMonMemTotal);
        tvMonNetDown = (TextView) findViewById(R.id.tvMonNetDown);
        tvMonNetUp = (TextView) findViewById(R.id.tvMonNetUp);
        tvMonDiskFree = (TextView) findViewById(R.id.tvMonDiskFree);
        tvMonDiskTotal = (TextView) findViewById(R.id.tvMonDiskTotal);
        tvMonSysInfo = (TextView) findViewById(R.id.tvMonSysInfo);
        tvMonGpu = (TextView) findViewById(R.id.tvMonGpu);
        tvMonDiskActive = (TextView) findViewById(R.id.tvMonDiskActive);

        // 预览
        svPreview = (SurfaceView) findViewById(R.id.svPreview);
        tvPreviewHint = (TextView) findViewById(R.id.tvPreviewHint);
        tvChipRes = (TextView) findViewById(R.id.tvChipRes);
        tvChipFps = (TextView) findViewById(R.id.tvChipFps);
        tvChipEngine = (TextView) findViewById(R.id.tvChipEngine);
        tvCameraState = (TextView) findViewById(R.id.tvCameraState);
        tvCameraHint = (TextView) findViewById(R.id.tvCameraHint);
        btnSwitchCam = (TextView) findViewById(R.id.btnSwitchCam);
        btnTorch = (TextView) findViewById(R.id.btnTorch);
        pbMicLevel = (ProgressBar) findViewById(R.id.pbMicLevel);
        pbSpkLevel = (ProgressBar) findViewById(R.id.pbSpkLevel);
        tvMicDb = (TextView) findViewById(R.id.tvMicDb);
        tvSpkDb = (TextView) findViewById(R.id.tvSpkDb);
        swVideo = (Switch) findViewById(R.id.swVideo);
        swMic = (Switch) findViewById(R.id.swMic);
        swSpeaker = (Switch) findViewById(R.id.swSpeaker);
        tvVideoState = (TextView) findViewById(R.id.tvVideoState);
        tvMicState = (TextView) findViewById(R.id.tvMicState);
        tvSpeakerState = (TextView) findViewById(R.id.tvSpeakerState);

        // 快捷键
        macroGrid = (LinearLayout) findViewById(R.id.macroGrid);
        tvMacroCount = (TextView) findViewById(R.id.tvMacroCount);

        // 设置
        opt480 = (TextView) findViewById(R.id.opt480);
        opt720 = (TextView) findViewById(R.id.opt720);
        opt1080 = (TextView) findViewById(R.id.opt1080);
        opt1440 = (TextView) findViewById(R.id.opt1440);
        optFps15 = (TextView) findViewById(R.id.optFps15);
        optFps24 = (TextView) findViewById(R.id.optFps24);
        optFps30 = (TextView) findViewById(R.id.optFps30);
        optFps60 = (TextView) findViewById(R.id.optFps60);
        tvVideoQualityHint = (TextView) findViewById(R.id.tvVideoQualityHint);
        optEngAuto = (TextView) findViewById(R.id.optEngAuto);
        optEngCam1 = (TextView) findViewById(R.id.optEngCam1);
        optEngCam2 = (TextView) findViewById(R.id.optEngCam2);
        optRate16 = (TextView) findViewById(R.id.optRate16);
        optRate44 = (TextView) findViewById(R.id.optRate44);
        optRate48 = (TextView) findViewById(R.id.optRate48);
        tvSpeakerVolumeVal = (TextView) findViewById(R.id.tvSpeakerVolumeVal);
        sbSpeakerVolume = (SeekBar) findViewById(R.id.sbSpeakerVolume);
        etSettingsPin = (EditText) findViewById(R.id.etSettingsPin);
        swAutoReconnect = (Switch) findViewById(R.id.swAutoReconnect);
        swModCpu = (Switch) findViewById(R.id.swModCpu);
        swModGpu = (Switch) findViewById(R.id.swModGpu);
        swModTools = (Switch) findViewById(R.id.swModTools);
        swModProc = (Switch) findViewById(R.id.swModProc);
        swModLinks = (Switch) findViewById(R.id.swModLinks);
        optCpuFirst = (TextView) findViewById(R.id.optCpuFirst);
        optGpuFirst = (TextView) findViewById(R.id.optGpuFirst);
        tvClipCount = (TextView) findViewById(R.id.tvClipCount);
        btnClipHistory = (TextView) findViewById(R.id.btnClipHistory);
        tvAboutInfo = (TextView) findViewById(R.id.tvAboutInfo);
        tvAboutInfo.setText("PhoneBridge Android Client " + currentVersionName()
                + "\n开发团队：点星科技 · 开发者：small-star-wei\nCore Protocol v1 · 最低 Android 6.0 (API 23)");

        // 日志
        tvLogCount = (TextView) findViewById(R.id.tvLogCount);
        btnClearLogs = (TextView) findViewById(R.id.btnClearLogs);
        logScroll = (ScrollView) findViewById(R.id.logScroll);
        tvLogs = (TextView) findViewById(R.id.tvLogs);
        bindLinksPage();
    }

    private void bindLinksPage() {
        enabledLinks.addAll(prefs.getEnabledLinks());
        // 默认：视频/麦克风/扬声器都走 Wi-Fi+USB；蓝牙(1.2Mbps)默认不做视频链路（视频走蓝牙会卡死）。
        routeMatrix[0][0] = routeMatrix[0][1] = true;
        routeMatrix[1][0] = routeMatrix[1][1] = true;
        routeMatrix[2][0] = routeMatrix[2][1] = true;

        tvLinksHint = (TextView) findViewById(R.id.tvLinksHint);
        tvLaneSummary = (TextView) findViewById(R.id.tvLaneSummary);
        tvPrimaryLink = (TextView) findViewById(R.id.tvPrimaryLink);
        tvEnabledLinks = (TextView) findViewById(R.id.tvEnabledLinks);
        tvVideoLane = (TextView) findViewById(R.id.tvVideoLane);
        linkLaneContainer = (LinearLayout) findViewById(R.id.linkLaneContainer);
        // 链路启用开关：点一下启用/停用该链路（沿用总览页的同一套切换与重连逻辑）
        int[] laneIds = { R.id.btnLaneWifi, R.id.btnLaneUsb, R.id.btnLaneBt };
        for (int c = 0; c < 3; c++) {
            final int cc = c;
            laneButtons[c] = (TextView) findViewById(laneIds[c]);
            laneButtons[c].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleHomeLink(cc);
                }
            });
        }
        int[][] routeIds = {
                { R.id.btnRouteVideoWifi, R.id.btnRouteMicWifi, R.id.btnRouteSpkWifi },
                { R.id.btnRouteVideoUsb, R.id.btnRouteMicUsb, R.id.btnRouteSpkUsb },
                { R.id.btnRouteVideoBt, R.id.btnRouteMicBt, R.id.btnRouteSpkBt },
        };
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                final int rr = r, cc = c;
                routeButtons[r][c] = (TextView) findViewById(routeIds[r][c]);
                routeButtons[r][c].setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        // 矩阵行=链路，列=通道；切换后至少保留一条链路承载该通道
                        routeMatrix[cc][rr] = !routeMatrix[cc][rr];
                        boolean any = false;
                        for (int k = 0; k < 3; k++) any |= routeMatrix[cc][k];
                        if (!any) routeMatrix[cc][rr] = true;
                        updateRouteButtons();
                    }
                });
            }
        }
        updateRouteButtons();

        seekVideoQuota = (SeekBar) findViewById(R.id.seekVideoQuota);
        tvVideoQuota = (TextView) findViewById(R.id.tvVideoQuota);
        swAudioPriority = (Switch) findViewById(R.id.swAudioPriority);
        btnApplyPlan = (TextView) findViewById(R.id.btnApplyPlan);
        seekVideoQuota.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                seekQuotaGuard = true;
                tvVideoQuota.setText(progress + "%");
                seekQuotaGuard = false;
            }
        });
        btnApplyPlan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyLinkPlan();
            }
        });

        // USB 首次授权引导与免 ADB 直连模式
        btnUsbDevSettings.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                } catch (Throwable t) {
                    toast("请到 设置 → 关于手机 → 连点「版本号」7 次，再返回开启「USB 调试」");
                }
            }
        });
        btnUsbModeAdb.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                prefs.setUsbDirectMode(false);
                updateUsbModeUi();
                toast("已选择 ADB 转发（127.0.0.1:47811）");
            }
        });
        btnUsbModeDirect.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                prefs.setUsbDirectMode(true);
                detectUsbDirectHost();
                updateUsbModeUi();
                toast("已选择 USB 网络共享直连（免 ADB）");
            }
        });
        btnUsbDetect.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                detectUsbDirectHost();
            }
        });
        btnUsbTether.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent("android.settings.TETHER_SETTINGS"));
                } catch (Throwable t) {
                    try { startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS)); }
                    catch (Throwable ignore) { toast("请到 设置 → 更多连接方式 → USB 网络共享 开启"); }
                }
            }
        });
        btnUsbRefresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                refreshUsbDiagnostics();
            }
        });
        btnUsbUseWifi.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                toggleHomeLink(0);
            }
        });
        etUsbDirectHost.setText(prefs.getUsbDirectHost());
        updateUsbModeUi();

        // ---- v2 三通道激活中心：小卡点选 + 一键激活流程 ----
        int[] chCardIds = { R.id.chCardVideo, R.id.chCardMic, R.id.chCardSpeaker };
        int[] chStateIds = { R.id.tvChVideoState, R.id.tvChMicState, R.id.tvChSpeakerState };
        for (int r = 0; r < 3; r++) {
            final int rr = r;
            channelCards[r] = findViewById(chCardIds[r]);
            channelStateViews[r] = (TextView) findViewById(chStateIds[r]);
            channelCards[r].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (activationRunning) return;
                    channelSelected[rr] = !channelSelected[rr];
                    updateChannelCards();
                }
            });
        }
        tvActivationFlow = (TextView) findViewById(R.id.tvActivationFlow);
        btnActivateChannels = (TextView) findViewById(R.id.btnActivateChannels);
        btnStopChannels = (TextView) findViewById(R.id.btnStopChannels);
        btnActivateChannels.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startActivationFlow(); }
        });
        btnStopChannels.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { stopAllChannels(); }
        });
        updateChannelCards();

    }

    /** 矩阵芯片：行=链路（Wi-Fi/USB/蓝牙），列=通道（摄像头/麦克风/扬声器）；未连接时置灰不可点。 */
    private void updateRouteButtons() {
        boolean connected = engine != null && engine.isConnected();
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) {
                TextView chip = routeButtons[row][col];
                if (chip == null) {
                    continue;
                }
                boolean on = routeMatrix[col][row];
                chip.setText(on ? "●" : "○");
                chip.setBackgroundResource(on ? R.drawable.bg_option_on : R.drawable.bg_option);
                chip.setTextColor(getResources().getColor(on ? R.color.pb_dark_text : R.color.pb_muted));
                chip.setAlpha(connected ? 1f : 0.45f);
                chip.setClickable(connected);
            }
        }
        for (int c = 0; c < 3; c++) {
            if (laneButtons[c] == null) {
                continue;
            }
            boolean enabled = enabledLinks.contains(ChannelScheduler.ALL_LINKS[c]);
            laneButtons[c].setBackgroundResource(enabled ? R.drawable.bg_option_on : R.drawable.bg_option);
            laneButtons[c].setTextColor(getResources().getColor(enabled ? R.color.pb_dark_text : R.color.pb_muted));
            laneButtons[c].setText(c == 0 ? "Wi-Fi" : (c == 1 ? "USB" : "蓝牙"));
        }
    }

    private JSONObject buildLinkPlan() {
        JSONObject root = new JSONObject();
        try {
            root.put("command", Messages.CMD_LINK_PLAN);
            root.put("audio_priority", swAudioPriority.isChecked());
            JSONObject routes = new JSONObject();
            String[] chNames = { ChannelScheduler.CH_VIDEO, ChannelScheduler.CH_MIC, ChannelScheduler.CH_SPEAKER };
            for (int r = 0; r < 3; r++) {
                JSONObject route = new JSONObject();
                org.json.JSONArray arr = new org.json.JSONArray();
                for (int c = 0; c < 3; c++) {
                    if (routeMatrix[r][c]) arr.put(ChannelScheduler.ALL_LINKS[c]);
                }
                route.put("links", arr);
                route.put("quota", r == 0 ? seekVideoQuota.getProgress() : (r == 1 ? 15 : 15));
                routes.put(chNames[r], route);
            }
            root.put("routes", routes);
        } catch (Exception ignore) {
            // ignore
        }
        return root;
    }

    private void applyLinkPlan() {
        if (engine == null) return;
        JSONObject plan = buildLinkPlan();
        engine.getLinkScheduler().applyPlan(plan);
        boolean sent = engine.sendLinkPlan(plan);
        Toast.makeText(this, sent ? "分流计划已下发双端" : "未连接，计划已保存到本机", Toast.LENGTH_SHORT).show();
    }

    private void showBondedBtPicker() {
        showBondedBtPicker(null);
    }

    /** 从手机已配对的蓝牙设备里选择电脑（避免手填 MAC；以前该字段为空/填错导致蓝牙永远不连接）。 */
    @android.annotation.SuppressLint("MissingPermission")
    private void showBondedBtPicker(final Runnable afterPick) {
        try {
            if (!hasBtConnectPermission()) {
                requestNeededPermissions();
                toast("请先授予蓝牙权限后再选择已配对电脑");
                return;
            }
            android.bluetooth.BluetoothAdapter adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                toast("本机不支持蓝牙");
                return;
            }
            if (!adapter.isEnabled()) {
                toast("蓝牙未开启：请在系统蓝牙设置里开启并配对电脑");
                openSystemLinkUi(ChannelScheduler.LINK_BT);
                return;
            }
            java.util.Set<android.bluetooth.BluetoothDevice> bonded = adapter.getBondedDevices();
            final java.util.List<android.bluetooth.BluetoothDevice> list = new java.util.ArrayList<android.bluetooth.BluetoothDevice>();
            if (bonded != null) list.addAll(bonded);
            if (list.isEmpty()) {
                toast("没有已配对的蓝牙设备：请在系统蓝牙设置里先配对电脑");
                openSystemLinkUi(ChannelScheduler.LINK_BT);
                return;
            }
            String[] labels = new String[list.size()];
            for (int i = 0; i < list.size(); i++) {
                android.bluetooth.BluetoothDevice d = list.get(i);
                String n = d.getName();
                labels[i] = (n == null || n.length() == 0 ? "蓝牙设备" : n) + "\n" + d.getAddress();
            }
            new AlertDialog.Builder(this)
                    .setTitle("选择已配对的电脑蓝牙")
                    .setItems(labels, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) {
                            android.bluetooth.BluetoothDevice d = list.get(which);
                            String addr = d.getAddress();
                            if (engine != null) engine.setBtDeviceAddress(addr);
                            toast("已选择蓝牙设备：" + d.getName() + " " + addr);
                            if (afterPick != null) handler.post(afterPick);
                        }
                    })
                    .setNeutralButton("系统蓝牙设置", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) {
                            openSystemLinkUi(ChannelScheduler.LINK_BT);
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Throwable t) {
            toast("读取蓝牙设备失败：" + t.getMessage());
        }
    }

    // ---------------------------------------------------------------------
    // 分流页 v2：三通道激活中心（清晰的选择 → 一键激活 → 状态回显流程）
    // ---------------------------------------------------------------------

    private void updateChannelCards() {
        if (channelCards[0] == null || engine == null) return;
        boolean connected = engine.isConnected();
        boolean[] on = {
                connected && engine.isVideoOn(),
                connected && engine.isMicOn(),
                connected && engine.isSpeakerOn(),
        };
        int selected = 0;
        for (int i = 0; i < 3; i++) {
            if (channelSelected[i]) selected++;
            channelCards[i].setBackgroundResource(channelSelected[i] ? R.drawable.bg_channel_on : R.drawable.bg_channel_off);
            String state;
            int color;
            if (on[i]) {
                state = "● 运行中";
                color = R.color.pb_ok;
            } else if (activationRunning && channelSelected[i]) {
                state = "启动中…";
                color = R.color.pb_lime;
            } else if (channelSelected[i]) {
                state = connected ? "待激活" : "待连接";
                color = R.color.pb_lime;
            } else {
                state = "未选";
                color = R.color.pb_muted;
            }
            if (!Texts.eq(channelStateViews[i].getText(), state)) channelStateViews[i].setText(state);
            channelStateViews[i].setTextColor(getResources().getColor(color));
        }
        String label = activationRunning ? "正在激活…" : ("激活已选通道 (" + selected + ")");
        if (!Texts.eq(btnActivateChannels.getText(), label)) btnActivateChannels.setText(label);
        btnActivateChannels.setAlpha(selected == 0 || activationRunning || !connected ? 0.45f : 1f);
    }

    /** 一键激活流程：检查连接 → 下发分流计划 → 按音频优先顺序逐个启动通道 → 显示真实结果。 */
    private void startActivationFlow() {
        if (activationRunning || engine == null) return;
        if (!engine.isConnected()) {
            toast("请先连接电脑，再激活通道");
            return;
        }
        int selected = 0;
        for (int i = 0; i < 3; i++) if (channelSelected[i]) selected++;
        if (selected == 0) {
            toast("先点选要激活的通道");
            return;
        }

        activationRunning = true;
        final boolean[] sel = channelSelected.clone();
        tvActivationFlow.setTextColor(getResources().getColor(R.color.pb_lime));
        tvActivationFlow.setText("① 检查连接 ✓  →  ② 正在下发分流计划…");
        updateChannelCards();

        applyLinkPlan();

        handler.postDelayed(new Runnable() {
            int step = 0;
            // 过载时优先保障音频：先麦克风、扬声器，最后摄像头（相机流量最大）
            final int[] order = { 1, 2, 0 };

            @Override
            public void run() {
                if (!activationRunning) return;
                if (engine == null || !engine.isConnected()) {
                    activationRunning = false;
                    tvActivationFlow.setTextColor(getResources().getColor(R.color.pb_warn));
                    tvActivationFlow.setText("连接已断开，激活中止");
                    updateChannelCards();
                    return;
                }
                while (step < order.length && !sel[order[step]]) step++;
                if (step < order.length) {
                    int ch = order[step];
                    String[] names = { "摄像头", "麦克风", "扬声器" };
                    tvActivationFlow.setText("② 分流已应用  →  ③ 启动 " + names[ch] + " …");
                    if (ch == 0) engine.setVideoEnabled(true);
                    else if (ch == 1) engine.setMicEnabled(true);
                    else engine.setSpeakerEnabled(true);
                    step++;
                    handler.postDelayed(this, 550);
                    updateChannelCards();
                    return;
                }

                activationRunning = false;
                int onCount = (engine.isVideoOn() ? 1 : 0) + (engine.isMicOn() ? 1 : 0) + (engine.isSpeakerOn() ? 1 : 0);
                String result = "✓ 激活完成 " + onCount + "/3 运行中 · 摄像头 " + (engine.isVideoOn() ? "●" : "○")
                        + " · 麦克风 " + (engine.isMicOn() ? "●" : "○")
                        + " · 扬声器 " + (engine.isSpeakerOn() ? "●" : "○");
                tvActivationFlow.setText(result);
                tvActivationFlow.setTextColor(getResources().getColor(R.color.pb_ok));
                updateChannelCards();
            }
        }, 450);
    }

    private void stopAllChannels() {
        if (engine == null || !engine.isConnected()) {
            toast("未连接电脑");
            return;
        }
        activationRunning = false;
        if (engine.isVideoOn()) engine.setVideoEnabled(false);
        if (engine.isMicOn()) engine.setMicEnabled(false);
        if (engine.isSpeakerOn()) engine.setSpeakerEnabled(false);
        tvActivationFlow.setTextColor(getResources().getColor(R.color.pb_muted));
        tvActivationFlow.setText("已停止全部通道 · 重新点选后点「激活已选通道」");
        updateChannelCards();
    }

    private void setupPager() {
        // 页面指示点
        float d = getResources().getDisplayMetrics().density;
        for (int i = 0; i < PAGE_COUNT; i++) {
            View dot = new View(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) (5 * d), (int) (5 * d));
            lp.leftMargin = (int) (4 * d);
            lp.rightMargin = (int) (4 * d);
            dot.setLayoutParams(lp);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(0xFF3A4A3F);
            dot.setBackground(g);
            pageDots.addView(dot);
            pageDotViews[i] = dot;
        }
        pager.setOnPageChangedListener(new PagerView.OnPageChangedListener() {
            @Override
            public void onPageChanged(int index) {
                applyPage(index);
            }
        });
    }

    private void loadPrefsIntoViews() {
        etHost.setText(prefs.getHost());
        etPort.setText(String.valueOf(prefs.getPort()));
        etPin.setText(prefs.getPin());
        etSettingsPin.setText(prefs.getPin());
        swAutoReconnect.setChecked(prefs.isAutoReconnect());
        sbSpeakerVolume.setProgress(Math.round(prefs.getSpeakerVolume() * 100f));
        tvSpeakerVolumeVal.setText(Math.round(prefs.getSpeakerVolume() * 100f) + "%");
    }

    // ---------------------------------------------------------------------
    // 监听器
    // ---------------------------------------------------------------------

    private void setupListeners() {
        for (int i = 0; i < PAGE_COUNT; i++) {
            final int idx = i;
            navViews[i].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    setPage(idx);
                }
            });
        }
        btnTrackpadTop = findViewById(R.id.btnTrackpadTop);
        btnTrackpadTop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(MainActivity.this, TrackpadActivity.class));
                } catch (Throwable t) {
                    toast("无法打开触控板：" + t.getMessage());
                }
            }
        });

        btnOpenPlayer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openPlayer();
            }
        });
        btnClockTop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openClock();
            }
        });
        btnAboutTop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAboutDialog();
            }
        });
        disallowPagerIntercept(sbSpeakerVolume);

        // 常驻三路链路卡片：单选互斥，点哪条就只连哪条（点击即生效）
        int[] homeLinkIds = { R.id.homeLinkWifi, R.id.homeLinkUsb, R.id.homeLinkBt };
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            homeLinkCards[idx].setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { toggleHomeLink(idx); }
            });
        }
        // 配置标签：只切下方配置面板，不改变链路组合、不强制断开
        btnModeWifi.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectHomePanel(0);
            }
        });
        btnModeUsb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectHomePanel(1);
            }
        });
        btnModeBt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectHomePanel(2);
            }
        });
        btnModeListen.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleListenMode();
            }
        });
        btnBtPick.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showBondedBtPicker();
                refreshUi();
            }
        });
        btnBtPair.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSystemLinkUi(ChannelScheduler.LINK_BT);
            }
        });

        btnConnect.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onConnectClicked();
            }
        });
        btnScan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivityForResult(new Intent(MainActivity.this, QrScanActivity.class), REQ_QR);
                } catch (Throwable t) {
                    toast("无法打开扫码界面：" + t.getMessage());
                }
            }
        });
        tileClock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openClock();
            }
        });
        tilePlayer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openPlayer();
            }
        });

        // 相机预览 Surface
        svPreview.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                if (engine != null) {
                    engine.setPreviewSurface(holder);
                    previewHolderAttached = true;
                }
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                if (engine != null && !previewHolderAttached) {
                    engine.setPreviewSurface(holder);
                    previewHolderAttached = true;
                }
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                previewHolderAttached = false;
                if (engine != null) {
                    engine.setPreviewSurface(null);
                }
            }
        });

        btnSwitchCam.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (engine != null) {
                    engine.switchCamera();
                }
            }
        });
        btnTorch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (engine != null) {
                    engine.toggleTorch();
                }
            }
        });

        swVideo.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                if (!syncGuard && engine != null) {
                    engine.setVideoEnabled(isChecked);
                }
            }
        });
        swMic.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                if (!syncGuard && engine != null) {
                    engine.setMicEnabled(isChecked);
                }
            }
        });
        swSpeaker.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                if (!syncGuard && engine != null) {
                    engine.setSpeakerEnabled(isChecked);
                }
            }
        });

        // 设置：视频分辨率 / 帧率 / 引擎 / 采样率
        opt480.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyVideoConfig(640, 480, prefs.getVideoFps());
            }
        });
        opt720.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyVideoConfig(1280, 720, prefs.getVideoFps());
            }
        });
        opt1080.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyVideoConfig(1920, 1080, prefs.getVideoFps());
            }
        });
        opt1440.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyVideoConfig(2560, 1440, prefs.getVideoFps());
            }
        });
        optFps15.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyVideoConfig(prefs.getVideoWidth(), prefs.getVideoHeight(), 15);
            }
        });
        optFps24.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyVideoConfig(prefs.getVideoWidth(), prefs.getVideoHeight(), 24);
            }
        });
        optFps30.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyVideoConfig(prefs.getVideoWidth(), prefs.getVideoHeight(), 30);
            }
        });
        optFps60.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyVideoConfig(prefs.getVideoWidth(), prefs.getVideoHeight(), 60);
            }
        });
        optEngAuto.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyEnginePref(0);
            }
        });
        optEngCam1.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyEnginePref(1);
            }
        });
        optEngCam2.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyEnginePref(2);
            }
        });
        optRate16.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyMicRate(16000);
            }
        });
        optRate44.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyMicRate(44100);
            }
        });
        optRate48.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyMicRate(48000);
            }
        });

        sbSpeakerVolume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && !seekSpkGuard) {
                    tvSpeakerVolumeVal.setText(progress + "%");
                    if (engine != null) {
                        engine.setSpeakerVolume(progress / 100f);
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        swAutoReconnect.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                if (!syncGuard && engine != null) {
                    engine.setAutoReconnect(isChecked);
                }
            }
        });
        // 界面模块：显隐开关 + 总览左列顺序（写入偏好后立即应用）
        android.widget.CompoundButton.OnCheckedChangeListener modListener =
                new android.widget.CompoundButton.OnCheckedChangeListener() {
                    @Override
                    public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                        if (syncGuard) {
                            return;
                        }
                        Object tag = buttonView.getTag();
                        if (tag == null) {
                            return;
                        }
                        prefs.setModuleVisible(String.valueOf(tag), isChecked);
                        applyModulePrefs();
                    }
                };
        swModCpu.setTag("cpu");
        swModGpu.setTag("gpu");
        swModTools.setTag("tools");
        swModProc.setTag("proc");
        swModLinks.setTag("links");
        swModCpu.setOnCheckedChangeListener(modListener);
        swModGpu.setOnCheckedChangeListener(modListener);
        swModTools.setOnCheckedChangeListener(modListener);
        swModProc.setOnCheckedChangeListener(modListener);
        swModLinks.setOnCheckedChangeListener(modListener);
        View.OnClickListener orderClick = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.setCpuCardFirst(v.getId() == R.id.optCpuFirst);
                applyModulePrefs();
            }
        };
        optCpuFirst.setOnClickListener(orderClick);
        optGpuFirst.setOnClickListener(orderClick);
        btnClipHistory.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestClipboardHistory();
            }
        });
        applyModulePrefs();
        findViewById(R.id.btnPermissions).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Throwable t) {
                    toast("无法打开系统应用设置：" + t.getMessage());
                }
            }
        });
        findViewById(R.id.btnResetSettings).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                resetDefaults();
            }
        });
        View btnAboutSettings = findViewById(R.id.btnAboutSettings);
        if (btnAboutSettings != null) {
            btnAboutSettings.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showAboutDialog();
                }
            });
        }

        // PIN 双向同步
        TextWatcher pinWatcher = new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (pinSyncGuard) {
                    return;
                }
                pinSyncGuard = true;
                String pin = s == null ? "" : s.toString().trim();
                if (etPin != etSettingsPin && !pin.equals(etPin.getText().toString())) {
                    etPin.setText(pin);
                }
                if (etSettingsPin != etPin && !pin.equals(etSettingsPin.getText().toString())) {
                    etSettingsPin.setText(pin);
                }
                prefs.setPin(pin);
                if (engine != null) {
                    engine.setPin(pin);
                }
                pinSyncGuard = false;
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        };
        etPin.addTextChangedListener(pinWatcher);
        etSettingsPin.addTextChangedListener(pinWatcher);

        btnClearLogs.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                synchronized (logLock) {
                    logRing.clear();
                }
                Log.clear();
                logDirty = true;
                flushLogs();
            }
        });
    }

    /** 让 SeekBar 等横向拖动控件不触发翻页容器的拦截。 */
    private void disallowPagerIntercept(View v) {
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View view, MotionEvent event) {
                int a = event.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                    if (view.getParent() != null) {
                        view.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                }
                return false;
            }
        });
    }

    // ---------------------------------------------------------------------
    // 服务绑定
    // ---------------------------------------------------------------------

    private void startBridgeService() {
        Intent svc = new Intent(this, BridgeService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (Throwable t) {
            Log.e(TAG, "启动 BridgeService 失败: " + t);
            toast("启动后台服务失败：" + t.getMessage());
        }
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
        if (clipboardManager != null && !clipboardListenerRegistered) {
            try {
                clipboardManager.addPrimaryClipChangedListener(clipboardListener);
                clipboardListenerRegistered = true;
            } catch (Throwable ignore) {
                // ignore
            }
        }
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(ticker);
        if (clipboardManager != null && clipboardListenerRegistered) {
            try {
                clipboardManager.removePrimaryClipChangedListener(clipboardListener);
            } catch (Throwable ignore) {
                // ignore
            }
            clipboardListenerRegistered = false;
        }
        if (bound) {
            if (engine != null) {
                engine.setListener(null);
                engine.setPreviewSurface(null);
                previewHolderAttached = false;
            }
            try {
                unbindService(serviceConn);
            } catch (Throwable ignore) {
                // 忽略
            }
            bound = false;
            engine = null;
        }
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(ticker);
        // 米家二维码弹窗与轮询随界面销毁一起停止
        stopMijiaPolling();
        dismissMijiaQrDialog();
        super.onDestroy();
    }

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            BridgeService.LocalBinder b = (BridgeService.LocalBinder) service;
            engine = b.getEngine();
            if (engine != null) {
                engine.setListener(engineListener);
                if (engine.getState() == BridgeEngine.STATE_IDLE && engine.getMode() != prefs.getMode()) {
                    engine.setMode(prefs.getMode());
                }
            }
            if (!previewHolderAttached) {
                SurfaceHolder h = svPreview.getHolder();
                if (h != null && h.getSurface() != null && h.getSurface().isValid() && engine != null) {
                    engine.setPreviewSurface(h);
                    previewHolderAttached = true;
                }
            }
            List<String> existing = Log.snapshot();
            synchronized (logLock) {
                logRing.clear();
                for (int i = 0; i < existing.size(); i++) {
                    while (logRing.size() >= MAX_LOG_LINES) {
                        logRing.pollFirst();
                    }
                    logRing.addLast(existing.get(i));
                }
            }
            logDirty = true;
            flushLogs();
            refreshUi();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            engine = null;
            refreshUi();
        }
    };

    private final BridgeEngine.Listener engineListener = new BridgeEngine.Listener() {
        @Override
        public void onEngineChanged() {
            // 链路回调来自后台线程（如附加 Wi-Fi 链路的 onStateChanged）→ 必须切回 UI 线程，
            // 否则 refreshUi 里的控件操作会抛 “Animators may only be run on Looper threads”。
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    // 已连上电脑：关闭仍停留的 PIN 弹窗
                    if (engine != null && engine.isConnected() && pinDialog != null && pinDialog.isShowing()) {
                        try { pinDialog.dismiss(); } catch (Throwable ignore) { }
                    }
                    refreshUi();
                    // 剪贴板历史回传到达时弹出点选列表
                    showClipboardHistoryDialogIfNeeded();
                }
            });
        }

        @Override
        public void onLog(String line) {
            appendLog(line);
        }

        @Override
        public void onErrorEvent(final String code, final String message) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    toast(message != null && message.length() > 0 ? message : code);
                }
            });
        }

        @Override
        public void onPinRequired(final String code, final String message) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    refreshUi();
                    showPinDialog(code, message);
                }
            });
        }

        @Override
        public void onClipboardReceived(final String text) {
            runOnUiThread(new Runnable() {
                @Override public void run() { applyClipboardFromPc(text); }
            });
        }

        @Override
        public void onPcScreenshot(final String id, final String mime, final byte[] data, final String error) {
            runOnUiThread(new Runnable() {
                @Override public void run() { handlePcScreenshot(data, error); }
            });
        }

    };

    // ---------------------------------------------------------------------
    // 页面切换 / 导航样式
    // ---------------------------------------------------------------------

    private void setPage(int index) {
        if (index < 0 || index >= PAGE_COUNT) {
            return;
        }
        // 切页前清掉焦点并收起键盘：避免分页容器为显示旧页的输入框焦点而把页面滚回去。
        View focus = getCurrentFocus();
        if (focus != null) {
            focus.clearFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            }
        }
        pager.setCurrentPage(index);
        applyPage(index);
    }

    private void applyPage(int index) {
        if (index < 0 || index >= PAGE_COUNT) {
            return;
        }
        currentPage = index;
        for (int i = 0; i < PAGE_COUNT; i++) {
            boolean on = i == index;
            navViews[i].setBackgroundResource(on ? R.drawable.bg_nav_on : 0);
            int color = Color.parseColor(on ? "#10160D" : "#98A69A");
            navGlyphs[i].setTextColor(color);
            navLabels[i].setTextColor(color);
            navLabels[i].setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            if (pageDotViews[i] != null && pageDotViews[i].getBackground() instanceof GradientDrawable) {
                GradientDrawable g = (GradientDrawable) pageDotViews[i].getBackground().mutate();
                g.setColor(on ? 0xFFC9F36A : 0xFF3A4A43);
            }
        }
        if (index == 5) {
            logDirty = true;
            flushLogs();
        }
        if (index == 7) {
            procLastRequestMs = 0;
            refreshProcessList(true);
        }
        if (index == 8) {
            // 进入米家页：查询登录状态，未拉取过设备时自动拉一次
            mijiaRenderedSignature = 0;
            BridgeEngine me = engine;
            if (me != null && me.isConnected()) {
                me.requestMijiaStatus();
                Messages.MiJiaDevices dev = me.getMijiaDevices();
                if (dev == null || !dev.valid) {
                    requestMijiaDevices(false);
                }
            }
            refreshMijiaPage(true);
        }
        refreshUi();
    }

    // ---------------------------------------------------------------------
    // 进程页（电脑真实进程：按需请求 / 排序 / 结束进程）
    // ---------------------------------------------------------------------

    /** 请求并渲染进程列表；request=true 时向电脑发起一次按需采样请求。 */
    private void refreshProcessList(boolean request) {
        BridgeEngine e = engine;
        boolean connected = e != null && e.isConnected();
        long now = System.currentTimeMillis();
        if (request && connected && now - procLastRequestMs > 900) {
            procLastRequestMs = now;
            e.requestProcessList(procSort, 60);
        }
        if (tvProcSummary == null) {
            return;
        }
        if (!connected) {
            tvProcSummary.setText("未连接电脑 · 连接后才可读取进程");
            renderProcessList(null, "连接电脑后按需加载进程列表。");
            return;
        }
        Messages.ProcessList pl = e == null ? null : e.getProcessList();
        if (pl == null || !pl.valid) {
            tvProcSummary.setText("正在读取电脑进程…");
            renderProcessList(null, "正在读取电脑进程…");
            return;
        }
        tvProcSummary.setText(pl.items.size() + " / " + pl.total + " 个进程 · "
                + clockFmt.format(new java.util.Date(pl.updatedAtMs)));
        renderProcessList(pl, null);
    }

    /** 渲染进程列表：signature 不变时跳过重建，避免每 1.8s 无谓刷新导致闪烁。 */
    private void renderProcessList(Messages.ProcessList pl, String placeholder) {
        if (procList == null) {
            return;
        }
        if (pl == null) {
            int sig = placeholder == null ? 0 : placeholder.hashCode();
            if (sig == procRenderedSignature) {
                return;
            }
            procRenderedSignature = sig;
            procList.removeAllViews();
            TextView tv = new TextView(this);
            tv.setText(placeholder == null ? "" : placeholder);
            tv.setTextColor(getResources().getColor(R.color.pb_muted));
            tv.setTextSize(11);
            float d = getResources().getDisplayMetrics().density;
            tv.setPadding((int) (8 * d), (int) (10 * d), (int) (8 * d), (int) (10 * d));
            procList.addView(tv);
            return;
        }
        StringBuilder sig = new StringBuilder(pl.items.size() * 16);
        for (Messages.ProcessInfo p : pl.items) {
            sig.append(p.pid).append(':').append(p.cpu).append(':').append(p.memMb).append(';');
        }
        int signature = sig.toString().hashCode();
        if (signature == procRenderedSignature) {
            return;
        }
        procRenderedSignature = signature;
        procList.removeAllViews();
        float d = getResources().getDisplayMetrics().density;
        if (pl.items.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("电脑未返回任何进程");
            tv.setTextColor(getResources().getColor(R.color.pb_muted));
            tv.setTextSize(11);
            tv.setPadding((int) (8 * d), (int) (10 * d), (int) (8 * d), (int) (10 * d));
            procList.addView(tv);
            return;
        }
        LayoutInflater inflater = LayoutInflater.from(this);
        for (final Messages.ProcessInfo p : pl.items) {
            View row = inflater.inflate(R.layout.item_process, procList, false);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = (int) (3 * d);
            row.setLayoutParams(lp);
            TextView title = (TextView) row.findViewById(R.id.itemProcTitle);
            TextView sub = (TextView) row.findViewById(R.id.itemProcSub);
            TextView cpu = (TextView) row.findViewById(R.id.itemProcCpu);
            TextView mem = (TextView) row.findViewById(R.id.itemProcMem);
            TextView pid = (TextView) row.findViewById(R.id.itemProcPid);
            String app = p.app == null || p.app.length() == 0 ? p.name : p.app;
            title.setText(app + (p.prot ? " · 受保护" : ""));
            String subtitle = p.name + " · " + p.pid;
            if (p.window != null && p.window.length() > 0) {
                subtitle = p.window + " · " + p.name;
            }
            sub.setText(subtitle);
            cpu.setText(String.format(Locale.US, "%.1f%%", p.cpu));
            cpu.setTextColor(getResources().getColor(
                    p.cpu >= 60 ? R.color.pb_err : (p.cpu >= 25 ? R.color.pb_warn : R.color.pb_lime)));
            mem.setText(p.memMb >= 1024
                    ? String.format(Locale.US, "%.2f GB", p.memMb / 1024.0)
                    : String.format(Locale.US, "%.0f MB", p.memMb));
            pid.setText(String.valueOf(p.pid));
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showProcessDetail(p);
                }
            });
            row.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    confirmKillProcess(p);
                    return true;
                }
            });
            procList.addView(row);
        }
    }

    private void showProcessDetail(final Messages.ProcessInfo p) {
        String started = p.startedAt > 0
                ? new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new java.util.Date(p.startedAt * 1000L))
                : "未知";
        StringBuilder sb = new StringBuilder();
        sb.append("应用：").append(p.app == null || p.app.length() == 0 ? p.name : p.app).append('\n');
        sb.append("进程：").append(p.name).append('\n');
        sb.append("PID：").append(p.pid).append('\n');
        sb.append("CPU：").append(String.format(Locale.US, "%.1f%%", p.cpu)).append('\n');
        sb.append("内存：").append(p.memMb >= 1024
                ? String.format(Locale.US, "%.2f GB", p.memMb / 1024.0)
                : String.format(Locale.US, "%.0f MB", p.memMb)).append('\n');
        sb.append("启动：").append(started).append('\n');
        if (p.window != null && p.window.length() > 0) {
            sb.append("窗口：").append(p.window).append('\n');
        }
        sb.append("状态：").append(p.prot ? "受保护（不可结束）" : "可结束");
        new AlertDialog.Builder(this)
                .setTitle("进程详情")
                .setMessage(sb.toString())
                .setPositiveButton("结束进程", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        confirmKillProcess(p);
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void confirmKillProcess(final Messages.ProcessInfo p) {
        if (p.prot) {
            toast("该进程受保护，已拒绝结束");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("结束进程")
                .setMessage("确定要结束「" + (p.app == null || p.app.length() == 0 ? p.name : p.app)
                        + "」（PID " + p.pid + "）吗？\n未保存的数据可能丢失。")
                .setPositiveButton("结束", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        BridgeEngine e = engine;
                        if (e == null || !e.isConnected()) {
                            toast("未连接电脑");
                            return;
                        }
                        e.requestProcessKill(p.pid);
                        procLastRequestMs = 0;
                        handler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                refreshProcessList(true);
                            }
                        }, 600);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------------------------------------------------------------
    // 米家页（电脑端持有小米云端凭证，手机端发命令遥控真实设备）
    // ---------------------------------------------------------------------

    /** 点「登录」：向电脑请求二维码；回包到达后由 onEngineChanged 触发弹窗。 */
    private void startMijiaLogin() {
        BridgeEngine e = engine;
        if (e == null || !e.isConnected()) {
            toast("未连接电脑");
            return;
        }
        Messages.MiJiaStatus st = e.getMijiaStatus();
        if (st != null && st.loggedIn) {
            toast("米家已登录，无需重复扫码");
            requestMijiaDevices(true);
            return;
        }
        mijiaWaitingQr = true;
        mijiaQrRefreshing = false;
        mijiaQrLastRequestAt = System.currentTimeMillis();
        if (!e.requestMijiaLogin()) {
            mijiaWaitingQr = false;
            toast("请求发送失败，请检查连接");
            return;
        }
        toast("正在向小米账号服务申请登录二维码…");
    }

    /** 请求设备列表；manual=true 时给出明确的用户反馈。 */
    private void requestMijiaDevices(boolean manual) {
        BridgeEngine e = engine;
        if (e == null || !e.isConnected()) {
            toast("未连接电脑");
            return;
        }
        if (!e.requestMijiaDevices()) {
            toast("请求发送失败，请检查连接");
            return;
        }
        if (manual) {
            toast("正在读取米家设备列表…");
        }
    }

    private void logoutMijia() {
        BridgeEngine e = engine;
        if (e == null || !e.isConnected()) {
            toast("未连接电脑");
            return;
        }
        e.mijiaLogout();
        stopMijiaPolling();
        dismissMijiaQrDialog();
        mijiaRenderedSignature = 0;
        toast("已请求退出米家登录");
    }

    /** 每次引擎变更/切页调用：只更新状态文字与设备列表（列表签名不变时跳过重建）。 */
    private void refreshMijiaPage(boolean force) {
        BridgeEngine e = engine;
        boolean connected = e != null && e.isConnected();
        Messages.MiJiaStatus st = e == null ? null : e.getMijiaStatus();
        Messages.MiJiaDevices devices = e == null ? null : e.getMijiaDevices();

        if (mjStatusText != null) {
            String text;
            if (!connected) {
                text = "未连接电脑 · 登录状态未知";
            } else if (st == null || !st.valid) {
                text = "正在查询米家登录状态…";
            } else if (st.loggedIn) {
                text = "已登录" + (st.expireMs > 0
                        ? " · 凭证至 " + new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(st.expireMs))
                        : "");
            } else {
                text = st.error != null && st.error.length() > 0 ? ("未登录 · " + st.error) : "未登录 · 点「登录」用米家 App 扫码";
            }
            mjStatusText.setText(text);
        }

        // 底部状态行：设备总数 + 最近一次失败原因（真实数据，不做估算）
        if (mjFooterText != null) {
            String footer;
            if (!connected) {
                footer = "未连接电脑 · 设备信息不可用";
            } else if (devices == null || !devices.valid) {
                footer = "尚未读取设备 · 点「刷新设备」";
            } else {
                int online = 0;
                for (Messages.MiJiaDevice dd : devices.items) {
                    if (dd.online) {
                        online++;
                    }
                }
                footer = "共 " + devices.items.size() + " 台设备（在线 " + online + " 台）";
            }
            String err = e == null ? "" : e.getMijiaError();
            if (err != null && err.length() > 0) {
                footer = footer + " · " + err;
            } else {
                footer = footer + " · 点开关下发控制，长按查看 did / IP";
            }
            mjFooterText.setText(footer);
        }

        // 二维码回包：页面可见才弹窗，不可见只保留状态；已弹窗时原地换新不打断扫码
        if (mijiaWaitingQr && e != null) {
            byte[] png = e.getMijiaQrPng();
            String poll = e.getMijiaPollStatus();
            if (png != null) {
                mijiaWaitingQr = false;
                mijiaQrRefreshing = false;
                if (currentPage == 8 || (mijiaQrDialog != null && mijiaQrDialog.isShowing())) {
                    showMijiaQrDialog(png);
                }
            } else if ("ok".equals(poll)) {
                mijiaWaitingQr = false;
                mijiaQrRefreshing = false;
                toast("米家已登录");
                requestMijiaDevices(true);
            } else if (e.getMijiaError() != null && e.getMijiaError().length() > 0) {
                mijiaWaitingQr = false;
                mijiaQrRefreshing = false;
                if (mijiaQrDialog != null && mijiaQrDialog.isShowing()) {
                    if (mijiaQrStatusText != null) {
                        mijiaQrStatusText.setText("二维码更新失败：" + e.getMijiaError() + "，稍后自动重试");
                    }
                } else {
                    toast("获取二维码失败：" + e.getMijiaError());
                }
            }
        }

        // 扫码结果：成功则关窗并刷新设备；过期自动申请新二维码并原地替换
        if (!mijiaWaitingQr && mijiaQrDialog != null && mijiaQrDialog.isShowing() && e != null) {
            String poll = e.getMijiaPollStatus();
            if ("ok".equals(poll)) {
                stopMijiaPolling();
                dismissMijiaQrDialog();
                toast("扫码成功，已登录米家");
                requestMijiaDevices(true);
            } else if ("expired".equals(poll)) {
                refreshMijiaQr("二维码已过期");
            } else if ("error".equals(poll)) {
                // 网络抖动不终止轮询，继续重试；到时自动换新二维码
                if (mijiaQrStatusText != null) {
                    mijiaQrStatusText.setText("扫码轮询异常：" + e.getMijiaError() + "，自动重试中");
                }
            }
        }

        if (mjDeviceList == null) {
            return;
        }
        if (!force && currentPage != 8) {
            return;
        }
        renderMijiaDevices(devices, connected);
    }

    private void renderMijiaDevices(Messages.MiJiaDevices devices, boolean connected) {
        if (mjDeviceList == null) {
            return;
        }
        if (!connected) {
            renderMijiaPlaceholder("未连接电脑 · 连接后读取米家设备", true);
            return;
        }
        if (devices == null || !devices.valid) {
            renderMijiaPlaceholder("尚未读取设备 · 点「刷新设备」", true);
            return;
        }
        if (devices.items.isEmpty()) {
            String msg = devices.error != null && devices.error.length() > 0
                    ? devices.error
                    : "该米家账号下没有云端设备";
            renderMijiaPlaceholder(msg, true);
            return;
        }
        StringBuilder sig = new StringBuilder(devices.items.size() * 24);
        for (Messages.MiJiaDevice d : devices.items) {
            sig.append(d.did).append(':').append(d.online).append(':').append(d.hasPower).append(':')
                    .append(d.power).append(';');
        }
        int signature = sig.toString().hashCode();
        if (signature == mijiaRenderedSignature) {
            return;
        }
        mijiaRenderedSignature = signature;
        mjDeviceList.removeAllViews();
        float d = getResources().getDisplayMetrics().density;
        LayoutInflater inflater = LayoutInflater.from(this);
        for (final Messages.MiJiaDevice dev : devices.items) {
            View row = inflater.inflate(R.layout.item_mijia_device, mjDeviceList, false);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = (int) (3 * d);
            row.setLayoutParams(lp);
            TextView name = (TextView) row.findViewById(R.id.itemMjName);
            TextView sub = (TextView) row.findViewById(R.id.itemMjSub);
            TextView state = (TextView) row.findViewById(R.id.itemMjState);
            Switch sw = (Switch) row.findViewById(R.id.itemMjSwitch);
            name.setText(dev.name);
            String model = dev.model == null || dev.model.length() == 0 ? "未知型号" : dev.model;
            sub.setText(model + (dev.localip != null && dev.localip.length() > 0 ? " · " + dev.localip : ""));
            if (!dev.online) {
                state.setText("离线");
                state.setTextColor(getResources().getColor(R.color.pb_err));
            } else if (!dev.hasPower) {
                state.setText("状态未知");
                state.setTextColor(getResources().getColor(R.color.pb_muted));
            } else {
                state.setText(dev.power ? "开" : "关");
                state.setTextColor(getResources().getColor(dev.power ? R.color.pb_lime : R.color.pb_muted));
            }
            sw.setOnCheckedChangeListener(null);
            sw.setChecked(dev.online && dev.hasPower && dev.power);
            sw.setEnabled(dev.online);
            sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                    if (buttonView.isPressed()) {
                        setMijiaDevicePower(dev, isChecked);
                    }
                }
            });
            row.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showMijiaDeviceDetail(dev);
                    return true;
                }
            });
            mjDeviceList.addView(row);
        }
    }

    private void renderMijiaPlaceholder(String text, boolean resetSignature) {
        if (mjDeviceList == null) {
            return;
        }
        if (resetSignature) {
            int sig = text == null ? 0 : text.hashCode();
            if (sig == mijiaRenderedSignature) {
                return;
            }
            mijiaRenderedSignature = sig;
        }
        mjDeviceList.removeAllViews();
        TextView tv = new TextView(this);
        tv.setText(text == null ? "" : text);
        tv.setTextColor(getResources().getColor(R.color.pb_muted));
        tv.setTextSize(11);
        float d = getResources().getDisplayMetrics().density;
        tv.setPadding((int) (8 * d), (int) (10 * d), (int) (8 * d), (int) (10 * d));
        mjDeviceList.addView(tv);
    }

    /** 下发开关：只发命令，不回填本地状态（3 秒不回包时提示，最终以云端回读为准）。 */
    private void setMijiaDevicePower(final Messages.MiJiaDevice dev, boolean on) {
        BridgeEngine e = engine;
        if (e == null || !e.isConnected()) {
            toast("未连接电脑");
            mijiaRenderedSignature = 0;
            refreshMijiaPage(true);
            return;
        }
        if (dev.hasPower && dev.power == on) {
            return;
        }
        if (!e.setMijiaProp(dev.did, dev.siid, dev.piid, Boolean.valueOf(on))) {
            toast("请求发送失败，请检查连接");
            mijiaRenderedSignature = 0;
            refreshMijiaPage(true);
            return;
        }
        toast("已下发「" + dev.name + "」→ " + (on ? "开" : "关") + "，等待云端回读…");
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                // 3 秒后强制按云端回读值重绘；没回包时仍显示服务器值，绝不猜测
                mijiaRenderedSignature = 0;
                refreshMijiaPage(true);
            }
        }, 3000);
    }

    private void showMijiaDeviceDetail(Messages.MiJiaDevice dev) {
        StringBuilder sb = new StringBuilder();
        sb.append("名称：").append(dev.name).append('\n');
        sb.append("型号：").append(dev.model == null || dev.model.length() == 0 ? "未知" : dev.model).append('\n');
        sb.append("did：").append(dev.did).append('\n');
        sb.append("局域网 IP：").append(dev.localip == null || dev.localip.length() == 0 ? "云端未提供" : dev.localip).append('\n');
        sb.append("在线：").append(dev.online ? "是" : "否").append('\n');
        sb.append("开关属性：siid=").append(dev.siid).append(" piid=").append(dev.piid).append('\n');
        sb.append("最近回读：").append(dev.hasPower ? (dev.power ? "开" : "关") : "尚未读取");
        new AlertDialog.Builder(this)
                .setTitle("米家设备详情")
                .setMessage(sb.toString())
                .setPositiveButton("读取当前状态", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        BridgeEngine e = engine;
                        if (e != null && e.isConnected()) {
                            e.requestMijiaGet(dev.did, dev.siid, dev.piid);
                            toast("正在读取「" + dev.name + "」当前状态…");
                        }
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 弹全屏二维码弹窗并启动 2 秒轮询；弹窗已打开时原地替换二维码，不打断扫码。 */
    private void showMijiaQrDialog(byte[] png) {
        if (isFinishing()) {
            return;
        }
        Bitmap bmp = null;
        try {
            bmp = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.length);
        } catch (Throwable ignore) {
            bmp = null;
        }
        if (bmp == null) {
            toast("二维码图片解码失败，请重试");
            return;
        }
        if (mijiaQrDialog != null && mijiaQrDialog.isShowing() && mijiaQrImage != null) {
            mijiaQrImage.setImageBitmap(bmp);
            mijiaQrShownAt = System.currentTimeMillis();
            if (mijiaQrStatusText != null) {
                mijiaQrStatusText.setText("等待扫码…（米家 App → 我的 → 右上角扫一扫，过期自动更新）");
            }
            startMijiaPolling();
            return;
        }
        dismissMijiaQrDialog();

        float d = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding((int) (16 * d), (int) (16 * d), (int) (16 * d), (int) (8 * d));

        TextView title = new TextView(this);
        title.setText("用米家 App 扫码登录");
        title.setTextColor(getResources().getColor(R.color.pb_lime));
        title.setTextSize(14);
        title.setGravity(Gravity.CENTER);
        box.addView(title);

        ImageView iv = new ImageView(this);
        iv.setImageBitmap(bmp);
        iv.setAdjustViewBounds(true);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ivLp.topMargin = (int) (12 * d);
        iv.setLayoutParams(ivLp);
        mijiaQrImage = iv;
        box.addView(iv);

        mijiaQrStatusText = new TextView(this);
        mijiaQrStatusText.setText("等待扫码…（米家 App → 我的 → 右上角扫一扫，过期自动更新）");
        mijiaQrStatusText.setTextColor(getResources().getColor(R.color.pb_muted));
        mijiaQrStatusText.setTextSize(11);
        mijiaQrStatusText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = (int) (10 * d);
        mijiaQrStatusText.setLayoutParams(stLp);
        box.addView(mijiaQrStatusText);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setGravity(Gravity.CENTER);
        outer.addView(box);
        scroll.addView(outer);

        mijiaQrDialog = new AlertDialog.Builder(this)
                .setView(scroll)
                .setNegativeButton("取消", null)
                .create();
        mijiaQrDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                stopMijiaPolling();
                mijiaQrDialog = null;
                mijiaQrImage = null;
                mijiaQrStatusText = null;
                mijiaQrShownAt = 0;
                mijiaQrRefreshing = false;
            }
        });
        mijiaQrDialog.show();
        if (mijiaQrDialog.getWindow() != null) {
            mijiaQrDialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        mijiaQrShownAt = System.currentTimeMillis();
        startMijiaPolling();
    }

    private void dismissMijiaQrDialog() {
        try {
            if (mijiaQrDialog != null && mijiaQrDialog.isShowing()) {
                mijiaQrDialog.dismiss();
            }
        } catch (Throwable ignore) {
            // 弹窗已被系统回收
        }
        mijiaQrDialog = null;
        mijiaQrImage = null;
        mijiaQrStatusText = null;
        mijiaQrShownAt = 0;
        mijiaQrRefreshing = false;
    }

    /** 每 2 秒向电脑请求一次扫码结果；到时或电脑报 expired 时自动换新二维码。 */
    private void startMijiaPolling() {
        stopMijiaPolling();
        mijiaPollTask = new Runnable() {
            @Override
            public void run() {
                BridgeEngine e = engine;
                if (e == null || !e.isConnected() || mijiaQrDialog == null) {
                    mijiaPollTask = null;
                    return;
                }
                if (!mijiaWaitingQr) {
                    if (mijiaQrShownAt > 0
                            && System.currentTimeMillis() - mijiaQrShownAt >= MIJIA_QR_TTL_MS) {
                        refreshMijiaQr("二维码即将过期");
                    } else {
                        e.requestMijiaPoll();
                    }
                }
                handler.postDelayed(this, 2000);
            }
        };
        handler.postDelayed(mijiaPollTask, 2000);
    }

    /** 自动向电脑申请新二维码；成功回包时原地替换弹窗图片，失败则稍后重试。 */
    private void refreshMijiaQr(String reason) {
        BridgeEngine e = engine;
        if (e == null || !e.isConnected() || mijiaQrDialog == null || !mijiaQrDialog.isShowing()) {
            return;
        }
        if (mijiaWaitingQr || mijiaQrRefreshing
                || System.currentTimeMillis() - mijiaQrLastRequestAt < 5000L) {
            return;
        }
        mijiaQrRefreshing = true;
        mijiaWaitingQr = true;
        mijiaQrLastRequestAt = System.currentTimeMillis();
        if (mijiaQrStatusText != null) {
            mijiaQrStatusText.setText(reason + "，正在自动更新二维码…");
        }
        if (!e.requestMijiaLogin()) {
            mijiaWaitingQr = false;
            mijiaQrRefreshing = false;
            if (mijiaQrStatusText != null) {
                mijiaQrStatusText.setText("二维码更新失败，稍后自动重试");
            }
        }
    }

    private void stopMijiaPolling() {
        if (mijiaPollTask != null) {
            handler.removeCallbacks(mijiaPollTask);
            mijiaPollTask = null;
        }
    }

    // ---------------------------------------------------------------------
    // 刷新 UI
    // ---------------------------------------------------------------------

    private void refreshUi() {
        BridgeEngine e = engine;
        int state = e == null ? BridgeEngine.STATE_IDLE : e.getState();
        boolean connected = e != null && e.isConnected();
        boolean listening = state == BridgeEngine.STATE_LISTENING;

        // 顶栏状态胶囊
        String pill;
        int pillBg;
        int pillColor;
        if (connected) {
            pill = "● 已连接";
            pillBg = R.drawable.bg_pill_ok;
            pillColor = Color.parseColor("#7EE0A0");
        } else if (state == BridgeEngine.STATE_CONNECTING) {
            pill = "● 连接中";
            pillBg = R.drawable.bg_pill_warn;
            pillColor = Color.parseColor("#F5C451");
        } else if (listening) {
            pill = "● 监听中";
            pillBg = R.drawable.bg_pill_info;
            pillColor = Color.parseColor("#C9F36A");
        } else if (state == BridgeEngine.STATE_RECONNECT_WAIT) {
            pill = "● 重连中";
            pillBg = R.drawable.bg_pill_warn;
            pillColor = Color.parseColor("#F5C451");
        } else {
            pill = "● 未连接";
            pillBg = R.drawable.bg_pill_idle;
            pillColor = Color.parseColor("#98A69A");
        }
        if (!Texts.eq(tvTopStatus.getText(), pill)) {
            tvTopStatus.setText(pill);
        }
        tvTopStatus.setBackgroundResource(pillBg);
        tvTopStatus.setTextColor(pillColor);

        // 时钟 / 问候语
        Date nowDate = new Date();
        tvClockMini.setText(clockFmt.format(nowDate));
        tvHeaderDateTime.setText(headerDateTimeFmt.format(nowDate));
        int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        String greet = hour < 5 ? "凌晨好" : (hour < 9 ? "早上好" : (hour < 12 ? "上午好" : (hour < 14 ? "中午好" : (hour < 18 ? "下午好" : "晚上好"))));
        tvGreeting.setText(greet + " · 点星科技");

        long elapsedNow = android.os.SystemClock.elapsedRealtime();
        Messages.PcStats pc = e != null ? e.getPcStats() : null;
        boolean pcFresh = connected && pc != null && pc.valid && (elapsedNow - pc.updatedAtMs) <= 3500;
        Messages.MediaState ms = e != null ? e.getMediaState() : null;
        boolean speakerOn = connected && e.isSpeakerOn();
        boolean msFresh = ms != null && ms.valid && (elapsedNow - ms.updatedAtMs) <= 2500;

        refreshHome(e, connected, mode(e), pcFresh, pc, msFresh, ms, speakerOn);
        refreshMonitor(e, connected, pcFresh, pc, msFresh, ms);
        refreshCameraPage(e, connected);
        refreshSettings();
        refreshModuleTiles(connected, msFresh, ms, speakerOn);
        refreshLinks(e, connected, pcFresh, pc, msFresh, ms);
        // 米家页：状态文字 / 二维码到货处理 / 设备列表（签名不变时跳过重建）
        refreshMijiaPage(false);

        // 会话信息（连接卡片）
        tvSession.setText(buildSessionText(e, state, connected, mode(e)));

        // 监听模式提示（带真实本机 IP）
        if (e != null) {
            String ip = e.getLocalIp();
            int port = prefs.getPort();
            tvListenHint.setText("监听模式：本机 " + ip + ":" + port + " 等待电脑连接。\n"
                    + (prefs.getPin().length() > 0 ? "已设置 PIN，拨号方必须匹配" : "未设置 PIN（任何局域网设备可连接，建议在设置中配置 PIN）")
                    + "\n电脑端可执行 adb forward tcp:" + port + " tcp:" + port + " 后连接 127.0.0.1:" + port + "，或使用“手动 IP 配对”。");
        }

        // 日志计数
        synchronized (logLock) {
            tvLogCount.setText(logRing.size() + " 条");
        }
    }

    private int mode(BridgeEngine e) {
        return e != null ? e.getMode() : prefs.getMode();
    }

    private void refreshHome(BridgeEngine e, boolean connected, int mode, boolean pcFresh, Messages.PcStats pc,
                             boolean msFresh, Messages.MediaState ms, boolean speakerOn) {
        if (pcFresh) {
            if (pc.updatedAtMs != lastPcStatsAt) {
                lastPcStatsAt = pc.updatedAtMs;
                cpuHistory.addLast((float) pc.cpuPercent);
                while (cpuHistory.size() > 60) {
                    cpuHistory.pollFirst();
                }
                gpuHistory.addLast((float) pc.gpuPercent);
                while (gpuHistory.size() > 60) {
                    gpuHistory.pollFirst();
                }
            }
            tvPcCpu.setText(Math.round(pc.cpuPercent) + "%");
            boolean fromTaskManager = pc.statsSource != null && pc.statsSource.startsWith("任务管理器");
            tvPcCpuHint.setText(fromTaskManager ? "任务管理器同源" : "实时采样");
            if (pc.memTotalMb > 0) {
                tvPcMem.setText(String.format(Locale.US, "%.1f / %.1f GB", pc.memUsedMb / 1024.0, pc.memTotalMb / 1024.0));
            } else {
                tvPcMem.setText("—");
            }
            tvPcGpu.setText(Math.round(pc.gpuPercent) + "%");
            tvPcGpuHint.setText(fromTaskManager ? "任务管理器同源" : "实时采样");
            tvPcUptime.setText(formatUptimeSec(pc.uptimeSec));
            stylePill(tvPcLiveBadge, "● 实时", R.drawable.bg_pill_ok, Color.parseColor("#7EE0A0"));
            if (cpuHistory.size() >= 2) {
                float[] vals = new float[cpuHistory.size()];
                int i = 0;
                for (Float f : cpuHistory) {
                    vals[i++] = f;
                }
                sparkCpu.setData(vals);
                sparkCpuBig.setData(vals);
            }
            if (gpuHistory.size() >= 2) {
                float[] gvals = new float[gpuHistory.size()];
                int i = 0;
                for (Float f : gpuHistory) {
                    gvals[i++] = f;
                }
                sparkGpu.setData(gvals);
            }
        } else {
            tvPcCpu.setText("—%");
            tvPcCpuHint.setText("连接电脑后实时采样");
            tvPcMem.setText("—");
            tvPcGpu.setText("—%");
            tvPcGpuHint.setText("连接电脑后显示");
            tvPcUptime.setText("—");
            stylePill(tvPcLiveBadge, "无数据", R.drawable.bg_pill_idle, Color.parseColor("#98A69A"));
            if (cpuHistory.isEmpty()) {
                sparkCpu.setData(null);
                sparkCpuBig.setData(null);
            }
            if (gpuHistory.isEmpty()) {
                sparkGpu.setData(null);
            }
        }
        if (!connected) {
            cpuHistory.clear();
            gpuHistory.clear();
            lastPcStatsAt = -1;
        }
        // 在线链路不依赖 PC 统计包，每次刷新同步，避免蓝牙/Wi-Fi 中断后显示滞后
        tvPcMode.setText(connected ? activeLinksLabel(e, mode) : "—");

        // 配置标签只切面板，与链路组合/连接方式解耦；样式仅在选中状态变化时重设，消除刷新跳动
        if (mode != lastModeSeen) {
            lastModeSeen = mode;
        }
        applyHomeTab(btnModeWifi, homePanel == 0, 0);
        applyHomeTab(btnModeUsb, homePanel == 1, 1);
        applyHomeTab(btnModeBt, homePanel == 2, 2);
        applyHomeTab(btnModeListen, mode == BridgeEngine.MODE_LISTEN, 3);
        boxWifi.setVisibility(homePanel == 0 ? View.VISIBLE : View.GONE);
        boxUsb.setVisibility(homePanel == 1 ? View.VISIBLE : View.GONE);
        if (boxBt != null) boxBt.setVisibility(homePanel == 2 ? View.VISIBLE : View.GONE);
        boxListen.setVisibility(homePanel == 3 ? View.VISIBLE : View.GONE);

        boolean listening = e != null && e.getState() == BridgeEngine.STATE_LISTENING;
        // 常驻三路链路状态带：在线/连接中/未连接/未启用一目了然，点击卡片即单选并连接该链路
        updateHomeLinkStrip(e, connected || listening);

        boolean btEnabled = enabledLinks.contains(ChannelScheduler.LINK_BT);
        boolean btActive = isLinkActive(e, ChannelScheduler.LINK_BT);
        if (tvBtStatus != null) {
            String btStatus = btActive ? "● 蓝牙链路在线（BT 4.2+ / SPP RFCOMM）"
                    : (btEnabled ? "◌ 蓝牙已选中，点「连接」建立（BT 4.2+ / SPP）"
                        : "蓝牙 4.2+ / SPP RFCOMM · 点击上方「蓝牙」卡片连接");
            if (!Texts.eq(tvBtStatus.getText(), btStatus)) tvBtStatus.setText(btStatus);
            int color = btActive ? R.color.pb_ok : (btEnabled ? R.color.pb_lime : R.color.pb_muted);
            tvBtStatus.setTextColor(getResources().getColor(color));
        }
        if (tvBtHint != null && e != null) {
            String mac = e.getBtDeviceAddress();
            if (mac == null || mac.length() == 0) mac = prefs.getBtDeviceAddress();
            String macText = (mac == null || mac.length() == 0) ? "未选择设备" : mac;
            String err = e.getLastBluetoothError();
            String txt;
            if (btActive) {
                String cipher = e.getLastBluetoothCipherLabel();
                txt = "当前蓝牙设备：" + macText + "\n蓝牙链路在线"
                        + (cipher != null && cipher.length() > 0 ? "（" + cipher + "）" : "") + "。";
            } else if (err != null && err.length() > 0) {
                txt = "当前蓝牙设备：" + macText + "\n连接失败：" + err
                        + "\n请确认双端为 1.2.38、电脑蓝牙已开启，且手机与电脑已系统配对。";
            } else {
                txt = "当前蓝牙设备：" + macText
                        + "\n先在手机系统蓝牙中配对电脑，再点「选择已配对的电脑蓝牙」；"
                        + "需要多链路并行可在「总览 → 连接电脑」的链路卡片中点选组合。";
            }
            if (!txt.equals(tvBtHint.getText().toString())) tvBtHint.setText(txt);
        }

        int btnKey = connected ? 1 : (listening ? 2 : (mode == BridgeEngine.MODE_LISTEN ? 3 : 0));
        if (btnConnect.getTag(R.id.btnConnect) instanceof Integer
                && ((Integer) btnConnect.getTag(R.id.btnConnect)).intValue() == btnKey) {
            // 状态未变，不重复设置背景
        } else {
            btnConnect.setTag(R.id.btnConnect, Integer.valueOf(btnKey));
            if (connected || listening) {
                btnConnect.setBackgroundResource(R.drawable.bg_btn_danger);
                btnConnect.setTextColor(Color.parseColor("#FF9C94"));
            } else {
                btnConnect.setBackgroundResource(R.drawable.bg_btn_primary);
                btnConnect.setTextColor(Color.parseColor("#10160D"));
            }
        }
        String btnLabel = connected ? "断开连接"
                : (listening ? "停止监听"
                    : (mode == BridgeEngine.MODE_LISTEN ? "开始监听" : "连接（" + enabledLinksLabel() + "）"));
        if (!Texts.eq(btnConnect.getText(), btnLabel)) btnConnect.setText(btnLabel);
        btnConnect.setAlpha(e != null && e.isBusy() && !connected && !listening ? 0.55f : 1f);

        refreshPeers(e);
    }

    private void refreshMonitor(BridgeEngine e, boolean connected, boolean pcFresh, Messages.PcStats pc,
                                boolean msFresh, Messages.MediaState ms) {
        if (pcFresh) {
            tvTrendCpu.setText(String.format(Locale.US, "%.1f%%", pc.cpuPercent));
            tvMonCpu.setText(String.format(Locale.US, "%.1f%%", pc.cpuPercent));
            tvMonFreq.setText(pc.cpuFreqMhz > 0 ? String.format(Locale.US, "%.2f GHz", pc.cpuFreqMhz / 1000.0) : "—");
            tvMonCores.setText(pc.cpuLogical > 0 ? pc.cpuLogical + " 线程" : "—");
            tvMonUptime.setText(formatUptimeSec(pc.uptimeSec));
            tvMonGpu.setText(String.format(Locale.US, "%.0f%%", pc.gpuPercent));
            tvMonDiskActive.setText(String.format(Locale.US, "%.0f%%", pc.diskActivePercent));
            if (pc.memTotalMb > 0) {
                double usedGb = pc.memUsedMb / 1024.0;
                double totalGb = pc.memTotalMb / 1024.0;
                tvMonMemUsed.setText(String.format(Locale.US, "%.1f GB", usedGb));
                tvMonMemFree.setText(String.format(Locale.US, "%.1f GB", Math.max(0, totalGb - usedGb)));
                tvMonMemTotal.setText(String.format(Locale.US, "%.1f GB", totalGb));
            } else {
                tvMonMemUsed.setText("—");
                tvMonMemFree.setText("—");
                tvMonMemTotal.setText("—");
            }
            tvMonNetDown.setText(fmtNet(pc.netDownKbps));
            tvMonNetUp.setText(fmtNet(pc.netUpKbps));
            tvMonDiskFree.setText(pc.diskTotalGb > 0 ? String.format(Locale.US, "%.1f GB", pc.diskFreeGb) : "—");
            tvMonDiskTotal.setText(pc.diskTotalGb > 0 ? String.format(Locale.US, "%.1f GB", pc.diskTotalGb) : "—");
            String os = pc.osCaption == null ? "" : pc.osCaption;
            if (os.startsWith("Microsoft ")) {
                os = os.substring("Microsoft ".length());
            }
            tvMonSysInfo.setText("主机名：" + (pc.pcName != null && pc.pcName.length() > 0 ? pc.pcName : "—")
                    + "\n系统：" + (os.length() > 0 ? os : "—")
                    + "\n连接方式：" + (connected && e != null ? activeLinksLabel(e, e.getMode()) : "—")
                    + " · RTT " + (connected && e != null ? String.format(Locale.US, "%.1f ms", e.getRttMs()) : "—"));
        } else {
            tvTrendCpu.setText("—%");
            tvMonCpu.setText("—");
            tvMonFreq.setText("—");
            tvMonCores.setText("—");
            tvMonUptime.setText("—");
            tvMonGpu.setText("—");
            tvMonDiskActive.setText("—");
            tvMonMemUsed.setText("—");
            tvMonMemFree.setText("—");
            tvMonMemTotal.setText("—");
            tvMonNetDown.setText("—");
            tvMonNetUp.setText("—");
            tvMonDiskFree.setText("—");
            tvMonDiskTotal.setText("—");
            tvMonSysInfo.setText("连接电脑后显示主机名、系统版本与连接质量");
        }

        BridgeConnectionStats stats = new BridgeConnectionStats(e, connected);
        tvMonRtt.setText(connected && e != null ? String.format(Locale.US, "%.1f ms", e.getRttMs()) : "—");
        tvMonVideoKbps.setText(connected ? kbps(stats.videoKbps) : "—");
        tvMonAudioKbps.setText(connected ? kbps(stats.audioKbps) : "—");
        tvMonFps.setText(connected ? String.format(Locale.US, "%.1f fps", stats.fps) : "—");
        tvMonDropVideo.setText(connected ? String.valueOf(stats.captureDrops + stats.droppedVideo) : "—");
        tvMonDropAudio.setText(connected ? String.valueOf(stats.droppedAudio) : "—");
    }

    private void refreshCameraPage(BridgeEngine e, boolean connected) {
        Messages.VideoConfig vc = connected && e.isVideoOn() ? e.getVideoActual() : null;
        if (vc != null) {
            tvChipRes.setText(vc.width + "×" + vc.height);
            tvChipFps.setText(vc.fps + " fps");
            tvChipEngine.setText(e.getCameraEngineName());
        } else {
            tvChipRes.setText("--");
            tvChipFps.setText("--");
            tvChipEngine.setText("--");
        }
        tvPreviewHint.setVisibility(connected && e.isVideoOn() ? View.GONE : View.VISIBLE);
        tvPreviewHint.setText(connected ? "摄像头未开启（在右侧开启“摄像头”开关）" : "摄像头未开启（连接电脑后开启）");
        btnTorch.setText(e != null && e.isTorchOn() ? "闪光灯：开" : "闪光灯：关");
        btnSwitchCam.setAlpha(connected ? 1f : 0.5f);
        btnTorch.setAlpha(connected ? 1f : 0.5f);

        syncGuard = true;
        swVideo.setChecked(connected && e.isVideoOn());
        swMic.setChecked(connected && e.isMicOn());
        swSpeaker.setChecked(connected && e.isSpeakerOn());
        syncGuard = false;
        swVideo.setEnabled(connected);
        swMic.setEnabled(connected);
        swSpeaker.setEnabled(connected);
        swVideo.setAlpha(connected ? 1f : 0.5f);
        swMic.setAlpha(connected ? 1f : 0.5f);
        swSpeaker.setAlpha(connected ? 1f : 0.5f);

        BridgeConnectionStats stats = new BridgeConnectionStats(e, connected);
        tvVideoState.setText(!connected ? "未连接" : (!e.isVideoOn() ? "未开启" : (vc != null
                ? vc.width + "×" + vc.height + " · " + vc.fps + "fps · " + kbps(stats.fps > 0 ? stats.videoKbps : 0)
                : "启动中…")));
        Messages.AudioConfig ma = connected && e.isMicOn() ? e.getMicActual() : null;
        tvMicState.setText(!connected ? "未连接" : (!e.isMicOn() ? "未开启" : (ma != null
                ? (ma.sampleRate / 1000) + "kHz · 单声道 · " + kbps(stats.audioKbps)
                : "启动中…")));
        Messages.AudioConfig sa = connected && e.isSpeakerOn() ? e.getSpeakerActual() : null;
        tvSpeakerState.setText(!connected ? "未连接" : (!e.isSpeakerOn() ? "未开启" : (sa != null
                ? (sa.sampleRate / 1000) + "kHz · " + (sa.channels == 1 ? "单声道" : "立体声") + " · 接收 " + e.getSpeakerReceivedBlocks() + " 块"
                : "启动中…")));
        tvCameraState.setText(connected
                ? (e.isVideoOn() ? "已连接 · 正在传输" : "已连接 · 摄像头未开启")
                : "未连接");
        tvCameraState.setTextColor(Color.parseColor(connected && e.isVideoOn() ? "#7EE0A0" : "#98A69A"));

        // 预览页底部音频电平表：麦克风=电脑端收到的手机麦克风 RMS；扬声器=电脑回环输出 RMS（都是 dBFS）
        Messages.MediaState mstate = e != null ? e.getMediaState() : null;
        boolean meterFresh = mstate != null && mstate.valid
                && (SystemClock.elapsedRealtime() - mstate.updatedAtMs) <= 2500;
        updateAudioMeter(pbMicLevel, tvMicDb, connected && e != null && e.isMicOn() && meterFresh,
                meterFresh ? mstate.micLevel : 0);
        updateAudioMeter(pbSpkLevel, tvSpkDb, connected && e != null && e.isSpeakerOn() && meterFresh,
                meterFresh ? mstate.level : 0);
    }

    /** 应用「界面模块」设置：卡片/导航显隐 + 总览左列顺序（偏好持久化，重进 App 保持）。 */
    private void applyModulePrefs() {
        if (prefs == null) {
            return;
        }
        syncGuard = true;
        if (swModCpu != null) {
            swModCpu.setChecked(prefs.isModuleVisible("cpu"));
        }
        if (swModGpu != null) {
            swModGpu.setChecked(prefs.isModuleVisible("gpu"));
        }
        if (swModTools != null) {
            swModTools.setChecked(prefs.isModuleVisible("tools"));
        }
        if (swModProc != null) {
            swModProc.setChecked(prefs.isModuleVisible("proc"));
        }
        if (swModLinks != null) {
            swModLinks.setChecked(prefs.isModuleVisible("links"));
        }
        syncGuard = false;

        setVisibleIfFound(R.id.cardCpu, prefs.isModuleVisible("cpu"));
        setVisibleIfFound(R.id.cardGpu, prefs.isModuleVisible("gpu"));
        setVisibleIfFound(R.id.boxTools, prefs.isModuleVisible("tools"));
        setVisibleIfFound(R.id.navProc, prefs.isModuleVisible("proc"));
        setVisibleIfFound(R.id.navLinks, prefs.isModuleVisible("links"));

        // 总览左列顺序：CPU / GPU 谁在上，小工具卡固定在末尾
        LinearLayout left = (LinearLayout) findViewById(R.id.homeLeftCol);
        View cardCpu = findViewById(R.id.cardCpu);
        View cardGpu = findViewById(R.id.cardGpu);
        View boxTools = findViewById(R.id.boxTools);
        if (left != null && cardCpu != null && cardGpu != null && boxTools != null) {
            boolean cpuFirst = prefs.isCpuCardFirst();
            View first = cpuFirst ? cardCpu : cardGpu;
            View second = cpuFirst ? cardGpu : cardCpu;
            left.removeAllViews();
            setTopMarginDp(first, 0);
            setTopMarginDp(second, 4);
            left.addView(first);
            left.addView(second);
            left.addView(boxTools);
        }

        if (optCpuFirst != null) {
            styleOption(optCpuFirst, prefs.isCpuCardFirst());
        }
        if (optGpuFirst != null) {
            styleOption(optGpuFirst, !prefs.isCpuCardFirst());
        }
        updateClipHistoryBadge();
    }

    private void setVisibleIfFound(int id, boolean visible) {
        View v = findViewById(id);
        if (v != null) {
            v.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
    }

    private void setTopMarginDp(View v, int value) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ((ViewGroup.MarginLayoutParams) lp).topMargin =
                    (int) (value * getResources().getDisplayMetrics().density + 0.5f);
            v.setLayoutParams(lp);
        }
    }

    /** 剪贴板历史条数（真实拉取结果，未拉取过为 0）。 */
    private void updateClipHistoryBadge() {
        if (tvClipCount == null) {
            return;
        }
        int n = 0;
        if (engine != null) {
            Messages.ClipboardHistory h = engine.getClipboardHistory();
            n = h == null ? 0 : h.items.size();
        }
        tvClipCount.setText(n + " 条");
    }

    /** 向电脑拉取最近 20 条剪贴板历史，回传后弹窗点选。 */
    private void requestClipboardHistory() {
        if (engine == null || !engine.isConnected()) {
            toast("请先连接电脑");
            return;
        }
        clipHistoryPending = true;
        clipHistoryRequestAtMs = System.currentTimeMillis();
        if (!engine.requestClipboardHistory()) {
            clipHistoryPending = false;
            toast("请求发送失败，请检查连接");
            return;
        }
        toast("正在拉取电脑剪贴板历史…");
    }

    /** 拉取结果到达时弹出历史列表（点选条目 → 写入手机剪贴板并同步电脑）。 */
    private void showClipboardHistoryDialogIfNeeded() {
        if (!clipHistoryPending || engine == null) {
            return;
        }
        Messages.ClipboardHistory h = engine.getClipboardHistory();
        if (h == null || h.updatedAtMs < clipHistoryRequestAtMs) {
            // 本条 onEngineChanged 来自其它遥测（pc_stats 每秒刷新），历史响应还没到
            return;
        }
        if (h.items.size() == 0) {
            clipHistoryPending = false;
            toast("电脑剪贴板历史为空");
            return;
        }
        clipHistoryPending = false;
        final List<Messages.ClipboardHistory.Entry> items =
                new ArrayList<Messages.ClipboardHistory.Entry>(h.items);
        String[] labels = new String[items.size()];
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
        for (int i = 0; i < items.size(); i++) {
            Messages.ClipboardHistory.Entry e = items.get(i);
            String when = e.ts > 0 ? fmt.format(new Date(e.ts)) : "";
            String src = "phone".equals(e.source) ? "手机" : "电脑";
            String one = e.text.replace('\n', ' ').replace('\r', ' ');
            if (one.length() > 42) {
                one = one.substring(0, 42) + "…";
            }
            labels[i] = (when.length() > 0 ? when + " · " : "") + src + " · " + one;
        }
        new AlertDialog.Builder(this)
                .setTitle("剪贴板历史（" + items.size() + " 条）")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        Messages.ClipboardHistory.Entry e = items.get(which);
                        writePhoneClipboard(e.text);
                        if (engine != null) {
                            engine.sendClipboard(e.text);
                        }
                        toast("已回填到手机剪贴板并同步电脑");
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 写入手机系统剪贴板（带防回环，不受「剪贴板同步」开关限制）。 */
    private void writePhoneClipboard(String text) {
        if (text == null || text.length() == 0) {
            return;
        }
        lastSyncedClipboard = text;
        clipboardApplyGuard = true;
        try {
            if (clipboardManager == null) {
                clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            }
            if (clipboardManager != null) {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("PhoneBridge", text));
            }
        } catch (Throwable t) {
            Log.w(TAG, "写入手机剪贴板失败: " + t.getMessage());
        } finally {
            clipboardApplyGuard = false;
        }
    }

    private void refreshSettings() {
        int w = prefs.getVideoWidth();
        int fps = prefs.getVideoFps();
        styleOption(opt480, w <= 640);
        styleOption(opt720, w > 640 && w <= 1280);
        styleOption(opt1080, w > 1280 && w <= 1920);
        styleOption(opt1440, w > 1920);
        styleOption(optFps15, fps == 15);
        styleOption(optFps24, fps == 24);
        styleOption(optFps30, fps == 30 || fps == 25);
        styleOption(optFps60, fps >= 50);
        refreshVideoQualityHint(w, fps);
        int eng = prefs.getEnginePref();
        styleOption(optEngAuto, eng == 0);
        styleOption(optEngCam1, eng == 1);
        styleOption(optEngCam2, eng == 2);
        int rate = prefs.getMicRate();
        styleOption(optRate16, rate == 16000);
        styleOption(optRate44, rate == 44100);
        styleOption(optRate48, rate == 48000);

        float vol = prefs.getSpeakerVolume();
        if (!seekSpkGuard) {
            seekSpkGuard = true;
            sbSpeakerVolume.setProgress(Math.round(vol * 100f));
            seekSpkGuard = false;
        }
        tvSpeakerVolumeVal.setText(Math.round(vol * 100f) + "%");

        syncGuard = true;
        swAutoReconnect.setChecked(prefs.isAutoReconnect());
        syncGuard = false;
    }

    /**
     * 画质档位提示：2K（2560×1440）与 60fps 为高负载档，
     * 2K 60fps 明确标注不稳定，并说明相机不支持时会自动回退到最近可用分辨率/帧率（不伪造配置）。
     */
    private void refreshVideoQualityHint(int w, int fps) {
        if (tvVideoQualityHint == null) {
            return;
        }
        boolean is2k = w > 1920;
        boolean highFps = fps >= 50;
        String text;
        if (is2k && highFps) {
            text = "当前 2K（2560×1440）· " + fps + "fps：不稳定档位，多数机型会发热、掉帧或直接回退；"
                    + "建议 1080p 60fps 或 2K 30fps。实际生效值以预览页芯片显示为准。";
        } else if (is2k) {
            text = "当前 2K（2560×1440）· " + fps + "fps：实验档位，需相机支持 2560×1440；"
                    + "不支持时自动回退到最近可用分辨率。2K 60fps 不稳定，建议保持 30fps。";
        } else if (highFps) {
            text = "当前 " + w + "p · " + fps + "fps：需要相机支持 60fps 预览，"
                    + "否则自动回退到最近帧率。最高支持 2K · 60fps，其中 2K 60fps 不稳定。";
        } else {
            text = "最高支持 2K（2560×1440）· 60fps；2K 60fps 为不稳定档位，推荐 1080p 30/60fps。";
        }
        tvVideoQualityHint.setText(text);
        int color;
        if (is2k && highFps) {
            color = 0xFFFFB347;
        } else if (is2k || highFps) {
            color = 0xFFFFD98A;
        } else {
            color = getResources().getColor(R.color.pb_muted);
        }
        tvVideoQualityHint.setTextColor(color);
    }

    private void refreshModuleTiles(boolean connected, boolean msFresh, Messages.MediaState ms, boolean speakerOn) {
        if (connected && speakerOn && msFresh && ms.playing) {
            tvPlayerMini.setText("正在播放");
            tvPlayerMini.setTextColor(Color.parseColor("#C9F36A"));
        } else if (connected && speakerOn && msFresh) {
            tvPlayerMini.setText("未在播放");
            tvPlayerMini.setTextColor(Color.parseColor("#98A69A"));
        } else if (connected) {
            tvPlayerMini.setText("未开启回传");
            tvPlayerMini.setTextColor(Color.parseColor("#F5C451"));
        } else {
            tvPlayerMini.setText("未连接");
            tvPlayerMini.setTextColor(Color.parseColor("#98A69A"));
        }
    }

    private void refreshLinks(BridgeEngine e, boolean connected, boolean pcFresh, Messages.PcStats pc,
                              boolean msFresh, Messages.MediaState ms) {
        if (e == null) return;
        ChannelScheduler sched = e.getLinkScheduler();
        List<ChannelScheduler.LinkSnapshot> local = sched.linkSnapshots();
        JSONObject remote = e.getLinkStatus();
        org.json.JSONArray remoteLinks = remote == null ? null : remote.optJSONArray("links");
        float density = getResources().getDisplayMetrics().density;

        int online = 0;
        boolean[] activeFlags = new boolean[3];
        String[] laneNames = { "Wi-Fi", "USB", "蓝牙" };

        // 第一遍：判定各链路是否真实在线
        for (int c = 0; c < 3; c++) {
            String link = ChannelScheduler.ALL_LINKS[c];
            ChannelScheduler.LinkSnapshot ls = findSnap(local, link);
            JSONObject rs = findRemote(remoteLinks, link);
            activeFlags[c] = (ls != null && ls.active) || (rs != null && rs.optBoolean("active"));
            if (activeFlags[c]) online++;
        }

        for (int c = 0; c < 3; c++) {
            String link = ChannelScheduler.ALL_LINKS[c];
            if (linkLaneCards[c] == null) {
                TextView row = new TextView(this);
                row.setTextSize(9.5f);
                row.setSingleLine(true);
                row.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackgroundResource(R.drawable.bg_tile);
                row.setPadding((int) (8 * density), (int) (5 * density), (int) (8 * density), (int) (5 * density));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
                if (c > 0) lp.topMargin = (int) (3 * density);
                row.setLayoutParams(lp);
                linkLaneContainer.addView(row);
                linkLaneCards[c] = row;
            }

            ChannelScheduler.LinkSnapshot ls = findSnap(local, link);
            JSONObject rs = findRemote(remoteLinks, link);
            boolean enabled = enabledLinks.contains(link);
            boolean schedulerActive = ls != null && ls.active;
            int connState = e.getLinkConnectionState(link);
            double tx = ls != null ? ls.txKbps : 0;
            double rtt = ls != null ? ls.rttMs : 0;
            long drop = ls != null ? ls.droppedVideo : 0;
            int lanes = Math.max(1, sched.activeLinkCount());
            drop += (e.getSessionDroppedVideo() + e.getVideoCaptureDrops()) / lanes;
            if (rs != null) {
                // 远端只作补充（本地缺失时采用），避免本地+远端速率重复累加
                if (ls == null) tx = rs.optDouble("txKbps", 0);
                rtt = rs.optDouble("rttMs", rtt);
                drop += rs.optLong("droppedVideo", 0);
            }
            boolean otherLinkActive = false;
            for (int k = 0; k < 3; k++) {
                if (k != c && activeFlags[k]) { otherLinkActive = true; break; }
            }

            LinkStatusPresenter.Model m = LinkStatusPresenter.build(
                    enabled, e.getState(), connState, schedulerActive,
                    tx, rtt, drop, otherLinkActive);

            int toneColor;
            int bgRes;
            switch (m.tone) {
                case LinkStatusPresenter.TONE_ONLINE:
                    toneColor = 0xFFC9F36A; bgRes = R.drawable.bg_channel_on; break;
                case LinkStatusPresenter.TONE_BUSY:
                    toneColor = 0xFFF5C451; bgRes = R.drawable.bg_lane_connecting; break;
                case LinkStatusPresenter.TONE_DISABLED:
                    toneColor = 0xFF6F7D71; bgRes = R.drawable.bg_tile; break;
                default:
                    toneColor = 0xFF98A69A; bgRes = R.drawable.bg_tile; break;
            }
            TextView row = linkLaneCards[c];
            String line = laneNames[c] + "  " + m.dotText + " " + m.statusText
                    + "   " + m.rateLabel + " " + m.rateText
                    + "   " + m.metaText;
            if (!Texts.eq(row.getText(), line)) row.setText(line);
            row.setTextColor(m.tone == LinkStatusPresenter.TONE_ONLINE ? 0xFFEDF3E9 : toneColor);
            row.setBackgroundResource(bgRes);
        }
        // 摘要：当前主链路（USB > Wi-Fi > 蓝牙）、已启用链路数、视频实际承载链路
        int primary = -1;
        int[] rank = { 1, 0, 2 };
        for (int i = 0; i < rank.length && primary < 0; i++) {
            if (activeFlags[rank[i]]) primary = rank[i];
        }
        if (tvPrimaryLink != null) {
            tvPrimaryLink.setText(primary >= 0 ? laneNames[primary] : "—");
        }
        if (tvEnabledLinks != null) {
            tvEnabledLinks.setText(enabledLinks.size() + "/3");
        }
        String videoLane = "—";
        double bestTx = -1;
        for (int c = 0; c < 3; c++) {
            if (!activeFlags[c] || !routeMatrix[0][c]) continue;
            ChannelScheduler.LinkSnapshot ls = findSnap(local, ChannelScheduler.ALL_LINKS[c]);
            double tx = ls != null ? ls.txKbps : 0;
            if (tx > bestTx) {
                bestTx = tx;
                videoLane = laneNames[c];
            }
        }
        if (tvVideoLane != null) {
            tvVideoLane.setText(videoLane);
        }
        tvLaneSummary.setText(connected
                ? ("在线 " + online + " · 已启用 " + enabledLinks.size())
                : "未连接 · 矩阵不可用");
        tvLinksHint.setText(connected
                ? ("在线 " + online + "/3 · " + (sched.isAudioPriority() ? "音频优先" : "均衡模式"))
                : "未连接");
        tvLinksHint.setTextColor(getResources().getColor(connected ? R.color.pb_ok : R.color.pb_muted));
        tvLinksHint.setBackgroundResource(connected ? R.drawable.bg_pill_ok : R.drawable.bg_pill_idle);

        updateRouteButtons();
        updateChannelCards();
    }

    private static ChannelScheduler.LinkSnapshot findSnap(List<ChannelScheduler.LinkSnapshot> local, String link) {
        if (local == null) return null;
        for (ChannelScheduler.LinkSnapshot s : local) {
            if (link != null && link.equals(s.link)) return s;
        }
        return null;
    }

    private static JSONObject findRemote(org.json.JSONArray remoteLinks, String link) {
        if (remoteLinks == null || link == null) return null;
        for (int i = 0; i < remoteLinks.length(); i++) {
            JSONObject o = remoteLinks.optJSONObject(i);
            if (o != null && link.equals(o.optString("link"))) return o;
        }
        return null;
    }

    // ---------------------------------------------------------------------
    // 关于 / 在线更新
    // ---------------------------------------------------------------------

    private String currentVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "1.2.38";
        }
    }

    private int currentVersionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception e) {
            return 4;
        }
    }

    private void showAboutDialog() {
        if (aboutDialog != null && aboutDialog.isShowing()) return;
        View root = getLayoutInflater().inflate(R.layout.dialog_about, null);
        tvAboutVersionBadge = (TextView) root.findViewById(R.id.tvAboutVersionBadge);
        tvAboutVersion = (TextView) root.findViewById(R.id.tvAboutVersion);
        tvUpdateStatus = (TextView) root.findViewById(R.id.tvUpdateStatus);
        tvUpdateDetail = (TextView) root.findViewById(R.id.tvUpdateDetail);
        progressUpdateBox = (LinearLayout) root.findViewById(R.id.progressUpdateBox);
        pbDownload = (ProgressBar) root.findViewById(R.id.pbDownload);
        tvDownloadPct = (TextView) root.findViewById(R.id.tvDownloadPct);
        btnCheckUpdate = (TextView) root.findViewById(R.id.btnCheckUpdate);
        btnDownloadUpdate = (TextView) root.findViewById(R.id.btnDownloadUpdate);
        btnOpenReleasePage = (TextView) root.findViewById(R.id.btnOpenReleasePage);
        btnViewNotes = (TextView) root.findViewById(R.id.btnViewNotes);
        TextView btnAboutClose = (TextView) root.findViewById(R.id.btnAboutClose);
        TextView tvAboutEmail = (TextView) root.findViewById(R.id.tvAboutEmail);
        TextView tvAboutRepo = (TextView) root.findViewById(R.id.tvAboutRepo);

        String verName = currentVersionName();
        tvAboutVersionBadge.setText("v" + verName);
        tvAboutVersion.setText("当前版本：v" + verName + " (" + currentVersionCode() + ")");

        btnAboutClose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (aboutDialog != null) aboutDialog.dismiss();
            }
        });
        btnCheckUpdate.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { runUpdateCheck(true); }
        });
        btnDownloadUpdate.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startApkDownload(); }
        });
        if (btnViewNotes != null) {
            btnViewNotes.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showFullReleaseNotesDialog(); }
            });
        }
        tvUpdateDetail.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showFullReleaseNotesDialog(); }
        });
        btnOpenReleasePage.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String url = pendingRelease != null && pendingRelease.htmlUrl != null
                        && pendingRelease.htmlUrl.length() > 0
                        ? pendingRelease.htmlUrl : UpdateChecker.RELEASES_PAGE_URL;
                openUrl(url);
            }
        });
        tvAboutEmail.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    Intent i = new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:xwei88390@gmail.com"));
                    i.putExtra(Intent.EXTRA_SUBJECT, "PhoneBridge 反馈");
                    startActivity(i);
                } catch (Exception e) {
                    toast("未找到邮件应用");
                }
            }
        });
        tvAboutRepo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                openUrl("https://github.com/David-chinese-wei/PhoneBridge");
            }
        });

        aboutDialog = new AlertDialog.Builder(this)
                .setView(root)
                .create();
        aboutDialog.setCancelable(true);
        aboutDialog.show();

        // 展示上次静默检查结果（若有）
        if (pendingRelease != null && pendingRelease.hasUpdate) {
            renderRelease(pendingRelease);
        } else {
            tvUpdateStatus.setText("检查中…");
            tvUpdateDetail.setText("正在连接 GitHub Releases 查询最新版本…");
            runUpdateCheck(true);
        }
    }

    /** fromDialog=true 时更新弹窗；false 为启动静默检查，只用于点亮顶栏新版本红点。 */
    private void runUpdateCheck(final boolean fromDialog) {
        if (updateChecking) return;
        updateChecking = true;
        if (fromDialog && tvUpdateStatus != null) {
            tvUpdateStatus.setText("检查中…");
            tvUpdateStatus.setTextColor(Color.parseColor("#98A69A"));
            tvUpdateDetail.setText("正在连接 GitHub Releases 查询最新版本…");
        }
        final String cur = currentVersionName();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final UpdateChecker.ReleaseInfo info = UpdateChecker.checkForUpdates(cur);
                    handler.post(new Runnable() {
                        @Override public void run() {
                            updateChecking = false;
                            pendingRelease = info;
                            if (info.hasUpdate) {
                                if (tvAboutBadge != null) tvAboutBadge.setVisibility(View.VISIBLE);
                                if (fromDialog) renderRelease(info);
                            } else {
                                if (tvAboutBadge != null) tvAboutBadge.setVisibility(View.GONE);
                                if (fromDialog && tvUpdateStatus != null) {
                                    tvUpdateStatus.setText("已是最新版本");
                                    tvUpdateStatus.setTextColor(Color.parseColor("#98A69A"));
                                    tvUpdateDetail.setText("当前 v" + cur + " 已是 GitHub Releases 上的最新版本。");
                                    if (btnDownloadUpdate != null) btnDownloadUpdate.setVisibility(View.GONE);
                                }
                            }
                        }
                    });
                } catch (final Exception ex) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            updateChecking = false;
                            if (fromDialog && tvUpdateStatus != null) {
                                tvUpdateStatus.setText("检查失败");
                                tvUpdateStatus.setTextColor(Color.parseColor("#E8846B"));
                                String msg = ex.getMessage() == null ? "网络异常" : ex.getMessage();
                                tvUpdateDetail.setText(msg + "\n可稍后重试，或点「打开发布页」手动查看。");
                            }
                        }
                    });
                }
            }
        }, "pb-update-check").start();
    }

    private void renderRelease(UpdateChecker.ReleaseInfo info) {
        if (tvUpdateStatus == null || info == null) return;
        tvUpdateStatus.setText("发现新版本 " + info.displayVersion());
        tvUpdateStatus.setTextColor(Color.parseColor("#C9F36A"));
        StringBuilder sb = new StringBuilder();
        sb.append("最新版本：").append(info.displayVersion());
        if (info.prerelease) sb.append("（预发布）");
        if (info.sizeText().length() > 0) sb.append(" · ").append(info.sizeText());
        sb.append('\n');
        String notes = info.notes == null ? "" : info.notes.trim();
        sb.append(notes.length() > 0 ? notes : "点击「下载更新」下载安装包，安装后覆盖升级。");
        tvUpdateDetail.setText(sb.toString());
        if (btnViewNotes != null) {
            btnViewNotes.setVisibility(notes.length() > 0 ? View.VISIBLE : View.GONE);
        }
        if (btnDownloadUpdate != null) {
            btnDownloadUpdate.setVisibility(info.apkUrl != null ? View.VISIBLE : View.GONE);
        }
    }

    /** 弹出完整、可滚动、纯文本排版的更新日志窗口（去掉 Markdown 符号，内容不截断）。 */
    private void showFullReleaseNotesDialog() {
        final UpdateChecker.ReleaseInfo info = pendingRelease;
        if (info == null) {
            toast("请先点击「检查更新」获取版本信息");
            return;
        }
        final android.app.Dialog dlg = new android.app.Dialog(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);
        box.setBackgroundResource(R.drawable.bg_dialog);

        TextView title = new TextView(this);
        title.setText("更新日志 · " + info.displayVersion());
        title.setTextColor(Color.parseColor("#C9F36A"));
        title.setTextSize(16);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        box.addView(title);

        TextView body = new TextView(this);
        String notes = info.notes == null ? "" : info.notes.trim();
        body.setText(notes.length() > 0 ? notes : "本版本暂无文字更新说明，可点「打开发布页」查看详情。");
        body.setTextColor(Color.parseColor("#EDF3E9"));
        body.setTextSize(13);
        body.setLineSpacing(0, 1.22f);
        body.setTextIsSelectable(true);
        int bpad = (int) (10 * getResources().getDisplayMetrics().density);
        body.setPadding(0, bpad, 0, bpad);

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(body);
        LinearLayout.LayoutParams svlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        svlp.topMargin = (int) (8 * getResources().getDisplayMetrics().density);
        box.addView(sv, svlp);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnsLp.topMargin = (int) (10 * getResources().getDisplayMetrics().density);

        TextView btnClose = new TextView(this);
        btnClose.setText("关闭");
        btnClose.setGravity(android.view.Gravity.CENTER);
        btnClose.setTextColor(Color.parseColor("#EDF3E9"));
        btnClose.setTextSize(13);
        btnClose.setBackgroundResource(R.drawable.bg_btn_ghost);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dlg.dismiss(); }
        });
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                0, (int) (38 * getResources().getDisplayMetrics().density), 1f);
        closeLp.setMargins(0, 0, (int) (8 * getResources().getDisplayMetrics().density), 0);
        btns.addView(btnClose, closeLp);

        if (info.apkUrl != null) {
            TextView btnDl = new TextView(this);
            btnDl.setText("下载更新");
            btnDl.setGravity(android.view.Gravity.CENTER);
            btnDl.setTextColor(Color.parseColor("#10160D"));
            btnDl.setTextSize(13);
            btnDl.setTypeface(null, android.graphics.Typeface.BOLD);
            btnDl.setBackgroundResource(R.drawable.bg_btn_primary);
            btnDl.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    dlg.dismiss();
                    startApkDownload();
                }
            });
            btns.addView(btnDl, new LinearLayout.LayoutParams(
                    0, (int) (38 * getResources().getDisplayMetrics().density), 1f));
        }

        box.addView(btns, btnsLp);
        dlg.setContentView(box);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        }
        dlg.show();
        if (w != null) {
            w.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.86),
                        (int) (getResources().getDisplayMetrics().heightPixels * 0.82));
        }
    }

    private void startApkDownload() {
        if (pendingRelease == null || pendingRelease.apkUrl == null) {
            toast("没有可下载的 APK，可点「打开发布页」手动下载");
            return;
        }
        if (btnDownloadUpdate != null) btnDownloadUpdate.setEnabled(false);
        if (progressUpdateBox != null) progressUpdateBox.setVisibility(View.VISIBLE);
        if (pbDownload != null) pbDownload.setProgress(0);
        if (tvDownloadPct != null) tvDownloadPct.setText("0%");
        final UpdateChecker.ReleaseInfo info = pendingRelease;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    File dir = ApkFileProvider.updateDir(MainActivity.this);
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    String name = info.apkName != null && info.apkName.endsWith(".apk")
                            ? info.apkName : "PhoneBridge-" + info.versionName + ".apk";
                    final File out = new File(dir, name);
                    UpdateChecker.downloadApk(info.apkUrl, out, new UpdateChecker.ProgressCallback() {
                        @Override public void onProgress(final long done, final long total) {
                            handler.post(new Runnable() {
                                @Override public void run() {
                                    int pct = total > 0 ? (int) (done * 100 / total) : 0;
                                    if (pbDownload != null) pbDownload.setProgress(pct);
                                    if (tvDownloadPct != null) {
                                        tvDownloadPct.setText(pct + "% · " + (done / 1024) + " / " + (total / 1024) + " KB");
                                    }
                                }
                            });
                        }
                    });
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (btnDownloadUpdate != null) btnDownloadUpdate.setEnabled(true);
                            if (tvDownloadPct != null) tvDownloadPct.setText("下载完成，正在调起安装…");
                            installApk(out);
                        }
                    });
                } catch (final Exception ex) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (btnDownloadUpdate != null) btnDownloadUpdate.setEnabled(true);
                            if (tvDownloadPct != null) {
                                String msg = ex.getMessage() == null ? "下载失败" : ex.getMessage();
                                tvDownloadPct.setText("下载失败：" + msg);
                            }
                        }
                    });
                }
            }
        }, "pb-update-download").start();
    }

    private void installApk(File apk) {
        try {
            Uri uri = ApkFileProvider.uriFor(this, apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("调起安装失败：可点「打开发布页」手动下载");
        }
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            toast("无法打开浏览器");
        }
    }

    private void styleModeButton(TextView v, boolean on) {
        v.setBackgroundResource(on ? R.drawable.bg_option_on : 0);
        v.setTextColor(Color.parseColor(on ? "#10160D" : "#98A69A"));
        v.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
    }

    /** 总览的多链路按钮：bg_option_on=真实在线(绿) / bg_option=已启用待连接 / 透明=未启用。 */
    private void styleLinkButton(TextView v, boolean enabled, boolean active) {
        if (active) {
            v.setBackgroundResource(R.drawable.bg_option_on);
            v.setTextColor(Color.parseColor("#10160D"));
            v.setTypeface(null, android.graphics.Typeface.BOLD);
        } else if (enabled) {
            v.setBackgroundResource(R.drawable.bg_option);
            v.setTextColor(Color.parseColor("#C9F36A"));
            v.setTypeface(null, android.graphics.Typeface.NORMAL);
        } else {
            v.setBackgroundResource(0);
            v.setTextColor(Color.parseColor("#98A69A"));
            v.setTypeface(null, android.graphics.Typeface.NORMAL);
        }
    }

    private boolean isLinkActive(BridgeEngine e, String link) {
        if (e == null) return false;
        for (ChannelScheduler.LinkSnapshot s : e.getLinkScheduler().linkSnapshots()) {
            if (link.equals(s.link) && s.active) return true;
        }
        return false;
    }

    /**
     * 总览首页三张链路卡：单选互斥，点哪条就只连哪条，点击即生效。
     * 需要多链路并行时请到「多链路」配置页显式勾选组合，绝不在这里隐式拉起第二条链路。
     */
    /**
     * 总览首页三张链路卡：多选切换（Wi-Fi / USB / 蓝牙 可任意组合）。
     * 点卡片只切换选中状态；选中的组合会在点「连接」时一起建立。已连接时改选 → 自动按新组合重连。
     */
    private void toggleHomeLink(int idx) {
        if (engine == null) return;
        if (engine.getMode() == BridgeEngine.MODE_LISTEN && engine.getState() == BridgeEngine.STATE_LISTENING) {
            toast("监听模式下不能切换拨号链路，请先点「监听」退出");
            return;
        }
        String link = ChannelScheduler.ALL_LINKS[idx];
        if (enabledLinks.contains(link)) {
            if (enabledLinks.size() <= 1) {
                toast("至少保留一条链路");
                return;
            }
            enabledLinks.remove(link);
        } else {
            enabledLinks.add(link);
        }
        engine.setEnabledLinks(enabledLinks);
        int targetMode = enabledLinks.contains(ChannelScheduler.LINK_USB) ? BridgeEngine.MODE_USB
                : (enabledLinks.contains(ChannelScheduler.LINK_WIFI) ? BridgeEngine.MODE_WIFI : BridgeEngine.MODE_BT);
        homePanel = targetMode == BridgeEngine.MODE_USB ? 1 : (targetMode == BridgeEngine.MODE_BT ? 2 : 0);
        lastModeSeen = targetMode;
        if (etHost != null) {
            etHost.setText(targetMode == BridgeEngine.MODE_USB ? usbHostLabel() : prefs.getHost());
        }
        boolean btNeedPick = false;
        if (enabledLinks.contains(ChannelScheduler.LINK_BT)) {
            String mac = engine.getBtDeviceAddress();
            if (mac == null || mac.trim().length() == 0) mac = prefs.getBtDeviceAddress();
            btNeedPick = (mac == null || mac.trim().length() == 0);
        }
        boolean needDisconnect = engine.getState() != BridgeEngine.STATE_IDLE;
        if (needDisconnect) {
            engine.disconnect();
        }
        engine.setMode(targetMode);
        prefs.setMode(targetMode);
        if (pendingLinkSwitch != null) handler.removeCallbacks(pendingLinkSwitch);
        final Runnable doConnect = new Runnable() {
            @Override public void run() {
                pendingLinkSwitch = null;
                if (engine == null || engine.isBusy()) return;
                engine.connect();
                refreshUi();
            }
        };
        // 只有“单选 USB”时才弹 USB 未就绪引导；只要还选了 Wi-Fi/蓝牙，就立刻按组合连接，
        // USB 不在时网络/蓝牙链路也要能独立连上（USB 会在后台继续自动重试）。
        if (enabledLinks.size() == 1 && enabledLinks.contains(ChannelScheduler.LINK_USB)) {
            refreshUsbDiagnostics();
            pendingLinkSwitch = new Runnable() {
                @Override public void run() {
                    if (!usbAdbReady && !usbTetherReady && !prefs.isUsbDirectMode()) {
                        showUsbGuidance(doConnect);
                    } else {
                        doConnect.run();
                    }
                }
            };
        } else {
            pendingLinkSwitch = doConnect;
        }
        if (btNeedPick) {
            toast("请先选择已配对的电脑蓝牙");
            showBondedBtPicker(new Runnable() {
                @Override public void run() {
                    if (pendingLinkSwitch != null) handler.post(pendingLinkSwitch);
                }
            });
        } else if (needDisconnect) {
            handler.postDelayed(pendingLinkSwitch, 450);
            toast("已更新链路组合 " + enabledLinksLabel() + "，正在重连…");
        } else {
            handler.post(pendingLinkSwitch);
            toast("已选 " + enabledLinksLabel() + "，正在连接…");
        }
        refreshUi();
    }
    /** 当前 USB 主机地址标签（ADB 转发 127.0.0.1 / USB 网络共享直连网关 IP）。 */
    private String usbHostLabel() {
        if (prefs.isUsbDirectMode()) {
            String h = prefs.getUsbDirectHost();
            if (h != null && h.trim().length() > 0) return h.trim();
            String usbIp = com.dianxing.phonebridge.util.NetworkUtils.getUsbInterfaceIpv4();
            if (com.dianxing.phonebridge.util.NetworkUtils.isUsbIpv4(usbIp)) {
                return usbIp.substring(0, usbIp.lastIndexOf('.') + 1) + "1";
            }
        }
        return "127.0.0.1";
    }

    private void updateUsbModeUi() {
        boolean direct = prefs.isUsbDirectMode();
        if (btnUsbModeAdb == null || btnUsbModeDirect == null) return;
        btnUsbModeAdb.setBackgroundResource(direct ? R.drawable.bg_option : R.drawable.bg_option_on);
        btnUsbModeAdb.setTextColor(getResources().getColor(direct ? R.color.pb_muted : R.color.pb_dark_text));
        btnUsbModeDirect.setBackgroundResource(direct ? R.drawable.bg_option_on : R.drawable.bg_option);
        btnUsbModeDirect.setTextColor(getResources().getColor(direct ? R.color.pb_dark_text : R.color.pb_muted));
        if (boxUsbDirect != null) boxUsbDirect.setVisibility(direct ? View.VISIBLE : View.GONE);
    }

    private void detectUsbDirectHost() {
        String usbIp = com.dianxing.phonebridge.util.NetworkUtils.getUsbInterfaceIpv4();
        if (com.dianxing.phonebridge.util.NetworkUtils.isUsbIpv4(usbIp)) {
            String gateway = usbIp.substring(0, usbIp.lastIndexOf('.') + 1) + "1";
            String saved = prefs.getUsbDirectHost();
            if (saved == null || saved.trim().length() == 0) {
                prefs.setUsbDirectHost(gateway);
            }
            if (etUsbDirectHost != null) etUsbDirectHost.setText(prefs.getUsbDirectHost());
            tvUsbDirectStatus.setText("已检测到手机 USB 网卡 " + usbIp + "，电脑 USB 网卡通常为 " + gateway
                    + "。在手机「设置 → 更多连接方式 → USB 网络共享」开启后点「连接」即可，无需 adb 授权。");
        } else {
            tvUsbDirectStatus.setText("未检测到 USB 网络共享网卡：请在手机「设置 → 更多连接方式（或移动网络共享）→ USB 网络共享」开启，"
                    + "保持数据线连接电脑；若系统不支持该选项，请使用 ADB 转发并在弹窗中允许 USB 调试授权。");
        }
    }

    /** 后台探测 ADB 隧道与 USB 网络共享网卡，并把实时结果展示在 USB 面板，避免「无任何反应」。 */
    private void refreshUsbDiagnostics() {
        final int port = prefs.getPort() > 0 ? prefs.getPort() : Prefs.DEFAULT_PORT;
        final String usbIp = com.dianxing.phonebridge.util.NetworkUtils.getUsbInterfaceIpv4();
        final String gateway = com.dianxing.phonebridge.net.UsbLinkDiagnostics.inferGatewayFromUsbIp(usbIp);
        usbTetherReady = !gateway.isEmpty();
        if (usbTetherReady) {
            String saved = prefs.getUsbDirectHost();
            if (saved == null || saved.trim().length() == 0) {
                prefs.setUsbDirectHost(gateway);
                if (etUsbDirectHost != null) etUsbDirectHost.setText(gateway);
            }
        }
        new Thread(new Runnable() {
            @Override public void run() {
                final boolean adb = com.dianxing.phonebridge.net.UsbLinkDiagnostics.isAdbTunnelReady(port, 300);
                usbAdbReady = adb;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (tvUsbDirectStatus == null) return;
                        String adbText = adb ? "已就绪" : "未建立（电脑端 adb reverse 未生效，或手机未授权 USB 调试）";
                        String tetherText = usbTetherReady
                                ? "已开启（手机 " + usbIp + "，电脑网关 " + gateway + "）"
                                : "未开启（点「开启 USB 网络共享」即可免 ADB 直连）";
                        tvUsbDirectStatus.setText("USB 实时检测\n· ADB 隧道 127.0.0.1:" + port + "：" + adbText
                                + "\n· USB 网络共享：" + tetherText
                                + "\n· USB 3.2 Gen2 接 Gen1 口无反应时换 USB 2.0 口/数据线，或改用 Wi-Fi。");
                    }
                });
            }
        }, "usb-diag").start();
    }

    /** 当 USB 两条路径都未就绪时给出明确可操作的引导，而不是无声重试。 */
    private void showUsbGuidance(final Runnable onProceed) {
        try {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("USB 尚未就绪")
                    .setMessage("未检测到电脑 ADB 隧道，也未开启手机 USB 网络共享。\n\n"
                            + "① ADB：开发者选项 → 开启 USB 调试 → 插数据线 → 手机弹窗勾选「一律允许此计算机」并选「传输文件」；\n"
                            + "② 免 ADB：开启手机「USB 网络共享」后选直连模式，无需 adb 权限；\n"
                            + "③ USB 3.2 Gen2 接 Gen1 口若电脑无反应，换 USB 2.0 口或数据线，也可直接用 Wi-Fi。")
                    .setPositiveButton("改用 Wi-Fi", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int which) { toggleHomeLink(0); }
                    })
                    .setNeutralButton("开启 USB 网络共享", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int which) {
                            try { startActivity(new Intent("android.settings.TETHER_SETTINGS")); }
                            catch (Throwable t) { toast("请到 设置 → 更多连接方式 → USB 网络共享"); }
                        }
                    })
                    .setNegativeButton("仍要连接", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int which) {
                            if (onProceed != null) onProceed.run();
                        }
                    })
                    .show();
        } catch (Throwable t) {
            toast("USB 尚未就绪：请开启 USB 调试授权或 USB 网络共享，也可改用 Wi-Fi");
            if (onProceed != null) onProceed.run();
        }
    }

    private String enabledLinksLabel() {
        StringBuilder sb = new StringBuilder();
        String[] names = { "Wi-Fi", "USB", "蓝牙" };
        for (int i = 0; i < 3; i++) {
            if (!enabledLinks.contains(ChannelScheduler.ALL_LINKS[i])) continue;
            if (sb.length() > 0) sb.append(" + ");
            sb.append(names[i]);
        }
        return sb.length() > 0 ? sb.toString() : "Wi-Fi";
    }

    /** 配置标签只切换展示面板；不改变链路组合、不强制断开重连、不跳出 App。 */
    private void selectHomePanel(int panel) {
        if (engine == null) return;
        homePanel = panel;
        lastModeSeen = engine.getMode();
        refreshUi();
    }

    /** 仅在选中状态变化时更新背景/颜色/字重（文字保持 XML 固定值不变，宽度恒定）。 */
    private void applyHomeTab(TextView v, boolean selected, int idx) {
        if (v == null) return;
        int key = selected ? 1 : 0;
        if (homeTabStyleCache[idx] == key) return;
        homeTabStyleCache[idx] = key;
        if (selected) {
            v.setBackgroundResource(R.drawable.bg_option_on);
            v.setTextColor(Color.parseColor("#10160D"));
            v.setTypeface(null, android.graphics.Typeface.BOLD);
        } else {
            v.setBackgroundResource(R.drawable.bg_option);
            v.setTextColor(Color.parseColor("#98A69A"));
            v.setTypeface(null, android.graphics.Typeface.NORMAL);
        }
    }

    /** 常驻三路链路状态带：在线/连接中/未连接/未启用；仅状态变化时更新样式，避免刷新闪动。 */
    private void updateHomeLinkStrip(BridgeEngine e, boolean live) {
        String[] names = { "Wi-Fi", "USB", "蓝牙" };
        int online = 0;
        for (int i = 0; i < 3; i++) {
            String link = ChannelScheduler.ALL_LINKS[i];
            boolean enabled = enabledLinks.contains(link);
            boolean active = isLinkActive(e, link);
            int connState = e == null ? -1 : e.getLinkConnectionState(link);
            int tone;
            String title;
            String state;
            if (active) {
                online++;
                tone = 0;
                title = "● " + names[i];
                state = "在线";
            } else if (enabled && (connState == com.dianxing.phonebridge.net.BridgeConnection.STATE_CONNECTING
                    || connState == com.dianxing.phonebridge.net.BridgeConnection.STATE_HANDSHAKING
                    || connState == com.dianxing.phonebridge.net.BridgeConnection.STATE_RECONNECT_WAIT
                    || (live && e != null && e.getState() == BridgeEngine.STATE_CONNECTING))) {
                tone = 1;
                title = "◌ " + names[i];
                state = connState == com.dianxing.phonebridge.net.BridgeConnection.STATE_RECONNECT_WAIT ? "重连中" : "连接中";
            } else if (enabled && e != null && e.getState() == BridgeEngine.STATE_LISTENING) {
                tone = 1;
                title = "◌ " + names[i];
                state = "等待接入";
            } else if (!enabled) {
                tone = 3;
                title = "○ " + names[i];
                state = "未启用";
            } else {
                tone = 2;
                title = "○ " + names[i];
                state = "未连接";
            }
            if (homeLinkCards[i] == null) continue;
            if (homeLinkStyleCache[i] != tone) {
                homeLinkStyleCache[i] = tone;
                homeLinkCards[i].setBackgroundResource(tone == 0 ? R.drawable.bg_channel_on
                        : (tone == 1 ? R.drawable.bg_lane_connecting : R.drawable.bg_tile));
                homeLinkTitles[i].setTextColor(tone == 0 ? 0xFFC9F36A
                        : (tone == 1 ? 0xFFF5C451 : (tone == 3 ? 0xFF6F7D71 : 0xFFEDF3E9)));
                homeLinkStates[i].setTextColor(tone == 0 ? 0xFFEDF3E9 : 0xFF98A69A);
            }
            if (!Texts.eq(homeLinkTitles[i].getText(), title)) homeLinkTitles[i].setText(title);
            if (!Texts.eq(homeLinkStates[i].getText(), state)) homeLinkStates[i].setText(state);
        }
        if (tvConnModeBadge != null) {
            boolean badgeLive = online > 0;
            String badge = badgeLive ? ("在线 " + online + "/3") : ("已选 " + enabledLinks.size() + "/3");
            int badgeKey = badgeLive ? 1 : 0;
            Integer old = tvConnModeBadge.getTag(R.id.tvConnModeBadge) instanceof Integer
                    ? (Integer) tvConnModeBadge.getTag(R.id.tvConnModeBadge) : null;
            if (old == null || old.intValue() != badgeKey) {
                tvConnModeBadge.setTag(R.id.tvConnModeBadge, Integer.valueOf(badgeKey));
                tvConnModeBadge.setBackgroundResource(badgeLive ? R.drawable.bg_pill_ok : R.drawable.bg_pill_idle);
                tvConnModeBadge.setTextColor(Color.parseColor(badgeLive ? "#7EE0A0" : "#98A69A"));
            }
            if (!Texts.eq(tvConnModeBadge.getText(), badge)) tvConnModeBadge.setText(badge);
        }
    }

    /** 总览 Wi-Fi / USB 按钮：选择主连接方式（互斥），蓝牙作为可选附加链路；已连接时按新方式重连。 */
    private void toggleLinkEnabled(String link) {
        if (engine == null) return;
        if (prefs.getMode() == BridgeEngine.MODE_LISTEN) {
            toast("监听模式下不能切换拨号链路，请先点「监听」退出");
            return;
        }
        boolean isPrimaryChoice = ChannelScheduler.LINK_WIFI.equals(link)
                || ChannelScheduler.LINK_USB.equals(link);
        boolean wasOn = isPrimaryChoice
                ? (enabledLinks.contains(link) && engine.getMode() == (ChannelScheduler.LINK_USB.equals(link)
                        ? BridgeEngine.MODE_USB : BridgeEngine.MODE_WIFI))
                : enabledLinks.contains(link);
        int wantPrimary;
        if (isPrimaryChoice) {
            // 点击 Wi-Fi/USB 即明确选择该主链路，不能让另一条链路继续抢占主链路
            enabledLinks.remove(ChannelScheduler.LINK_WIFI);
            enabledLinks.remove(ChannelScheduler.LINK_USB);
            enabledLinks.add(link);
            wantPrimary = ChannelScheduler.LINK_USB.equals(link)
                    ? BridgeEngine.MODE_USB : BridgeEngine.MODE_WIFI;
        } else {
            if (wasOn) {
                enabledLinks.remove(link);
            } else {
                enabledLinks.add(link);
            }
            // 蓝牙附加链路不改变主连接方式，按当前主链路继续
            wantPrimary = engine.getMode() == BridgeEngine.MODE_USB
                    ? BridgeEngine.MODE_USB : BridgeEngine.MODE_WIFI;
        }
        final int targetMode = wantPrimary;
        engine.setEnabledLinks(enabledLinks);
        boolean needReconnect = engine.isConnected() || engine.getState() == BridgeEngine.STATE_CONNECTING;
        if (engine.getState() != BridgeEngine.STATE_IDLE) {
            if (needReconnect) {
                engine.disconnect();
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (engine == null || engine.getState() != BridgeEngine.STATE_IDLE) return;
                        engine.setMode(targetMode);
                        prefs.setMode(targetMode);
                        etHost.setText(targetMode == BridgeEngine.MODE_USB ? usbHostLabel() : prefs.getHost());
                        engine.connect();
                    }
                }, 400);
            }
            refreshUi();
            return;
        }
        engine.setMode(targetMode);
        prefs.setMode(targetMode);
        // 只改变输入框显示，绝不把 127.0.0.1 写进 Wi-Fi 主机配置
        etHost.setText(targetMode == BridgeEngine.MODE_USB ? usbHostLabel() : prefs.getHost());
        if (!wasOn && ChannelScheduler.LINK_BT.equals(link)) openSystemLinkUi(link);
        toast(wasOn ? "已停用 " + ChannelScheduler.displayName(link)
                : "已选择 " + ChannelScheduler.displayName(link) + (needReconnect ? "，正在重连…" : "，点「连接」生效"));
        refreshUi();
    }

    /** 监听是角色（等待电脑连进来），与 Wi-Fi/USB 拨号链路互斥；再点一次可退出监听模式。 */
    private void toggleListenMode() {
        if (engine == null) return;
        if (engine.getState() == BridgeEngine.STATE_LISTENING) {
            engine.disconnect();
            return;
        }
        if (engine.isConnected() || engine.getState() == BridgeEngine.STATE_CONNECTING) {
            toast("请先点「断开连接」，再切换监听模式");
            return;
        }
        if (engine.getMode() == BridgeEngine.MODE_LISTEN) {
            int back = enabledLinks.contains(ChannelScheduler.LINK_USB)
                    ? BridgeEngine.MODE_USB : BridgeEngine.MODE_WIFI;
            engine.setMode(back);
            prefs.setMode(back);
            etHost.setText(back == BridgeEngine.MODE_USB ? usbHostLabel() : prefs.getHost());
            homePanel = back == BridgeEngine.MODE_USB ? 1 : 0;
            lastModeSeen = back;
            toast("已退出监听模式（用 Wi-Fi / USB 连接）");
        } else {
            engine.setMode(BridgeEngine.MODE_LISTEN);
            prefs.setMode(BridgeEngine.MODE_LISTEN);
            homePanel = 3;
            lastModeSeen = BridgeEngine.MODE_LISTEN;
            toast("已切换到监听模式：点「开始监听」等待电脑连接");
        }
        refreshUi();
    }

    /** 打开 Android 系统 Wi-Fi 设置 / 蓝牙配对界面：让用户选网络、连上同一 Wi-Fi、完成蓝牙配对。 */
    private boolean hasBtConnectPermission() {
        return Build.VERSION.SDK_INT < 31
                || (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED);
    }

    @android.annotation.SuppressLint("MissingPermission")
    private void openSystemLinkUi(String link) {
        if (!hasBtConnectPermission() && ChannelScheduler.LINK_BT.equals(link)) {
            requestNeededPermissions();
        }
        try {
            if (ChannelScheduler.LINK_WIFI.equals(link)) {
                startActivity(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS));
            } else if (ChannelScheduler.LINK_BT.equals(link)) {
                startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
            }
        } catch (Exception ex) {
            try {
                if (ChannelScheduler.LINK_BT.equals(link)) {
                    startActivity(new Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE));
                }
            } catch (Exception ex2) {
                toast("无法打开系统连接界面：" + ex2.getMessage());
            }
        }
    }

    private void styleOption(TextView v, boolean on) {
        v.setBackgroundResource(on ? R.drawable.bg_option_on : R.drawable.bg_option);
        v.setTextColor(Color.parseColor(on ? "#10160D" : "#98A69A"));
        v.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
    }

    private void stylePill(TextView v, String text, int bgRes, int color) {
        if (!Texts.eq(v.getText(), text)) {
            v.setText(text);
        }
        v.setBackgroundResource(bgRes);
        v.setTextColor(color);
    }

    /** 总览面板序号 → 引擎连接方式（0=Wi-Fi, 1=USB, 2=蓝牙, 3=监听）。 */
    private int panelMode(int panel) {
        return panel == 1 ? BridgeEngine.MODE_USB
                : (panel == 2 ? BridgeEngine.MODE_BT
                : (panel == 3 ? BridgeEngine.MODE_LISTEN : BridgeEngine.MODE_WIFI));
    }

    /** 汇总当前所有在线链路的连接方式标签（多链路同时显示为 "Wi-Fi + USB" 等，不再只显示一种）。 */
    private String activeLinksLabel(BridgeEngine e, int fallbackMode) {
        StringBuilder sb = new StringBuilder();
        if (e != null) {
            try {
                for (ChannelScheduler.LinkSnapshot s : e.getLinkScheduler().linkSnapshots()) {
                    if (!s.active) continue;
                    String shortName = ChannelScheduler.LINK_USB.equals(s.link) ? "USB"
                            : (ChannelScheduler.LINK_BT.equals(s.link) ? "蓝牙" : "Wi-Fi");
                    if (sb.indexOf(shortName) < 0) {
                        if (sb.length() > 0) sb.append(" + ");
                        sb.append(shortName);
                    }
                }
            } catch (Throwable ignore) { }
        }
        return sb.length() > 0 ? sb.toString() : MODE_TEXTS[Math.max(0, Math.min(3, fallbackMode))];
    }

    private String buildSessionText(BridgeEngine e, int state, boolean connected, int mode) {
        if (e == null) {
            return "服务绑定中…";
        }
        if (connected) {
            return "对端：" + e.getPeerName() + " · " + activeLinksLabel(e, mode) + " · RTT "
                    + String.format(Locale.US, "%.1f", e.getRttMs()) + " ms · 运行 " + formatDuration(e.getUptimeMs())
                    + "\n收发字节：发送 " + formatBytes(e.getStats().bytesSent) + " · 接收 " + formatBytes(e.getStats().bytesReceived);
        }
        if (state == BridgeEngine.STATE_CONNECTING) {
            String host = prefs.getHost();
            return "正在连接 " + (host.length() > 0 ? host : (mode == BridgeEngine.MODE_USB ? "127.0.0.1" : "…"))
                    + ":" + prefs.getPort() + " …";
        }
        if (state == BridgeEngine.STATE_LISTENING) {
            return "正在监听 " + e.getLocalIp() + ":" + prefs.getPort()
                    + (prefs.getPin().length() > 0 ? " · PIN 校验已开启" : " · 未设置 PIN")
                    + "\n等待电脑（adb forward 或手动 IP）连接…";
        }
        if (state == BridgeEngine.STATE_RECONNECT_WAIT) {
            return "连接已断开，" + e.getReconnectDelayMs() + " ms 后自动重连…";
        }
        return "未连接 · 选择上方发现的电脑，或输入 IP / 扫码配对";
    }

    private void refreshPeers(BridgeEngine e) {
        if (e == null || e.getMode() != BridgeEngine.MODE_WIFI) {
            lastPeerSig = "";
            peerList.removeAllViews();
            tvPeersEmpty.setVisibility(View.VISIBLE);
            tvPeersEmpty.setText("切换到 Wi-Fi 模式后自动搜索局域网内的电脑…");
            return;
        }
        List<Discovery.Peer> peers = e.getPeers();
        StringBuilder sig = new StringBuilder();
        if (peers != null) {
            for (int i = 0; i < peers.size(); i++) {
                Discovery.Peer p = peers.get(i);
                sig.append(p.serverId).append('|').append(p.ip).append('|').append(p.tcpPort).append('|')
                        .append(p.pinRequired).append('|').append(p.name).append(';');
            }
        }
        String signature = sig.toString();
        if (signature.equals(lastPeerSig)) {
            return;
        }
        lastPeerSig = signature;
        peerList.removeAllViews();
        if (peers == null || peers.isEmpty()) {
            tvPeersEmpty.setVisibility(View.VISIBLE);
            tvPeersEmpty.setText(e.isProbing() ? "正在搜索局域网内的电脑…" : "未在搜索（切到 Wi-Fi 模式开始发现）");
            return;
        }
        tvPeersEmpty.setVisibility(View.GONE);
        float d = getResources().getDisplayMetrics().density;
        for (int i = 0; i < peers.size(); i++) {
            final Discovery.Peer p = peers.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBackgroundResource(R.drawable.bg_peer);
            row.setPadding((int) (9 * d), (int) (6 * d), (int) (9 * d), (int) (6 * d));
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = (int) (4 * d);
            row.setLayoutParams(rlp);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView name = new TextView(this);
            name.setText(p.name != null && p.name.length() > 0 ? p.name : "电脑");
            name.setTextColor(Color.parseColor("#EDF3E9"));
            name.setTextSize(12f);
            name.setTypeface(null, android.graphics.Typeface.BOLD);
            TextView sub = new TextView(this);
            sub.setText(p.ip + ":" + p.tcpPort + " · " + (p.pinRequired ? "需要 PIN" : "免 PIN"));
            sub.setTextColor(Color.parseColor("#98A69A"));
            sub.setTextSize(9f);
            col.addView(name);
            col.addView(sub);
            row.addView(col);

            TextView act = new TextView(this);
            act.setText("连接 ›");
            act.setTextColor(Color.parseColor("#C9F36A"));
            act.setTextSize(11f);
            act.setTypeface(null, android.graphics.Typeface.BOLD);
            row.addView(act);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectPeer(p);
                }
            });
            peerList.addView(row);
        }
    }

    private void selectPeer(Discovery.Peer p) {
        etHost.setText(p.ip);
        etPort.setText(String.valueOf(p.tcpPort));
        prefs.setHost(p.ip);
        prefs.setPort(p.tcpPort);
        if (!p.pinRequired) {
            connectNow();
        } else if (prefs.getPin().length() > 0) {
            connectNow();
        } else {
            etPin.requestFocus();
            toast("该电脑需要 PIN，请先在上方输入电脑显示的 PIN 并点击连接");
        }
    }

    // ---------------------------------------------------------------------
    // 操作
    // ---------------------------------------------------------------------

    private void switchMode(int mode) {
        // 仅在引擎接受模式切换后才落盘，避免 prefs 与实际连接状态分叉
        if (engine != null) {
            engine.setMode(mode);
            if (engine.getMode() != mode) {
                refreshUi();
                return;
            }
        }
        prefs.setMode(mode);
        etHost.setText(mode == BridgeEngine.MODE_USB ? usbHostLabel() : prefs.getHost());
        if (mode == BridgeEngine.MODE_USB && etPort.getText().toString().trim().length() == 0) {
            etPort.setText(String.valueOf(Prefs.DEFAULT_PORT));
        }
        refreshUi();
    }

    private void onConnectClicked() {
        if (engine == null) {
            toast("服务尚未就绪，请稍候");
            return;
        }
        if (engine.isConnected() || engine.getState() == BridgeEngine.STATE_LISTENING) {
            engine.disconnect();
            refreshUi();
            return;
        }
        int mode = engine.getMode();
        if (mode == BridgeEngine.MODE_LISTEN) {
            engine.setPin(etPin.getText().toString().trim());
            engine.connect();
            refreshUi();
            return;
        }
        connectNow();
    }

    private void connectNow() {
        if (engine == null) {
            return;
        }
        int mode = engine.getMode();
        String host = etHost.getText().toString().trim();
        if (mode == BridgeEngine.MODE_BT) {
            String pin = etPin.getText().toString().trim();
            prefs.setPin(pin);
            engine.setPin(pin);
            engine.connect();
            refreshUi();
            return;
        }
        if (mode == BridgeEngine.MODE_USB) {
            // 默认 adb reverse → 127.0.0.1；免 ADB 的 USB 网络共享直连 → 电脑 USB 网卡 IP。
            // 两者都绝不覆盖已保存的 Wi-Fi 电脑地址。
            if (prefs.isUsbDirectMode()) {
                String direct = etUsbDirectHost != null ? etUsbDirectHost.getText().toString().trim() : "";
                if (direct.length() == 0 || "127.0.0.1".equals(direct) || "localhost".equals(direct)) {
                    toast("USB 直连需要填写电脑 USB 网卡 IP（如 192.168.42.1），或点「自动检测」");
                    return;
                }
                prefs.setUsbDirectHost(direct);
                host = direct;
            } else {
                host = "127.0.0.1";
            }
            etHost.setText(host);
        } else {
            if (host.length() == 0 || "127.0.0.1".equals(host) || "localhost".equals(host)) {
                toast("Wi-Fi 方式需要电脑的局域网 IP，请从“发现的电脑”中选择或手动填写");
                return;
            }
            prefs.setHost(host);
        }
        int port = Prefs.DEFAULT_PORT;
        try {
            port = Integer.parseInt(etPort.getText().toString().trim());
        } catch (Throwable ignore) {
            // 使用默认端口
        }
        String pin = etPin.getText().toString().trim();
        prefs.setPort(port);
        prefs.setPin(pin);
        if (!pin.equals(etSettingsPin.getText().toString())) {
            pinSyncGuard = true;
            etSettingsPin.setText(pin);
            pinSyncGuard = false;
        }
        engine.setPin(pin);
        final Runnable doConnect = new Runnable() {
            @Override public void run() {
                if (engine == null || engine.isBusy()) return;
                engine.connect();
                refreshUi();
            }
        };
        final boolean checkUsbAdb = mode == BridgeEngine.MODE_USB && !prefs.isUsbDirectMode()
                && enabledLinks.size() == 1;
        if (checkUsbAdb) {
            refreshUsbDiagnostics();
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!usbAdbReady && !usbTetherReady) showUsbGuidance(doConnect);
                    else doConnect.run();
                }
            }, 400);
        } else {
            doConnect.run();
        }
    }

    // ---------------------------------------------------------------------
    // ------------------------------------------------------------------
    // 快捷键 · 宏（原「应用」页：快捷键与宏；复用触控板/键盘页的组合键选择器）
    // ------------------------------------------------------------------

    private static final String[][] PC_STEP_ACTIONS = {
            { "截图", "screenshot" },
            { "显示桌面", "show_desktop" },
            { "任务管理器", "task_manager" },
            { "文件资源管理器", "explorer" },
            { "系统设置", "settings" },
            { "切换窗口", "alt_tab" },
            { "运行窗口", "run" },
    };
    private static final String[][] MEDIA_STEP_ACTIONS = {
            { "静音切换", "mute" },
            { "播放 / 暂停", "play_pause" },
            { "上一曲", "prev" },
            { "下一曲", "next" },
    };
    private static final String[][] APP_STEP_ACTIONS = {
            { "浏览器", "browser" },
            { "VS Code", "vscode" },
            { "Blender", "blender" },
            { "终端", "terminal" },
            { "文件资源管理器", "explorer" },
            { "Windows 设置", "settings" },
    };

    private void loadMacros() {
        String raw = prefs.getString(K_MACROS, "");
        List<ShortcutMacro> loaded = (raw != null && raw.trim().length() > 0)
                ? ShortcutMacro.deserialize(raw) : new ArrayList<ShortcutMacro>();
        boolean fromLegacy = false;
        if (loaded.isEmpty()) {
            String legacy = prefs.getString("shortcuts_v1", "");
            loaded = ShortcutMacro.fromLegacy(legacy);
            fromLegacy = !loaded.isEmpty();
        }
        if (loaded.isEmpty()) loaded = ShortcutMacro.defaults();
        macroSlots.clear();
        macroSlots.addAll(loaded);
        if (fromLegacy || raw == null || raw.trim().length() == 0) saveMacros();
    }

    private void saveMacros() {
        prefs.setString(K_MACROS, ShortcutMacro.serialize(macroSlots));
    }

    private void renderMacros() {
        if (macroGrid == null) return;
        macroGrid.removeAllViews();
        if (tvMacroCount != null) {
            tvMacroCount.setText(macroSlots.size() + " / " + ShortcutMacro.MAX_SLOTS + " 个槽位");
        }
        float d = getResources().getDisplayMetrics().density;
        // 列数随屏幕宽度自适应：宽屏横屏（≥760dp，如 20:9 机型）4 列，常见 16:9 横屏（约 640dp）3 列
        int widthDp = getResources().getConfiguration().screenWidthDp;
        final int cols = widthDp >= 760 ? 4 : 3;
        boolean hasAdd = macroSlots.size() < ShortcutMacro.MAX_SLOTS;
        int total = macroSlots.size() + (hasAdd ? 1 : 0);
        int rows = (total + cols - 1) / cols;
        int index = 0;
        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (r > 0) rowLp.topMargin = (int) (4 * d);
            row.setLayoutParams(rowLp);
            for (int c = 0; c < cols; c++) {
                LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                if (c > 0) cellLp.leftMargin = (int) (5 * d);
                View cell;
                if (index < macroSlots.size()) {
                    cell = buildMacroCard(index);
                } else if (hasAdd && index == macroSlots.size()) {
                    cell = buildAddMacroCard();
                } else {
                    cell = new View(this);
                    cell.setVisibility(View.INVISIBLE);
                }
                cell.setLayoutParams(cellLp);
                row.addView(cell);
                index++;
            }
            macroGrid.addView(row);
        }
    }

    private View buildMacroCard(final int idx) {
        final ShortcutMacro m = macroSlots.get(idx);
        float d = getResources().getDisplayMetrics().density;
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_tile);
        card.setPadding((int) (9 * d), (int) (7 * d), (int) (9 * d), (int) (7 * d));
        card.setMinimumHeight((int) (48 * d));
        card.setClickable(true);
        card.setFocusable(true);
        TextView name = new TextView(this);
        name.setText(m.name != null && m.name.trim().length() > 0 ? m.name : m.summary());
        name.setTextSize(12f);
        name.setTextColor(getResources().getColor(R.color.pb_text));
        name.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD));
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.addView(name);
        TextView sum = new TextView(this);
        sum.setText(m.summary());
        sum.setTextSize(9f);
        sum.setTextColor(getResources().getColor(R.color.pb_lime));
        sum.setSingleLine(true);
        sum.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = (int) (2 * d);
        card.addView(sum, slp);
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { runMacro(idx); }
        });
        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { showMacroEditor(idx); return true; }
        });
        return card;
    }

    private View buildAddMacroCard() {
        float d = getResources().getDisplayMetrics().density;
        TextView add = new TextView(this);
        add.setText("＋ 添加快捷键");
        add.setTextSize(11f);
        add.setTextColor(getResources().getColor(R.color.pb_lime));
        add.setGravity(Gravity.CENTER);
        add.setBackgroundResource(R.drawable.bg_tile);
        add.setClickable(true);
        add.setFocusable(true);
        add.setMinHeight((int) (48 * d));
        add.setPadding((int) (6 * d), (int) (7 * d), (int) (6 * d), (int) (7 * d));
        add.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showMacroEditor(-1); }
        });
        return add;
    }

    private void runMacro(int idx) {
        if (idx < 0 || idx >= macroSlots.size()) return;
        if (engine == null || !engine.isConnected()) {
            toast("未连接电脑");
            return;
        }
        final ShortcutMacro m = macroSlots.get(idx);
        final int token = ++macroRunToken;
        int delay = 0;
        for (int i = 0; i < m.steps.size(); i++) {
            final ShortcutMacro.Step step = m.steps.get(i);
            if (i == 0) {
                executeMacroStep(engine, step);
            } else {
                handler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (token == macroRunToken && engine != null && engine.isConnected()) {
                            executeMacroStep(engine, step);
                        }
                    }
                }, delay);
            }
            delay += ShortcutMacro.clampInterval(m.intervalMs);
        }
        if (m.steps.size() > 1) toast("执行宏：" + m.name + "（" + m.steps.size() + " 步）");
    }

    private void executeMacroStep(BridgeEngine e, ShortcutMacro.Step step) {
        if (e == null || step == null) return;
        if (ShortcutMacro.TYPE_KEY.equals(step.type)) {
            e.sendKeyboardTap(step.vk, step.mods);
        } else if (ShortcutMacro.TYPE_TEXT.equals(step.type)) {
            e.sendKeyboardText(step.value == null ? "" : step.value);
        } else if (ShortcutMacro.TYPE_PC.equals(step.type)) {
            e.sendPcAction(step.value == null ? "" : step.value);
        } else if (ShortcutMacro.TYPE_APP.equals(step.type)) {
            e.sendLaunchApp(step.value == null ? "" : step.value);
        } else if (ShortcutMacro.TYPE_MEDIA.equals(step.type)) {
            e.sendMediaKey(step.value == null ? "" : step.value);
        }
    }

    /** 预览页的麦克风/扬声器分贝表：RMS(0..1) → dBFS（显示 -60..0 dB），进度条同区间映射到 0..1000。 */
    private void updateAudioMeter(ProgressBar bar, TextView tv, boolean active, double rms) {
        if (bar == null || tv == null) return;
        if (!active) {
            bar.setProgress(0);
            tv.setText("-- dB");
            tv.setTextColor(Color.parseColor("#98A69A"));
            return;
        }
        double r = Math.max(0.0, Math.min(1.0, rms));
        double db = 20.0 * Math.log10(Math.max(r, 0.000001));
        db = Math.max(-60.0, Math.min(0.0, db));
        tv.setText(String.format(Locale.US, "%.1f dB", db));
        tv.setTextColor(Color.parseColor("#C9F36A"));
        bar.setProgress((int) Math.round((db + 60.0) / 60.0 * 1000.0));
    }

    // ---------------- 快捷键 / 宏 编辑器 ----------------

    private void showMacroEditor(final int editIndex) {
        final boolean isNew = editIndex < 0;
        if (isNew && macroSlots.size() >= ShortcutMacro.MAX_SLOTS) {
            toast("最多 " + ShortcutMacro.MAX_SLOTS + " 个快捷键槽位，可长按删除旧槽位");
            return;
        }
        final ShortcutMacro original = isNew ? null : macroSlots.get(editIndex);
        final List<ShortcutMacro.Step> work = new ArrayList<ShortcutMacro.Step>();
        if (original != null) work.addAll(original.steps);
        final View root = LayoutInflater.from(this).inflate(R.layout.dialog_macro_editor, null);
        final TextView title = (TextView) root.findViewById(R.id.tvMacroEditorTitle);
        final EditText etName = (EditText) root.findViewById(R.id.etMacroName);
        final EditText etInterval = (EditText) root.findViewById(R.id.etMacroInterval);
        final LinearLayout stepsBox = (LinearLayout) root.findViewById(R.id.macroStepsBox);
        final TextView btnAddStep = (TextView) root.findViewById(R.id.btnMacroAddStep);
        final TextView btnDelete = (TextView) root.findViewById(R.id.btnMacroDelete);
        title.setText(isNew ? "添加快捷键 / 宏" : "编辑快捷键 / 宏");
        if (original != null) {
            etName.setText(original.name);
            etInterval.setText(String.valueOf(original.intervalMs));
        } else {
            etInterval.setText(String.valueOf(ShortcutMacro.DEFAULT_INTERVAL_MS));
        }
        final AlertDialog dialog = new AlertDialog.Builder(this).setView(root).create();
        final Runnable[] renderStepsHolder = new Runnable[1];
        final Runnable renderSteps = new Runnable() {
            @Override public void run() {
                stepsBox.removeAllViews();
                if (work.isEmpty()) {
                    TextView empty = new TextView(MainActivity.this);
                    empty.setText("还没有步骤，点下方「＋ 添加步骤」");
                    empty.setTextColor(Color.parseColor("#98A69A"));
                    empty.setTextSize(10f);
                    empty.setGravity(Gravity.CENTER);
                    stepsBox.addView(empty);
                } else {
                    float d = getResources().getDisplayMetrics().density;
                    for (int i = 0; i < work.size(); i++) {
                        final int idx = i;
                        final ShortcutMacro.Step st = work.get(i);
                        LinearLayout row = new LinearLayout(MainActivity.this);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        TextView label = new TextView(MainActivity.this);
                        label.setText((i + 1) + ". " + st.summary());
                        label.setTextSize(11f);
                        label.setTextColor(getResources().getColor(R.color.pb_text));
                        label.setSingleLine(true);
                        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
                        label.setBackgroundResource(R.drawable.bg_tile);
                        label.setPadding((int) (8 * d), (int) (5 * d), (int) (8 * d), (int) (5 * d));
                        label.setClickable(true);
                        label.setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) { editMacroStep(idx, work, renderStepsHolder[0]); }
                        });
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                        row.addView(label, lp);
                        TextView del = new TextView(MainActivity.this);
                        del.setText("×");
                        del.setTextSize(14f);
                        del.setTextColor(getResources().getColor(R.color.pb_err));
                        del.setGravity(Gravity.CENTER);
                        del.setPadding((int) (10 * d), 0, (int) (4 * d), 0);
                        del.setClickable(true);
                        del.setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                if (idx >= 0 && idx < work.size()) work.remove(idx);
                                renderStepsHolder[0].run();
                            }
                        });
                        row.addView(del);
                        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        if (i > 0) rlp.topMargin = (int) (3 * d);
                        stepsBox.addView(row, rlp);
                    }
                }
                btnAddStep.setText(work.isEmpty() ? "＋ 添加步骤"
                        : "＋ 添加步骤（" + work.size() + " / " + ShortcutMacro.MAX_STEPS + "）");
            }
        };
        renderStepsHolder[0] = renderSteps;
        btnAddStep.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showMacroStepTypePicker(-1, work, renderSteps); }
        });
        btnDelete.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!isNew && editIndex >= 0 && editIndex < macroSlots.size()) {
                    macroSlots.remove(editIndex);
                    saveMacros();
                    renderMacros();
                    toast("已删除槽位");
                }
                dialog.dismiss();
            }
        });
        root.findViewById(R.id.btnMacroCancel).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dialog.dismiss(); }
        });
        root.findViewById(R.id.btnMacroSave).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (work.isEmpty()) { toast("请至少添加一个步骤"); return; }
                int interval = ShortcutMacro.DEFAULT_INTERVAL_MS;
                try { interval = Integer.parseInt(etInterval.getText().toString().trim()); } catch (Exception ignore) { }
                interval = ShortcutMacro.clampInterval(interval);
                ShortcutMacro m;
                if (isNew) {
                    if (macroSlots.size() >= ShortcutMacro.MAX_SLOTS) { toast("槽位已满"); return; }
                    m = new ShortcutMacro("");
                    m.steps.addAll(work);
                    m.intervalMs = interval;
                    String name = etName.getText().toString().trim();
                    m.name = name.length() > 0 ? name : m.summary();
                    macroSlots.add(m);
                } else {
                    m = macroSlots.get(editIndex);
                    m.steps.clear();
                    m.steps.addAll(work);
                    m.intervalMs = interval;
                    String name = etName.getText().toString().trim();
                    m.name = name.length() > 0 ? name : m.summary();
                }
                saveMacros();
                renderMacros();
                toast("已保存：" + m.name);
                dialog.dismiss();
            }
        });
        if (isNew) btnDelete.setVisibility(View.GONE);
        renderSteps.run();
        dialog.show();
    }

    private void applyStepEdit(int replaceIdx, List<ShortcutMacro.Step> work, ShortcutMacro.Step step, Runnable rerender) {
        if (replaceIdx >= 0 && replaceIdx < work.size()) {
            work.set(replaceIdx, step);
        } else if (work.size() < ShortcutMacro.MAX_STEPS) {
            work.add(step);
        }
        rerender.run();
    }

    private void editMacroStep(final int replaceIdx, final List<ShortcutMacro.Step> work, final Runnable rerender) {
        if (replaceIdx < 0 || replaceIdx >= work.size()) return;
        ShortcutMacro.Step st = work.get(replaceIdx);
        if (ShortcutMacro.TYPE_KEY.equals(st.type)) {
            showKeyStepPicker(replaceIdx, work, rerender, st.mods, st.vk);
        } else if (ShortcutMacro.TYPE_TEXT.equals(st.type)) {
            showTextStepDialog(replaceIdx, work, rerender, st.value);
        } else if (ShortcutMacro.TYPE_PC.equals(st.type)) {
            showOptionStepDialog(replaceIdx, work, rerender, ShortcutMacro.TYPE_PC, PC_STEP_ACTIONS, "更换电脑动作");
        } else if (ShortcutMacro.TYPE_MEDIA.equals(st.type)) {
            showOptionStepDialog(replaceIdx, work, rerender, ShortcutMacro.TYPE_MEDIA, MEDIA_STEP_ACTIONS, "更换媒体键");
        } else if (ShortcutMacro.TYPE_APP.equals(st.type)) {
            showOptionStepDialog(replaceIdx, work, rerender, ShortcutMacro.TYPE_APP, APP_STEP_ACTIONS, "更换应用");
        }
    }

    private void showMacroStepTypePicker(final int replaceIdx, final List<ShortcutMacro.Step> work, final Runnable rerender) {
        if (replaceIdx < 0 && work.size() >= ShortcutMacro.MAX_STEPS) {
            toast("一个宏最多 " + ShortcutMacro.MAX_STEPS + " 个步骤");
            return;
        }
        final String[] types = { "键盘快捷键（修饰键 + 主键）", "输入文本", "电脑动作（截图 / 窗口 / 任务管理器…）", "媒体键（播放 / 静音…）", "打开应用 / 程序" };
        new AlertDialog.Builder(this)
                .setTitle("添加步骤")
                .setItems(types, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which == 0) showKeyStepPicker(replaceIdx, work, rerender, 0, 'A');
                        else if (which == 1) showTextStepDialog(replaceIdx, work, rerender, "");
                        else if (which == 2) showOptionStepDialog(replaceIdx, work, rerender, ShortcutMacro.TYPE_PC, PC_STEP_ACTIONS, "选择电脑动作");
                        else if (which == 3) showOptionStepDialog(replaceIdx, work, rerender, ShortcutMacro.TYPE_MEDIA, MEDIA_STEP_ACTIONS, "选择媒体键");
                        else showOptionStepDialog(replaceIdx, work, rerender, ShortcutMacro.TYPE_APP, APP_STEP_ACTIONS, "选择应用");
                    }
                })
                .show();
    }

    private void showKeyStepPicker(final int replaceIdx, final List<ShortcutMacro.Step> work, final Runnable rerender,
                                   int initMods, int initVk) {
        ShortcutComboPicker.show(this, replaceIdx >= 0 ? "编辑键盘快捷键" : "选择键盘快捷键",
                initMods, initVk, new ShortcutComboPicker.Callback() {
                    @Override public void onPicked(int mods, int vk) {
                        applyStepEdit(replaceIdx, work, ShortcutMacro.Step.key(mods, vk), rerender);
                    }
                });
    }

    private void showTextStepDialog(final int replaceIdx, final List<ShortcutMacro.Step> work, final Runnable rerender,
                                    String initial) {
        final EditText input = new EditText(this);
        input.setHint("输入要发送到电脑的文字（支持中文）");
        input.setText(initial == null ? "" : initial);
        input.setSingleLine(true);
        input.setTextColor(getResources().getColor(R.color.pb_text));
        input.setHintTextColor(Color.parseColor("#8A968C"));
        input.setBackgroundResource(R.drawable.bg_input);
        float d = getResources().getDisplayMetrics().density;
        input.setPadding((int) (10 * d), (int) (8 * d), (int) (10 * d), (int) (8 * d));
        new AlertDialog.Builder(this)
                .setTitle(replaceIdx >= 0 ? "编辑输入文本" : "输入文本")
                .setView(input)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        String text = input.getText().toString();
                        if (text.length() == 0) {
                            toast("请输入文本");
                        } else {
                            applyStepEdit(replaceIdx, work, ShortcutMacro.Step.text(text), rerender);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showOptionStepDialog(final int replaceIdx, final List<ShortcutMacro.Step> work, final Runnable rerender,
                                      final String type, final String[][] options, String title) {
        String[] labels = new String[options.length];
        for (int i = 0; i < options.length; i++) labels[i] = options[i][0];
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        ShortcutMacro.Step step;
                        if (ShortcutMacro.TYPE_PC.equals(type)) step = ShortcutMacro.Step.pc(options[which][1]);
                        else if (ShortcutMacro.TYPE_MEDIA.equals(type)) step = ShortcutMacro.Step.media(options[which][1]);
                        else step = ShortcutMacro.Step.app(options[which][1]);
                        applyStepEdit(replaceIdx, work, step, rerender);
                    }
                })
                .show();
    }

    private void sendMediaKey(String key) {
        if (engine == null || !engine.isConnected()) {
            toast("未连接电脑");
            return;
        }
        engine.sendMediaKey(key);
    }

    private void sendPcAction(String action) {
        if (engine == null || !engine.isConnected()) {
            toast("未连接电脑");
            return;
        }
        engine.sendPcAction(action);
    }

    private void launchApp(String target, String label) {
        if (engine == null || !engine.isConnected()) {
            toast("未连接电脑");
            return;
        }
        if (engine.sendLaunchApp(target)) {
            toast("已发送：在电脑上启动 " + label);
        }
    }

    private void confirmAction(String title, String message, final String action) {
        if (engine == null || !engine.isConnected()) {
            toast("未连接电脑");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        sendPcAction(action);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void applyVideoConfig(int w, int h, int fps) {
        prefs.setVideoConfig(w, h, fps);
        if (engine != null) {
            engine.setVideoConfig(w, h, fps);
        }
        refreshUi();
    }

    private void applyEnginePref(int pref) {
        prefs.setEnginePref(pref);
        if (engine != null) {
            engine.setEnginePreference(pref);
        }
        refreshUi();
    }

    private void applyMicRate(int rate) {
        prefs.setMicRate(rate);
        if (engine != null) {
            engine.setMicSampleRate(rate);
        }
        refreshUi();
    }

    private void resetDefaults() {
        applyVideoConfig(1280, 720, 30);
        applyEnginePref(0);
        applyMicRate(44100);
        prefs.setSpeakerVolume(0.8f);
        if (engine != null) {
            engine.setSpeakerVolume(0.8f);
        }
        prefs.setAutoReconnect(true);
        if (engine != null) {
            engine.setAutoReconnect(true);
        }
        refreshUi();
        toast("已恢复默认设置（分辨率 720p · 30fps · 44.1kHz · 扬声器 80%）");
    }

    private void openClock() {
        try {
            startActivity(new Intent(MainActivity.this, ClockActivity.class));
        } catch (Throwable t) {
            toast("无法打开时钟：" + t.getMessage());
        }
    }

    private void openPlayer() {
        try {
            startActivity(new Intent(MainActivity.this, PlayerActivity.class));
        } catch (Throwable t) {
            toast("无法打开播放页：" + t.getMessage());
        }
    }

    // ---------------------------------------------------------------------
    // 日志
    // ---------------------------------------------------------------------

    private void appendLog(String line) {
        if (line == null) {
            return;
        }
        final String text = line;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    appendLog(text);
                }
            });
            return;
        }
        synchronized (logLock) {
            while (logRing.size() >= MAX_LOG_LINES) {
                logRing.pollFirst();
            }
            logRing.addLast(text);
        }
        logDirty = true;
        tvLogCount.setText(logRing.size() + " 条");
        if (currentPage == 5) {
            flushLogs();
        }
    }

    private void flushLogs() {
        if (!logDirty) {
            return;
        }
        logDirty = false;
        StringBuilder sb = new StringBuilder();
        synchronized (logLock) {
            for (String s : logRing) {
                sb.append(s).append('\n');
            }
            if (logRing.isEmpty()) {
                sb.append("—— 暂无日志 ——");
            }
        }
        tvLogs.setText(sb.toString());
        logScroll.post(new Runnable() {
            @Override
            public void run() {
                logScroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    // ---------------------------------------------------------------------
    // 扫码结果 / PIN 对话框 / 权限
    // ---------------------------------------------------------------------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_QR && resultCode == RESULT_OK && data != null) {
            String ip = data.getStringExtra(QrScanActivity.EXTRA_IP);
            int port = data.getIntExtra(QrScanActivity.EXTRA_PORT, Prefs.DEFAULT_PORT);
            String pin = data.getStringExtra(QrScanActivity.EXTRA_PIN);
            String name = data.getStringExtra(QrScanActivity.EXTRA_NAME);
            String bt = data.getStringExtra(QrScanActivity.EXTRA_BT);
            String btName = data.getStringExtra(QrScanActivity.EXTRA_BT_NAME);
            boolean hasWifi = ip != null && ip.trim().length() > 0;
            boolean hasBt = bt != null && bt.trim().length() > 0;
            if (!hasWifi && !hasBt) {
                return;
            }
            if (hasWifi) {
                etHost.setText(ip);
                etPort.setText(String.valueOf(port));
                prefs.setHost(ip);
                prefs.setPort(port);
            }
            if (pin != null && pin.length() > 0) {
                pinSyncGuard = true;
                etPin.setText(pin);
                etSettingsPin.setText(pin);
                pinSyncGuard = false;
                prefs.setPin(pin);
            }
            if (hasBt && engine != null) {
                // 蓝牙地址落盘（engine.setBtDeviceAddress 内部同时写 prefs）
                engine.setBtDeviceAddress(bt.trim());
            }
            String pcName = (name != null && name.length() > 0) ? name : (hasWifi ? ip : bt);
            toast("已读取配对信息：" + pcName + (hasBt ? "（含蓝牙链路）" : ""));
            if (hasWifi && hasBt) {
                // 二维码同时带 Wi-Fi 与蓝牙：让用户选这次走哪条链路（或两条并行）
                showQrLinkChoice(ip, port, bt.trim(), btName, pcName);
            } else if (hasWifi) {
                applyQrLinkChoice(ChannelScheduler.LINK_WIFI, ip, port);
            } else {
                applyQrLinkChoice(ChannelScheduler.LINK_BT, ip, port);
            }
        }
    }

    /** 二维码同时带 Wi-Fi 局域网与蓝牙信息时，选择本次连接方式。 */
    private void showQrLinkChoice(final String ip, final int port, final String bt, String btName, String pcName) {
        String btLabel = (btName != null && btName.length() > 0 ? btName + " · " : "") + bt;
        final String[] labels = new String[] {
                "Wi-Fi 局域网（" + ip + ":" + port + "）",
                "蓝牙（" + btLabel + "）",
                "Wi-Fi + 蓝牙（双链路并行）"
        };
        new AlertDialog.Builder(this)
                .setTitle("选择连接方式 · " + pcName)
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            applyQrLinkChoice(ChannelScheduler.LINK_WIFI, ip, port);
                        } else if (which == 1) {
                            applyQrLinkChoice(ChannelScheduler.LINK_BT, ip, port);
                        } else {
                            applyQrLinkChoice("wifi+bt", ip, port);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 按二维码选定的链路组合发起连接：wifi / bt / wifi+bt。 */
    private void applyQrLinkChoice(String combo, String ip, int port) {
        if (engine == null) {
            return;
        }
        java.util.Set<String> links = new java.util.HashSet<String>();
        if (ChannelScheduler.LINK_WIFI.equals(combo)) {
            links.add(ChannelScheduler.LINK_WIFI);
        } else if (ChannelScheduler.LINK_BT.equals(combo)) {
            links.add(ChannelScheduler.LINK_BT);
        } else {
            links.add(ChannelScheduler.LINK_WIFI);
            links.add(ChannelScheduler.LINK_BT);
        }
        if (links.contains(ChannelScheduler.LINK_BT)) {
            String mac = engine.getBtDeviceAddress();
            if (mac == null || mac.trim().length() == 0) mac = prefs.getBtDeviceAddress();
            if (mac == null || mac.trim().length() == 0) {
                toast("未读取到电脑蓝牙地址：请在电脑端重新生成二维码，或手动选择已配对电脑蓝牙");
                return;
            }
            if (!hasBtConnectPermission()) {
                requestNeededPermissions();
            }
        }
        final int targetMode = links.contains(ChannelScheduler.LINK_WIFI)
                ? BridgeEngine.MODE_WIFI : BridgeEngine.MODE_BT;
        enabledLinks.clear();
        enabledLinks.addAll(links);
        engine.setEnabledLinks(enabledLinks);
        homePanel = targetMode == BridgeEngine.MODE_BT ? 2 : 0;
        lastModeSeen = targetMode;
        etHost.setText(targetMode == BridgeEngine.MODE_USB ? usbHostLabel() : prefs.getHost());
        final Runnable doConnect = new Runnable() {
            @Override
            public void run() {
                if (engine == null || engine.isBusy()) return;
                engine.connect();
                refreshUi();
            }
        };
        if (engine.getState() != BridgeEngine.STATE_IDLE) {
            engine.disconnect();
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (engine == null || engine.getState() != BridgeEngine.STATE_IDLE) return;
                    engine.setMode(targetMode);
                    prefs.setMode(targetMode);
                    doConnect.run();
                }
            }, 400);
        } else {
            engine.setMode(targetMode);
            prefs.setMode(targetMode);
            handler.postDelayed(doConnect, 150);
        }
        refreshUi();
    }

    private void showPinDialog(String code, String message) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        boolean required = "pin_required".equals(code);
        String title = required ? "需要连接 PIN" : "PIN 不正确";
        String msg = message != null && message.length() > 0 ? message : (required ? "该电脑需要 PIN 校验" : "PIN 错误，请重新输入");
        // 单实例复用：弹窗已显示时只更新提示并恢复输入，绝不叠出第二个弹窗
        if (pinDialog != null && pinDialog.isShowing()) {
            TextView tv = (TextView) pinDialog.findViewById(android.R.id.message);
            if (tv != null) {
                tv.setText(msg);
            }
            if (pinDialogInput != null) {
                pinDialogInput.setEnabled(true);
            }
            if (pinDialogOk != null) {
                pinDialogOk.setEnabled(true);
                pinDialogOk.setText("连接");
            }
            return;
        }
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setHint("请输入电脑端显示的连接 PIN");
        input.setSingleLine(true);
        input.setText(prefs.getPin());
        input.setSelection(input.getText().length());
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setView(input)
                .setPositiveButton("连接", null)
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        // 取消即停止本次连接尝试，避免自动重连把弹窗再次弹出来
                        if (engine != null) {
                            engine.disconnect();
                        }
                    }
                })
                .setCancelable(false)
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                final AlertDialog ad = (AlertDialog) d;
                Button ok = ad.getButton(DialogInterface.BUTTON_POSITIVE);
                ok.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        String pin = input.getText().toString().trim();
                        TextView tv = (TextView) ad.findViewById(android.R.id.message);
                        if (pin.length() == 0) {
                            if (tv != null) {
                                tv.setText("请输入 PIN 后再连接");
                            }
                            return;
                        }
                        pinSyncGuard = true;
                        etPin.setText(pin);
                        etSettingsPin.setText(pin);
                        pinSyncGuard = false;
                        prefs.setPin(pin);
                        if (engine == null) {
                            ad.dismiss();
                            return;
                        }
                        if (tv != null) {
                            tv.setText("正在校验 PIN…");
                        }
                        ok.setEnabled(false);
                        input.setEnabled(false);
                        engine.setPin(pin);
                        boolean sent = engine.retryPin(pin);
                        if (!sent) {
                            if (tv != null) {
                                tv.setText("连接已断开，请检查连接设置后重试");
                            }
                            ok.setEnabled(true);
                            input.setEnabled(true);
                        }
                    }
                });
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (pinDialog == d) {
                    pinDialog = null;
                    pinDialogInput = null;
                    pinDialogOk = null;
                }
            }
        });
        pinDialog = dialog;
        pinDialogInput = input;
        dialog.show();
        pinDialogOk = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
    }

    // ---------------------------------------------------------------------
    // 剪贴板双向同步 / 电脑截图存相册
    // ---------------------------------------------------------------------

    private String readClipboardText() {
        try {
            if (clipboardManager == null || !clipboardManager.hasPrimaryClip()) {
                return "";
            }
            ClipData clip = clipboardManager.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return "";
            }
            CharSequence cs = clip.getItemAt(0).coerceToText(this);
            return cs == null ? "" : cs.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 收到电脑剪贴板文本 → 写入手机系统剪贴板（带防回环）。 */
    private void applyClipboardFromPc(String text) {
        if (prefs == null || !prefs.isClipboardSync()) {
            return;
        }
        if (text == null || text.length() == 0) {
            return;
        }
        String cur = readClipboardText();
        if (text.equals(cur)) {
            lastSyncedClipboard = text;
            return;
        }
        lastSyncedClipboard = text;
        clipboardApplyGuard = true;
        try {
            if (clipboardManager != null) {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("PhoneBridge", text));
            }
        } catch (Throwable t) {
            Log.w(TAG, "写入手机剪贴板失败: " + t.getMessage());
        } finally {
            clipboardApplyGuard = false;
        }
        String preview = text.replace('\n', ' ').replace('\r', ' ');
        if (preview.length() > 18) {
            preview = preview.substring(0, 18) + "…";
        }
        toast("已同步电脑剪贴板：" + preview);
    }

    /** 收到电脑回传的截图数据 → 保存到手机相册（Pictures/PhoneBridge）。 */
    private void handlePcScreenshot(final byte[] data, final String error) {
        if (error != null && error.length() > 0) {
            toast("电脑截屏失败：" + error);
            return;
        }
        if (data == null || data.length == 0) {
            toast("电脑截屏失败：未收到图片数据");
            return;
        }
        toast("已收到电脑截图，正在保存到相册…");
        final Context appCtx = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final String name = "PC_Screenshot_"
                            + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
                    final String saved = GallerySaver.saveJpeg(appCtx, data, name);
                    Log.i(TAG, "电脑截图已保存到相册: " + saved + "（" + data.length + " 字节）");
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            toast("电脑截图已保存到相册：Pictures/PhoneBridge");
                        }
                    });
                } catch (final Throwable t) {
                    Log.w(TAG, "保存电脑截图失败: " + t.getMessage());
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            toast("保存电脑截图失败：" + t.getMessage());
                        }
                    });
                }
            }
        }, "pb-save-screenshot").start();
    }

    private void requestNeededPermissions() {
        List<String> req = new ArrayList<String>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.CAMERA);
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.RECORD_AUDIO);
        }
        // Android 6~9 保存电脑截图到公共相册目录需要写外部存储权限（Android 10+ 走 MediaStore 无需权限）
        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.BLUETOOTH_SCAN);
            }
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            req.add("android.permission.POST_NOTIFICATIONS");
        }
        if (req.isEmpty()) {
            return;
        }
        try {
            requestPermissions(req.toArray(new String[req.size()]), REQ_PERMISSIONS);
        } catch (Throwable t) {
            Log.w(TAG, "申请权限失败: " + t);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) {
            return;
        }
        boolean camOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        boolean micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (!camOk || !micOk) {
            StringBuilder sb = new StringBuilder("权限未完整授予：");
            if (!camOk) {
                sb.append("相机 ");
            }
            if (!micOk) {
                sb.append("麦克风 ");
            }
            sb.append("。开启摄像头/麦克风时会失败，请到系统设置中授权。");
            toast(sb.toString());
        }
        refreshUi();
    }

    // ---------------------------------------------------------------------
    // 工具
    // ---------------------------------------------------------------------

    @Override
    public void onBackPressed() {
        if (currentPage != 0) {
            setPage(0);
            return;
        }
        super.onBackPressed();
    }

    private void toast(String msg) {
        try {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignore) {
            // ignore
        }
    }

    private static String kbps(double v) {
        if (v >= 1000) {
            return String.format(Locale.US, "%.1f Mbps", v / 1000.0);
        }
        return Math.round(v) + " kbps";
    }

    private static String fmtNet(double kbps) {
        if (kbps >= 1000) {
            return String.format(Locale.US, "%.1f Mbps", kbps / 1000.0);
        }
        return String.format(Locale.US, "%.0f kbps", kbps);
    }

    private static String fmtNetShort(double kbps) {
        if (kbps >= 1000) {
            return String.format(Locale.US, "%.1fM", kbps / 1000.0);
        }
        return Math.round(kbps) + "K";
    }

    private static String formatBytes(long b) {
        if (b < 1024) {
            return b + " B";
        }
        if (b < 1024 * 1024) {
            return String.format(Locale.US, "%.1f KB", b / 1024.0);
        }
        if (b < 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024));
        }
        return String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024 * 1024));
    }

    private static String formatUptimeSec(long sec) {
        long s = Math.max(0, sec);
        long d = s / 86400;
        long h = (s % 86400) / 3600;
        long m = (s % 3600) / 60;
        if (d > 0) {
            return String.format(Locale.US, "%dd %02dh %02dm", d, h, m);
        }
        return String.format(Locale.US, "%dh %02dm", h, m);
    }

    private static String formatDuration(long ms) {
        long s = Math.max(0, ms / 1000);
        long h = s / 3600;
        long m = (s % 3600) / 60;
        long sec = s % 60;
        if (h > 0) {
            return String.format(Locale.US, "%dh %02dm %02ds", h, m, sec);
        }
        return String.format(Locale.US, "%02dm %02ds", m, sec);
    }

    /** 当前会话统计的轻量快照。 */
    private static final class BridgeConnectionStats {
        final double fps;
        final double videoKbps;
        final double audioKbps;
        final long bytesSent;
        final long bytesReceived;
        final long droppedVideo;
        final long droppedAudio;
        final long captureDrops;

        BridgeConnectionStats(BridgeEngine e, boolean connected) {
            BridgeConnection.StatsSnapshot s = connected && e != null ? e.getStats() : null;
            if (s == null) {
                fps = 0;
                videoKbps = 0;
                audioKbps = 0;
                bytesSent = 0;
                bytesReceived = 0;
                droppedVideo = 0;
                droppedAudio = 0;
                captureDrops = 0;
            } else {
                fps = s.fps;
                videoKbps = s.videoKbps;
                audioKbps = s.audioKbps;
                bytesSent = s.bytesSent;
                bytesReceived = s.bytesReceived;
                droppedVideo = s.droppedVideo;
                droppedAudio = s.droppedAudio;
                captureDrops = e.getVideoCaptureDrops();
            }
        }
    }

    /** 文本比较小工具。 */
    private static final class Texts {
        static boolean eq(CharSequence a, CharSequence b) {
            if (a == null) {
                return b == null;
            }
            return a.toString().equals(b == null ? null : b.toString());
        }
    }

    /** 手机物理音量键映射为双端同步音量（避免只改手机本地导致两侧不一致）。 */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (engine != null) {
                engine.adjustVolume(keyCode == KeyEvent.KEYCODE_VOLUME_UP ? 0.05f : -0.05f);
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }
}

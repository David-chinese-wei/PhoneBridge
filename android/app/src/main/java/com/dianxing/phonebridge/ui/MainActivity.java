package com.dianxing.phonebridge.ui;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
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
 * 右侧竖向导航 + 左侧横向滑动页面（总览 / 监控 / 预览 / 遥控 / 应用 / 设置 / 日志）。
 * 另含两个独立模块：翻页时钟 ClockActivity、横版音乐播放器 PlayerActivity。
 */
public class MainActivity extends Activity {
    private static final String TAG = "Main";
    private static final int REQ_PERMISSIONS = 101;
    private static final int REQ_QR = 102;
    private static final int MAX_LOG_LINES = 200;
    private static final int PAGE_COUNT = 8;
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

    // 总览
    private TextView tvPcLiveBadge, tvPcCpu, tvPcCpuHint, tvPcMem, tvPcUptime, tvPcMode, tvPcName;
    private TextView tvStatMem, tvStatMemUsed, tvStatDown, tvStatUp, tvStatDisk, tvStatFreq, tvStatCores;
    private SparklineView sparkCpu;
    private final ArrayDeque<Float> cpuHistory = new ArrayDeque<Float>();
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
    private View tileClock, tilePlayer, tileRemote, tileMonitor, tileApps;
    private TextView tvClockMini, tvPlayerMini;

    // 监控
    private TextView tvTrendCpu, tvMonCpu, tvMonFreq, tvMonCores, tvMonUptime;
    private TextView tvMonRtt, tvMonVideoKbps, tvMonAudioKbps, tvMonFps, tvMonDropVideo, tvMonDropAudio;
    private TextView tvMonMemUsed, tvMonMemFree, tvMonMemTotal;
    private TextView tvMonNetDown, tvMonNetUp, tvMonDiskFree, tvMonDiskTotal, tvMonSysInfo;
    private SparklineView sparkCpuBig;

    // 预览
    private SurfaceView svPreview;
    private TextView tvPreviewHint, tvChipRes, tvChipFps, tvChipEngine, tvCameraState, tvCameraHint;
    private TextView btnSwitchCam, btnTorch, btnPreviewScan;
    private Switch swVideo, swMic, swSpeaker;
    private TextView tvVideoState, tvMicState, tvSpeakerState;

    // 遥控
    private TextView tvMediaBadge, tvMediaStatus, tvMediaHint;
    private TextView btnPrev, btnPlayPause, btnNext, btnMute, btnEnableSpeaker;
    private TextView tvPcVolumeVal;
    private SeekBar sbPcVolume;
    private TextView btnPcLock, btnPcDesktop, btnPcTaskMgr, btnPcSleep, btnPcRestart, btnPcShutdown;
    // 遥控页 · 自定义快捷槽位
    private LinearLayout hkSlotRows;
    private TextView btnAddShortcut, btnResetShortcuts;
    private final List<String[]> shortcutDefs = new ArrayList<String[]>();
    private TextView tvRemoteRtt, tvRemoteUptime, tvRemoteStats, tvRemoteTraffic;

    // 应用
    private TextView btnAppBrowser, btnAppVscode, btnAppBlender, btnAppTerminal, btnAppExplorer, btnAppSettings;
    private TextView btnPowerLock, btnPowerSleep, btnPowerRestart, btnPowerShutdown;

    // 设置
    private TextView opt480, opt720, opt1080, optFps15, optFps24, optFps30;
    private TextView optEngAuto, optEngCam1, optEngCam2;
    private TextView optRate16, optRate44, optRate48;
    private TextView tvSpeakerVolumeVal;
    private SeekBar sbSpeakerVolume;
    private EditText etSettingsPin;
    private Switch swAutoReconnect;
    private TextView tvAboutInfo;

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

    // 多链路分流页（v2 · 车机式卡片 + 三通道激活中心）
    private TextView tvLinksHint;
    private LinearLayout linkLaneContainer;
    private final TextView[][] routeButtons = new TextView[3][3]; // 行=video/mic/speaker, 列=wifi/usb/bt
    private SeekBar seekVideoQuota;
    private TextView tvVideoQuota;
    private Switch swAudioPriority;
    private TextView btnApplyPlan;
    private final TextView[] linkToggleButtons = new TextView[3];
    private EditText etBtMac;
    private TextView btnApplyLinks;
    private TextView tvTmCpu, tvTmGpu, tvTmMem, tvTmDisk, tvTmNet, tvTmSource;
    private final LinearLayout[] linkLaneCards = new LinearLayout[3];
    private final TextView[][] linkLaneRows = new TextView[3][3]; // [卡][状态/速率/元信息]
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
    private boolean seekPcGuard = false;
    private boolean seekSpkGuard = false;
    private String lastPeerSig = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
    private final SimpleDateFormat headerDateTimeFmt = new SimpleDateFormat("HH:mm:ss EEEE · MM月dd日", Locale.CHINA);

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            handler.postDelayed(this, 600);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        setContentView(R.layout.activity_main);
        bindViews();
        setupPager();
        loadPrefsIntoViews();
        setupListeners();
        loadShortcuts();
        renderShortcutSlots();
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
        navViews[3] = findViewById(R.id.navRemote);
        navViews[4] = findViewById(R.id.navApps);
        navViews[5] = findViewById(R.id.navSettings);
        navViews[6] = findViewById(R.id.navLogs);
        navViews[7] = findViewById(R.id.navLinks);
        int[] glyphIds = { R.id.navHomeGlyph, R.id.navMonitorGlyph, R.id.navCameraGlyph, R.id.navRemoteGlyph,
                R.id.navAppsGlyph, R.id.navSettingsGlyph, R.id.navLogsGlyph, R.id.navLinksGlyph };
        int[] labelIds = { R.id.navHomeLabel, R.id.navMonitorLabel, R.id.navCameraLabel, R.id.navRemoteLabel,
                R.id.navAppsLabel, R.id.navSettingsLabel, R.id.navLogsLabel, R.id.navLinksLabel };
        for (int i = 0; i < PAGE_COUNT; i++) {
            navGlyphs[i] = (TextView) findViewById(glyphIds[i]);
            navLabels[i] = (TextView) findViewById(labelIds[i]);
        }

        // 总览
        tvPcLiveBadge = (TextView) findViewById(R.id.tvPcLiveBadge);
        tvPcCpu = (TextView) findViewById(R.id.tvPcCpu);
        tvPcCpuHint = (TextView) findViewById(R.id.tvPcCpuHint);
        tvPcMem = (TextView) findViewById(R.id.tvPcMem);
        tvPcUptime = (TextView) findViewById(R.id.tvPcUptime);
        tvPcMode = (TextView) findViewById(R.id.tvPcMode);
        tvPcName = (TextView) findViewById(R.id.tvPcName);
        tvStatMem = (TextView) findViewById(R.id.tvStatMem);
        tvStatMemUsed = (TextView) findViewById(R.id.tvStatMemUsed);
        tvStatDown = (TextView) findViewById(R.id.tvStatDown);
        tvStatUp = (TextView) findViewById(R.id.tvStatUp);
        tvStatDisk = (TextView) findViewById(R.id.tvStatDisk);
        tvStatFreq = (TextView) findViewById(R.id.tvStatFreq);
        tvStatCores = (TextView) findViewById(R.id.tvStatCores);
        sparkCpu = (SparklineView) findViewById(R.id.sparkCpu);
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
        tileRemote = findViewById(R.id.tileRemote);
        tileMonitor = findViewById(R.id.tileMonitor);
        tileApps = findViewById(R.id.tileApps);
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
        btnPreviewScan = (TextView) findViewById(R.id.btnPreviewScan);
        swVideo = (Switch) findViewById(R.id.swVideo);
        swMic = (Switch) findViewById(R.id.swMic);
        swSpeaker = (Switch) findViewById(R.id.swSpeaker);
        tvVideoState = (TextView) findViewById(R.id.tvVideoState);
        tvMicState = (TextView) findViewById(R.id.tvMicState);
        tvSpeakerState = (TextView) findViewById(R.id.tvSpeakerState);

        // 遥控
        tvMediaBadge = (TextView) findViewById(R.id.tvMediaBadge);
        tvMediaStatus = (TextView) findViewById(R.id.tvMediaStatus);
        tvMediaHint = (TextView) findViewById(R.id.tvMediaHint);
        btnPrev = (TextView) findViewById(R.id.btnPrev);
        btnPlayPause = (TextView) findViewById(R.id.btnPlayPause);
        btnNext = (TextView) findViewById(R.id.btnNext);
        btnMute = (TextView) findViewById(R.id.btnMute);
        btnEnableSpeaker = (TextView) findViewById(R.id.btnEnableSpeaker);
        tvPcVolumeVal = (TextView) findViewById(R.id.tvPcVolumeVal);
        sbPcVolume = (SeekBar) findViewById(R.id.sbPcVolume);
        btnPcLock = (TextView) findViewById(R.id.btnPcLock);
        btnPcDesktop = (TextView) findViewById(R.id.btnPcDesktop);
        btnPcTaskMgr = (TextView) findViewById(R.id.btnPcTaskMgr);
        btnPcSleep = (TextView) findViewById(R.id.btnPcSleep);
        btnPcRestart = (TextView) findViewById(R.id.btnPcRestart);
        btnPcShutdown = (TextView) findViewById(R.id.btnPcShutdown);
        hkSlotRows = (LinearLayout) findViewById(R.id.hkSlotRows);
        btnAddShortcut = (TextView) findViewById(R.id.btnAddShortcut);
        btnResetShortcuts = (TextView) findViewById(R.id.btnResetShortcuts);
        tvRemoteRtt = (TextView) findViewById(R.id.tvRemoteRtt);
        tvRemoteUptime = (TextView) findViewById(R.id.tvRemoteUptime);
        tvRemoteStats = (TextView) findViewById(R.id.tvRemoteStats);
        tvRemoteTraffic = (TextView) findViewById(R.id.tvRemoteTraffic);

        // 应用
        btnAppBrowser = (TextView) findViewById(R.id.btnAppBrowser);
        btnAppVscode = (TextView) findViewById(R.id.btnAppVscode);
        btnAppBlender = (TextView) findViewById(R.id.btnAppBlender);
        btnAppTerminal = (TextView) findViewById(R.id.btnAppTerminal);
        btnAppExplorer = (TextView) findViewById(R.id.btnAppExplorer);
        btnAppSettings = (TextView) findViewById(R.id.btnAppSettings);
        btnPowerLock = (TextView) findViewById(R.id.btnPowerLock);
        btnPowerSleep = (TextView) findViewById(R.id.btnPowerSleep);
        btnPowerRestart = (TextView) findViewById(R.id.btnPowerRestart);
        btnPowerShutdown = (TextView) findViewById(R.id.btnPowerShutdown);

        // 设置
        opt480 = (TextView) findViewById(R.id.opt480);
        opt720 = (TextView) findViewById(R.id.opt720);
        opt1080 = (TextView) findViewById(R.id.opt1080);
        optFps15 = (TextView) findViewById(R.id.optFps15);
        optFps24 = (TextView) findViewById(R.id.optFps24);
        optFps30 = (TextView) findViewById(R.id.optFps30);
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
        tvAboutInfo = (TextView) findViewById(R.id.tvAboutInfo);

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
        linkLaneContainer = (LinearLayout) findViewById(R.id.linkLaneContainer);
        int[][] routeIds = {
                { R.id.btnRouteVideoWifi, R.id.btnRouteVideoUsb, R.id.btnRouteVideoBt },
                { R.id.btnRouteMicWifi, R.id.btnRouteMicUsb, R.id.btnRouteMicBt },
                { R.id.btnRouteSpkWifi, R.id.btnRouteSpkUsb, R.id.btnRouteSpkBt },
        };
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                final int rr = r, cc = c;
                routeButtons[r][c] = (TextView) findViewById(routeIds[r][c]);
                routeButtons[r][c].setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        routeMatrix[rr][cc] = !routeMatrix[rr][cc];
                        // 至少保留一条链路
                        boolean any = false;
                        for (int k = 0; k < 3; k++) any |= routeMatrix[rr][k];
                        if (!any) routeMatrix[rr][cc] = true;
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

        int[] linkIds = { R.id.btnLinkWifi, R.id.btnLinkUsb, R.id.btnLinkBt };
        for (int c = 0; c < 3; c++) {
            final int idx = c;
            linkToggleButtons[c] = (TextView) findViewById(linkIds[c]);
            linkToggleButtons[c].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String key = ChannelScheduler.ALL_LINKS[idx];
                    boolean turnedOn = false;
                    if (enabledLinks.contains(key)) {
                        if (enabledLinks.size() > 1) enabledLinks.remove(key);
                    } else {
                        enabledLinks.add(key);
                        turnedOn = true;
                    }
                    updateLinkToggleButtons();
                    // 多选链路：点一下即应用并按新组合重连，不再需要再找「应用」按钮
                    if (btnApplyLinks != null) btnApplyLinks.performClick();
                }
            });
        }
        updateLinkToggleButtons();
        etBtMac = (EditText) findViewById(R.id.etBtMac);
        etBtMac.setText(prefs.getBtDeviceAddress());
        etBtMac.setFocusable(false);
        etBtMac.setClickable(true);
        etBtMac.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showBondedBtPicker(); }
        });
        btnApplyLinks = (TextView) findViewById(R.id.btnApplyLinks);
        btnApplyLinks.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (engine != null) {
                    String btMac = etBtMac.getText().toString().trim();
                    if (enabledLinks.contains(ChannelScheduler.LINK_BT) && btMac.length() == 0) {
                        toast("已选蓝牙：请先点 MAC 框选择已配对的电脑蓝牙");
                        showBondedBtPicker();
                        return;
                    }
                    engine.setEnabledLinks(enabledLinks);
                    engine.setBtDeviceAddress(btMac);
                    // 组合含 Wi-Fi 且不含 USB 时，确保有可用的局域网电脑 IP
                    if (enabledLinks.contains(ChannelScheduler.LINK_WIFI)
                            && !enabledLinks.contains(ChannelScheduler.LINK_USB)) {
                        String host = etHost != null ? etHost.getText().toString().trim() : "";
                        if (host.length() == 0 || "127.0.0.1".equals(host) || "localhost".equals(host)) {
                            host = prefs.getHost();
                        }
                        if (host.length() == 0 || "127.0.0.1".equals(host) || "localhost".equals(host)) {
                            toast("已保存链路组合，但 Wi-Fi 电脑 IP 未填写，无法立即连接");
                            refreshUi();
                            return;
                        }
                        prefs.setHost(host);
                    }
                    int target = enabledLinks.contains(ChannelScheduler.LINK_USB)
                            ? BridgeEngine.MODE_USB
                            : (enabledLinks.contains(ChannelScheduler.LINK_WIFI)
                                ? BridgeEngine.MODE_WIFI : BridgeEngine.MODE_BT);
                    // 多选组合即时生效：断开当前会话并按新组合重连，不再只保存不生效
                    boolean wasBusy = engine.getState() != BridgeEngine.STATE_IDLE;
                    if (wasBusy) engine.disconnect();
                    engine.setMode(target);
                    prefs.setMode(target);
                    homePanel = target == BridgeEngine.MODE_USB ? 1 : (target == BridgeEngine.MODE_BT ? 2 : 0);
                    lastModeSeen = target;
                    if (pendingLinkSwitch != null) handler.removeCallbacks(pendingLinkSwitch);
                    pendingLinkSwitch = new Runnable() {
                        @Override public void run() {
                            pendingLinkSwitch = null;
                            if (engine == null || engine.isBusy()) return;
                            engine.connect();
                            // 连接建立后静默下发分流计划，不弹第二条 toast 覆盖提示
                            handler.postDelayed(new Runnable() {
                                @Override public void run() {
                                    if (engine != null && engine.isConnected()) {
                                        engine.sendLinkPlan(buildLinkPlan());
                                    }
                                }
                            }, 1200);
                            refreshUi();
                        }
                    };
                    handler.postDelayed(pendingLinkSwitch, wasBusy ? 400 : 0);
                    toast("已应用链路组合 " + enabledLinksLabel() + "，正在连接…");
                }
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

        tvTmCpu = (TextView) findViewById(R.id.tvTmCpu);
        tvTmGpu = (TextView) findViewById(R.id.tvTmGpu);
        tvTmMem = (TextView) findViewById(R.id.tvTmMem);
        tvTmDisk = (TextView) findViewById(R.id.tvTmDisk);
        tvTmNet = (TextView) findViewById(R.id.tvTmNet);
        tvTmSource = (TextView) findViewById(R.id.tvTmSource);
    }

    private void updateRouteButtons() {
        String[] names = { "Wi-Fi", "USB", "蓝牙" };
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                routeButtons[r][c].setText(names[c]);
                routeButtons[r][c].setBackgroundResource(routeMatrix[r][c] ? R.drawable.bg_option_on : R.drawable.bg_option);
                routeButtons[r][c].setTextColor(getResources().getColor(routeMatrix[r][c] ? R.color.pb_dark_text : R.color.pb_muted));
            }
        }
    }

    private void updateLinkToggleButtons() {
        for (int c = 0; c < 3; c++) {
            boolean on = enabledLinks.contains(ChannelScheduler.ALL_LINKS[c]);
            linkToggleButtons[c].setBackgroundResource(on ? R.drawable.bg_option_on : R.drawable.bg_option);
            linkToggleButtons[c].setTextColor(getResources().getColor(on ? R.color.pb_dark_text : R.color.pb_muted));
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
                            etBtMac.setText(addr);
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
                state = connected ? "已选 · 待激活" : "已选 · 未连接";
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
        disallowPagerIntercept(sbPcVolume);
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
        // 预览页相机画面下方常驻「扫码连接电脑」：已连接时也可见，扫码后走同一套 REQ_QR 处理逻辑
        if (btnPreviewScan != null) {
            btnPreviewScan.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    btnScan.performClick();
                }
            });
        }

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
        tileRemote.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setPage(3);
            }
        });
        tileMonitor.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setPage(1);
            }
        });
        tileApps.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setPage(4);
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

        // 反控：媒体键
        btnPrev.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey("prev");
            }
        });
        btnPlayPause.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey("play_pause");
            }
        });
        btnNext.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey("next");
            }
        });
        btnMute.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey("mute");
            }
        });
        btnEnableSpeaker.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (engine != null) {
                    engine.setSpeakerEnabled(true);
                }
            }
        });
        sbPcVolume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && !seekPcGuard) {
                    tvPcVolumeVal.setText(progress + "%");
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (engine != null) {
                    engine.setPcVolume(seekBar.getProgress() / 100f);
                }
            }
        });
        btnPcLock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmAction("锁定电脑", "将立即锁定 Windows 会话，确定继续？", "lock");
            }
        });
        btnPcDesktop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendPcAction("show_desktop");
            }
        });
        btnPcTaskMgr.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendPcAction("task_manager");
            }
        });
        btnPcSleep.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmAction("电脑睡眠", "将让电脑进入睡眠状态，确定继续？", "sleep");
            }
        });
        btnPcRestart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmAction("重启电脑", "电脑将立即重启，未保存的工作会丢失。确定继续？", "restart");
            }
        });
        btnPcShutdown.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmAction("关闭电脑", "电脑将立即关机，未保存的工作会丢失。确定继续？", "shutdown");
            }
        });
        btnAddShortcut.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAddShortcutDialog(-1);
            }
        });
        btnResetShortcuts.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                shortcutDefs.clear();
                shortcutDefs.addAll(defaultShortcuts());
                saveShortcuts();
                renderShortcutSlots();
                toast("快捷槽位已恢复默认");
            }
        });

        // 应用启动器
        btnAppBrowser.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchApp("browser", "浏览器");
            }
        });
        btnAppVscode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchApp("vscode", "VS Code");
            }
        });
        btnAppBlender.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchApp("blender", "Blender");
            }
        });
        btnAppTerminal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchApp("terminal", "终端");
            }
        });
        btnAppExplorer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchApp("explorer", "文件管理");
            }
        });
        btnAppSettings.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchApp("settings", "系统设置");
            }
        });

        // 电源操作
        btnPowerLock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmAction("锁定电脑", "将立即锁定 Windows 会话，确定继续？", "lock");
            }
        });
        btnPowerSleep.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmAction("电脑睡眠", "将让电脑进入睡眠状态，确定继续？", "sleep");
            }
        });
        btnPowerRestart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmAction("重启电脑", "电脑将立即重启，未保存的工作会丢失。确定继续？", "restart");
            }
        });
        btnPowerShutdown.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmAction("关闭电脑", "电脑将立即关机，未保存的工作会丢失。确定继续？", "shutdown");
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
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(ticker);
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
    protected void onDestroy() {
        handler.removeCallbacks(ticker);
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
                @Override public void run() { refreshUi(); }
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
    };

    // ---------------------------------------------------------------------
    // 页面切换 / 导航样式
    // ---------------------------------------------------------------------

    private void setPage(int index) {
        if (index < 0 || index >= PAGE_COUNT) {
            return;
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
        if (index == 6) {
            logDirty = true;
            flushLogs();
        }
        refreshUi();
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
        refreshRemote(e, connected, msFresh, ms, speakerOn);
        refreshSettings();
        refreshModuleTiles(connected, msFresh, ms, speakerOn);
        refreshLinks(e, connected, pcFresh, pc, msFresh, ms);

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
            }
            tvPcCpu.setText(Math.round(pc.cpuPercent) + "%");
            tvPcCpuHint.setText("实时采样 · 最近 60 点趋势");
            tvPcName.setText(pc.pcName != null && pc.pcName.length() > 0 ? pc.pcName : "");
            if (pc.memTotalMb > 0) {
                tvPcMem.setText(String.format(Locale.US, "%.1f / %.1f GB", pc.memUsedMb / 1024.0, pc.memTotalMb / 1024.0));
                tvStatMem.setText(String.format(Locale.US, "%.1f%%", pc.memUsedMb * 100.0 / pc.memTotalMb));
                tvStatMemUsed.setText(String.format(Locale.US, "%.1f/%.0f GB", pc.memUsedMb / 1024.0, pc.memTotalMb / 1024.0));
            } else {
                tvPcMem.setText("—");
                tvStatMem.setText("—");
                tvStatMemUsed.setText("—");
            }
            tvPcUptime.setText(formatUptimeSec(pc.uptimeSec));
            tvStatDown.setText(fmtNet(pc.netDownKbps));
            tvStatUp.setText(fmtNet(pc.netUpKbps));
            tvStatDisk.setText(pc.diskTotalGb > 0 ? String.format(Locale.US, "%.1f GB", pc.diskFreeGb) : "—");
            tvStatFreq.setText(pc.cpuFreqMhz > 0 ? String.format(Locale.US, "%.2f GHz", pc.cpuFreqMhz / 1000.0) : "—");
            tvStatCores.setText(pc.cpuLogical > 0 ? pc.cpuLogical + " 线程" : "—");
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
        } else {
            tvPcCpu.setText("—%");
            tvPcCpuHint.setText("连接电脑后实时采样 CPU / 内存 / 网络");
            tvPcName.setText("");
            tvPcMem.setText("—");
            tvPcUptime.setText("—");
            tvStatMem.setText("—");
            tvStatMemUsed.setText("—");
            tvStatDown.setText("—");
            tvStatUp.setText("—");
            tvStatDisk.setText("—");
            tvStatFreq.setText("—");
            tvStatCores.setText("—");
            stylePill(tvPcLiveBadge, "无数据", R.drawable.bg_pill_idle, Color.parseColor("#98A69A"));
            if (cpuHistory.isEmpty()) {
                sparkCpu.setData(null);
                sparkCpuBig.setData(null);
            }
        }
        if (!connected) {
            cpuHistory.clear();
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
                        + "\n请确认双端为 1.2.24、电脑蓝牙已开启，且手机与电脑已系统配对。";
            } else {
                txt = "当前蓝牙设备：" + macText
                        + "\n先在手机系统蓝牙中配对电脑，再点「选择已配对的电脑蓝牙」；"
                        + "需要多链路并行可到「多链路」页勾选组合。";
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
    }

    private void refreshRemote(BridgeEngine e, boolean connected, boolean msFresh, Messages.MediaState ms,
                               boolean speakerOn) {
        tvRemoteSummaryCompat(connected, e);
        stylePill(tvMediaBadge, connected ? "已连接" : "未连接", connected ? R.drawable.bg_pill_ok : R.drawable.bg_pill_idle,
                connected ? Color.parseColor("#7EE0A0") : Color.parseColor("#98A69A"));
        boolean playing = connected && speakerOn && msFresh && ms.playing;
        if (!connected) {
            tvMediaStatus.setText("未连接电脑");
            tvMediaStatus.setTextColor(Color.parseColor("#98A69A"));
            tvMediaHint.setText("连接电脑后可反控媒体播放与系统音量");
        } else if (!speakerOn) {
            tvMediaStatus.setText("电脑未在播放");
            tvMediaStatus.setTextColor(Color.parseColor("#98A69A"));
            tvMediaHint.setText("需开启「扬声器」（电脑声音回传）才能获取电脑播放状态与电平");
        } else if (playing) {
            String title = ms.hasSession && ms.title != null && ms.title.length() > 0
                    ? ms.title + (ms.artist != null && ms.artist.length() > 0 ? " — " + ms.artist : "")
                    : "● 电脑正在播放";
            tvMediaStatus.setText(title);
            tvMediaStatus.setTextColor(Color.parseColor("#C9F36A"));
            tvMediaHint.setText("实时电平 " + String.format(Locale.US, "%d%%", Math.round(Math.min(1.0, ms.level * 4.0) * 100))
                    + " · 可在「音乐播放器」模块中拖动进度");
        } else {
            tvMediaStatus.setText("电脑未在播放");
            tvMediaStatus.setTextColor(Color.parseColor("#98A69A"));
            tvMediaHint.setText("在电脑上播放音乐后此处会显示实时状态，可直接反控");
        }
        btnEnableSpeaker.setVisibility(connected && !speakerOn ? View.VISIBLE : View.GONE);
        float actAlpha = connected ? 1f : 0.45f;
        btnPrev.setAlpha(actAlpha);
        btnPlayPause.setAlpha(actAlpha);
        btnNext.setAlpha(actAlpha);
        btnMute.setAlpha(actAlpha);
        btnPcLock.setAlpha(actAlpha);
        btnPcDesktop.setAlpha(actAlpha);
        btnPcTaskMgr.setAlpha(actAlpha);
        btnPcSleep.setAlpha(actAlpha);
        btnPcRestart.setAlpha(actAlpha);
        btnPcShutdown.setAlpha(actAlpha);
        if (hkSlotRows != null) hkSlotRows.setAlpha(actAlpha);
        sbPcVolume.setEnabled(connected);

        if (msFresh) {
            int pct = (int) Math.round(ms.volume * 100.0);
            if (!seekPcGuard) {
                seekPcGuard = true;
                sbPcVolume.setProgress(pct);
                seekPcGuard = false;
            }
            tvPcVolumeVal.setText(pct + "%");
        } else {
            tvPcVolumeVal.setText("—%");
        }

        BridgeConnectionStats stats = new BridgeConnectionStats(e, connected);
        if (connected && e != null) {
            tvRemoteRtt.setText("RTT：" + String.format(Locale.US, "%.1f", e.getRttMs()) + " ms");
            tvRemoteUptime.setText("运行时长：" + formatDuration(e.getUptimeMs()));
            tvRemoteStats.setText("发送：" + String.format(Locale.US, "%.1f fps", stats.fps) + " · 视频 " + kbps(stats.videoKbps) + " · 音频 " + kbps(stats.audioKbps));
            tvRemoteTraffic.setText("收发字节：发送 " + formatBytes(stats.bytesSent) + " · 接收 " + formatBytes(stats.bytesReceived));
        } else {
            tvRemoteRtt.setText("RTT：—");
            tvRemoteUptime.setText("运行时长：—");
            tvRemoteStats.setText("发送：—");
            tvRemoteTraffic.setText("收发字节：—");
        }
    }

    private void tvRemoteSummaryCompat(boolean connected, BridgeEngine e) {
        float actAlpha = connected ? 1f : 0.45f;
        btnAppBrowser.setAlpha(actAlpha);
        btnAppVscode.setAlpha(actAlpha);
        btnAppBlender.setAlpha(actAlpha);
        btnAppTerminal.setAlpha(actAlpha);
        btnAppExplorer.setAlpha(actAlpha);
        btnAppSettings.setAlpha(actAlpha);
        btnPowerLock.setAlpha(actAlpha);
        btnPowerSleep.setAlpha(actAlpha);
        btnPowerRestart.setAlpha(actAlpha);
        btnPowerShutdown.setAlpha(actAlpha);
    }

    private void refreshSettings() {
        int w = prefs.getVideoWidth();
        styleOption(opt480, w <= 640);
        styleOption(opt720, w > 640 && w <= 1280);
        styleOption(opt1080, w > 1280);
        int fps = prefs.getVideoFps();
        styleOption(optFps15, fps == 15);
        styleOption(optFps24, fps == 24);
        styleOption(optFps30, fps == 30 || fps == 25);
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
                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackgroundResource(R.drawable.bg_tile);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding((int) (10 * density), (int) (8 * density), (int) (10 * density), (int) (8 * density));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) lp.leftMargin = (int) (6 * density);
                card.setLayoutParams(lp);
                TextView row0 = new TextView(this);
                row0.setTextSize(10f);
                row0.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD));
                row0.setGravity(Gravity.CENTER_HORIZONTAL);
                TextView row1 = new TextView(this);
                row1.setTextSize(11f);
                row1.setGravity(Gravity.CENTER_HORIZONTAL);
                row1.setPadding(0, (int) (4 * density), 0, 0);
                TextView row2 = new TextView(this);
                row2.setTextSize(9f);
                row2.setGravity(Gravity.CENTER_HORIZONTAL);
                row2.setPadding(0, (int) (2 * density), 0, 0);
                card.addView(row0);
                card.addView(row1);
                card.addView(row2);
                linkLaneContainer.addView(card);
                linkLaneCards[c] = card;
                linkLaneRows[c][0] = row0;
                linkLaneRows[c][1] = row1;
                linkLaneRows[c][2] = row2;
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

            TextView row0 = linkLaneRows[c][0];
            TextView row1 = linkLaneRows[c][1];
            TextView row2 = linkLaneRows[c][2];
            row0.setText(laneNames[c] + "   " + m.dotText + " " + m.statusText);
            row1.setText(m.rateLabel + " " + m.rateText);
            row2.setText(m.metaText);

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
            row0.setTextColor(toneColor);
            row1.setTextColor(m.tone == LinkStatusPresenter.TONE_ONLINE ? 0xFFEDF3E9 : toneColor);
            row2.setTextColor(0xFF98A69A);
            linkLaneCards[c].setBackgroundResource(bgRes);
        }
        tvLaneSummary.setText("在线 " + online + " · 已启用 " + enabledLinks.size());
        tvLinksHint.setText("在线 " + online + "/3 · " + (sched.isAudioPriority() ? "音频优先" : "均衡模式"));

        // 任务管理器同源指标
        if (pcFresh && pc.valid) {
            tvTmCpu.setText(String.format(Locale.US, "%.0f%%", pc.cpuPercent));
            tvTmGpu.setText(String.format(Locale.US, "%.0f%%", pc.gpuPercent));
            tvTmMem.setText(pc.memTotalMb > 0
                    ? String.format(Locale.US, "%.1f/%.1fG", pc.memUsedMb / 1024.0, pc.memTotalMb / 1024.0) : "—");
            tvTmDisk.setText(String.format(Locale.US, "%.0f%%", pc.diskActivePercent));
            tvTmNet.setText(fmtNetShort(pc.netDownKbps) + "/" + fmtNetShort(pc.netUpKbps));
            tvTmSource.setText(pc.statsSource.length() > 0 ? pc.statsSource : "实时");
        } else {
            tvTmCpu.setText("—");
            tvTmGpu.setText("—");
            tvTmMem.setText("—");
            tvTmDisk.setText("—");
            tvTmNet.setText("—");
            tvTmSource.setText("未连接");
        }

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
            return "1.2.24";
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
    // 遥控页 · 自定义快捷槽位（可添加 / 更换 / 长按删除，SharedPreferences 持久化）
    // ---------------------------------------------------------------------

    private static final String K_SHORTCUTS = "shortcuts_v1";
    private static final int MAX_SHORTCUTS = 12;
    private static final String[][] SHORTCUT_ACTIONS = {
            { "截图", "screenshot", "" },
            { "显示桌面", "show_desktop", "" },
            { "任务管理器", "task_manager", "" },
            { "锁定电脑", "lock", "" },
            { "文件管理", "explorer", "" },
            { "系统设置", "settings", "" },
            { "切换窗口", "alt_tab", "" },
            { "运行窗口", "run", "" },
            { "静音切换", "media_mute", "" },
            { "播放 / 暂停", "media_play_pause", "" },
            { "上一曲", "media_prev", "" },
            { "下一曲", "media_next", "" },
            { "打开浏览器", "launch", "browser" },
            { "打开 VS Code", "launch", "vscode" },
            { "打开 Blender", "launch", "blender" },
            { "打开终端", "launch", "terminal" },
            { "打开文件管理器", "launch", "explorer" },
            { "打开 Windows 设置", "launch", "settings" },
    };

    private List<String[]> defaultShortcuts() {
        List<String[]> out = new ArrayList<String[]>();
        out.add(new String[] { "截图", "screenshot", "" });
        out.add(new String[] { "文件管理", "explorer", "" });
        out.add(new String[] { "系统设置", "settings", "" });
        out.add(new String[] { "切换窗口", "alt_tab", "" });
        out.add(new String[] { "运行窗口", "run", "" });
        out.add(new String[] { "静音切换", "media_mute", "" });
        return out;
    }

    private void loadShortcuts() {
        shortcutDefs.clear();
        String raw = prefs.getString(K_SHORTCUTS, "");
        if (raw.length() > 0) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(raw);
                for (int i = 0; i < arr.length() && shortcutDefs.size() < MAX_SHORTCUTS; i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String label = o.optString("label", "");
                    String action = o.optString("action", "");
                    if (label.length() == 0 || action.length() == 0) continue;
                    shortcutDefs.add(new String[] { label, action, o.optString("target", "") });
                }
            } catch (Exception ignore) {
                shortcutDefs.clear();
            }
        }
        if (raw.length() == 0) shortcutDefs.addAll(defaultShortcuts());
    }

    private void saveShortcuts() {
        org.json.JSONArray arr = new org.json.JSONArray();
        for (String[] s : shortcutDefs) {
            try {
                JSONObject o = new JSONObject();
                o.put("label", s[0]);
                o.put("action", s[1]);
                o.put("target", s[2] == null ? "" : s[2]);
                arr.put(o);
            } catch (Exception ignore) {
                // ignore
            }
        }
        prefs.setString(K_SHORTCUTS, arr.toString());
    }

    private void renderShortcutSlots() {
        if (hkSlotRows == null) return;
        hkSlotRows.removeAllViews();
        float d = getResources().getDisplayMetrics().density;
        // 固定高度、单行横向滑动的车机式快捷槽位：加槽位不会把页面撑出屏幕
        for (int i = 0; i < shortcutDefs.size(); i++) {
            final int idx = i;
            TextView slot = new TextView(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) (72 * d), (int) (40 * d));
            if (i > 0) lp.leftMargin = (int) (6 * d);
            slot.setLayoutParams(lp);
            slot.setBackgroundResource(R.drawable.bg_tile);
            slot.setGravity(Gravity.CENTER);
            slot.setPadding((int) (4 * d), 0, (int) (4 * d), 0);
            slot.setTextSize(10f);
            slot.setTextColor(Color.parseColor("#EDF3E9"));
            slot.setClickable(true);
            slot.setFocusable(true);
            slot.setSingleLine(true);
            slot.setEllipsize(android.text.TextUtils.TruncateAt.END);
            slot.setText(shortcutDefs.get(i)[0]);
            slot.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    executeShortcut(idx);
                }
            });
            slot.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showShortcutEditDialog(idx);
                    return true;
                }
            });
            hkSlotRows.addView(slot);
        }
    }
    private void executeShortcut(int idx) {
        if (idx < 0 || idx >= shortcutDefs.size()) return;
        String[] s = shortcutDefs.get(idx);
        String action = s[1];
        if (action.startsWith("media_")) {
            sendMediaKey(action.substring("media_".length()));
        } else if ("launch".equals(action)) {
            launchApp(s[2] == null ? "" : s[2], s[0]);
        } else {
            sendPcAction(action);
        }
    }

    private void showShortcutEditDialog(final int idx) {
        if (idx < 0 || idx >= shortcutDefs.size()) return;
        new AlertDialog.Builder(this)
                .setTitle("快捷槽位：" + shortcutDefs.get(idx)[0])
                .setItems(new String[] { "更换动作 / 应用", "删除这个槽位" }, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            showAddShortcutDialog(idx);
                        } else {
                            shortcutDefs.remove(idx);
                            saveShortcuts();
                            renderShortcutSlots();
                        }
                    }
                })
                .show();
    }

    private void showAddShortcutDialog(final int replaceIndex) {
        if (replaceIndex < 0 && shortcutDefs.size() >= MAX_SHORTCUTS) {
            toast("最多 " + MAX_SHORTCUTS + " 个快捷槽位，可长按删除旧槽位");
            return;
        }
        String[] labels = new String[SHORTCUT_ACTIONS.length];
        for (int i = 0; i < SHORTCUT_ACTIONS.length; i++) labels[i] = SHORTCUT_ACTIONS[i][0];
        new AlertDialog.Builder(this)
                .setTitle(replaceIndex >= 0 ? "更换为…" : "添加自定义快捷槽位")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String[] def = SHORTCUT_ACTIONS[which];
                        String[] item = new String[] { def[0], def[1], def[2] };
                        if (replaceIndex >= 0) shortcutDefs.set(replaceIndex, item);
                        else shortcutDefs.add(item);
                        saveShortcuts();
                        renderShortcutSlots();
                        toast("已保存槽位：" + def[0]);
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
        if (currentPage == 6) {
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
            if (ip != null && ip.length() > 0) {
                etHost.setText(ip);
                etPort.setText(String.valueOf(port));
                if (pin != null && pin.length() > 0) {
                    pinSyncGuard = true;
                    etPin.setText(pin);
                    etSettingsPin.setText(pin);
                    pinSyncGuard = false;
                    prefs.setPin(pin);
                }
                prefs.setHost(ip);
                prefs.setPort(port);
                toast("已读取配对信息：" + (name != null ? name : ip));
                connectNow();
            }
        }
    }

    private void showPinDialog(String code, String message) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setHint("请输入电脑端显示的连接 PIN");
        input.setSingleLine(true);
        input.setText(prefs.getPin());
        input.setSelection(input.getText().length());
        boolean required = "pin_required".equals(code);
        String title = required ? "需要连接 PIN" : "PIN 不正确";
        String msg = message != null && message.length() > 0 ? message : (required ? "该电脑需要 PIN 校验" : "PIN 错误，请重新输入");
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setView(input)
                .setPositiveButton("连接", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String pin = input.getText().toString().trim();
                        if (pin.length() == 0) {
                            return;
                        }
                        pinSyncGuard = true;
                        etPin.setText(pin);
                        etSettingsPin.setText(pin);
                        pinSyncGuard = false;
                        prefs.setPin(pin);
                        if (engine != null) {
                            engine.setPin(pin);
                            engine.retryPin(pin);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void requestNeededPermissions() {
        List<String> req = new ArrayList<String>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.CAMERA);
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.RECORD_AUDIO);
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

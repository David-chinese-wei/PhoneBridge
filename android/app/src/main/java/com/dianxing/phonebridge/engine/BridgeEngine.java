package com.dianxing.phonebridge.engine;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.SurfaceHolder;

import com.dianxing.phonebridge.media.CameraController;
import com.dianxing.phonebridge.media.CameraCallback;
import com.dianxing.phonebridge.media.H264Encoder;
import com.dianxing.phonebridge.media.MicStreamer;
import com.dianxing.phonebridge.media.SpeakerPlayer;
import com.dianxing.phonebridge.net.BridgeConnection;
import com.dianxing.phonebridge.net.ChannelScheduler;
import com.dianxing.phonebridge.net.Discovery;
import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.protocol.Protocol;
import com.dianxing.phonebridge.util.Log;
import com.dianxing.phonebridge.util.NetworkUtils;
import com.dianxing.phonebridge.util.Prefs;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * PhoneBridge 业务编排引擎（由前台服务持有）：
 * - 连接方式：Wi-Fi（发现/手输的电脑）、USB（adb reverse → 127.0.0.1:47811）、监听模式（本机监听 47811）；
 * - 握手成功后立即发送三通道 STREAM_STATE，并按 protocol.md §5 幂等规则处理收发；
 * - 本地开关 / 对端 STREAM_STATE 联动 CameraController / MicStreamer / SpeakerPlayer；
 * - 处理 CONTROL 命令；断线时停止全部采集播放、通道复位、按开关自动重连；
 * - 统计（fps、码率、丢弃数、rtt、运行时长、收发字节）每秒供 UI 展示。
 *
 * 线程模型：连接回调统一投递到主线程处理；媒体帧回调在采集线程直接入发送队列。
 */
public class BridgeEngine {
    private static final String TAG = "Engine";
    public static final String APP_VERSION = "1.2.37";

    public static final int MODE_WIFI = 0;
    public static final int MODE_USB = 1;
    public static final int MODE_LISTEN = 2;
    public static final int MODE_BT = 3;

    public static final int STATE_IDLE = 0;
    public static final int STATE_CONNECTING = 1;
    public static final int STATE_CONNECTED = 2;
    public static final int STATE_LISTENING = 3;
    public static final int STATE_RECONNECT_WAIT = 4;

    public interface Listener {
        /** 连接/通道/统计/发现列表等任何引擎状态变化（主线程回调）。 */
        void onEngineChanged();

        /** 日志行（可能来自任意线程）。 */
        void onLog(String line);

        /** 错误/提示事件（主线程回调）。 */
        void onErrorEvent(String code, String message);

        /** 拨号方需要用户输入/重输 PIN（主线程回调）。 */
        void onPinRequired(String code, String message);

        /** 收到电脑剪贴板文本（主线程回调）。 */
        void onClipboardReceived(String text);

        /** 收到电脑截图回传数据（主线程回调；data 为解码后的图片字节，error 非空表示电脑截屏失败）。 */
        void onPcScreenshot(String id, String mime, byte[] data, String error);
    }

    private final Context appCtx;
    private final Prefs prefs;
    /** 手机系统媒体音量（STREAM_MUSIC）——音量键、音量面板和电脑音量共用这一套。 */
    private final AudioManager audioManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CameraController cameraController;
    private final MicStreamer micStreamer = new MicStreamer();
    private final SpeakerPlayer speakerPlayer = new SpeakerPlayer();
    private final Discovery discovery;
    private volatile Listener listener;

    private volatile BridgeConnection conn;
    /** 多链路并行：key = wifi / usb / bt，每条链路一条独立 PBCP 会话。 */
    private final ChannelScheduler linkScheduler = new ChannelScheduler();
    private volatile com.dianxing.phonebridge.net.UdpAudioBridge udpAudio;
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private volatile long lastUdpSpeakerMs;
    /** 采集端（节流/编码积压）丢弃的视频帧计数，跨会话累计。 */
    private final java.util.concurrent.atomic.AtomicLong videoCaptureDrops =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.Map<String, BridgeConnection> connections =
            new java.util.HashMap<String, BridgeConnection>();
    private final java.util.Set<String> enabledLinks = new java.util.HashSet<String>();
    private volatile String btDeviceAddress = "";
    private volatile JSONObject lastLinkStatus = null;
    private volatile float lastLocalVolumeSent = -1f;
    private volatile int state = STATE_IDLE;
    private volatile int mode = MODE_WIFI;
    private volatile boolean destroyed = false;

    // 会话信息
    private volatile String peerName = "";
    private volatile String peerId = "";
    private volatile long connectedAtMs = 0;
    private volatile long reconnectDelayMs = 0;
    private volatile String statusDetail = "";
    private volatile BridgeConnection.StatsSnapshot stats = new BridgeConnection.StatsSnapshot();
    private final java.util.Map<String, BridgeConnection.StatsSnapshot> linkStats =
            new java.util.HashMap<String, BridgeConnection.StatsSnapshot>();

    // 通道状态（实际生效值）
    private volatile boolean videoOn = false;
    private volatile boolean videoStarting = false;
    private volatile Messages.VideoConfig videoPending = null;
    private volatile Messages.VideoConfig videoActual = null;
    /** 自适应码率当前目标（0=未初始化），按实测吞吐无上限探测，拥塞时退让。 */
    private volatile int abrBitrateBps = 0;
    private long abrLastDropVideo = 0;
    private long abrLastLogMs = 0;
    private String abrLastLink = null;
    /** 平滑后的实测发送速率（kbps），用于判断继续上调是否已无产出增益。 */
    private double abrTxAvgKbps = 0;
    private int abrNoGainRounds = 0;
    private volatile String primaryLinkName;
    private volatile String cameraEngineName = "";
    private volatile boolean torchOn = false;

    private volatile boolean micOn = false;
    private volatile Messages.AudioConfig micActual = null;

    private volatile boolean speakerOn = false;
    private volatile Messages.AudioConfig speakerActual = null;
    /** 电脑端播放状态（media_state），供音乐播放器模块显示。 */
    private volatile Messages.MediaState mediaState = new Messages.MediaState();
    /** 电脑运行状态（pc_stats），供仪表盘 PC 监控显示。 */
    private volatile Messages.PcStats pcStats = new Messages.PcStats();
    /** 电脑进程列表快照（按需请求，process_list 回传后填充）。 */
    private volatile Messages.ProcessList processList = new Messages.ProcessList();
    /** 电脑剪贴板历史快照（按需拉取，clipboard_history 回传后填充）。 */
    private volatile Messages.ClipboardHistory clipboardHistory = new Messages.ClipboardHistory();

    // ---- 米家智能家居（电脑端访问小米云端，手机端只做遥控） ----
    /** 米家登录状态（mijia_status 回包；未连接时 valid=false，界面显示「未知」）。 */
    private volatile Messages.MiJiaStatus mijiaStatus = new Messages.MiJiaStatus();
    /** 米家登录二维码 PNG 字节（mijia_qr 回包 base64 解码后保存，null 表示当前无二维码）。 */
    private volatile byte[] mijiaQrPng = null;
    /** 米家二维码内容（小米登录 loginUrl，用于兜底排查）。 */
    private volatile String mijiaLoginUrl = "";
    /** 米家设备列表快照（mijia_devices 回包）。 */
    private volatile Messages.MiJiaDevices mijiaDevices = new Messages.MiJiaDevices();
    /** 最近一次扫码轮询状态：pending / ok / expired / error。 */
    private volatile String mijiaPollStatus = "";
    /** 最近一次米家失败原因（如实展示，不做猜测）。 */
    private volatile String mijiaError = "";

    private volatile List<Discovery.Peer> peers = new ArrayList<Discovery.Peer>();

    public BridgeEngine(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
        this.prefs = new Prefs(appCtx);
        this.audioManager = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
        int m = prefs.getMode();
        if (m < 0 || m > MODE_BT) {
            m = MODE_WIFI;
        }
        this.mode = m;
        this.cameraController = new CameraController(appCtx);
        this.cameraController.setEnginePreference(prefs.getEnginePref());
        this.cameraController.setFacing(prefs.getFacing());
        this.cameraController.setListener(cameraListener);
        // 音量由手机系统 STREAM_MUSIC 控制（不再额外叠一层 AudioTrack 增益，避免双重缩放）
        this.speakerPlayer.setVolume(1f);
        this.enabledLinks.addAll(prefs.getEnabledLinks());
        this.btDeviceAddress = prefs.getBtDeviceAddress();
        this.discovery = new Discovery(appCtx, discoveryCallback);
        Log.addListener(logListener);
        Log.i(TAG, "引擎初始化: deviceId=" + prefs.getDeviceId() + " mode=" + modeName(mode));
        if (mode == MODE_WIFI) {
            startProbe();
        }
        Thread tickThread = new Thread(new Runnable() {
            @Override
            public void run() {
                int ticks = 0;
                while (!destroyed) {
                    syncListenerSchedulerLinks();
                    linkScheduler.tick();
                    if (++ticks % 3 == 0) {
                        adaptVideoBitrate();
                    }
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ignore) {
                        break;
                    }
                }
            }
        }, "link-scheduler-tick");
        tickThread.setDaemon(true);
        tickThread.start();
        linkScheduler.setVideoRouteListener(new ChannelScheduler.VideoRouteListener() {
            @Override public void onVideoRouteChanged() {
                try { cameraController.requestKeyFrame(); } catch (Throwable ignore) { }
            }
        });
        linkScheduler.setPrimaryLinkProvider(new ChannelScheduler.PrimaryLinkProvider() {
            @Override public String getPrimaryLink() {
                String p = primaryLinkName;
                if (p != null && !p.isEmpty()) return p;
                BridgeConnection c = conn;
                return c != null ? c.getLink() : null;
            }
        });
    }

    /**
     * 视频码率无上限探测（AIMD + 产出饱和检测）：
     * - 不设任何固定 Mbps 上限，也不按“上限的百分之几”限速；起步码率按分辨率/帧率给足余量，
     *   无拥塞时持续乘性上调，直到链路出现积压、丢帧或高 RTT，把当前分辨率/帧率能跑的速率跑满；
     * - 拥塞时退让到贴近实测吞吐，只给音频/控制帧留少量余量，避免过冲也避免掉得过低；
     * - 若连续上调后实测吞吐不再增长，判定编码器产出或链路已饱和，动态停在当前点（非固定上限）；
     * - 丢帧只统计当前视频承载链路，避免蓝牙等其它链路丢帧拖累 Wi-Fi/USB 码率。
     */
    private void adaptVideoBitrate() {
        if (!videoOn || videoActual == null || !"h264".equalsIgnoreCase(videoActual.format)) {
            abrBitrateBps = 0;
            abrLastLink = null;
            abrTxAvgKbps = 0;
            abrNoGainRounds = 0;
            return;
        }
        String vlink = linkScheduler.videoLink();
        if (vlink == null) return;
        ChannelScheduler.LinkSnapshot vs = null;
        for (ChannelScheduler.LinkSnapshot s : linkScheduler.linkSnapshots()) {
            if (s.active && vlink.equals(s.link)) {
                vs = s;
                break;
            }
        }
        if (vs == null) return;
        long dropped = linkScheduler.droppedVideoOnLink(vlink);
        if (!vlink.equals(abrLastLink)) {
            abrLastLink = vlink;
            abrBitrateBps = 0;
            abrTxAvgKbps = 0;
            abrNoGainRounds = 0;
            abrLastDropVideo = dropped;
        }
        int cur = abrBitrateBps;
        if (cur <= 0) {
            cur = H264Encoder.chooseBitrate(videoActual.width, videoActual.height, videoActual.fps);
            abrBitrateBps = cur;
            abrLastDropVideo = dropped;
            abrTxAvgKbps = vs.txKbps;
            abrNoGainRounds = 0;
            cameraController.setVideoBitrate(cur);
            return;
        }
        long dropDelta = Math.max(0, dropped - abrLastDropVideo);
        abrLastDropVideo = dropped;
        int pending = linkScheduler.pendingVideoOnLink(vlink);
        int audioPending = linkScheduler.pendingAudioOnLink(vlink);
        double txKbps = vs.txKbps;
        double rtt = vs.rttMs;
        double prevTx = abrTxAvgKbps;
        double smoothTx = prevTx <= 0 ? txKbps : prevTx * 0.5 + txKbps * 0.5;
        abrTxAvgKbps = smoothTx;

        long targetLong;
        boolean congested = pending >= 6 || dropDelta > 0 || rtt > 900;
        if (congested) {
            // 退让到贴近实测容量：实测有效时按实测吞吐的 92% 收敛，否则温和按比例退让
            long measured = (long) (txKbps * 1000.0 * 0.92);
            long gentle = (long) (cur * 0.85);
            targetLong = txKbps > 100.0 ? Math.min(gentle, Math.max(400_000L, measured)) : gentle;
            abrNoGainRounds = 0;
        } else {
            double measuredBps = smoothTx * 1000.0;
            boolean saturated = abrNoGainRounds >= 2 && cur > measuredBps * 1.35;
            if (saturated && smoothTx >= prevTx * 1.05) {
                abrNoGainRounds = 0;
                saturated = false;
            }
            if (saturated) {
                // 编码产出或链路已饱和，保持当前码率，不再无意义上调；一旦拥塞解除且吞吐回升会继续探测
                targetLong = cur;
            } else {
                // 无拥塞即继续上探，不设“达到目标百分之几”的限速判断；音频在途时涨幅收敛以预留余量
                double factor = audioPending > 0 ? 1.12 : 1.30;
                targetLong = (long) (cur * factor);
                if (targetLong < cur + 150_000L) targetLong = cur + 150_000L;
                if (prevTx > 0 && smoothTx < prevTx * 1.03) abrNoGainRounds++;
                else abrNoGainRounds = 0;
            }
        }
        // 仅做 int 类型溢出保护，不是带宽上限
        int target = (int) Math.max(400_000L, Math.min(Integer.MAX_VALUE, targetLong));
        if (Math.abs((long) target - cur) >= 150_000L) {
            abrBitrateBps = target;
            cameraController.setVideoBitrate(target);
        }
        long now = System.currentTimeMillis();
        if (now - abrLastLogMs >= 3000) {
            abrLastLogMs = now;
            Log.i(TAG, "速率探测[" + vlink + "] 实测=" + (int) txKbps + "kbps 目标=" + (target / 1000)
                    + "kbps 视频积压=" + pending + " 音频积压=" + audioPending + " 丢帧+" + dropDelta
                    + " RTT=" + (int) rtt + "ms 饱和轮次=" + abrNoGainRounds);
        }
    }

    // ---------------------------------------------------------------------
    // 回调
    // ---------------------------------------------------------------------

    private final Log.Listener logListener = new Log.Listener() {
        @Override
        public void onLog(String line) {
            Listener l = listener;
            if (l != null) {
                l.onLog(line);
            }
        }
    };

    private final Discovery.Callback discoveryCallback = new Discovery.Callback() {
        @Override
        public void onPeersChanged(final List<Discovery.Peer> list) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    peers = list;
                    // Wi-Fi 拨号模式下自动填入发现的电脑 IP（修复电脑 announce 携带虚拟网卡 IP 或用户未填 IP 导致 WiFi 连不上）
                    if (mode == MODE_WIFI && state == STATE_IDLE && list != null && !list.isEmpty()) {
                        String curHost = prefs.getHost();
                        if (!isUsableWifiHost(curHost)) {
                            String foundIp = list.get(0).ip;
                            if (isUsableWifiHost(foundIp)) {
                                prefs.setHost(foundIp);
                                prefs.setPort(list.get(0).tcpPort);
                                Log.i(TAG, "已自动填入发现的电脑 Wi-Fi 地址: " + foundIp);
                            }
                        }
                    }
                    notifyChanged();
                }
            });
        }

        @Override
        public void onLog(String msg) {
            Log.i("Discover", msg);
        }
    };

    private final CameraController.Listener cameraListener = new CameraController.Listener() {
        @Override
        public void onFrame(byte[] jpeg, long timestampUs) {
            if (!videoOn) {
                return;
            }
            linkScheduler.sendVideoFrame(jpeg, timestampUs, (byte) com.dianxing.phonebridge.protocol.Protocol.FLAG_KEYFRAME);
        }

        @Override
        public void onH264Frame(byte[] h264, long timestampUs, boolean keyframe) {
            if (!videoOn) {
                return;
            }
            byte flags = keyframe
                    ? (byte) (com.dianxing.phonebridge.protocol.Protocol.FLAG_KEYFRAME | com.dianxing.phonebridge.protocol.Protocol.FLAG_VIDEO_H264)
                    : (byte) com.dianxing.phonebridge.protocol.Protocol.FLAG_VIDEO_H264;
            linkScheduler.sendVideoFrame(h264, timestampUs, flags);
        }

        @Override
        public void onFrameDropped() {
            videoCaptureDrops.incrementAndGet();
        }

        @Override
        public void onStarted(final Messages.VideoConfig actual, final String engineName) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !videoOn) {
                        return;
                    }
                    videoStarting = false;
                    videoPending = null;
                    videoActual = actual == null ? null : actual.copy();
                    cameraEngineName = engineName == null ? "" : engineName;
                    if (torchOn) {
                        // 相机重启后硬件闪光灯已关闭，按期望状态恢复
                        boolean ok = cameraController.setTorch(true);
                        if (!ok) {
                            torchOn = false;
                            Log.w(TAG, "相机重启后恢复闪光灯失败");
                        }
                    }
                    Log.i(TAG, "摄像头已开启: " + videoActual + "，引擎=" + cameraEngineName);
                    BridgeConnection c = conn;
                    if (c != null) {
                        broadcastStreamState(Messages.StreamState.video(videoActual));
                    }
                    notifyChanged();
                }
            });
        }

        @Override
        public void onError(final String code, final String message) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    videoStarting = false;
                    boolean wasOn = videoOn;
                    videoOn = false;
                    videoActual = null;
                    videoPending = null;
                    torchOn = false;
                    if (wasOn) {
                        BridgeConnection c = conn;
                        if (c != null) {
                            c.sendError(code, message);
                            broadcastStreamState(Messages.StreamState.videoOff(code));
                        }
                    }
                    errorEvent(code, "摄像头错误：" + (message == null || message.length() == 0 ? code : message));
                }
            });
        }

        @Override
        public void onLog(String msg) {
            // 已在 Log.i 中记录
        }
    };

    private final MicStreamer.Callback micCallback = new MicStreamer.Callback() {
        @Override
        public void onFrame(byte[] pcm, long timestampUs) {
            if (!micOn) {
                return;
            }
            // Wi-Fi 下同时发一份 Opus UDP 小包（低延迟抗队头阻塞）；TCP 保留作兜底，PC 端自动去重
            com.dianxing.phonebridge.net.UdpAudioBridge udp = udpAudio;
            if (udp != null) {
                java.util.List<String> ips = new java.util.ArrayList<String>();
                String peerIp = udp.getLastSpeakerPeerIp();
                if (peerIp != null && peerIp.length() > 0) ips.add(peerIp);
                synchronized (connections) {
                    for (java.util.Map.Entry<String, BridgeConnection> e : connections.entrySet()) {
                        if (ChannelScheduler.LINK_WIFI.equals(e.getKey())) {
                            String h = e.getValue().getRemoteHost();
                            if (isUsableWifiHost(h) && !ips.contains(h)) ips.add(h);
                        }
                    }
                }
                if (!ips.isEmpty()) {
                    int rate = micActual != null ? micActual.sampleRate : micStreamer.getSampleRate();
                    udp.sendMic(pcm, rate > 0 ? rate : 48000, timestampUs, ips);
                }
            }
            linkScheduler.sendMicAudio(pcm, timestampUs);
        }

        @Override
        public void onError(final String code, final String message) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    if (!micOn) {
                        return;
                    }
                    micOn = false;
                    micActual = null;
                    micStreamer.stop();
                    BridgeConnection c = conn;
                    if (c != null) {
                        c.sendError(code, message);
                        broadcastStreamState(Messages.StreamState.micOff(code));
                    }
                    errorEvent(code, "麦克风错误：" + (message == null || message.length() == 0 ? code : message));
                }
            });
        }
    };

    private BridgeConnection createConnWithContext(BridgeConnection.Callback cb) {
        BridgeConnection c = new BridgeConnection(cb);
        c.setAppContext(appCtx);
        return c;
    }

    private final BridgeConnection.Callback connCallback = new BridgeConnection.Callback() {
        @Override
        public void onLog(String msg) {
            Log.i("Conn", msg);
        }

        @Override
        public void onStateChanged(final int st, final String detail) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    handleConnState(st, detail);
                }
            });
        }

        @Override
        public void onHandshake(final BridgeConnection.HandshakeInfo info) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    handleHandshake(info);
                }
            });
        }

        @Override
        public void onPinRequired(final String code, final String message) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    handlePinRequired(code, message);
                }
            });
        }

        @Override
        public void onHandshakeFailed(final String code, final String message) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    handleHandshakeFailed(code, message);
                }
            });
        }

        @Override
        public void onStreamState(final Messages.StreamState s) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    handleRemoteStreamState(null, s);
                }
            });
        }

        @Override
        public void onControl(final JSONObject c) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    handleControl(c);
                }
            });
        }

        @Override
        public void onError(final JSONObject e) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    Log.w("Peer", "收到对端 ERROR: " + e);
                    notifyChanged();
                }
            });
        }

        @Override
        public void onBye(final String reason) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    Log.i("Conn", "对端发送 BYE: " + reason);
                }
            });
        }

        @Override
        public void onDisconnected(final String reason, final boolean willReconnect, final long delayMs) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    handleDisconnected(reason, willReconnect, delayMs);
                }
            });
        }

        @Override
        public void onSpeakerAudio(byte[] pcm, long timestampUs) {
            // Wi-Fi UDP 音频正在工作：忽略同一路 TCP 扬声器冗余数据，避免重复播放产生回声/叠音
            com.dianxing.phonebridge.net.UdpAudioBridge udp = udpAudio;
            if (udp != null && udp.isSpeakerFresh()) return;
            if (speakerOn) {
                speakerPlayer.offer(pcm, timestampUs);
            }
        }

        @Override
        public void onStats(final BridgeConnection.StatsSnapshot s) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    stats = s;
                    notifyChanged();
                }
            });
        }

    };

    private final java.util.Set<String> listenerSchedLinks = new java.util.HashSet<String>();

    /** 监听模式下 conn 是一个 BridgeConnection 承载多条会话：按物理链路动态注册到调度器，定向收发互不抢占。 */
    private void syncListenerSchedulerLinks() {
        if (mode != MODE_LISTEN) return;
        BridgeConnection c = conn;
        if (c == null) return;
        java.util.List<String> active = c.getActiveListenerLinks();
        synchronized (listenerSchedLinks) {
            java.util.List<String> toRemove = new java.util.ArrayList<String>();
            for (String old : listenerSchedLinks) {
                if (!active.contains(old)) toRemove.add(old);
            }
            for (String r : toRemove) {
                listenerSchedLinks.remove(r);
                linkScheduler.unregister(r);
            }
            for (String l : active) {
                if (!listenerSchedLinks.contains(l)) {
                    listenerSchedLinks.add(l);
                    linkScheduler.register(l, c);
                }
            }
        }
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            main.post(r);
        }
    }

    private void notifyChanged() {
        if (destroyed) {
            return;
        }
        Listener l = listener;
        if (l != null) {
            l.onEngineChanged();
        }
    }

    private void errorEvent(String code, String message) {
        Log.e(TAG, "[" + code + "] " + message);
        Listener l = listener;
        if (l != null) {
            l.onErrorEvent(code, message);
        }
        notifyChanged();
    }

    // ---------------------------------------------------------------------
    // 生命周期 / UI 绑定
    // ---------------------------------------------------------------------

    public void setListener(Listener l) {
        listener = l;
    }

    public void setPreviewSurface(SurfaceHolder holder) {
        cameraController.setPreviewSurface(holder);
    }

    public void destroy() {
        destroyed = true;
        Log.removeListener(logListener);
        discovery.stop();
        BridgeConnection c = conn;
        conn = null;
        if (c != null) {
            c.shutdown();
        }
        releaseAudioEnhancements();
        Log.i(TAG, "引擎已销毁");
    }

    // ---------------------------------------------------------------------
    // 状态读取（UI 使用）
    // ---------------------------------------------------------------------

    public int getState() {
        return state;
    }

    /** 查询指定物理链路当前 BridgeConnection 实时状态（BridgeConnection.STATE_*）；尚未创建该链路连接返回 -1。 */
    public int getLinkConnectionState(String link) {
        if (link == null) return -1;
        String key = ChannelScheduler.normalize(link);
        synchronized (connections) {
            BridgeConnection c = connections.get(key);
            if (c != null) return c.getState();
        }
        return -1;
    }

    public int getMode() {
        return mode;
    }

    public String getStateText() {
        switch (state) {
            case STATE_CONNECTING:
                return "连接中";
            case STATE_CONNECTED:
                return "已连接";
            case STATE_LISTENING:
                return "监听中";
            case STATE_RECONNECT_WAIT:
                return "重连中";
            default:
                return "未连接";
        }
    }

    public static String modeName(int m) {
        if (m == MODE_USB) {
            return "USB";
        }
        if (m == MODE_LISTEN) {
            return "监听模式";
        }
        if (m == MODE_BT) {
            return "蓝牙";
        }
        return "Wi-Fi";
    }

    public String getModeText() {
        return modeName(mode);
    }

    public String getPeerName() {
        return peerName;
    }

    public String getPeerId() {
        return peerId;
    }

    public long getUptimeMs() {
        if (state != STATE_CONNECTED || connectedAtMs <= 0) {
            return 0;
        }
        return System.currentTimeMillis() - connectedAtMs;
    }

    public double getRttMs() {
        BridgeConnection.StatsSnapshot s = stats;
        return s == null ? 0 : s.rttMs;
    }

    public BridgeConnection.StatsSnapshot getStats() {
        return stats;
    }

    /** 采集端丢弃的视频帧数（跨会话累计）。 */
    public long getVideoCaptureDrops() {
        return videoCaptureDrops.get();
    }

    /** 全部链路会话内部（发送队列丢最旧）丢弃的视频帧总数。 */
    public long getSessionDroppedVideo() {
        long n = 0;
        synchronized (connections) {
            for (BridgeConnection c : connections.values()) {
                n += c.getStats().droppedVideo;
            }
        }
        return n;
    }

    public long getReconnectDelayMs() {
        return reconnectDelayMs;
    }

    public String getStatusDetail() {
        return statusDetail;
    }

    public boolean isVideoOn() {
        return videoOn;
    }

    public boolean isVideoStarting() {
        return videoStarting;
    }

    public Messages.VideoConfig getVideoActual() {
        return videoActual == null ? null : videoActual.copy();
    }

    public String getCameraEngineName() {
        return cameraEngineName;
    }

    public boolean isTorchOn() {
        return torchOn;
    }

    public boolean isMicOn() {
        return micOn;
    }

    public Messages.AudioConfig getMicActual() {
        return micActual == null ? null : micActual.copy();
    }

    public boolean isSpeakerOn() {
        return speakerOn;
    }

    public Messages.AudioConfig getSpeakerActual() {
        return speakerActual == null ? null : speakerActual.copy();
    }

    public Messages.MediaState getMediaState() {
        return mediaState;
    }

    public Messages.PcStats getPcStats() {
        return pcStats;
    }

    /** 电脑进程列表快照（未请求过时 valid=false、列表为空）。 */
    public Messages.ProcessList getProcessList() {
        return processList;
    }

    /** 请求电脑进程列表（按需，不会常驻轮询）。 */
    public boolean requestProcessList(String sort, int limit) {
        return sendControlInternal(Messages.controlProcessList(sort, limit), "进程列表（" + sort + "）");
    }

    // ---------------------------------------------------------------------
    // 米家智能家居（电脑端持有云端凭证，手机端只发控制命令）
    // ---------------------------------------------------------------------

    /** 米家登录状态（未连接或未查询过时 valid=false）。 */
    public Messages.MiJiaStatus getMijiaStatus() {
        return mijiaStatus;
    }

    /** 当前登录二维码 PNG 字节（无二维码时为 null）。 */
    public byte[] getMijiaQrPng() {
        return mijiaQrPng;
    }

    /** 当前二维码内容（loginUrl）。 */
    public String getMijiaLoginUrl() {
        return mijiaLoginUrl;
    }

    /** 米家设备列表快照（未拉取过时 valid=false、列表为空）。 */
    public Messages.MiJiaDevices getMijiaDevices() {
        return mijiaDevices;
    }

    /** 最近一次扫码轮询状态：pending / ok / expired / error / 空。 */
    public String getMijiaPollStatus() {
        return mijiaPollStatus;
    }

    /** 最近一次米家失败原因（成功时为空）。 */
    public String getMijiaError() {
        return mijiaError;
    }

    /** 查询电脑端米家登录状态。 */
    public boolean requestMijiaStatus() {
        return sendControlInternal(Messages.controlMijiaStatus(), "查询米家登录状态");
    }

    /** 请求电脑端生成米家扫码登录二维码。 */
    public boolean requestMijiaLogin() {
        // 先清掉上一张二维码快照与旧轮询状态，避免界面把旧图当成新回包
        mijiaQrPng = null;
        mijiaLoginUrl = "";
        mijiaPollStatus = "";
        mijiaError = "";
        return sendControlInternal(Messages.controlMijiaLogin(), "获取米家登录二维码");
    }

    /** 轮询一次扫码结果（电脑端每次只做一次短轮询）。 */
    public boolean requestMijiaPoll() {
        return sendControlInternal(Messages.controlMijiaPoll(), "轮询米家扫码结果");
    }

    /** 拉取米家设备列表。 */
    public boolean requestMijiaDevices() {
        return sendControlInternal(Messages.controlMijiaDevices(), "拉取米家设备列表");
    }

    /** 读取米家设备属性（默认开关属性 siid=2 / piid=1）。 */
    public boolean requestMijiaGet(String did, int siid, int piid) {
        if (did == null || did.length() == 0) {
            return false;
        }
        return sendControlInternal(Messages.controlMijiaGet(did, siid, piid), "读取米家属性 " + did);
    }

    /** 设置米家设备属性（value 为 Boolean / 数值，原样交给电脑端）。 */
    public boolean setMijiaProp(String did, int siid, int piid, Object value) {
        if (did == null || did.length() == 0 || value == null) {
            return false;
        }
        return sendControlInternal(Messages.controlMijiaSet(did, siid, piid, value), "设置米家属性 " + did);
    }

    /** 退出米家登录（清除电脑端本地凭证）。 */
    public boolean mijiaLogout() {
        return sendControlInternal(Messages.controlMijiaLogout(), "退出米家登录");
    }

    /** 请求结束电脑上的某个进程。 */
    public boolean requestProcessKill(int pid) {
        return sendControlInternal(Messages.controlProcessKill(pid), "结束进程 PID " + pid);
    }

    /** 反控电脑：拖动媒体播放进度（毫秒）。 */
    public boolean sendMediaSeek(long positionMs) {
        return sendControlInternal(Messages.controlMediaSeek(positionMs), "媒体进度 " + positionMs + " ms");
    }

    // ---------------------------------------------------------------------
    // 反控电脑（手机 → 电脑 CONTROL）
    // ---------------------------------------------------------------------

    private boolean sendControlInternal(JSONObject control, String what) {
        BridgeConnection c = conn;
        if (c == null || state != STATE_CONNECTED) {
            errorEvent("not_connected", "未连接电脑，无法" + what);
            return false;
        }
        boolean ok = linkScheduler.sendControl(control);
        Log.i(TAG, "反控电脑 → " + what + ": " + (ok ? "已发送" : "发送失败"));
        return ok;
    }

    /** 媒体键：play_pause / next / prev / stop / mute。 */
    public boolean sendMediaKey(String key) {
        if (key == null || key.length() == 0) {
            return false;
        }
        return sendControlInternal(Messages.controlMediaKey(key), "媒体键 " + key);
    }

    /** 设置电脑系统音量（0.0~1.0）。 */
    public boolean setPcVolume(float v) {
        if (v < 0f) {
            v = 0f;
        }
        if (v > 1f) {
            v = 1f;
        }
        return sendControlInternal(Messages.controlSetPcVolume(v), "电脑音量 " + Math.round(v * 100) + "%");
    }

    /** 快捷操作：lock / show_desktop / task_manager / sleep / shutdown / restart / screenshot / explorer / settings / alt_tab / run。 */
    public boolean sendPcAction(String action) {
        return sendPcAction(action, null);
    }

    /** 快捷操作（带目标，如 action=launch 时 target=browser/vscode/blender/terminal/explorer/settings）。 */
    public boolean sendPcAction(String action, String target) {
        if (action == null || action.length() == 0) {
            return false;
        }
        // 「截图」统一改为电脑全屏截屏并回传手机相册（而不是只触发系统截图工具）
        if ("screenshot".equals(action)) {
            return requestPcScreenshot();
        }
        String what = "launch".equals(action)
                ? "启动应用 " + target
                : "快捷操作 " + action;
        return sendControlInternal(Messages.controlPcAction(action, target), what);
    }

    /** 请求电脑全屏截图：电脑以 screenshot_data 回传，手机端收到后保存到相册。 */
    public boolean requestPcScreenshot() {
        return sendControlInternal(Messages.controlPcScreenshot(), "电脑截屏");
    }

    /** 手机 → 电脑：把手机复制的文本同步到电脑剪贴板。 */
    public boolean sendClipboard(String text) {
        if (text == null || text.length() == 0) {
            return false;
        }
        // 控制帧长度保护：超长文本截断，避免单帧过大拖垮控制通道
        String t = text.length() > 20000 ? text.substring(0, 20000) : text;
        return sendControlInternal(Messages.controlClipboard(t), "同步剪贴板（" + t.length() + " 字符）");
    }

    /** 手机 → 电脑：拉取最近 20 条剪贴板历史（电脑回传 clipboard_history）。 */
    public boolean requestClipboardHistory() {
        return sendControlInternal(Messages.controlClipboardHistory(), "拉取剪贴板历史");
    }

    /** 最近一次拉取到的剪贴板历史快照（未拉取过则为空列表）。 */
    public Messages.ClipboardHistory getClipboardHistory() {
        return clipboardHistory;
    }

    /** 在电脑上启动应用（browser / vscode / blender / terminal / explorer / settings）。 */
    public boolean sendLaunchApp(String target) {
        return sendPcAction("launch", target);
    }

    public long getSpeakerReceivedBlocks() {
        return speakerPlayer.getReceivedBlocks();
    }

    public long getSpeakerDroppedBlocks() {
        return speakerPlayer.getDroppedBlocks();
    }

    public long getSpeakerQueuedMs() {
        return speakerPlayer.getQueuedMs();
    }

    public List<Discovery.Peer> getPeers() {
        List<Discovery.Peer> l = peers;
        return l == null ? new ArrayList<Discovery.Peer>() : new ArrayList<Discovery.Peer>(l);
    }

    public boolean isProbing() {
        return discovery.isProbing();
    }

    public boolean isBusy() {
        return state != STATE_IDLE;
    }

    public boolean isConnected() {
        // 只有主链路真正完成握手并处于 ACTIVE 才算已连接；
        // 附加链路在线或旧状态残留都不能让界面显示“已连接”。
        BridgeConnection c = conn;
        return state == STATE_CONNECTED && c != null
                && c.getState() == BridgeConnection.STATE_ACTIVE;
    }

    public String getLocalIp() {
        return NetworkUtils.getPrimaryIpv4();
    }

    // ---------------------------------------------------------------------
    // 模式与连接控制
    // ---------------------------------------------------------------------

    public void setMode(int m) {
        if (state != STATE_IDLE) {
            Log.w(TAG, "请先断开当前连接再切换连接方式");
            notifyChanged();
            return;
        }
        if (m < 0 || m > MODE_BT) {
            m = MODE_WIFI;
        }
        if (mode == m) {
            notifyChanged();
            return;
        }
        mode = m;
        prefs.setMode(m);
        Log.i(TAG, "连接方式切换为: " + modeName(m));
        if (m == MODE_WIFI) {
            startProbe();
        } else {
            stopProbe();
        }
        notifyChanged();
    }

    private void startProbe() {
        if (destroyed || mode != MODE_WIFI || state != STATE_IDLE) {
            return;
        }
        discovery.startProbing(prefs.getDeviceId());
    }

    private void stopProbe() {
        discovery.stop();
        peers = new ArrayList<Discovery.Peer>();
    }

    /** 发起连接（Wi-Fi / USB 拨号，或监听模式开始监听）。 */
    /** 启动 Wi-Fi 低延迟辅助设施：UDP 音频通道 + WiFi Lock（消除安卓 WiFi 节电每 ~100ms DTIM 唤醒造成的音频卡顿）。 */
    private void ensureAudioEnhancements() {
        if (destroyed) return;
        try {
            if (udpAudio == null) {
                com.dianxing.phonebridge.net.UdpAudioBridge u = new com.dianxing.phonebridge.net.UdpAudioBridge(
                        new com.dianxing.phonebridge.net.UdpAudioBridge.Callback() {
                            @Override public void onSpeakerPcm(byte[] pcm48k, long timestampUs, String remoteIp) {
                                lastUdpSpeakerMs = System.currentTimeMillis();
                                if (speakerOn) {
                                    speakerPlayer.offer(pcm48k, timestampUs);
                                }
                            }
                        });
                udpAudio = u;
            }
            udpAudio.start();
        } catch (Throwable t) {
            Log.w(TAG, "UDP 音频启动失败（仅走 TCP 音频）: " + t.getMessage());
        }
        try {
            acquireWifiLowLatencyLock();
        } catch (Throwable t) {
            Log.w(TAG, "WiFi Lock 获取失败: " + t.getMessage());
        }
    }

    private void acquireWifiLowLatencyLock() {
        android.content.Context ctx = appCtx;
        if (ctx == null) return;
        android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) ctx.getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
        if (wm == null) return;
        if (wifiLock != null && wifiLock.isHeld()) return;
        int mode = android.os.Build.VERSION.SDK_INT >= 29
                ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF;
        wifiLock = wm.createWifiLock(mode, "PhoneBridge:low_latency");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();
    }

    private void releaseAudioEnhancements() {
        try {
            if (udpAudio != null) { udpAudio.stop(); udpAudio = null; }
        } catch (Throwable ignore) { }
        try {
            if (wifiLock != null) { if (wifiLock.isHeld()) wifiLock.release(); wifiLock = null; }
        } catch (Throwable ignore) { }
    }

    /** 解析 Wi-Fi 目标主机：优先使用 prefs 中合法 IP；为空或非法时自动取已发现电脑的 IP。 */
    private String resolveWifiHost() {
        String h = prefs.getHost();
        if (isUsableWifiHost(h)) return h.trim();
        java.util.List<Discovery.Peer> ps = peers;
        if (ps != null) {
            for (Discovery.Peer p : ps) {
                if (p != null && isUsableWifiHost(p.ip)) {
                    prefs.setHost(p.ip);
                    prefs.setPort(p.tcpPort);
                    Log.i(TAG, "Wi-Fi 地址为空，自动使用发现的电脑: " + p.ip);
                    return p.ip;
                }
            }
        }
        return h == null ? "" : h.trim();
    }

    public void connect() {
        if (state != STATE_IDLE) {
            Log.w(TAG, "当前状态不允许重复连接: " + getStateText());
            notifyChanged();
            return;
        }
        ensureAudioEnhancements();
        String pin = prefs.getPin();
        BridgeConnection.LocalInfo info = buildLocalInfo();
        if (mode == MODE_LISTEN) {
            BridgeConnection c = createConnWithContext(connCallback);
            c.setLocalInfo(info);
            c.setAutoReconnect(prefs.isAutoReconnect());
            conn = c;
            discovery.stop();
            peers = new ArrayList<Discovery.Peer>();
            try {
                c.startListener(Protocol.TCP_PORT, pin, info);
            } catch (Throwable t) {
                Log.e(TAG, "监听端口 " + Protocol.TCP_PORT + " 失败: " + t.getMessage());
                conn = null;
                state = STATE_IDLE;
                errorEvent("listen_failed", "无法监听端口 " + Protocol.TCP_PORT + "：" + t.getMessage());
                return;
            }
            state = STATE_LISTENING;
            // 广播本机监听服务
            discovery.startAnnouncing(info.deviceId, info.name, APP_VERSION, pin != null && pin.length() > 0,
                    Protocol.ROLE_ANDROID);
            String ip = NetworkUtils.getPrimaryIpv4();
            Log.i(TAG, "进入监听模式: " + (ip.length() > 0 ? ip : "0.0.0.0") + ":" + Protocol.TCP_PORT
                    + (pin != null && pin.length() > 0 ? "（需要 PIN）" : "（不校验 PIN）"));
            notifyChanged();
        } else {
            // 纯蓝牙模式（或用户只启用了蓝牙链路）时，主链路必须是 bt，不能再强行走 Wi-Fi
            String primary;
            if (mode == MODE_BT || (!enabledLinks.contains(ChannelScheduler.LINK_WIFI)
                    && !enabledLinks.contains(ChannelScheduler.LINK_USB)
                    && enabledLinks.contains(ChannelScheduler.LINK_BT))) {
                primary = ChannelScheduler.LINK_BT;
            } else {
                primary = (mode == MODE_USB) ? ChannelScheduler.LINK_USB : ChannelScheduler.LINK_WIFI;
            }
            if (ChannelScheduler.LINK_BT.equals(primary)
                    && (btDeviceAddress == null || btDeviceAddress.trim().length() == 0)) {
                conn = null;
                state = STATE_IDLE;
                errorEvent("bt_no_device", "尚未选择电脑蓝牙：请在蓝牙面板点「选择已配对电脑」");
                notifyChanged();
                return;
            }
            String wifiHost = resolveWifiHost();
            int wifiPort = prefs.getPort();
            if (ChannelScheduler.LINK_WIFI.equals(primary) && !isUsableWifiHost(wifiHost)) {
                conn = null;
                errorEvent("bad_host", "Wi-Fi 方式需要填写电脑局域网 IP（不能是 127.0.0.1），或从“发现的电脑”中选择设备");
                return;
            }
            String usbHost = resolveUsbHost();
            // 严格按用户显式勾选的链路组合建链：总览单选时只建立这一条，
            // 绝不因为 USB 拨号时有可用 Wi-Fi 地址就隐式把 Wi-Fi 拉起来。
            List<String> targets = com.dianxing.phonebridge.net.LinkSelection.resolveTargets(primary, enabledLinks);
            discovery.stop();
            peers = new ArrayList<Discovery.Peer>();
            state = STATE_CONNECTING;
            statusDetail = ChannelScheduler.LINK_BT.equals(primary)
                    ? "蓝牙 RFCOMM " + btDeviceAddress
                    : ChannelScheduler.displayName(primary)
                    + (ChannelScheduler.LINK_USB.equals(primary) ? " " + usbHost + ":" + Protocol.TCP_PORT
                        : " " + wifiHost + ":" + wifiPort);
            Log.i(TAG, "开始连接（主链路 " + statusDetail + "，本次链路 " + targets + "）");

            // 清理旧链路实例与调度映射，避免重连/重复 connect 时残留条目
            synchronized (connections) {
                for (BridgeConnection old : connections.values()) {
                    try { old.disconnect("user_disconnect"); } catch (Throwable ignore) { }
                }
                connections.clear();
            }
            linkScheduler.clear();
            linkStats.clear();
            primaryLinkName = primary;

            // 主链路：所有链路统一使用按实例归属的 linkCallback，避免副链路晋升为主连接后仍忽略硬件开关
            String mainHost = ChannelScheduler.LINK_USB.equals(primary) ? usbHost : wifiHost.trim();
            int mainPort = ChannelScheduler.LINK_USB.equals(primary) ? Protocol.TCP_PORT : wifiPort;
            BridgeConnection main = createLink(primary, mainHost, mainPort, pin, info);
            conn = main;
            if (ChannelScheduler.LINK_BT.equals(primary)) {
                main.startBluetooth(btDeviceAddress, pin);
            } else {
                main.startDialer(mainHost, mainPort, pin);
            }

            // 附加链路仅在「多链路」配置页显式勾选组合后才建立
            for (String extra : targets) {
                if (extra.equals(primary)) continue;
                if (ChannelScheduler.LINK_WIFI.equals(extra) && !isUsableWifiHost(wifiHost)) continue;
                String extraHost = ChannelScheduler.LINK_USB.equals(extra) ? usbHost : wifiHost.trim();
                int extraPort = ChannelScheduler.LINK_USB.equals(extra) ? Protocol.TCP_PORT : wifiPort;
                BridgeConnection ec = createLink(extra, extraHost, extraPort, pin, info);
                if (ChannelScheduler.LINK_BT.equals(extra)) {
                    ec.startBluetooth(btDeviceAddress.trim(), pin);
                } else {
                    ec.startDialer(extraHost, extraPort, pin);
                }
            }
            linkScheduler.applyPlan(linkScheduler.planJson());
            notifyChanged();
        }
    }

    /**
     * 解析 USB 目标主机：
     * - 默认 ADB 端口转发 → 127.0.0.1:47811（需手机开启 USB 调试并允许本机授权）；
     * - 免 ADB 的「USB 网络共享直连」→ 使用 RNDIS 网关 IP（如 192.168.42.1 / 192.168.137.1），
     *   先取用户指定值，未指定时按手机 USB 网卡地址自动推导。
     */
    private String resolveUsbHost() {
        if (prefs.isUsbDirectMode()) {
            String saved = prefs.getUsbDirectHost();
            if (saved != null && saved.trim().length() > 0
                    && !"127.0.0.1".equals(saved.trim()) && !"localhost".equals(saved.trim())) {
                return saved.trim();
            }
            String usbIp = NetworkUtils.getUsbInterfaceIpv4();
            if (NetworkUtils.isUsbIpv4(usbIp)) {
                String inferred = usbIp.substring(0, usbIp.lastIndexOf('.') + 1) + "1";
                prefs.setUsbDirectHost(inferred);
                return inferred;
            }
        }
        return "127.0.0.1";
    }

    /** Wi-Fi 目标必须是有效的局域网地址；127.0.0.1 / localhost 属于 USB 链路，不能混用。 */
    private static boolean isUsableWifiHost(String host) {
        if (host == null) return false;
        String h = host.trim();
        return h.length() > 0 && !"127.0.0.1".equals(h) && !"localhost".equals(h);
    }

    private BridgeConnection createLink(final String link, String host, int port, String pin, BridgeConnection.LocalInfo info) {
        final BridgeConnection[] ownerRef = new BridgeConnection[1];
        final BridgeConnection c = createConnWithContext(linkCallback(link, ownerRef));
        ownerRef[0] = c;
        c.setLink(link);
        c.setLocalInfo(info);
        c.setAutoReconnect(prefs.isAutoReconnect());
        c.setOnFrameSentListener(new BridgeConnection.OnFrameSentListener() {
            @Override
            public void onFrameSent(String linkKind, int bytes) {
                linkScheduler.recordSent(linkKind, bytes);
            }
        });
        synchronized (connections) {
            connections.put(link, c);
        }
        linkScheduler.register(link, c);
        Log.i(TAG, "已配置链路 " + ChannelScheduler.displayName(link)
                + (ChannelScheduler.LINK_BT.equals(link) ? " 蓝牙" : " " + host + ":" + port));
        return c;
    }

    private void sendStreamStatesTo(BridgeConnection lc) {
        if (lc == null) return;
        lc.sendStreamState(currentVideoStreamState());
        lc.sendStreamState(micOn && micActual != null ? Messages.StreamState.mic(micActual) : Messages.StreamState.micOff(null));
        lc.sendStreamState(speakerOn && speakerActual != null ? Messages.StreamState.speaker(speakerActual) : Messages.StreamState.speakerOff(null));
    }

    private Messages.StreamState currentVideoStreamState() {
        // videoStarting 期间也报告 on + 期望配置，避免发送 off 触发 PC 清空预览或二次启停抖动
        if (videoOn) {
            if (videoActual != null) return Messages.StreamState.video(videoActual);
            if (videoPending != null) return Messages.StreamState.video(videoPending);
        }
        return Messages.StreamState.videoOff(null);
    }

    /** 选主链路：当前主链路仍 ACTIVE 时保持粘滞，避免 USB/Wi-Fi 反复闪断时主链路标签来回跳。 */
    private BridgeConnection pickBestActiveLink() {
        String sticky = primaryLinkName;
        synchronized (connections) {
            if (sticky != null && sticky.length() > 0) {
                BridgeConnection cur = connections.get(ChannelScheduler.normalize(sticky));
                if (cur != null && cur.getState() == BridgeConnection.STATE_ACTIVE) return cur;
            }
            BridgeConnection best = null;
            for (BridgeConnection c : new java.util.LinkedHashSet<BridgeConnection>(connections.values())) {
                if (c == null || c.getState() != BridgeConnection.STATE_ACTIVE) continue;
                if (best == null || linkPriority(c.getLink()) > linkPriority(best.getLink())) best = c;
            }
            return best;
        }
    }

    private void handleDialLinkConnected(final String link, BridgeConnection owner, BridgeConnection.HandshakeInfo info) {
        if (destroyed || owner.getState() != BridgeConnection.STATE_ACTIVE) return;
        synchronized (connections) {
            // 若该链路已被更新的 BridgeConnection 取代，旧实例握手成功也不覆盖映射
            BridgeConnection mapped = connections.get(link);
            if (mapped != null && mapped != owner) return;
            connections.put(link, owner);
        }
        linkScheduler.register(link, owner);
        BridgeConnection best = pickBestActiveLink();
        if (best != null) {
            conn = best;
            primaryLinkName = best.getLink();
        } else {
            conn = owner;
            primaryLinkName = link;
        }
        state = STATE_CONNECTED;
        peerName = info.name == null ? "" : info.name;
        peerId = info.serverId == null ? "" : info.serverId;
        if (connectedAtMs == 0) connectedAtMs = System.currentTimeMillis();
        Log.i(TAG, "[" + link + "] 握手成功，当前主链路=" + primaryLinkName + ": " + info.name);
        sendStreamStatesTo(owner);
        notifyChanged();
    }

    private void handleDialLinkDisconnected(String link, BridgeConnection owner, String reason, boolean willReconnect, long delayMs) {
        boolean replacedByNewer;
        synchronized (connections) {
            BridgeConnection cur = connections.get(link);
            replacedByNewer = cur != null && cur != owner;
            // 旧实例晚到的断开回调绝不删除新实例映射；会自动重连的实例也保留映射供恢复后使用
            if (cur == owner && !willReconnect) {
                connections.remove(link);
            }
        }
        if (!replacedByNewer) linkStats.remove(link);
        if (!willReconnect) linkScheduler.unregister(owner);
        Log.w(TAG, "[" + link + "] 链路断开: " + reason + " willReconnect=" + willReconnect + " replaced=" + replacedByNewer);
        if (replacedByNewer) {
            notifyChanged();
            return;
        }

        BridgeConnection best = pickBestActiveLink();
        if (best != null) {
            conn = best;
            primaryLinkName = best.getLink();
            state = STATE_CONNECTED;
            sendStreamStatesTo(best);
            notifyChanged();
            return;
        }

        // 没有任何 ACTIVE 链路，但还有链路在自动重连/握手：保持本地硬件与通道开关状态，避免瞬时抖动关掉相机/麦克风
        boolean anyRetrying = willReconnect;
        if (!anyRetrying) {
            synchronized (connections) {
                for (BridgeConnection c : new java.util.LinkedHashSet<BridgeConnection>(connections.values())) {
                    if (c == null) continue;
                    int st = c.getState();
                    if (st == BridgeConnection.STATE_RECONNECT_WAIT || st == BridgeConnection.STATE_CONNECTING
                            || st == BridgeConnection.STATE_HANDSHAKING) {
                        anyRetrying = true;
                        break;
                    }
                }
            }
        }
        if (anyRetrying && mode != MODE_LISTEN) {
            state = STATE_RECONNECT_WAIT;
            reconnectDelayMs = delayMs;
            notifyChanged();
            return;
        }

        // 所有链路彻底断开（用户主动断开或不再重连）：才真正复位硬件与状态
        conn = null;
        primaryLinkName = null;
        stopAllChannelsLocal();
        // 米家：清空二维码与设备列表；登录状态置为「未知（未连接）」，不做任何猜测
        mijiaQrPng = null;
        mijiaLoginUrl = "";
        mijiaDevices = new Messages.MiJiaDevices();
        mijiaPollStatus = "";
        Messages.MiJiaStatus mijiaUnknown = new Messages.MiJiaStatus();
        mijiaUnknown.error = "未知（未连接电脑）";
        mijiaStatus = mijiaUnknown;
        mijiaError = "";
        linkStats.clear();
        peerName = "";
        peerId = "";
        connectedAtMs = 0;
        stats = new BridgeConnection.StatsSnapshot();
        synchronized (connections) { connections.clear(); }
        linkScheduler.clear();
        if (mode == MODE_WIFI && willReconnect == false && !"user_disconnect".equals(reason)) {
            state = STATE_IDLE;
        } else {
            state = STATE_IDLE;
        }
        if (mode == MODE_WIFI) startProbe();
        if (!"user_disconnect".equals(reason) && !"pin_failed".equals(reason) && !"pin_timeout".equals(reason)) {
            errorEvent(reason, disconnectReasonText(reason));
        }
        notifyChanged();
    }

    /** 每条链路独立的回调：携带实例引用，避免同链路重连/替换时旧回调误删新链路。 */
    private BridgeConnection.Callback linkCallback(final String link, final BridgeConnection[] ownerRef) {
        return new BridgeConnection.Callback() {
            @Override public void onLog(String msg) { Log.i(TAG, "[" + link + "] " + msg); }
            @Override public void onStateChanged(int st, String detail) { notifyChanged(); }
            @Override public void onHandshake(final BridgeConnection.HandshakeInfo info) {
                ensureAudioEnhancements();
                runOnMain(new Runnable() {
                    @Override public void run() { handleDialLinkConnected(link, ownerRef[0], info); }
                });
            }
            @Override public void onPinRequired(final String code, final String message) {
                runOnMain(new Runnable() { @Override public void run() { handlePinRequired(code, message); } });
            }
            @Override public void onHandshakeFailed(final String code, final String message) {
                Log.w(TAG, "[" + link + "] 握手失败: " + code + " " + message);
                if ("pin_required".equals(code) || "pin_invalid".equals(code)) {
                    runOnMain(new Runnable() { @Override public void run() { handlePinRequired(code, message); } });
                }
            }
            @Override public void onStreamState(final Messages.StreamState s) {
                // 只接受当前主连接的状态：副链路的旧帧会在重连瞬间覆盖主链路，造成麦克风/扬声器反复启停。
                final BridgeConnection source = ownerRef[0];
                runOnMain(new Runnable() {
                    @Override public void run() { handleRemoteStreamState(source, s); }
                });
            }
            @Override public void onControl(final JSONObject c) { connCallback.onControl(c); }
            @Override public void onError(JSONObject e) { connCallback.onError(e); }
            @Override public void onBye(String reason) {
                Log.i(TAG, "[" + link + "] 对端 BYE: " + reason);
            }
            @Override public void onDisconnected(final String reason, final boolean willReconnect, final long retryDelayMs) {
                runOnMain(new Runnable() {
                    @Override public void run() {
                        handleDialLinkDisconnected(link, ownerRef[0], reason, willReconnect, retryDelayMs);
                    }
                });
            }
            @Override public void onSpeakerAudio(byte[] pcm, long timestampUs) {
                connCallback.onSpeakerAudio(pcm, timestampUs);
            }
            @Override public void onStats(BridgeConnection.StatsSnapshot s) {
                runOnMain(new Runnable() {
                    @Override public void run() {
                        linkStats.put(link, s);
                        stats = mergeLinkStats();
                        notifyChanged();
                    }
                });
            }
        };
    }

    /** 用户主动断开（不自动重连；监听模式下停止监听）。 */
    public void disconnect() {
        if (state == STATE_IDLE && conn == null) {
            return;
        }
        Log.i(TAG, "用户主动断开连接");
        if (mode == MODE_LISTEN) {
            discovery.stop();
        }
        java.util.List<BridgeConnection> all;
        synchronized (connections) {
            all = new java.util.ArrayList<BridgeConnection>(connections.values());
            connections.clear();
        }
        linkScheduler.clear();
        linkStats.clear();
        for (BridgeConnection c : all) {
            c.disconnect("user_disconnect");
        }
        conn = null;
        primaryLinkName = null;
        state = STATE_IDLE;
        releaseAudioEnhancements();
        notifyChanged();
    }

    /** 拨号方收到 pin_required / pin_invalid 后，使用新 PIN 在同一连接重发 HELLO。 */
    public boolean retryPin(String pin) {
        prefs.setPin(pin);
        boolean sent = false;
        for (BridgeConnection c : snapshotAllConnections()) {
            try {
                if (c.retryHello(pin)) {
                    sent = true;
                }
            } catch (Throwable ignore) {
                // 单条链路失败不影响其它链路
            }
        }
        if (sent) {
            Log.i(TAG, "使用新 PIN 重试握手");
            return true;
        }
        // 旧会话已经结束/已握手完成：按当前配置用新 PIN 重新发起连接
        Log.w(TAG, "没有等待 PIN 的会话，使用新 PIN 重新发起连接");
        if (state != STATE_IDLE) {
            disconnect();
        }
        connect();
        return state != STATE_IDLE;
    }

    private BridgeConnection.LocalInfo buildLocalInfo() {
        BridgeConnection.LocalInfo li = new BridgeConnection.LocalInfo();
        li.deviceId = prefs.getDeviceId();
        li.name = Prefs.deviceName();
        li.model = Build.MODEL;
        li.osVersion = Build.VERSION.RELEASE;
        li.sdk = Build.VERSION.SDK_INT;
        li.appVersion = APP_VERSION;
        Messages.StreamConfigSet cfg = new Messages.StreamConfigSet();
        cfg.video = new Messages.VideoConfig(prefs.getVideoWidth(), prefs.getVideoHeight(), prefs.getVideoFps(), 0, false);
        cfg.video.format = "h264";
        cfg.mic = new Messages.AudioConfig(prefs.getMicRate(), 1);
        cfg.speaker = new Messages.AudioConfig(48000, 2);
        li.config = cfg;
        return li;
    }

    // ---------------------------------------------------------------------
    // 连接事件处理（主线程）
    // ---------------------------------------------------------------------

    private void handleConnState(int st, String detail) {
        statusDetail = detail == null ? "" : detail;
        if (st == BridgeConnection.STATE_CONNECTING || st == BridgeConnection.STATE_HANDSHAKING) {
            if (state != STATE_CONNECTED && state != STATE_LISTENING) {
                state = STATE_CONNECTING;
            }
        } else if (st == BridgeConnection.STATE_RECONNECT_WAIT) {
            state = STATE_RECONNECT_WAIT;
        } else if (st == BridgeConnection.STATE_LISTENING) {
            if (mode == MODE_LISTEN) {
                state = STATE_LISTENING;
            }
        }
        notifyChanged();
    }

    private void handleHandshake(BridgeConnection.HandshakeInfo info) {
        state = STATE_CONNECTED;
        peerName = info.name == null ? "" : info.name;
        peerId = info.serverId == null ? "" : info.serverId;
        connectedAtMs = System.currentTimeMillis();
        Log.i(TAG, "握手成功: 对端=" + peerName + (info.sessionId != null && info.sessionId.length() > 0 ? " session=" + info.sessionId : "")
                + (info.pinRequired ? "（PIN 已校验）" : ""));
        // 进入 ACTIVE 后立即发送三条 STREAM_STATE（默认 off，本地已开启则带实际 config）
        sendAllStreamStates();
        notifyChanged();
    }

    private java.util.List<BridgeConnection> snapshotAllConnections() {
        java.util.LinkedHashSet<BridgeConnection> set = new java.util.LinkedHashSet<BridgeConnection>();
        synchronized (connections) {
            set.addAll(connections.values());
        }
        // 始终包含当前主连接 conn，即使链路表曾因竞态漏掉它，也必须把开关/状态送到主会话
        if (conn != null) set.add(conn);
        set.remove(null);
        return new java.util.ArrayList<BridgeConnection>(set);
    }

    private void sendAllStreamStates() {
        // 每条链路都要同步通道状态，保证分流到任意链路的媒体帧都被对端会话接受
        for (BridgeConnection lc : snapshotAllConnections()) {
            sendStreamStatesTo(lc);
        }
    }

    /** 多条 TCP 链路并行时按链路汇总真实发送统计（每帧只会走其中一条，所以速率直接相加）。 */
    private BridgeConnection.StatsSnapshot mergeLinkStats() {
        BridgeConnection.StatsSnapshot merged = new BridgeConnection.StatsSnapshot();
        for (BridgeConnection.StatsSnapshot s : linkStats.values()) {
            if (s == null) continue;
            merged.active |= s.active;
            merged.fps += s.fps;
            merged.videoKbps += s.videoKbps;
            merged.audioKbps += s.audioKbps;
            merged.droppedVideo += s.droppedVideo;
            merged.droppedAudio += s.droppedAudio;
            merged.bytesSent += s.bytesSent;
            merged.bytesReceived += s.bytesReceived;
            if (s.rttMs > merged.rttMs) merged.rttMs = s.rttMs;
            if (s.mediaQueueMs > merged.mediaQueueMs) merged.mediaQueueMs = s.mediaQueueMs;
            if (s.uptimeMs > merged.uptimeMs) merged.uptimeMs = s.uptimeMs;
        }
        return merged;
    }

    /** 向所有在线链路广播通道状态（开关/配置变化时调用）。 */
    private void broadcastStreamState(Messages.StreamState st) {
        if (st == null) return;
        if (mode == MODE_LISTEN) {
            BridgeConnection mc = conn;
            if (mc != null) mc.sendStreamState(st);
            return;
        }
        for (BridgeConnection lc : snapshotAllConnections()) {
            lc.sendStreamState(st);
        }
    }

    private void handlePinRequired(String code, String message) {
        Log.w(TAG, "对端要求 PIN: " + code + (message != null && message.length() > 0 ? " (" + message + ")" : ""));
        state = STATE_CONNECTING;
        Listener l = listener;
        if (l != null) {
            l.onPinRequired(code, message == null ? "" : message);
        }
        notifyChanged();
    }

    private void handleHandshakeFailed(String code, String message) {
        String msg;
        if ("version_unsupported".equals(code)) {
            msg = "协议版本不兼容，请升级电脑端";
        } else if ("busy".equals(code)) {
            msg = "电脑端已有活动会话，稍后自动重试";
        } else if ("rejected".equals(code)) {
            msg = "电脑端拒绝了本次连接";
        } else if ("pin_required".equals(code) || "pin_invalid".equals(code) || "pin_failed".equals(code)) {
            msg = "PIN 校验失败" + (message != null && message.length() > 0 ? "：" + message : "");
        } else {
            msg = message != null && message.length() > 0 ? message : code;
        }
        errorEvent(code, msg);
    }

    private static int linkPriority(String link) {
        if (ChannelScheduler.LINK_USB.equals(link)) return 3;
        if (ChannelScheduler.LINK_WIFI.equals(link)) return 2;
        return 1;
    }

    private void updateAllAudioFormats(Integer micRate, Integer speakerRate, Integer speakerChannels) {
        java.util.List<BridgeConnection> all;
        synchronized (connections) {
            all = new java.util.ArrayList<BridgeConnection>(connections.values());
        }
        for (BridgeConnection c : all) {
            c.updateAudioFormats(micRate, speakerRate, speakerChannels);
        }
    }

    private void handleDisconnected(String reason, boolean willReconnect, long delayMs) {
        reconnectDelayMs = delayMs;
        // 多链路关键保护：清理非活跃非监听连接，若仍有其它 ACTIVE 链路在线则晋升最优链路继续运行，
        // 绝不因为一条 Wi-Fi 断开就把所有链路从表里清空并关掉还在工作的麦克风/扬声器/相机。
        final java.util.List<BridgeConnection> activeLinks = new java.util.ArrayList<BridgeConnection>();
        synchronized (connections) {
            java.util.Iterator<java.util.Map.Entry<String, BridgeConnection>> it = connections.entrySet().iterator();
            while (it.hasNext()) {
                java.util.Map.Entry<String, BridgeConnection> e = it.next();
                BridgeConnection c = e.getValue();
                if (c == null || (c.getState() != BridgeConnection.STATE_ACTIVE && !c.isListening())) {
                    it.remove();
                    linkScheduler.unregister(e.getKey());
                } else if (c.getState() == BridgeConnection.STATE_ACTIVE) {
                    activeLinks.add(c);
                }
            }
        }
        if (!activeLinks.isEmpty()) {
            BridgeConnection best = activeLinks.get(0);
            for (BridgeConnection c : activeLinks) {
                if (linkPriority(c.getLink()) > linkPriority(best.getLink())) best = c;
            }
            conn = best;
            state = STATE_CONNECTED;
            linkScheduler.register(best.getLink(), best);
            sendAllStreamStates();
            Log.i(TAG, "主链路断开(" + reason + ")，已切换到剩余链路 " + best.getLink() + " 继续运行，通道保持开启");
            notifyChanged();
            return;
        }

        boolean listening = (mode == MODE_LISTEN && conn != null && conn.isListening());
        // 无任何在线链路：停止全部采集/播放，通道复位为 OFF
        stopAllChannelsLocal();
        peerName = "";
        peerId = "";
        connectedAtMs = 0;
        stats = new BridgeConnection.StatsSnapshot();
        mediaState = new Messages.MediaState();
        pcStats = new Messages.PcStats();
        if (listening) {
            state = STATE_LISTENING;
            Log.i(TAG, "会话结束(" + reason + ")，继续监听等待新连接");
        } else if (willReconnect) {
            state = STATE_RECONNECT_WAIT;
            Log.i(TAG, "连接断开(" + reason + ")，" + delayMs + "ms 后自动重连");
        } else {
            state = STATE_IDLE;
            conn = null;
            synchronized (connections) {
                connections.clear();
            }
            linkScheduler.clear();
            linkStats.clear();
            Log.i(TAG, "连接已断开: " + reason);
            if (mode == MODE_WIFI) {
                startProbe();
            }
            if (!"user_disconnect".equals(reason) && !"pin_failed".equals(reason) && !"pin_timeout".equals(reason)) {
                errorEvent(reason, disconnectReasonText(reason));
            }
        }
        notifyChanged();
    }

    private String disconnectReasonText(String reason) {
        if ("connect_failed".equals(reason)) {
            if (mode == MODE_BT || "bt".equals(primaryLinkName)) {
                String err = getLastBluetoothError();
                return "蓝牙连接失败：" + (err != null && err.length() > 0
                        ? err : "请确认电脑端已启动 1.2.37、蓝牙已开启且已配对");
            }
            if (mode == MODE_USB || "usb".equals(primaryLinkName)) {
                return prefs.isUsbDirectMode()
                        ? "USB 网络共享直连失败：请确认手机已开启「USB 网络共享」、电脑 IP 正确且电脑端已启动"
                        : "ADB 隧道未建立：请开启「USB 调试」并在手机弹窗勾选允许本机，或改用 USB 网络共享直连（免 ADB）";
            }
            return "无法连接到电脑，请检查 IP、端口与网络";
        }
        if ("heartbeat_timeout".equals(reason)) {
            return "心跳超时，连接已断开";
        }
        if ("handshake_timeout".equals(reason)) {
            return "握手超时，已断开";
        }
        if ("protocol_error".equals(reason)) {
            return "协议错误，连接已断开";
        }
        if ("version_unsupported".equals(reason)) {
            return "协议版本不兼容，请升级";
        }
        if ("remote_bye".equals(reason)) {
            return "电脑端已断开连接";
        }
        if ("write_failed".equals(reason)) {
            return "网络发送失败，连接已断开";
        }
        if ("unstable_link".equals(reason)) {
            return "该链路短时间反复断开，已暂停自动重连；请确认电脑端已启动同版本、网线/Wi-Fi 正常后重新点选链路";
        }
        if ("connection_closed".equals(reason)) {
            return "连接已被对端关闭";
        }
        if ("busy".equals(reason)) {
            return "电脑端忙";
        }
        return "连接已断开：" + reason;
    }

    // ---------------------------------------------------------------------
    // STREAM_STATE：来自对端
    // ---------------------------------------------------------------------

    private void handleRemoteStreamState(BridgeConnection source, Messages.StreamState rs) {
        if (rs == null) {
            return;
        }
        if (source != null && conn != null && source != conn) {
            // 副链路迟到/重复的状态帧忽略，主链路是权威状态源
            return;
        }
        if (Messages.STREAM_VIDEO.equals(rs.channel)) {
            if (!rs.on) {
                if (!videoOn && !videoStarting) {
                    return; // 本地已经是 off → 幂等忽略，不回复
                }
                Log.i(TAG, "对端请求关闭摄像头");
                stopVideoLocal();
                notifyChanged();
            } else {
                Messages.VideoConfig req = rs.videoConfig;
                if (req == null) {
                    req = desiredVideoConfig();
                }
                if (videoOn && !videoStarting && remoteVideoMatches(videoActual, rs)) {
                    return; // 完全一致 → 不回复
                }
                if (videoOn && videoStarting && videoPending != null) {
                    // 启动过程中收到另一条链路相同尺寸/帧率的 on 请求（或多链路广播 echo）时直接忽略，避免反复重启相机
                    Messages.VideoConfig reqV = req;
                    if (videoPending.width == reqV.width && videoPending.height == reqV.height && videoPending.fps == reqV.fps) {
                        return;
                    }
                }
                Log.i(TAG, "对端请求开启摄像头: " + req);
                prefs.setVideoConfig(req.width, req.height, req.fps);
                startVideo(req);
            }
        } else if (Messages.STREAM_MIC.equals(rs.channel)) {
            if (!rs.on) {
                if (!micOn) {
                    return;
                }
                Log.i(TAG, "对端请求关闭麦克风");
                stopMicLocal();
                notifyChanged();
            } else {
                int rate = normalizeRate(rs.audioConfig == null ? prefs.getMicRate() : rs.audioConfig.sampleRate);
                if (micOn && micActual != null && micActual.sampleRate == rate) {
                    return; // 完全一致 → 不回复
                }
                Log.i(TAG, "对端请求开启麦克风: " + rate + "Hz");
                prefs.setMicRate(rate);
                startMic(rate);
            }
        } else if (Messages.STREAM_SPEAKER.equals(rs.channel)) {
            if (!rs.on) {
                if (!speakerOn) {
                    return;
                }
                Log.i(TAG, "对端请求关闭扬声器");
                stopSpeakerLocal();
                notifyChanged();
            } else {
                Messages.AudioConfig req = rs.audioConfig == null ? new Messages.AudioConfig(48000, 2) : rs.audioConfig;
                int rate = normalizeRate(req.sampleRate);
                int ch = req.channels == 1 ? 1 : 2;
                if (speakerOn && speakerActual != null && speakerActual.sampleRate == rate && speakerActual.channels == ch) {
                    return; // 完全一致 → 不回复
                }
                Log.i(TAG, "对端请求开启扬声器: " + rate + "Hz/" + ch + "ch");
                startSpeaker(rate, ch);
            }
        } else {
            Log.w(TAG, "忽略未知通道的 STREAM_STATE: " + rs.channel);
        }
    }

    /** 远端视频请求与本地实际状态比较（rotation/mirror 仅在请求显式携带时比较）。 */
    private static boolean remoteVideoMatches(Messages.VideoConfig actual, Messages.StreamState rs) {
        if (actual == null || rs == null) {
            return false;
        }
        Messages.VideoConfig req = rs.videoConfig;
        if (req == null) {
            return false;
        }
        if (!actual.sameStream(req)) {
            return false;
        }
        if (rs.configJson != null) {
            if (rs.configJson.has("rotation") && actual.rotation != req.rotation) {
                return false;
            }
            if (rs.configJson.has("mirror") && actual.mirror != req.mirror) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------
    // 通道本地操作（仅主线程调用）
    // ---------------------------------------------------------------------

    private Messages.VideoConfig desiredVideoConfig() {
        Messages.VideoConfig v = new Messages.VideoConfig(prefs.getVideoWidth(), prefs.getVideoHeight(), prefs.getVideoFps(), 0, false);
        v.format = "h264";
        return v;
    }

    private static int normalizeRate(int rate) {
        if (rate == 16000 || rate == 44100 || rate == 48000) {
            return rate;
        }
        if (rate <= 16000) {
            return 16000;
        }
        if (rate < 42000) {
            return 44100;
        }
        return 48000;
    }

    private boolean hasCameraPermission() {
        try {
            return appCtx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean hasMicPermission() {
        try {
            return appCtx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void startVideo(Messages.VideoConfig req) {
        if (state != STATE_CONNECTED) {
            notifyChanged();
            return;
        }
        if (!hasCameraPermission()) {
            videoOn = false;
            videoStarting = false;
            videoActual = null;
            errorEvent("camera_permission_denied", "未授予相机权限，请在系统设置中开启后重试");
            return;
        }
        if (req.format == null || req.format.length() == 0) {
            req.format = "h264";
        }
        videoOn = true;
        videoStarting = true;
        videoActual = null;
        videoPending = req.copy();
        torchOn = false;
        cameraController.setEnginePreference(prefs.getEnginePref());
        cameraController.setFacing(prefs.getFacing());
        cameraController.start(req);
        notifyChanged();
    }

    private void stopVideoLocal() {
        videoOn = false;
        videoStarting = false;
        videoActual = null;
        videoPending = null;
        torchOn = false;
        cameraController.stop();
    }

    private void sendVideoOffState(String reason) {
        BridgeConnection c = conn;
        if (c != null) {
            broadcastStreamState(Messages.StreamState.videoOff(reason));
        }
    }

    private void sendVideoState() {
        BridgeConnection c = conn;
        if (c == null) {
            return;
        }
        broadcastStreamState(currentVideoStreamState());
    }

    private void startMic(int rate) {
        if (state != STATE_CONNECTED) {
            notifyChanged();
            return;
        }
        if (!hasMicPermission()) {
            micOn = false;
            micActual = null;
            errorEvent("mic_permission_denied", "未授予麦克风权限，请在系统设置中开启后重试");
            return;
        }
        int r = normalizeRate(rate);
        micStreamer.stop();
        micOn = false;
        micActual = null;
        boolean ok = micStreamer.start(r, micCallback);
        if (!ok) {
            micOn = false;
            micActual = null;
            BridgeConnection c = conn;
            if (c != null) {
                c.sendError("mic_failed", "麦克风启动失败（" + r + "Hz）");
                broadcastStreamState(Messages.StreamState.micOff("mic_failed"));
            }
            errorEvent("mic_failed", "麦克风启动失败（" + r + "Hz）");
            return;
        }
        micOn = true;
        // 必须使用硬件实际开启的采样率（部分设备会回退 48k/44.1k），否则 PC 虚拟麦按错误比率重采样导致变调
        int actualRate = micStreamer.getSampleRate() > 0 ? micStreamer.getSampleRate() : r;
        micActual = new Messages.AudioConfig(actualRate, 1);
        updateAllAudioFormats(actualRate, null, null);
        Log.i(TAG, "麦克风已开启: " + micActual + (actualRate != r ? "（请求 " + r + "Hz 回退）" : ""));
        sendMicState();
        notifyChanged();
    }

    private void stopMicLocal() {
        micOn = false;
        micActual = null;
        micStreamer.stop();
    }

    private void sendMicState() {
        BridgeConnection c = conn;
        if (c == null) {
            return;
        }
        if (micOn && micActual != null) {
            broadcastStreamState(Messages.StreamState.mic(micActual));
        } else {
            broadcastStreamState(Messages.StreamState.micOff(null));
        }
    }

    private void sendMicOffState(String reason) {
        BridgeConnection c = conn;
        if (c != null) {
            broadcastStreamState(Messages.StreamState.micOff(reason));
        }
    }

    private void startSpeaker(int rate, int channels) {
        if (state != STATE_CONNECTED) {
            notifyChanged();
            return;
        }
        speakerPlayer.stop();
        speakerPlayer.setInputFormat(rate, channels);
        speakerOn = false;
        speakerActual = null;
        boolean ok = speakerPlayer.start(rate, channels);
        if (!ok) {
            speakerOn = false;
            speakerActual = null;
            BridgeConnection c = conn;
            if (c != null) {
                c.sendError("speaker_failed", "AudioTrack 初始化失败");
                broadcastStreamState(Messages.StreamState.speakerOff("speaker_failed"));
            }
            errorEvent("speaker_failed", "扬声器初始化失败");
            return;
        }
        speakerOn = true;
        speakerActual = new Messages.AudioConfig(speakerPlayer.getSampleRate(), speakerPlayer.getChannels());
        speakerPlayer.setInputFormat(rate, channels);
        speakerPlayer.setVolume(1f);
        applyMediaVolume(prefs.getSpeakerVolume());
        updateAllAudioFormats(null, rate, channels);
        boolean fallback = (rate != speakerActual.sampleRate || channels != speakerActual.channels);
        Log.i(TAG, "扬声器已开启: " + speakerActual + (fallback ? "（请求 " + rate + "/" + channels + " 不可用，已回退）" : ""));
        BridgeConnection c = conn != null ? conn : this.conn;
        if (c != null && fallback) {
            // 只在主连接请求电脑切换源格式（多链路下避免副连接分别改不同会话的 slot 导致格式不一致）
            c.sendControl(Messages.controlSetSpeakerConfig(speakerActual.sampleRate, speakerActual.channels));
        }
        sendSpeakerState();
        notifyChanged();
    }

    private void stopSpeakerLocal() {
        speakerOn = false;
        speakerActual = null;
        speakerPlayer.stop();
    }

    private void sendSpeakerState() {
        BridgeConnection c = conn;
        if (c == null) {
            return;
        }
        if (speakerOn && speakerActual != null) {
            broadcastStreamState(Messages.StreamState.speaker(speakerActual));
        } else {
            broadcastStreamState(Messages.StreamState.speakerOff(null));
        }
    }

    private void sendSpeakerOffState(String reason) {
        BridgeConnection c = conn;
        if (c != null) {
            broadcastStreamState(Messages.StreamState.speakerOff(reason));
        }
    }

    private void stopAllChannelsLocal() {
        videoOn = false;
        videoStarting = false;
        videoActual = null;
        videoPending = null;
        torchOn = false;
        cameraEngineName = "";
        try {
            cameraController.stop();
        } catch (Throwable t) {
            Log.w(TAG, "停止相机异常: " + t);
        }
        micOn = false;
        micActual = null;
        try {
            micStreamer.stop();
        } catch (Throwable t) {
            Log.w(TAG, "停止麦克风异常: " + t);
        }
        speakerOn = false;
        speakerActual = null;
        try {
            speakerPlayer.stop();
        } catch (Throwable t) {
            Log.w(TAG, "停止扬声器异常: " + t);
        }
    }

    // ---------------------------------------------------------------------
    // 本地 UI 操作
    // ---------------------------------------------------------------------

    public void setVideoEnabled(boolean on) {
        if (on == videoOn) {
            notifyChanged();
            return;
        }
        if (state != STATE_CONNECTED) {
            Log.w(TAG, "未连接，无法切换摄像头");
            notifyChanged();
            return;
        }
        Log.i(TAG, "本地" + (on ? "开启" : "关闭") + "摄像头");
        if (on) {
            startVideo(desiredVideoConfig());
        } else {
            stopVideoLocal();
            sendVideoOffState(null);
            notifyChanged();
        }
    }

    public void setMicEnabled(boolean on) {
        if (on == micOn) {
            notifyChanged();
            return;
        }
        if (state != STATE_CONNECTED) {
            Log.w(TAG, "未连接，无法切换麦克风");
            notifyChanged();
            return;
        }
        Log.i(TAG, "本地" + (on ? "开启" : "关闭") + "麦克风");
        if (on) {
            startMic(prefs.getMicRate());
        } else {
            stopMicLocal();
            sendMicOffState(null);
            notifyChanged();
        }
    }

    public void setSpeakerEnabled(boolean on) {
        if (on == speakerOn) {
            notifyChanged();
            return;
        }
        if (state != STATE_CONNECTED) {
            Log.w(TAG, "未连接，无法切换扬声器");
            notifyChanged();
            return;
        }
        Log.i(TAG, "本地" + (on ? "开启" : "关闭") + "扬声器");
        if (on) {
            startSpeaker(48000, 2);
        } else {
            stopSpeakerLocal();
            sendSpeakerOffState(null);
            notifyChanged();
        }
    }

    public void setVideoConfig(int width, int height, int fps) {
        prefs.setVideoConfig(width, height, fps);
        Log.i(TAG, "视频配置修改为 " + width + "x" + height + "@" + fps);
        if (state == STATE_CONNECTED && videoOn) {
            startVideo(desiredVideoConfig());
        } else {
            notifyChanged();
        }
    }

    public void setMicSampleRate(int rate) {
        int r = normalizeRate(rate);
        prefs.setMicRate(r);
        Log.i(TAG, "麦克风采样率修改为 " + r + "Hz");
        if (state == STATE_CONNECTED && micOn) {
            startMic(r);
        } else {
            notifyChanged();
        }
    }

    public void setEnginePreference(int pref) {
        prefs.setEnginePref(pref);
        cameraController.setEnginePreference(pref);
        Log.i(TAG, "相机引擎偏好修改为 " + enginePrefName(pref));
        if (state == STATE_CONNECTED && videoOn) {
            startVideo(desiredVideoConfig());
        } else {
            notifyChanged();
        }
    }

    public static String enginePrefName(int pref) {
        if (pref == CameraController.ENGINE_CAMERA1) {
            return "Camera1";
        }
        if (pref == CameraController.ENGINE_CAMERA2) {
            return "Camera2";
        }
        return "自动";
    }

    public void setCameraFacing(String facing) {
        String f = "front".equals(facing) ? "front" : "back";
        prefs.setFacing(f);
        cameraController.setFacing(f);
        Log.i(TAG, "相机朝向修改为 " + ("front".equals(f) ? "前置" : "后置"));
        if (state == STATE_CONNECTED && videoOn) {
            startVideo(desiredVideoConfig());
        } else {
            notifyChanged();
        }
    }

    public void switchCamera() {
        String f = "front".equals(prefs.getFacing()) ? "back" : "front";
        setCameraFacing(f);
    }

    public void setSpeakerVolume(float v) {
        if (v < 0f) {
            v = 0f;
        }
        if (v > 1f) {
            v = 1f;
        }
        prefs.setSpeakerVolume(v);
        applyMediaVolume(v);
        speakerPlayer.setVolume(1f);
        lastLocalVolumeSent = v;
        // 双向音量同步：手机调音量 → 电脑系统音量同步变化
        if (state == STATE_CONNECTED) {
            setPcVolume(v);
        }
        notifyChanged();
    }

    /** 当前手机系统「媒体音量」比例（0..1）。硬件音量键/系统音量条调的就是这个。 */
    public float getMediaVolumeRatio() {
        if (audioManager == null) return prefs.getSpeakerVolume();
        try {
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max <= 0) return prefs.getSpeakerVolume();
            return audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) max;
        } catch (Throwable t) {
            return prefs.getSpeakerVolume();
        }
    }

    /** 把 0..1 音量应用到手机系统媒体音量（与音量键同一套档位，真正改变手机音量）。 */
    private void applyMediaVolume(float v) {
        if (v < 0f) v = 0f;
        if (v > 1f) v = 1f;
        if (audioManager == null) return;
        try {
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int idx = Math.round(v * max);
            if (idx < 0) idx = 0;
            if (idx > max) idx = max;
            if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) != idx) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0);
            }
        } catch (Throwable t) {
            Log.w(TAG, "设置手机媒体音量失败: " + t.getMessage());
        }
    }

    // ---------------------------------------------------------------------
    // 多链路 / 音量同步 / 键盘映射 API（供 UI 调用）
    // ---------------------------------------------------------------------

    public ChannelScheduler getLinkScheduler() {
        return linkScheduler;
    }

    public JSONObject getLinkStatus() {
        return lastLinkStatus;
    }

    public java.util.Set<String> getEnabledLinks() {
        synchronized (connections) {
            return new java.util.HashSet<String>(enabledLinks);
        }
    }

    /** 设置允许并行启用的链路组合（wifi / usb / bt 任意其一、其二或全部）。需断开后重连生效。 */
    public void setEnabledLinks(java.util.Set<String> links) {
        synchronized (connections) {
            enabledLinks.clear();
            if (links != null) {
                for (String l : links) enabledLinks.add(ChannelScheduler.normalize(l));
            }
        }
        prefs.setEnabledLinks(enabledLinks);
        Log.i(TAG, "已启用链路组合: " + enabledLinks);
        notifyChanged();
    }

    public void setBtDeviceAddress(String address) {
        btDeviceAddress = address == null ? "" : address.trim();
        prefs.setBtDeviceAddress(btDeviceAddress);
        notifyChanged();
    }

    public String getBtDeviceAddress() {
        return btDeviceAddress;
    }

    /** 最近一次蓝牙链路连接失败原因，供总览蓝牙面板展示。 */
    public String getLastBluetoothError() {
        BridgeConnection bt;
        synchronized (connections) {
            bt = connections.get(ChannelScheduler.LINK_BT);
        }
        return bt == null ? "" : bt.getLastBluetoothError();
    }

    /** 最近一次成功建立的蓝牙 RFCOMM 候选标签（加密/非加密、UUID/通道），供总览页展示。 */
    public String getLastBluetoothCipherLabel() {
        BridgeConnection bt;
        synchronized (connections) {
            bt = connections.get(ChannelScheduler.LINK_BT);
        }
        return bt == null ? "" : bt.getLastBluetoothCipherLabel();
    }

    /** 手机下发分流计划到电脑（routes / quota / audio_priority）。 */
    /** 触控板模块：向当前主链路发送一帧二进制触点包。 */
    public boolean sendTouchpadPacket(byte[] payload) {
        BridgeConnection c = conn;
        if (c == null) return false;
        return c.sendTouchpadFrame(payload);
    }

    /** 电脑键盘模块：发送一帧已编码的键盘数据包（0x62）。 */
    public boolean sendKeyboardPacket(byte[] payload) {
        BridgeConnection c = conn;
        if (c == null) return false;
        return c.sendKeyboardFrame(payload);
    }

    /** 电脑键盘模块：发送 Unicode 文本（自动按码点分片，保护 emoji 代理对不被截断）。 */
    public boolean sendKeyboardText(String text) {
        BridgeConnection c = conn;
        if (c == null || text == null || text.length() == 0) return false;
        java.util.List<String> chunks = com.dianxing.phonebridge.trackpad.KeyboardPacket.splitUtf8(text, 1024);
        for (String chunk : chunks) {
            if (!c.sendKeyboardFrame(com.dianxing.phonebridge.trackpad.KeyboardPacket.encodeText(chunk))) {
                return false;
            }
        }
        return !chunks.isEmpty();
    }

    /** 电脑键盘模块：发送一次组合/普通按键（KeyTap，可携带 Ctrl/Shift/Alt/Win mods 位掩码）。 */
    public boolean sendKeyboardTap(int vkCode, int mods) {
        BridgeConnection c = conn;
        if (c == null) return false;
        return c.sendKeyboardFrame(com.dianxing.phonebridge.trackpad.KeyboardPacket.encodeKey(
                com.dianxing.phonebridge.trackpad.KeyboardPacket.KIND_KEY_TAP, vkCode, mods));
    }

    public boolean sendKeyboardKey(int kind, int vkCode, int mods) {
        BridgeConnection c = conn;
        if (c == null) return false;
        return c.sendKeyboardFrame(com.dianxing.phonebridge.trackpad.KeyboardPacket.encodeKey(kind, vkCode, mods));
    }

    /** 电脑键盘模块：下发键盘开关配置（走 PC keyboard_config 分支）。 */
    public boolean sendKeyboardConfig(boolean enabled) {
        BridgeConnection c = conn;
        if (c == null) return false;
        try {
            JSONObject o = new JSONObject();
            o.put("command", "keyboard_config");
            o.put("enabled", enabled);
            return c.sendControl(o);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 触控板模块：向当前主链路下发开关与灵敏度配置（走 PC touchpad_config 处理分支）。 */
    public boolean sendTouchpadConfig(boolean enabled, double cursor, double scroll, double pinch) {
        BridgeConnection c = conn;
        if (c == null) return false;
        try {
            JSONObject o = new JSONObject();
            o.put("command", "touchpad_config");
            o.put("enabled", enabled);
            o.put("cursorSensitivity", cursor);
            o.put("scrollSensitivity", scroll);
            o.put("pinchSensitivity", pinch);
            return c.sendControl(o);
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean sendLinkPlan(JSONObject plan) {
        JSONObject p;
        try {
            p = plan == null ? linkScheduler.planJson() : new JSONObject(plan.toString());
            p.put("command", Messages.CMD_LINK_PLAN);
        } catch (Exception e) {
            Log.e(TAG, "构造 link_plan 失败: " + e);
            return false;
        }
        linkScheduler.applyPlan(p);
        return sendControlInternal(p, "多链路分流计划");
    }

    /** 键盘音量键映射事件（up / down / mute）。 */
    public boolean sendVolumeKey(String key) {
        JSONObject c = new JSONObject();
        try {
            c.put("command", Messages.CMD_VOLUME_KEY);
            c.put("key", key);
        } catch (Exception ignore) {
            // ignore
        }
        return sendControlInternal(c, "键盘音量键 " + key);
    }

    /** 手机物理音量键 / UI 音量加减：调本地并同步到电脑，保持两侧一致。 */
    public void adjustVolume(float delta) {
        // 以手机真实系统媒体音量为基准（可能不是 prefs 里存的值）
        setSpeakerVolume(getMediaVolumeRatio() + delta);
    }

    public void setAutoReconnect(boolean on) {
        prefs.setAutoReconnect(on);
        BridgeConnection c = conn;
        if (c != null) {
            c.setAutoReconnect(on);
        }
        Log.i(TAG, "自动重连 " + (on ? "已开启" : "已关闭"));
        notifyChanged();
    }

    /** 设置连接 PIN（拨号时作为 hello.pin；监听模式下作为本机校验 PIN）。仅持久化，不打断当前会话。 */
    public void setPin(String pin) {
        prefs.setPin(pin);
        notifyChanged();
    }

    public boolean setTorch(boolean on) {
        if (!videoOn || videoActual == null) {
            Log.w(TAG, "摄像头未开启，无法控制闪光灯");
            errorEvent("unsupported", "请先开启摄像头后再使用闪光灯");
            return false;
        }
        boolean ok = cameraController.setTorch(on);
        if (!ok) {
            if (on) {
                Log.w(TAG, "设备不支持闪光灯或设置失败");
                BridgeConnection c = conn;
                if (c != null) {
                    c.sendError("unsupported", "设备不支持闪光灯");
                }
                errorEvent("unsupported", "设备不支持闪光灯");
                notifyChanged();
                return false;
            }
            ok = true; // 关闭失败视为已关闭
        }
        torchOn = on;
        notifyChanged();
        return ok;
    }

    public void toggleTorch() {
        setTorch(!torchOn);
    }

    // ---------------------------------------------------------------------
    // CONTROL 命令（来自电脑）
    // ---------------------------------------------------------------------

    private void badCommand(String msg) {
        Log.w(TAG, "非法命令: " + msg);
        BridgeConnection c = conn;
        if (c != null) {
            c.sendError("bad_command", msg);
        }
    }

    /** 把云端回读到的默认开关属性写回设备列表条目（本地绝不猜测开关状态）。 */
    private void applyMijiaProp(Messages.MiJiaProp prop) {
        if (prop == null || !prop.ok || !prop.hasValue) {
            return;
        }
        Messages.MiJiaDevices list = mijiaDevices;
        Messages.MiJiaDevice dev = list == null ? null : list.find(prop.did);
        if (dev == null) {
            return;
        }
        if (prop.siid == dev.siid && prop.piid == dev.piid) {
            dev.power = prop.boolValue(dev.power);
            dev.hasPower = true;
        }
    }

    private void applyFacing(String facing, boolean fromRemote) {
        if (!fromRemote && facing.equals(prefs.getFacing())) {
            return;
        }
        prefs.setFacing(facing);
        cameraController.setFacing(facing);
        Log.i(TAG, "相机朝向 → " + ("front".equals(facing) ? "前置" : "后置") + (fromRemote ? "（对端命令）" : ""));
        if (videoOn && state == STATE_CONNECTED) {
            startVideo(desiredVideoConfig()); // 重启相机后 onStarted 会回发带新 rotation/mirror 的 STREAM_STATE
        } else {
            notifyChanged();
        }
    }

    private void handleControl(JSONObject c) {
        if (c == null) {
            return;
        }
        String cmd = c.optString("command", "");
        if (Messages.CMD_SCREENSHOT_DATA.equals(cmd)) {
            Log.i(TAG, "收到 CONTROL: screenshot_data " + c.optInt("width", 0) + "x" + c.optInt("height", 0)
                    + " (" + c.optString("data", "").length() + " base64 字符)");
        } else if (Messages.CMD_CLIPBOARD.equals(cmd)) {
            Log.i(TAG, "收到 CONTROL: clipboard (" + c.optString("text", "").length() + " 字符)");
        } else if (Messages.CMD_MIJIA_QR.equals(cmd)) {
            Log.i(TAG, "收到 CONTROL: mijia_qr (二维码 " + c.optString("qrPng", "").length() + " base64 字符)");
        } else {
            Log.i(TAG, "收到 CONTROL: " + c.toString());
        }
        if (Messages.CMD_LINK_STATUS.equals(cmd)) {
            lastLinkStatus = c;
            notifyChanged();
        } else if (Messages.CMD_LINK_PLAN.equals(cmd)) {
            linkScheduler.applyPlan(c);
            Log.i(TAG, "多链路分流计划已同步");
            notifyChanged();
        } else if (Messages.CMD_PROCESS_LIST.equals(cmd)) {
            // 电脑回传的进程列表：只保留最新快照，界面按需读取
            Messages.ProcessList pl = Messages.ProcessList.fromJson(c);
            processList = pl;
            Log.i(TAG, "收到进程列表: " + pl.items.size() + " 条 / 共 " + pl.total + " 个进程（" + pl.sort + "）");
            notifyChanged();
        } else if (Messages.CMD_MIJIA_STATUS.equals(cmd)) {
            // 电脑端米家登录状态（只读本地凭证，不含 token）
            Messages.MiJiaStatus st = Messages.MiJiaStatus.fromJson(c);
            mijiaStatus = st;
            mijiaError = st.error;
            Log.i(TAG, "米家登录状态: " + (st.loggedIn ? "已登录" : "未登录")
                    + (st.expireMs > 0 ? "（凭证至 " + st.expireMs + "）" : "")
                    + (st.error.length() > 0 ? " — " + st.error : ""));
            notifyChanged();
        } else if (Messages.CMD_MIJIA_QR.equals(cmd)) {
            // 电脑端返回的登录二维码：base64 PNG 解码后暂存，弹窗由界面自行决定
            Messages.MiJiaQr qr = Messages.MiJiaQr.fromJson(c);
            mijiaLoginUrl = qr.loginUrl;
            mijiaError = qr.error;
            mijiaPollStatus = "";
            byte[] png = null;
            if (qr.qrPng.length() > 0) {
                try {
                    png = android.util.Base64.decode(qr.qrPng, android.util.Base64.DEFAULT);
                } catch (IllegalArgumentException e) {
                    png = null;
                    mijiaError = "二维码数据解码失败：" + e.getMessage();
                }
            }
            mijiaQrPng = png;
            if (qr.loggedIn) {
                mijiaPollStatus = "ok";
            }
            Log.i(TAG, "米家登录二维码: " + (png == null ? "未取得（" + qr.error + "）" : (png.length + " 字节")));
            notifyChanged();
        } else if (Messages.CMD_MIJIA_POLL.equals(cmd)) {
            Messages.MiJiaPoll poll = Messages.MiJiaPoll.fromJson(c);
            mijiaPollStatus = poll.status;
            mijiaError = poll.error;
            if ("ok".equals(poll.status)) {
                mijiaQrPng = null;
                mijiaLoginUrl = "";
                Log.i(TAG, "米家扫码登录成功");
            } else {
                Log.i(TAG, "米家扫码轮询: " + poll.status + (poll.error.length() > 0 ? " — " + poll.error : ""));
            }
            notifyChanged();
        } else if (Messages.CMD_MIJIA_DEVICES.equals(cmd)) {
            Messages.MiJiaDevices devices = Messages.MiJiaDevices.fromJson(c);
            mijiaDevices = devices;
            mijiaError = devices.error;
            Log.i(TAG, "米家设备列表: " + devices.items.size() + " 台 / 共 " + devices.total
                    + (devices.error.length() > 0 ? " — " + devices.error : ""));
            // 拿到列表后逐个回读默认开关属性（最多 40 台），保证界面显示的是云端真实值
            int asked = 0;
            for (Messages.MiJiaDevice d : devices.items) {
                if (asked++ >= 40) {
                    break;
                }
                requestMijiaGet(d.did, d.siid, d.piid);
            }
            notifyChanged();
        } else if (Messages.CMD_MIJIA_PROP.equals(cmd)) {
            Messages.MiJiaProp prop = Messages.MiJiaProp.fromJson(c);
            applyMijiaProp(prop);
            Log.i(TAG, "米家属性回读: did=" + prop.did + " siid=" + prop.siid + " piid=" + prop.piid
                    + " ok=" + prop.ok + (prop.hasValue ? " value=" + prop.value : "")
                    + (prop.error.length() > 0 ? " — " + prop.error : ""));
            mijiaError = prop.error;
            notifyChanged();
        } else if (Messages.CMD_MIJIA_SET.equals(cmd)) {
            boolean ok = c.optBoolean("ok", false);
            String did = c.optString("did", "");
            String err = c.optString("error", "");
            mijiaError = ok ? "" : (err == null || err.length() == 0 ? "设置米家属性失败" : err);
            Log.i(TAG, "米家属性设置: did=" + did + " " + (ok ? "成功" : "失败 — " + mijiaError));
            if (!ok) {
                errorEvent("mijia_set_failed", "设置米家属性失败: " + mijiaError);
            }
            // 设置成功后立刻回读一次真实值，绝不在本地猜测开关状态
            if (ok && did != null && did.length() > 0) {
                Messages.MiJiaDevice dev = mijiaDevices.find(did);
                requestMijiaGet(did, dev == null ? 2 : dev.siid, dev == null ? 1 : dev.piid);
            }
            notifyChanged();
        } else if (Messages.CMD_MIJIA_LOGOUT.equals(cmd)) {
            mijiaStatus = new Messages.MiJiaStatus();
            mijiaQrPng = null;
            mijiaLoginUrl = "";
            mijiaDevices = new Messages.MiJiaDevices();
            mijiaPollStatus = "";
            mijiaError = "";
            Log.i(TAG, "米家已退出登录（电脑端凭证已清除）");
            notifyChanged();
        } else if (Messages.CMD_PROCESS_KILL.equals(cmd)) {
            int pid = c.optInt("pid", 0);
            boolean ok = c.optBoolean("ok", false);
            String err = c.optString("error", "");
            String nm = c.optString("target", "");
            Log.i(TAG, "结束进程结果: PID " + pid + " " + (ok ? "成功" : "失败") + (err.length() > 0 ? " — " + err : ""));
            errorEvent(ok ? "process_kill_ok" : "process_kill_failed",
                    ok ? ("已结束进程 " + (nm.length() > 0 ? nm : ("PID " + pid))) : ("结束进程失败: " + err));
            notifyChanged();
        } else if (Messages.CMD_SET_VIDEO_CONFIG.equals(cmd)) {
            if (!c.has("width") || !c.has("height") || !c.has("fps")) {
                badCommand("set_video_config 缺少 width/height/fps");
                return;
            }
            int w = c.optInt("width", -1);
            int h = c.optInt("height", -1);
            int fps = c.optInt("fps", -1);
            // 画质上限：最高 2K（2560×1440）、最高 60fps（更高配置由相机/编码器自动回退，不在此处接受虚高请求）
            boolean fpsOk = (fps >= 5 && fps <= 60);
            if (w < 160 || w > 2560 || h < 120 || h > 1440 || !fpsOk) {
                badCommand("set_video_config 参数非法（上限 2560x1440@60）: " + w + "x" + h + "@" + fps);
                return;
            }
            prefs.setVideoConfig(w, h, fps);
            if (videoOn) {
                Messages.VideoConfig nc = new Messages.VideoConfig(w, h, fps, 0, false);
                nc.format = (videoActual != null && videoActual.format != null) ? videoActual.format : "h264";
                startVideo(nc);
            } else {
                Log.i(TAG, "视频当前为 off，已记录期望配置 " + w + "x" + h + "@" + fps);
                notifyChanged();
            }
        } else if (Messages.CMD_SWITCH_CAMERA.equals(cmd)) {
            String f = "front".equals(prefs.getFacing()) ? "back" : "front";
            applyFacing(f, true);
        } else if (Messages.CMD_SET_CAMERA.equals(cmd)) {
            String f = c.optString("facing", "");
            if (!"front".equals(f) && !"back".equals(f)) {
                badCommand("set_camera facing 非法: " + f);
                return;
            }
            applyFacing(f, true);
        } else if (Messages.CMD_SET_TORCH.equals(cmd)) {
            if (!c.has("on")) {
                badCommand("set_torch 缺少 on");
                return;
            }
            boolean on = c.optBoolean("on", false);
            if (!videoOn || videoActual == null) {
                BridgeConnection cc = conn;
                if (cc != null) {
                    cc.sendError("unsupported", "摄像头未开启，无法控制闪光灯");
                }
                return;
            }
            boolean ok = cameraController.setTorch(on);
            if (!ok) {
                if (on) {
                    BridgeConnection cc = conn;
                    if (cc != null) {
                        cc.sendError("unsupported", "设备不支持闪光灯");
                    }
                    errorEvent("unsupported", "设备不支持闪光灯");
                } else {
                    ok = true;
                }
            } else {
                torchOn = on;
            }
            notifyChanged();
        } else if (Messages.CMD_SET_MIC_CONFIG.equals(cmd)) {
            if (!c.has("sampleRate")) {
                badCommand("set_mic_config 缺少 sampleRate");
                return;
            }
            int rate = c.optInt("sampleRate", -1);
            if (rate != 16000 && rate != 44100 && rate != 48000) {
                badCommand("set_mic_config sampleRate 非法: " + rate);
                return;
            }
            prefs.setMicRate(rate);
            if (micOn) {
                startMic(rate);
            } else {
                Log.i(TAG, "麦克风当前为 off，已记录期望采样率 " + rate);
                notifyChanged();
            }
        } else if (Messages.CMD_SET_SPEAKER_VOLUME.equals(cmd)) {
            if (!c.has("volume")) {
                badCommand("set_speaker_volume 缺少 volume");
                return;
            }
            double v = c.optDouble("volume", -1);
            if (Double.isNaN(v) || v < 0 || v > 1) {
                badCommand("set_speaker_volume volume 非法: " + v);
                return;
            }
            float fv = (float) v;
            prefs.setSpeakerVolume(fv);
            // 电脑音量变化 → 同步修改手机系统媒体音量（不是只改本 App 的 AudioTrack 增益）
            applyMediaVolume(fv);
            speakerPlayer.setVolume(1f);
            lastLocalVolumeSent = fv;
            // 电脑侧下发的音量只在本机生效，绝不回发 set_pc_volume：
            // 否则手机→电脑→手机形成回环，两端音量会来回震荡导致不一致。
            Log.i(TAG, "电脑侧同步手机媒体音量 → " + Math.round(fv * 100) + "%（已抑制回环）");
            notifyChanged();
        } else if (Messages.CMD_MEDIA_STATE.equals(cmd)) {
            Messages.MediaState ms = Messages.MediaState.fromJson(c, mediaState);
            ms.updatedAtMs = android.os.SystemClock.elapsedRealtime();
            mediaState = ms;
            notifyChanged();
        } else if (Messages.CMD_PC_STATS.equals(cmd)) {
            Messages.PcStats ps = Messages.PcStats.fromJson(c);
            ps.updatedAtMs = android.os.SystemClock.elapsedRealtime();
            pcStats = ps;
            notifyChanged();
        } else if (Messages.CMD_REQUEST_KEYFRAME.equals(cmd)) {
            try {
                cameraController.requestKeyFrame();
                Log.i(TAG, "收到 request_keyframe，已请求 H.264 编码器立即输出 IDR");
            } catch (Throwable t) {
                Log.w(TAG, "request_keyframe 处理失败: " + t.getMessage());
            }
        } else if (Messages.CMD_CLIPBOARD.equals(cmd)) {
            String text = c.optString("text", "");
            if (text != null && text.length() > 0) {
                Listener l = listener;
                if (l != null) {
                    l.onClipboardReceived(text);
                }
            }
        } else if (Messages.CMD_CLIPBOARD_HISTORY.equals(cmd)) {
            Messages.ClipboardHistory h = Messages.ClipboardHistory.fromJson(c);
            clipboardHistory = h;
            Log.i(TAG, "剪贴板历史: " + h.items.size() + " 条");
            notifyChanged();
        } else if (Messages.CMD_SCREENSHOT_DATA.equals(cmd)) {
            Messages.ScreenshotData sd = Messages.ScreenshotData.fromJson(c);
            byte[] bytes = new byte[0];
            if (sd.error.length() == 0) {
                try {
                    bytes = android.util.Base64.decode(sd.data, android.util.Base64.DEFAULT);
                } catch (Throwable t) {
                    sd.error = "截图数据解码失败: " + t.getMessage();
                }
            }
            Log.i(TAG, "电脑截图: " + sd.width + "x" + sd.height + " " + bytes.length + " 字节"
                    + (sd.error.length() > 0 ? " 失败: " + sd.error : ""));
            Listener l = listener;
            if (l != null) {
                l.onPcScreenshot(sd.id, sd.mime, bytes, sd.error);
            }
            notifyChanged();
        } else if (Messages.CMD_SET_SPEAKER_CONFIG.equals(cmd)) {
            // 协议中 set_speaker_config 为手机→电脑方向；若电脑发来则按请求重启播放并回发实际状态
            int rate = normalizeRate(c.optInt("sampleRate", 48000));
            int ch = c.optInt("channels", 2) == 1 ? 1 : 2;
            if (speakerOn) {
                startSpeaker(rate, ch);
            } else {
                Log.i(TAG, "扬声器当前为 off，忽略 set_speaker_config");
            }
        } else {
            Log.i(TAG, "忽略未知命令: " + cmd);
        }
    }
}

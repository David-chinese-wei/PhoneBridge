package com.dianxing.phonebridge.net;

import com.dianxing.phonebridge.media.OpusAudioCodec;
import com.dianxing.phonebridge.protocol.Frame;
import com.dianxing.phonebridge.protocol.FrameCodec;
import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.protocol.Protocol;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 单条 TCP 连接上的 PBCP 会话承载：
 * - 拨号方（dialer）与监听方（listener）两种角色；
 * - 独立读线程 + 写线程，每通道有界队列（视频 6 帧 / 音频 16 块 / 控制 64 条，满则丢最旧）；
 * - 握手状态机、PIN 重试、心跳 2s / 10s 超时、STATS 每秒、BYE、拨号方自动重连（1/2/3/5s 退避）。
 */
public class BridgeConnection {

    public static final int ROLE_DIALER = 1;
    public static final int ROLE_LISTENER = 2;

    public static final int STATE_IDLE = 0;
    public static final int STATE_CONNECTING = 1;
    public static final int STATE_HANDSHAKING = 2;
    public static final int STATE_ACTIVE = 3;
    public static final int STATE_RECONNECT_WAIT = 4;
    public static final int STATE_LISTENING = 5;

    private static final int CTRL_QUEUE_CAP = 128;
    private static final int VIDEO_QUEUE_CAP = 10;
    private static final int AUDIO_QUEUE_CAP = 16;

    /** 蓝牙 RFCOMM 服务 UUID（与 Windows 端 RfcommServiceProvider 一致）。 */
    public static final UUID BT_SERVICE_UUID = UUID.fromString("a4f8e1b0-7c2d-4e35-9a10-6b5c0d8e2f41");
    /** 标准串口 SPP UUID（Windows 11 同时广播，兼容 Android 6.0 老蓝牙栈的 SDP 查询）。 */
    public static final UUID BT_SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");

    /** 本端身份与期望初始配置（HELLO / HELLO_ACK 使用）。 */
    public static class LocalInfo {
        public String deviceId = "";
        public String name = "";
        public String model = "";
        public String osVersion = "";
        public int sdk;
        public String appVersion = "1.2.35";
        public Messages.StreamConfigSet config = new Messages.StreamConfigSet();
    }

    /** 握手成功信息。 */
    public static class HandshakeInfo {
        public boolean dialerSide;
        public String serverId = "";
        public String name = "";
        public String sessionId = "";
        public boolean pinRequired;
        public long serverTimeMs;
        public Messages.StreamConfigSet config;
        public Messages.Hello peerHello;
    }

    /** 每秒统计快照。 */
    public static class StatsSnapshot {
        public boolean active;
        public double fps;
        public double videoKbps;
        public double audioKbps;
        public double rttMs;
        public double mediaQueueMs;
        public long droppedVideo;
        public long droppedAudio;
        public long bytesSent;
        public long bytesReceived;
        public long uptimeMs;
    }

    public interface Callback {
        void onLog(String msg);

        void onStateChanged(int state, String detail);

        void onHandshake(HandshakeInfo info);

        void onPinRequired(String code, String message);

        void onHandshakeFailed(String code, String message);

        void onStreamState(Messages.StreamState state);

        void onControl(JSONObject control);

        void onError(JSONObject error);

        void onBye(String reason);

        /** willReconnect=true 时表示拨号方将在 retryDelayMs 后自动重连。 */
        void onDisconnected(String reason, boolean willReconnect, long retryDelayMs);

        /** 收到电脑回传的扬声器 PCM 块（通道 SPEAKER）。 */
        void onSpeakerAudio(byte[] pcm, long timestampUs);

        /**
         * 收到电脑画面投屏帧（TYPE_SCREEN_FRAME，负载为单帧 JPEG）。
         * 在读线程上回调：实现方必须立刻返回（只做入槽/丢弃），禁止在此解码 JPEG。
         */
        void onScreenFrame(byte[] jpeg, long timestampUs);

        void onStats(StatsSnapshot snapshot);
    }

    /** 帧实际写出回调（用于多链路调度器统计真实速率）。 */
    public interface OnFrameSentListener {
        void onFrameSent(String link, int bytes);
    }

    private volatile OnFrameSentListener frameSentListener;

    public void setOnFrameSentListener(OnFrameSentListener listener) {
        this.frameSentListener = listener;
    }

    private final Callback cb;
    private final ScheduledExecutorService scheduler;
    private final Object lock = new Object();

    private volatile boolean running;
    private volatile boolean autoReconnect = true;
    private volatile int state = STATE_IDLE;
    private volatile int role = 0;
    private volatile String host = "";
    private volatile int port = Protocol.TCP_PORT;
    private volatile String listenerPin = "";
    private volatile String link = "wifi";
    private volatile String btAddress = "";
    private volatile LocalInfo localInfo = new LocalInfo();
    private volatile int reconnectAttempt = 0;
    /** 连续「握手成功后极短时间即断开」次数，用于退避与熔断，防止 1 秒无限闪断。 */
    private volatile int fastDropStreak = 0;
    private volatile String lastPin = "";
    private volatile String lastBluetoothError = "";
    private volatile String lastBluetoothCipherLabel = "";

    /** 最近一次蓝牙连接失败原因，供 UI 展示（避免“直接不可用”且无提示）。 */
    public String getLastBluetoothError() {
        return lastBluetoothError;
    }

    /** 最近一次蓝牙 RFCOMM 成功建立的候选方式（加密/非加密、UUID/通道），供 UI 展示兼容状态。 */
    public String getLastBluetoothCipherLabel() {
        return lastBluetoothCipherLabel;
    }

    // guarded by lock
    private Session session;
    private final java.util.List<Session> listenerSessions = new java.util.ArrayList<Session>();
    private ServerSocket serverSocket;
    private Thread acceptThread;

    private volatile android.content.Context appContext;

    public void setAppContext(android.content.Context ctx) {
        this.appContext = ctx != null ? ctx.getApplicationContext() : null;
    }

    private boolean hasBtScanPermission() {
        if (android.os.Build.VERSION.SDK_INT < 31) return true;
        return appContext != null && appContext.checkSelfPermission("android.permission.BLUETOOTH_SCAN")
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasBtConnectPermission() {
        if (android.os.Build.VERSION.SDK_INT < 31) return true;
        return appContext != null && appContext.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    public BridgeConnection(Callback cb) {
        this.cb = cb;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "bridge-timer");
                t.setDaemon(true);
                return t;
            }
        });
        scheduler.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                if (role == ROLE_LISTENER) {
                    java.util.List<Session> snapshot;
                    synchronized (lock) {
                        snapshot = new java.util.ArrayList<Session>(listenerSessions);
                    }
                    for (Session s : snapshot) {
                        try { s.tick(); } catch (Throwable t) { log("tick 异常: " + t); }
                    }
                } else {
                    Session s = session;
                    if (s != null) {
                        // 只有稳定在线超过阈值才复位退避，避免「握手成功 20ms 就断」把闪断计数清零
                        if (fastDropStreak > 0 && s.handshakeDone && s.activeSinceMs > 0
                                && System.currentTimeMillis() - s.activeSinceMs >= ReconnectPolicy.STABLE_ACTIVITY_MS) {
                            synchronized (lock) {
                                fastDropStreak = 0;
                                reconnectAttempt = 0;
                            }
                            log("链路稳定在线超过 10s，重连退避已复位");
                        }
                        try { s.tick(); } catch (Throwable t) { log("tick 异常: " + t); }
                    }
                }
            }
        }, 250, 250, TimeUnit.MILLISECONDS);
    }

    private void log(String msg) {
        cb.onLog(msg);
    }

    private void setState(int s, String detail) {
        state = s;
        cb.onStateChanged(s, detail);
    }

    public int getState() {
        return state;
    }

    public void setAutoReconnect(boolean on) {
        autoReconnect = on;
    }

    private final OpusAudioCodec opusCodec = new OpusAudioCodec();
    private volatile boolean opusEnabled;
    private volatile int micRate = 48000;
    private volatile int micChannels = 1;
    private volatile int speakerRate = 48000;
    private volatile int speakerChannels = 2;

    /** 动态更新本连接音频编解码的源/目标格式（采集回退或扬声器重配时调用，避免 Opus 按旧采样率切帧）。 */
    public void updateAudioFormats(Integer newMicRate, Integer newSpeakerRate, Integer newSpeakerChannels) {
        if (newMicRate != null && newMicRate > 0) micRate = newMicRate;
        if (newSpeakerRate != null && newSpeakerRate > 0) speakerRate = newSpeakerRate;
        if (newSpeakerChannels != null && (newSpeakerChannels == 1 || newSpeakerChannels == 2)) {
            speakerChannels = newSpeakerChannels;
        }
    }

    public void setLocalInfo(LocalInfo info) {
        if (info != null) {
            localInfo = info;
            if (info.config != null && info.config.mic != null) {
                micRate = info.config.mic.sampleRate > 0 ? info.config.mic.sampleRate : 48000;
                micChannels = info.config.mic.channels > 0 ? info.config.mic.channels : 1;
            }
            if (info.config != null && info.config.speaker != null) {
                speakerRate = info.config.speaker.sampleRate > 0 ? info.config.speaker.sampleRate : 48000;
                speakerChannels = info.config.speaker.channels > 0 ? info.config.speaker.channels : 2;
            }
        }
    }

    /** 本连接承载的物理链路：wifi / usb / bt；写入 HELLO.link 供 PC 端识别。 */
    public void setLink(String linkKind) {
        this.link = linkKind == null ? "wifi" : linkKind;
    }

    public String getLink() {
        return link;
    }

    // ---------------------------------------------------------------------
    // 拨号方
    // ---------------------------------------------------------------------

    /** 开始拨号连接；断线后根据 autoReconnect 退避重连，直到 disconnect() 或不可重试错误。 */
    public void startDialer(String host, int port, String initialPin) {
        synchronized (lock) {
            if (running) {
                return;
            }
            role = ROLE_DIALER;
            this.host = host;
            this.port = port;
            // 自动纠正未显式设置 link 的直连场景：连回环或 USB 网络共享子网即 USB 链路
            if (("wifi".equals(link) || link == null) && host != null) {
                if ("127.0.0.1".equals(host) || "localhost".equals(host)
                        || com.dianxing.phonebridge.util.NetworkUtils.isUsbIpv4(host)) {
                    link = "usb";
                }
            }
            running = true;
            reconnectAttempt = 0;
            fastDropStreak = 0;
        }
        setState(STATE_CONNECTING, host + ":" + port);
        final String pin = initialPin == null ? "" : initialPin;
        lastPin = pin;
        scheduler.execute(new Runnable() {
            @Override
            public void run() {
                dialerConnect(pin);
            }
        });
    }

    /** 开始蓝牙 RFCOMM 拨号；断线后自动重连，直到 disconnect()。 */
    public void startBluetooth(String address, String initialPin) {
        synchronized (lock) {
            if (running) {
                return;
            }
            role = ROLE_DIALER;
            link = "bt";
            btAddress = address == null ? "" : address;
            running = true;
            reconnectAttempt = 0;
            fastDropStreak = 0;
        }
        setState(STATE_CONNECTING, "bt:" + btAddress);
        final String pin = initialPin == null ? "" : initialPin;
        lastPin = pin;
        scheduler.execute(new Runnable() {
            @Override
            public void run() {
                bluetoothConnect(pin);
            }
        });
    }

    @android.annotation.SuppressLint("MissingPermission")
    private void bluetoothConnect(String initialPin) {
        if (!running || role != ROLE_DIALER) {
            return;
        }
        final Session s = new Session(ROLE_DIALER);
        Closeable sock = null;
        try {
            if (!hasBtConnectPermission() || !hasBtScanPermission()) {
                throw new IOException("缺少蓝牙连接/扫描权限，请在系统设置授权");
            }
            android.bluetooth.BluetoothAdapter adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                throw new IOException("本机不支持蓝牙");
            }
            if (!adapter.isEnabled()) {
                throw new IOException("手机蓝牙未开启");
            }
            if (btAddress == null || !btAddress.matches("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")) {
                throw new IOException("尚未选择电脑蓝牙：请在蓝牙面板点「选择已配对电脑」");
            }
            // Android 官方要求：蓝牙扫描期间 RFCOMM connect 极易失败，连接前先取消发现
            try {
                if (adapter.isDiscovering()) {
                    adapter.cancelDiscovery();
                }
            } catch (Throwable ignore) {
                // 忽略权限差异
            }

            // Android 6.0（API 23）RFCOMM 要求目标设备已在系统蓝牙中配对，否则 SDP / connect 必然失败
            boolean bonded = false;
            try {
                java.util.Set<android.bluetooth.BluetoothDevice> paired = adapter.getBondedDevices();
                if (paired != null) {
                    for (android.bluetooth.BluetoothDevice d : paired) {
                        if (btAddress.equalsIgnoreCase(d.getAddress())) {
                            bonded = true;
                            break;
                        }
                    }
                }
            } catch (Throwable ignore) { }
            if (!bonded) {
                throw new IOException("电脑蓝牙尚未与手机配对：请先在手机系统蓝牙设置中配对电脑，再回到 App 选择该设备");
            }

            final android.bluetooth.BluetoothDevice device = adapter.getRemoteDevice(btAddress);

            // 按需逐个创建候选 socket（不一次性预建全部，避免 Android 6.0 蓝牙栈资源耗尽）。
            // 关键兼容点：Windows 11 蓝牙适配器常无输入/显示能力，secure socket 要求的“已认证链接密钥”
            // 会失败，因此必须同时尝试 createInsecureRfcommSocketToServiceRecord；
            // 并同时覆盖自定义 UUID 与标准 SPP UUID（Windows 端两套 SDP 均已广播）。
            java.util.List<java.util.concurrent.Callable<android.bluetooth.BluetoothSocket>> candidates =
                    new java.util.ArrayList<java.util.concurrent.Callable<android.bluetooth.BluetoothSocket>>();
            candidates.add(new java.util.concurrent.Callable<android.bluetooth.BluetoothSocket>() {
                @Override public android.bluetooth.BluetoothSocket call() throws Exception {
                    return device.createRfcommSocketToServiceRecord(BT_SERVICE_UUID);
                }
            });
            candidates.add(new java.util.concurrent.Callable<android.bluetooth.BluetoothSocket>() {
                @Override public android.bluetooth.BluetoothSocket call() throws Exception {
                    return device.createInsecureRfcommSocketToServiceRecord(BT_SERVICE_UUID);
                }
            });
            candidates.add(new java.util.concurrent.Callable<android.bluetooth.BluetoothSocket>() {
                @Override public android.bluetooth.BluetoothSocket call() throws Exception {
                    return device.createRfcommSocketToServiceRecord(BT_SPP_UUID);
                }
            });
            candidates.add(new java.util.concurrent.Callable<android.bluetooth.BluetoothSocket>() {
                @Override public android.bluetooth.BluetoothSocket call() throws Exception {
                    return device.createInsecureRfcommSocketToServiceRecord(BT_SPP_UUID);
                }
            });
            // 最后兜底：部分 Windows 蓝牙栈 SDP 条目 Android 6.0 解析不到，直接尝试 RFCOMM 通道 1~4
            for (int ch = 1; ch <= 4; ch++) {
                final int channel = ch;
                candidates.add(new java.util.concurrent.Callable<android.bluetooth.BluetoothSocket>() {
                    @Override public android.bluetooth.BluetoothSocket call() throws Exception {
                        java.lang.reflect.Method m = device.getClass().getMethod("createRfcommSocket", int.class);
                        return (android.bluetooth.BluetoothSocket) m.invoke(device, channel);
                    }
                });
            }

            android.bluetooth.BluetoothSocket connected = null;
            String lastErr = "无可用蓝牙通道";
            String[] labels = { "加密自定义UUID", "非加密自定义UUID", "加密SPP", "非加密SPP",
                    "通道1", "通道2", "通道3", "通道4" };
            for (int i = 0; i < candidates.size(); i++) {
                if (!running) {
                    return;
                }
                android.bluetooth.BluetoothSocket cand = null;
                java.util.concurrent.ExecutorService exec = null;
                String label = i < labels.length ? labels[i] : ("候选" + (i + 1));
                try {
                    cand = candidates.get(i).call();
                    final android.bluetooth.BluetoothSocket target = cand;
                    final java.util.concurrent.atomic.AtomicReference<IOException> errRef =
                            new java.util.concurrent.atomic.AtomicReference<IOException>();
                    exec = Executors.newSingleThreadExecutor(new ThreadFactory() {
                        @Override public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "bt-rfcomm-connect");
                            t.setDaemon(true);
                            return t;
                        }
                    });
                    exec.submit(new Runnable() {
                        @Override public void run() {
                            try { target.connect(); }
                            catch (IOException e) { errRef.set(e); }
                            catch (Throwable t) { errRef.set(new IOException(t.toString())); }
                        }
                    }).get(5, TimeUnit.SECONDS);
                    if (errRef.get() == null) {
                        connected = cand;
                        cand = null; // 成功后交由 Session 持有
                        lastBluetoothCipherLabel = label;
                        log("蓝牙 RFCOMM 连接成功（" + label + "，BT 4.2+ / SPP 兼容模式）");
                        break;
                    }
                    lastErr = label + ": " + errRef.get().getMessage();
                } catch (Throwable t) {
                    lastErr = label + ": " + (t.getMessage() != null ? t.getMessage() : t.toString());
                } finally {
                    if (exec != null) exec.shutdownNow();
                    if (cand != null) closeQuietly(cand);
                }
            }
            if (connected == null) {
                throw new IOException("蓝牙 RFCOMM 连接失败（电脑端需已启动 PhoneBridge 且蓝牙开启、已配对）：" + lastErr);
            }
            sock = connected;
            synchronized (lock) {
                if (!running) {
                    closeQuietly(sock);
                    return;
                }
                session = s;
            }
            lastBluetoothError = "";
            setState(STATE_HANDSHAKING, "bt handshake");
            android.bluetooth.BluetoothSocket finalBs = connected;
            s.attachStream(finalBs.getInputStream(), finalBs.getOutputStream(), finalBs, initialPin);
        } catch (IOException e) {
            closeQuietly(sock);
            String msg = e.getMessage() != null ? e.getMessage() : e.toString();
            lastBluetoothError = msg;
            log("蓝牙连接失败: " + msg);
            if (!s.ended.get()) {
                onSessionEnded(s, "connect_failed");
            }
        } catch (Throwable t) {
            closeQuietly(sock);
            String msg = t.getMessage() != null ? t.getMessage() : t.toString();
            lastBluetoothError = msg;
            log("蓝牙连接异常: " + msg);
            if (!s.ended.get()) {
                onSessionEnded(s, "connect_failed");
            }
        }
    }

    /** 拨号方在收到 pin_required / pin_invalid 后使用新 PIN 重发 HELLO（同一连接）。返回是否真正发出。 */
    public boolean retryHello(String pin) {
        Session s;
        synchronized (lock) {
            s = session;
        }
        if (s != null && !s.aborted && !s.handshakeDone) {
            log("重发 HELLO（PIN 重试）");
            lastPin = pin == null ? "" : pin;
            // 延长等待 PIN 的会话超时，避免用户输入较慢时会话被提前回收
            s.pinDeadlineMs = System.currentTimeMillis() + 120000L;
            s.sendHello(pin == null ? "" : pin);
            return true;
        }
        return false;
    }

    private void dialerConnect(String initialPin) {
        if (!running || role != ROLE_DIALER) {
            return;
        }
        final String h = host;
        final int p = port;
        log("TCP 连接 " + h + ":" + p + " ...");
        final Session s = new Session(ROLE_DIALER);
        Socket sock = null;
        try {
            sock = new Socket();
            sock.connect(new InetSocketAddress(h, p), 5000);
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(0);
            try { sock.setSendBufferSize(512 * 1024); sock.setReceiveBufferSize(2 * 1024 * 1024); } catch (Throwable ignore) { }
            synchronized (lock) {
                if (!running) {
                    closeQuietly(sock);
                    return;
                }
                session = s;
            }
            setState(STATE_HANDSHAKING, "handshake");
            s.attach(sock, initialPin);
        } catch (IOException e) {
            closeQuietly(sock);
            log("连接失败: " + e.getMessage());
            if (!s.ended.get()) {
                onSessionEnded(s, "connect_failed");
            }
        } catch (Throwable t) {
            closeQuietly(sock);
            log("连接异常: " + t);
            if (!s.ended.get()) {
                onSessionEnded(s, "connect_failed");
            }
        }
    }


    // ---------------------------------------------------------------------
    // 监听方
    // ---------------------------------------------------------------------

    /** 开始监听；port 被占用等异常抛出给调用方处理。会话结束后继续 accept。 */
    public void startListener(int port, String pin, LocalInfo info) throws IOException {
        synchronized (lock) {
            if (running) {
                return;
            }
            role = ROLE_LISTENER;
            listenerPin = pin == null ? "" : pin;
            if (info != null) {
                localInfo = info;
            }
            running = true;
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(port));
            serverSocket = ss;
            acceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop();
                }
            }, "bridge-accept");
            acceptThread.start();
        }
        setState(STATE_LISTENING, "0.0.0.0:" + port);
    }

    public boolean isListening() {
        ServerSocket ss;
        synchronized (lock) {
            ss = serverSocket;
        }
        return running && role == ROLE_LISTENER && ss != null && !ss.isClosed();
    }

    private void acceptLoop() {
        log("开始监听端口 " + port);
        while (running) {
            ServerSocket ss;
            synchronized (lock) {
                ss = serverSocket;
            }
            if (ss == null) {
                break;
            }
            Socket sock;
            try {
                sock = ss.accept();
            } catch (IOException e) {
                break; // serverSocket 被关闭
            }
            try {
                sock.setTcpNoDelay(true);
                sock.setSoTimeout(0);
                // 发送缓冲限 256KB（参考 scrcpy 背压思路：避免内核悄悄缓存数秒视频造成延迟越滚越大）
                sock.setSendBufferSize(512 * 1024);
                sock.setReceiveBufferSize(2 * 1024 * 1024);
            } catch (IOException ignore) {
                // 忽略设置失败
            }
            // 多链路监听：允许 WiFi + USB(RNDIS/adb) 多条 TCP 同时接入，不再因为已有会话就回 busy 拒绝。
            // 上限 6 条并发会话防恶意占满；握手成功后按 hello.link 去重替换同链路旧会话。
            Session ns = new Session(ROLE_LISTENER);
            String inferred = inferLinkFromSocket(sock);
            ns.sessionLink = inferred;
            java.util.List<Session> toClose = new java.util.ArrayList<Session>();
            synchronized (lock) {
                listenerSessions.add(ns);
                // 先清理已结束会话
                for (java.util.Iterator<Session> it = listenerSessions.iterator(); it.hasNext(); ) {
                    Session old = it.next();
                    if (old.aborted || old.ended.get()) it.remove();
                }
                if (listenerSessions.size() > 6) {
                    // 淘汰最早的未握手或已失效会话
                    Session oldest = listenerSessions.get(0);
                    if (!oldest.ended.get() && !oldest.aborted) toClose.add(oldest);
                }
                session = pickPrimaryListenerLocked();
            }
            for (Session old : toClose) {
                listenerSessions.remove(old);
                try { old.closeGraceful("busy", true); } catch (Throwable ignore) { }
            }
            log("接受连接: " + sock.getRemoteSocketAddress() + " 推断链路=" + inferred);
            ns.attach(sock, null);
        }
        log("监听循环结束");
    }

    private void sendBusyAndClose(Socket sock) {
        try {
            Messages.HelloAck ack = new Messages.HelloAck();
            ack.ok = false;
            ack.code = "busy";
            ack.message = "监听方已有活动会话";
            Frame f = new Frame(Protocol.TYPE_HELLO_ACK, Protocol.CH_CONTROL, Protocol.FLAG_JSON, 0,
                    Messages.toBytes(ack.toJson()));
            OutputStream out = sock.getOutputStream();
            FrameCodec.writeFrame(out, f);
        } catch (Throwable ignore) {
            // 忽略
        }
        closeQuietly(sock);
    }

    // ---------------------------------------------------------------------
    // 主动断开（用户操作）
    // ---------------------------------------------------------------------

    /** 用户主动断开：拨号方不重连；监听方停止监听；活动会话发送 BYE 后关闭。 */
    public void disconnect(String reason) {
        Session s = session;
        java.util.List<Session> targets;
        synchronized (lock) {
            running = false;
            targets = new java.util.ArrayList<Session>(listenerSessions);
            if (session != null && !targets.contains(session)) targets.add(session);
            if (targets.isEmpty() && session != null) targets.add(session);
            if (role == ROLE_LISTENER) targets = new java.util.ArrayList<Session>(listenerSessions);
        }
        s = session != null ? session : (targets.isEmpty() ? null : targets.get(0));
        if (role == ROLE_LISTENER) {
            for (final Session fs : targets) {
                fs.closeGraceful(reason, true);
                scheduler.schedule(new Runnable() {
                    @Override public void run() { if (!fs.ended.get()) fs.abort(reason); }
                }, 800, TimeUnit.MILLISECONDS);
            }
            closeServerQuietly();
            listenerSessions.clear();
            session = null;
            setState(STATE_IDLE, reason);
            cb.onDisconnected(reason, false, 0);
            return;
        }
        if (s != null) {
            s.closeGraceful(reason, true);
            final Session fs = s;
            final String r = reason;
            scheduler.schedule(new Runnable() {
                @Override
                public void run() {
                    if (!fs.ended.get()) {
                        fs.abort(r);
                    }
                }
            }, 800, TimeUnit.MILLISECONDS);
        } else {
            boolean listener;
            synchronized (lock) {
                listener = (role == ROLE_LISTENER);
            }
            if (listener) {
                closeServerQuietly();
            }
            setState(STATE_IDLE, reason);
            cb.onDisconnected(reason, false, 0);
        }
    }

    private void closeServerQuietly() {
        ServerSocket ss;
        synchronized (lock) {
            ss = serverSocket;
            serverSocket = null;
        }
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignore) {
                // 忽略
            }
        }
    }

    public void shutdown() {
        synchronized (lock) {
            running = false;
        }
        Session s;
        synchronized (lock) {
            s = session;
            session = null;
        }
        java.util.List<Session> allL;
        synchronized (lock) {
            allL = new java.util.ArrayList<Session>(listenerSessions);
            listenerSessions.clear();
        }
        for (Session ls : allL) {
            ls.abort("shutdown");
        }
        if (s != null) {
            s.abort("shutdown");
        }
        closeServerQuietly();
        scheduler.shutdownNow();
    }

    // ---------------------------------------------------------------------
    // 发送 API（线程安全）
    // ---------------------------------------------------------------------

    private static String inferLinkFromSocket(Socket sock) {
        try {
            String localIp = sock.getLocalAddress() != null ? sock.getLocalAddress().getHostAddress() : "";
            String remoteIp = sock.getInetAddress() != null ? sock.getInetAddress().getHostAddress() : "";
            if ("127.0.0.1".equals(remoteIp) || "::1".equals(remoteIp)) return "usb";
            if (com.dianxing.phonebridge.util.NetworkUtils.isUsbIpv4(localIp) || com.dianxing.phonebridge.util.NetworkUtils.isUsbIpv4(remoteIp)) return "usb";
        } catch (Throwable ignore) { }
        return "wifi";
    }

    private static String normalizeLinkKind(String raw, String fallback) {
        if (raw == null || raw.trim().length() == 0) return fallback;
        String s = raw.trim().toLowerCase(java.util.Locale.US);
        if ("bt".equals(s) || "bluetooth".equals(s) || "rfcomm".equals(s)) return "bt";
        if ("usb".equals(s) || "adb".equals(s) || "wire".equals(s)) return "usb";
        return "wifi";
    }

    /** 主会话优先级：USB > WiFi > 蓝牙；偏好已完成握手的会话。 */
    private Session pickPrimaryListenerLocked() {
        Session best = null;
        int bestRank = -1;
        for (Session s : listenerSessions) {
            if (s.aborted || s.closing || s.ended.get()) continue;
            String lk = s.sessionLink != null ? s.sessionLink : "wifi";
            int rank = ("usb".equals(lk) ? 30 : ("wifi".equals(lk) ? 20 : 10)) + (s.handshakeDone ? 2 : 1);
            if (rank > bestRank) { bestRank = rank; best = s; }
        }
        return best;
    }

    private java.util.List<Session> activeTargetSessions() {
        if (role != ROLE_LISTENER) {
            Session s = activeSession();
            return s == null ? java.util.Collections.<Session>emptyList() : java.util.Collections.singletonList(s);
        }
        java.util.List<Session> out = new java.util.ArrayList<Session>();
        synchronized (lock) {
            for (Session s : listenerSessions) {
                if (!s.aborted && !s.closing && s.handshakeDone) out.add(s);
            }
        }
        return out;
    }

    public int getActiveSessionCount() {
        if (role != ROLE_LISTENER) {
            return activeSession() != null ? 1 : 0;
        }
        int n = 0;
        synchronized (lock) {
            for (Session s : listenerSessions) if (!s.aborted && !s.ended.get()) n++;
        }
        return n;
    }

    public java.util.List<String> getActiveListenerLinks() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        synchronized (lock) {
            for (Session ls : listenerSessions) {
                if (!ls.aborted && !ls.closing && ls.handshakeDone && ls.sessionLink != null && !out.contains(ls.sessionLink)) {
                    out.add(ls.sessionLink);
                }
            }
        }
        return out;
    }

    public String getRemoteHost() {
        return host;
    }

    private Session activeSession() {
        Session s;
        synchronized (lock) {
            s = session;
        }
        if (s == null || s.aborted || s.closing || !s.handshakeDone) {
            return null;
        }
        return s;
    }

    /** 发送一帧触控板原始触点数据；只发本 BridgeConnection 当前活动会话一次，避免多链路重复注入。 */
    public boolean sendTouchpadFrame(byte[] payload) {
        Session s = activeSession();
        if (s == null || payload == null || payload.length == 0) return false;
        s.enqueueControl(new Frame(Protocol.TYPE_TOUCHPAD, Protocol.CH_CONTROL, 0, 0, payload));
        return true;
    }

    /** 发送一帧键盘文本/按键数据；同样只发当前活动会话一次，避免多链路重复输入。 */
    public boolean sendKeyboardFrame(byte[] payload) {
        Session s = activeSession();
        if (s == null || payload == null || payload.length == 0) return false;
        s.enqueueControl(new Frame(Protocol.TYPE_KEYBOARD, Protocol.CH_CONTROL, 0, 0, payload));
        return true;
    }

    public boolean sendStreamState(Messages.StreamState st) {
        java.util.List<Session> targets = activeTargetSessions();
        for (Session s : targets) s.sendJson(Protocol.TYPE_STREAM_STATE, st.toJson());
        return !targets.isEmpty();
    }

    public boolean sendControl(JSONObject control) {
        java.util.List<Session> targets = activeTargetSessions();
        for (Session s : targets) s.sendJson(Protocol.TYPE_CONTROL, control);
        return !targets.isEmpty();
    }

    public boolean sendError(String code, String message) {
        java.util.List<Session> targets = activeTargetSessions();
        for (Session s : targets) s.sendJson(Protocol.TYPE_ERROR, Messages.buildError(code, message));
        return !targets.isEmpty();
    }

    /** 发送一帧 JPEG；队列上限 2 帧，满则丢最旧并计入 droppedVideo。 */
    public boolean sendVideoFrame(byte[] jpeg, long timestampUs) {
        Session s = activeSession();
        if (s == null || jpeg == null || jpeg.length == 0 || jpeg.length > Protocol.MAX_PAYLOAD) {
            return false;
        }
        Frame f = new Frame(Protocol.TYPE_VIDEO_FRAME, Protocol.CH_VIDEO, Protocol.FLAG_KEYFRAME, timestampUs, jpeg);
        return s.enqueueMedia(Protocol.CH_VIDEO, f, s.videoQ, VIDEO_QUEUE_CAP);
    }

    /** 发送麦克风 PCM16LE 块；队列上限 6 块，满则丢最旧并计入 droppedAudio。 */
    public boolean sendMicAudio(byte[] pcm, long timestampUs) {
        Frame f = new Frame(Protocol.TYPE_AUDIO_FRAME, Protocol.CH_MICROPHONE, 0, timestampUs, pcm);
        return sendMicAudioDirect(f);
    }

    /** 供 ChannelScheduler 直接投递已构造的视频/麦克风帧。 */
    public boolean sendVideoFrameDirect(Frame f) {
        return sendVideoFrameDirectToLink(null, f);
    }

    /**
     * 按调度器选中的物理链路定向投递视频帧。
     * 修复监听模式下多条会话并存时只投给内部主会话（优先 USB）导致 WiFi 链路空转的问题。
     */
    public boolean sendVideoFrameDirectToLink(String linkKind, Frame f) {
        if (f == null || f.payload == null || f.payload.length == 0
                || f.payload.length > Protocol.MAX_PAYLOAD) {
            return false;
        }
        Session s = resolveSessionForLink(linkKind);
        if (s == null || !s.handshakeDone || s.aborted || s.closing) return false;
        return s.enqueueMedia(Protocol.CH_VIDEO, f, s.videoQ, VIDEO_QUEUE_CAP);
    }

    private Session resolveSessionForLink(String linkKind) {
        if (role != ROLE_LISTENER) {
            // 拨号模式下本对象只代表一条物理链路：若调度器指定了其它链路标签，拒绝错投（返回 false 让调度器重选）
            if (linkKind != null) {
                String target = normalizeLinkKind(linkKind, link);
                if (!target.equals(link)) return null;
            }
            return activeSession();
        }
        String target = linkKind == null ? null : normalizeLinkKind(linkKind, linkKind);
        synchronized (lock) {
            if (target != null) {
                for (Session ls : listenerSessions) {
                    if (target.equals(ls.sessionLink) && ls.handshakeDone && !ls.aborted && !ls.closing && !ls.ended.get()) {
                        return ls;
                    }
                }
                return null;
            }
            Session prim = pickPrimaryListenerLocked();
            if (prim != null && prim.handshakeDone) return prim;
            for (Session ls : listenerSessions) {
                if (ls.handshakeDone && !ls.aborted && !ls.closing) return ls;
            }
            return null;
        }
    }

    public boolean sendMicAudioDirect(Frame f) {
        return sendMicAudioDirectToLink(null, f);
    }

    public boolean sendMicAudioDirectToLink(String linkKind, Frame f) {
        if (f == null || f.payload == null || f.payload.length == 0
                || f.payload.length > Protocol.MAX_PAYLOAD) {
            return false;
        }
        Session s = resolveSessionForLink(linkKind);
        if (s == null || !s.handshakeDone || s.aborted || s.closing) return false;
        Frame out = f;
        if (s.sessionOpus && f.type == Protocol.TYPE_AUDIO_FRAME && f.channel == Protocol.CH_MICROPHONE) {
            // 麦克风线上固定 1ch Opus（编码器内部把输入重采样到 48k/1ch）
            byte[] encoded = opusCodec.encode(f.payload, micRate, 1, 1);
            if (encoded != null) {
                out = new Frame(f.type, f.channel, f.flags | Protocol.FLAG_AUDIO_OPUS, f.timestamp, encoded);
            }
        }
        s.enqueueMedia(Protocol.CH_MICROPHONE, out, s.micQ, AUDIO_QUEUE_CAP);
        return true;
    }

    public int pendingVideo() {
        Session s = activeSession();
        if (s == null) return 0;
        synchronized (s.qLock) { return s.videoQ.size(); }
    }

    public int pendingVideoForLink(String linkKind) {
        Session s = resolveSessionForLink(linkKind);
        if (s == null) return 0;
        synchronized (s.qLock) { return s.videoQ.size(); }
    }

    public int pendingAudioForLink(String linkKind) {
        Session s = resolveSessionForLink(linkKind);
        if (s == null) return 0;
        synchronized (s.qLock) { return s.micQ.size() + s.speakerQ.size(); }
    }

    public int pendingAudio() {
        Session s = activeSession();
        if (s == null) return 0;
        synchronized (s.qLock) { return s.micQ.size() + s.speakerQ.size(); }
    }

    public int pendingTotal() {
        Session s = activeSession();
        if (s == null) return 0;
        synchronized (s.qLock) {
            return s.controlQ.size() + s.videoQ.size() + s.micQ.size() + s.speakerQ.size();
        }
    }

    public StatsSnapshot getStats() {
        Session s = activeSession();
        // 只读快照：外部 UI/诊断读取绝不能清零发送统计窗口，否则每秒帧率/码率被反复归零导致偏低甚至为 0
        return s == null ? new StatsSnapshot() : s.computeStats(System.currentTimeMillis(), false);
    }

    /** 零分配读取当前 RTT（供调度器高频选路使用）。 */
    public double currentRttMs() {
        Session s = activeSession();
        return s == null ? 0 : s.rttMs;
    }

    // ---------------------------------------------------------------------
    // 会话结束处理（拨号方重连 / 监听方继续 accept）
    // ---------------------------------------------------------------------

    private void onSessionEnded(Session s, String reason) {
        boolean isDialer = (s.srole == ROLE_DIALER);
        synchronized (lock) {
            if (s.srole == ROLE_LISTENER) {
                listenerSessions.remove(s);
                session = pickPrimaryListenerLocked();
            } else if (session == s) {
                session = null;
            }
        }
        if (isDialer) {
            boolean retry = false;
            boolean paused = false;
            long delay = 0;
            long activeDurationMs = s.activeSinceMs > 0 ? System.currentTimeMillis() - s.activeSinceMs : -1;
            boolean fastDrop = ReconnectPolicy.isFastDrop(activeDurationMs);
            int streak;
            synchronized (lock) {
                if (fastDrop) {
                    fastDropStreak++;
                    streak = fastDropStreak;
                } else {
                    fastDropStreak = 0;
                    streak = 0;
                }
                paused = ReconnectPolicy.shouldPause(streak);
                // 远端 BYE（例如电脑端“刷新连接”/重启监听）属于可恢复断开，应自动重连；
                // 只有本地用户主动断开、PIN 失败、握手不可重试错误或连续闪断熔断才不重试。
                boolean retryable = !s.nonRetryable
                        && !"user_disconnect".equals(reason)
                        && !"pin_failed".equals(reason)
                        && !"pin_timeout".equals(reason)
                        && !paused;
                if (running && retryable && autoReconnect) {
                    retry = true;
                    delay = ReconnectPolicy.nextDelayMs(streak, "bt".equals(link), System.nanoTime());
                    reconnectAttempt++;
                } else {
                    running = false;
                }
            }
            if (fastDrop) {
                log("握手后 " + activeDurationMs + "ms 内即断开（连续闪断 " + streak + " 次）"
                        + (paused ? "，已暂停自动重连" : ""));
            }
            if (retry) {
                log("连接中断(" + reason + ")，" + delay + "ms 后自动重连");
                setState(STATE_RECONNECT_WAIT, reason);
                cb.onDisconnected(reason, true, delay);
                final String retryPin = lastPin;
                final boolean btLink = "bt".equals(link);
                scheduler.schedule(new Runnable() {
                    @Override
                    public void run() {
                        if (btLink) {
                            bluetoothConnect(retryPin);
                        } else {
                            dialerConnect(retryPin);
                        }
                    }
                }, delay, TimeUnit.MILLISECONDS);
            } else {
                String finalReason = paused ? "unstable_link" : reason;
                setState(STATE_IDLE, finalReason);
                cb.onDisconnected(finalReason, false, 0);
            }
        } else {
            boolean stillRunning;
            int remaining;
            synchronized (lock) {
                stillRunning = running;
                session = pickPrimaryListenerLocked();
                remaining = 0;
                for (Session ls : listenerSessions) {
                    if (!ls.aborted && !ls.ended.get()) remaining++;
                }
            }
            if (stillRunning) {
                if (session != null && session.handshakeDone) setState(STATE_ACTIVE, "active");
                else setState(STATE_LISTENING, "listening");
            } else {
                closeServerQuietly();
                setState(STATE_IDLE, reason);
            }
            // 多链路监听：仍有多条会话在线时不向上层抛“连接已断开”（避免误停麦克风/扬声器），仅最后一条断开时通知
            if (remaining == 0 || !stillRunning) {
                cb.onDisconnected(reason, false, 0);
            }
        }
    }

    private static void closeQuietly(Closeable s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignore) {
                // 忽略
            }
        }
    }

    // =====================================================================
    // Session：一条 TCP 连接
    // =====================================================================

    private final class Session {
        final int srole;
        volatile String sessionLink;
        volatile boolean sessionOpus;
        volatile Socket socket;
        volatile Closeable closer;
        volatile InputStream in;
        volatile OutputStream out;
        volatile boolean aborted;
        volatile boolean closing;
        volatile boolean handshakeDone;
        volatile String closeReason;
        long lastFlushMs = System.currentTimeMillis();
        boolean nonRetryable; // 拨号方：握手失败且不应自动重连

        final Object qLock = new Object();
        final ArrayDeque<Frame> controlQ = new ArrayDeque<Frame>(16);
        final ArrayDeque<Frame> videoQ = new ArrayDeque<Frame>(4);
        final ArrayDeque<Frame> micQ = new ArrayDeque<Frame>(8);
        final ArrayDeque<Frame> speakerQ = new ArrayDeque<Frame>(8);
        final long[] seq = new long[Protocol.CHANNEL_COUNT];
        final AtomicBoolean ended = new AtomicBoolean(false);

        // 握手
        volatile long handshakeStartMs;
        volatile boolean pinWaiting;
        volatile long pinDeadlineMs;
        volatile int pinFailures;

        // 统计
        volatile long lastReceiveMs;
        long activeSinceMs;
        long lastHeartbeatSentMs;
        long lastStatsSentMs;
        volatile double rttMs;
        long bytesSent;
        long bytesReceived;
        long droppedVideo;
        long droppedAudio;
        long winStartMs;
        long winVideoFrames;
        long winVideoBytes;
        long winAudioBytes;

        Session(int role) {
            this.srole = role;
            this.sessionLink = link;
        }

        void attach(Socket sock, String initialPin) {
            this.socket = sock;
            this.closer = sock;
            try {
                this.in = sock.getInputStream();
                // 64KB 输出缓冲：高码率下合并视频帧写入，减少 syscall；写线程按延迟策略决定 flush 时机
                this.out = new BufferedOutputStream(sock.getOutputStream(), 64 * 1024);
            } catch (IOException e) {
                log("获取 socket 流失败: " + e.getMessage());
                closeReason = "socket_init_failed";
                abort("socket_init_failed");
                return;
            }
            startPumps(initialPin);
        }

        void attachStream(InputStream in, OutputStream out, Closeable closer, String initialPin) {
            this.closer = closer;
            this.in = in;
            this.out = out;
            startPumps(initialPin);
        }

        private void startPumps(String initialPin) {
            long now = System.currentTimeMillis();
            lastReceiveMs = now;
            handshakeStartMs = now;
            Thread writer = new Thread(new Runnable() {
                @Override
                public void run() {
                    writerLoop();
                }
            }, "bridge-writer");
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    readerLoop();
                }
            }, "bridge-reader");
            writer.start();
            reader.start();
            if (srole == ROLE_DIALER) {
                sendHello(initialPin == null ? "" : initialPin);
            }
        }

        // ------------------------- 发送入队 -------------------------

        private void enqueueControl(Frame f) {
            synchronized (qLock) {
                if (aborted || closing) {
                    return;
                }
                f.seq = seq[Protocol.CH_CONTROL] & 0xFFFFFFFFL;
                seq[Protocol.CH_CONTROL] = (seq[Protocol.CH_CONTROL] + 1) & 0xFFFFFFFFL;
                while (controlQ.size() >= CTRL_QUEUE_CAP) {
                    controlQ.pollFirst();
                }
                controlQ.addLast(f);
                qLock.notifyAll();
            }
        }

        void sendJson(int type, JSONObject json) {
            enqueueControl(new Frame(type, Protocol.CH_CONTROL, Protocol.FLAG_JSON, 0, Messages.toBytes(json)));
        }

        boolean enqueueMedia(int ch, Frame f, ArrayDeque<Frame> q, int cap) {
            synchronized (qLock) {
                if (aborted || closing || !handshakeDone) {
                    return false;
                }
                f.seq = seq[ch] & 0xFFFFFFFFL;
                seq[ch] = (seq[ch] + 1) & 0xFFFFFFFFL;
                boolean isH264 = ch == Protocol.CH_VIDEO && (f.flags & Protocol.FLAG_VIDEO_H264) != 0;
                if (isH264) {
                    // H.264 参考链保护：队列满绝不偷偷挤掉队里的参考帧。
                    // 新 IDR 到来时直接清空旧队列（旧 P 帧已无意义，新 IDR 自包含可独立解码）；
                    // 普通 P 帧在队列满时直接丢弃本帧并返回 false，让调度器标记等待下一 IDR。
                    boolean isKey = (f.flags & Protocol.FLAG_KEYFRAME) != 0;
                    if (q.size() >= cap) {
                        if (isKey) {
                            droppedVideo += q.size();
                            q.clear();
                        } else {
                            droppedVideo++;
                            return false;
                        }
                    }
                    q.addLast(f);
                    qLock.notifyAll();
                    return true;
                }
                // MJPEG 帧间独立：队列最多保留 2 帧（最新优先，类似 ScreenStream conflated 队列），绝不让过期 JPEG 排队
                int effCap = Math.min(cap, 2);
                while (q.size() >= effCap) {
                    q.pollFirst();
                    if (ch == Protocol.CH_VIDEO) {
                        droppedVideo++;
                    } else {
                        droppedAudio++;
                    }
                }
                q.addLast(f);
                qLock.notifyAll();
                return true;
            }
        }

        void sendHello(String pin) {
            if (aborted || closing) {
                return;
            }
            Messages.Hello h = new Messages.Hello();
            LocalInfo li = localInfo;
            h.role = Protocol.ROLE_ANDROID;
            h.deviceId = li.deviceId;
            h.name = li.name;
            h.model = li.model;
            h.osVersion = li.osVersion;
            h.sdk = li.sdk;
            h.appVersion = li.appVersion;
            h.pin = pin == null ? "" : pin;
            h.link = link;
            if ("bt".equals(link)) {
                // 基线兼容蓝牙 4.2 BR/EDR + SPP RFCOMM；Android API < 31 无法读取控制器版本，
                // 保守声明 4.2，对端 5.4 设备自动按基线互通。
                Messages.BluetoothInfo bt = new Messages.BluetoothInfo();
                bt.minSpec = "4.2";
                bt.spec = "4.2";
                bt.transport = "br-edr";
                bt.profile = "spp";
                bt.uuid = BT_SERVICE_UUID.toString();
                bt.maxFrameBytes = 1013;
                bt.encrypted = false;
                h.bluetooth = bt;
            }
            if (li.config != null) {
                h.config = li.config;
            }
            pinWaiting = false;
            pinDeadlineMs = 0;
            handshakeStartMs = System.currentTimeMillis();
            enqueueControl(new Frame(Protocol.TYPE_HELLO, Protocol.CH_CONTROL, Protocol.FLAG_JSON, 0,
                    Messages.toBytes(h.toJson())));
        }

        // ------------------------- 写线程 -------------------------

        void writerLoop() {
            try {
                while (true) {
                    Frame f = null;
                    boolean done = false;
                    synchronized (qLock) {
                        while (true) {
                            if (aborted) {
                                return;
                            }
                            if (!closing) {
                                if (!controlQ.isEmpty()) {
                                    f = controlQ.pollFirst();
                                    break;
                                }
                                // 音频优先：麦克风 / 扬声器排在视频之前
                                if (!micQ.isEmpty()) {
                                    f = micQ.pollFirst();
                                    break;
                                }
                                if (!speakerQ.isEmpty()) {
                                    f = speakerQ.pollFirst();
                                    break;
                                }
                                if (!videoQ.isEmpty()) {
                                    f = videoQ.pollFirst();
                                    break;
                                }
                                qLock.wait();
                            } else {
                                // 优雅关闭：只把剩余控制帧（STREAM_STATE off / ERROR / BYE）写完
                                if (!controlQ.isEmpty()) {
                                    f = controlQ.pollFirst();
                                } else {
                                    done = true;
                                }
                                break;
                            }
                        }
                    }
                    if (f == null) {
                        if (done) {
                            break;
                        }
                        continue;
                    }
                    OutputStream os = out;
                    if (os == null) {
                        break;
                    }
                    FrameCodec.writeFrameUnflushed(os, f);
                    int len;
                    boolean moreQueued;
                    synchronized (qLock) {
                        len = f.payload == null ? 0 : f.payload.length;
                        bytesSent += Protocol.HEADER_SIZE + len;
                        if (f.type == Protocol.TYPE_VIDEO_FRAME) {
                            winVideoFrames++;
                            winVideoBytes += len;
                        } else if (f.type == Protocol.TYPE_AUDIO_FRAME && f.channel == Protocol.CH_MICROPHONE) {
                            winAudioBytes += len;
                        }
                        moreQueued = !controlQ.isEmpty() || !micQ.isEmpty() || !speakerQ.isEmpty() || !videoQ.isEmpty();
                    }
                    // 控制/音频帧立即刷出保证低延迟；视频帧在队列排空或距上次刷出 8ms 时刷出，兼顾吞吐与延迟
                    long nowFlush = System.currentTimeMillis();
                    if (f.type != Protocol.TYPE_VIDEO_FRAME || !moreQueued || nowFlush - lastFlushMs >= 8L) {
                        os.flush();
                        lastFlushMs = nowFlush;
                    }
                    OnFrameSentListener fl = frameSentListener;
                    if (fl != null) {
                        fl.onFrameSent(link, Protocol.HEADER_SIZE + len);
                    }
                }
                // 控制队列已写完 → 关闭连接
                closeSocket();
                abort(closeReason != null ? closeReason : "closed");
            } catch (Throwable t) {
                if (!aborted) {
                    log("写线程退出: " + t);
                    abort("write_failed");
                }
            }
        }

        // ------------------------- 读线程 -------------------------

        void readerLoop() {
            String reason = "connection_closed";
            try {
                while (!aborted) {
                    InputStream is = in;
                    if (is == null) {
                        break;
                    }
                    Frame f;
                    try {
                        f = FrameCodec.readFrame(is);
                    } catch (FrameCodec.FrameException fe) {
                        if (fe.kind == FrameCodec.FrameException.KIND_VERSION) {
                            log("协议版本错误: " + fe.getMessage());
                            if (handshakeDone || srole == ROLE_DIALER) {
                                sendJson(Protocol.TYPE_ERROR, Messages.buildError("version_unsupported", "protocol version unsupported"));
                            }
                            nonRetryable = true;
                            reason = "version_unsupported";
                            closeGraceful(reason, false);
                            // 不立即返回：等待写线程把 ERROR 写出并关闭 socket
                            continue;
                        } else if (fe.kind == FrameCodec.FrameException.KIND_MAGIC) {
                            log("协议错误：magic 校验失败");
                            reason = "protocol_error";
                        } else if (fe.kind == FrameCodec.FrameException.KIND_LENGTH) {
                            log("协议错误：负载长度超限");
                            reason = "protocol_error";
                        }
                        return;
                    } catch (EOFException eof) {
                        reason = "connection_closed";
                        return;
                    } catch (IOException ioe) {
                        if (!aborted && !closing) {
                            reason = "connection_closed";
                        }
                        return;
                    }
                    if (f == null) {
                        reason = "connection_closed";
                        return;
                    }
                    lastReceiveMs = System.currentTimeMillis();
                    bytesReceived += Protocol.HEADER_SIZE + (f.payload == null ? 0 : f.payload.length);
                    try {
                        handleFrame(f);
                    } catch (Throwable t) {
                        log("处理帧异常: " + t);
                    }
                }
            } finally {
                if (!aborted && !closing) {
                    abort(reason);
                }
            }
        }

        // ------------------------- 收帧分发 -------------------------

        private void handleFrame(Frame f) {
            if (!handshakeDone) {
                handleHandshakeFrame(f);
                return;
            }
            switch (f.type) {
                case Protocol.TYPE_HEARTBEAT: {
                    if (f.payload != null && f.payload.length == 8) {
                        Frame ack = new Frame(Protocol.TYPE_HEARTBEAT_ACK, Protocol.CH_HEARTBEAT, 0, 0, f.payload);
                        enqueueControl(ack);
                    }
                    break;
                }
                case Protocol.TYPE_HEARTBEAT_ACK: {
                    long echoed = FrameCodec.parseHeartbeat(f.payload);
                    if (echoed > 0) {
                        long r = System.currentTimeMillis() - echoed;
                        rttMs = r >= 0 ? r : 0;
                    }
                    break;
                }
                case Protocol.TYPE_STREAM_STATE: {
                    JSONObject o = Messages.parseQuietly(f.payload);
                    if (o == null) {
                        log("忽略无法解析的 STREAM_STATE");
                        break;
                    }
                    cb.onStreamState(Messages.StreamState.fromJson(o));
                    break;
                }
                case Protocol.TYPE_CONTROL: {
                    JSONObject o = Messages.parseQuietly(f.payload);
                    if (o == null) {
                        log("忽略无法解析的 CONTROL");
                        break;
                    }
                    cb.onControl(o);
                    break;
                }
                case Protocol.TYPE_ERROR: {
                    JSONObject o = Messages.parseQuietly(f.payload);
                    if (o != null) {
                        cb.onError(o);
                    }
                    break;
                }
                case Protocol.TYPE_BYE: {
                    JSONObject o = Messages.parseQuietly(f.payload);
                    String reason = Messages.parseByeReason(o);
                    log("收到 BYE: " + reason);
                    // 只有明确终止性 BYE 才不自动重连；link_replaced / server_restart / 刷新连接等属于可恢复替换，必须重连
                    nonRetryable = "user_disconnect".equals(reason)
                            || "pin_failed".equals(reason)
                            || "version_unsupported".equals(reason)
                            || "protocol_error".equals(reason);
                    cb.onBye(reason);
                    abort("remote_bye");
                    break;
                }
                case Protocol.TYPE_AUDIO_FRAME: {
                    if (f.channel == Protocol.CH_SPEAKER) {
                        byte[] pcm = f.payload;
                        if (sessionOpus || (f.flags & Protocol.FLAG_AUDIO_OPUS) != 0) {
                            // 扬声器线上固定 2ch Opus，解码后重采样回本地播放源格式
                            byte[] decoded = opusCodec.decode(f.payload, speakerRate, speakerChannels, 2);
                            if (decoded == null) {
                                break;
                            }
                            pcm = decoded;
                        }
                        cb.onSpeakerAudio(pcm, f.timestamp);
                    }
                    // 其他通道音频（手机不接收麦克风/未知通道）忽略
                    break;
                }
                case Protocol.TYPE_VIDEO_FRAME:
                case Protocol.TYPE_STATS:
                    break; // 手机端不消费视频/对端统计
                case Protocol.TYPE_SCREEN_FRAME: {
                    // 读线程只把 JPEG 交给上层单元素槽（丢旧保新）；解码必须在独立线程做
                    if (f.payload != null && f.payload.length > 0) {
                        cb.onScreenFrame(f.payload, f.timestamp);
                    }
                    break;
                }
                default:
                    log("忽略未知帧类型 " + Protocol.typeName(f.type) + " len=" + (f.payload == null ? 0 : f.payload.length));
                    break;
            }
        }

        private void handleHandshakeFrame(Frame f) {
            if (f.channel != Protocol.CH_CONTROL) {
                return;
            }
            if (srole == ROLE_DIALER) {
                if (f.type != Protocol.TYPE_HELLO_ACK) {
                    return;
                }
                JSONObject o = Messages.parseQuietly(f.payload);
                if (o == null) {
                    return;
                }
                Messages.HelloAck ack = Messages.HelloAck.fromJson(o);
                if (ack.ok) {
                    // 双方均声明支持且当前为蓝牙链路时启用 Opus 压缩；否则保持 PCM16 兼容
                    sessionLink = link;
                    sessionOpus = ack.opusAudio && "bt".equals(link);
                    opusEnabled = sessionOpus;
                    if (sessionOpus) {
                        log("蓝牙音频已启用 Opus 压缩（Concentus，48kHz）");
                    }
                    if ("bt".equals(link) && ack.bluetooth != null) {
                        log("蓝牙能力协商：本机 BT 4.2 基线 / 对端 BT " + ack.bluetooth.spec
                                + "，SPP RFCOMM，单帧上限 " + ack.bluetooth.maxFrameBytes + " 字节");
                    }
                    handshakeDone = true;
                    long now = System.currentTimeMillis();
                    activeSinceMs = now;
                    winStartMs = now;
                    lastReceiveMs = now;
                    lastStatsSentMs = now;
                    lastHeartbeatSentMs = now;
                    // 不在此处清零 reconnectAttempt：只有稳定在线超过 STABLE_ACTIVITY_MS 才复位，
                    // 否则「握手成功即断」会让退避永远停在 1000ms 形成闪断风暴。
                    pinWaiting = false;
                    HandshakeInfo info = new HandshakeInfo();
                    info.dialerSide = true;
                    info.serverId = ack.serverId;
                    info.name = ack.name;
                    info.sessionId = ack.sessionId;
                    info.pinRequired = ack.pinRequired;
                    info.serverTimeMs = ack.serverTimeMs;
                    info.config = ack.config;
                    setState(STATE_ACTIVE, "active");
                    cb.onHandshake(info);
                } else {
                    String code = ack.code == null ? "" : ack.code;
                    if ("pin_required".equals(code) || "pin_invalid".equals(code)) {
                        pinFailures++;
                        if (pinFailures >= Protocol.MAX_PIN_RETRIES) {
                            cb.onHandshakeFailed(code, ack.message.length() > 0 ? ack.message : "PIN 重试次数超限");
                            nonRetryable = true;
                            closeReason = "pin_failed";
                            abort("pin_failed");
                        } else {
                            pinWaiting = true;
                            pinDeadlineMs = System.currentTimeMillis() + 120000L;
                            cb.onPinRequired(code, ack.message);
                        }
                    } else {
                        cb.onHandshakeFailed(code, ack.message);
                        boolean busy = "busy".equals(code);
                        nonRetryable = !busy;
                        closeReason = code.length() > 0 ? code : "rejected";
                        abort("handshake_failed:" + code);
                    }
                }
            } else {
                if (f.type != Protocol.TYPE_HELLO) {
                    return;
                }
                JSONObject o = Messages.parseQuietly(f.payload);
                if (o == null) {
                    return;
                }
                Messages.Hello hello = Messages.Hello.fromJson(o);
                if (hello.protocol != Protocol.VERSION) {
                    sendAck(failAck("version_unsupported", "协议版本不支持"));
                    nonRetryable = true;
                    closeGraceful("version_unsupported", false);
                    return;
                }
                String wantPin = listenerPin == null ? "" : listenerPin;
                String gotPin = hello.pin == null ? "" : hello.pin;
                if (wantPin.length() > 0 && !wantPin.equals(gotPin)) {
                    pinFailures++;
                    String code = gotPin.length() == 0 ? "pin_required" : "pin_invalid";
                    sendAck(failAck(code, "pin_required".equals(code) ? "需要 PIN" : "PIN 不正确"));
                    if (pinFailures >= Protocol.MAX_PIN_RETRIES) {
                        log("PIN 错误次数超限，断开连接");
                        cb.onHandshakeFailed(code, "PIN 错误次数超限");
                        nonRetryable = true;
                        closeGraceful("pin_failed", false);
                    } else {
                        handshakeStartMs = System.currentTimeMillis();
                    }
                    return;
                }
                String sessionId = UUID.randomUUID().toString();
                Messages.HelloAck ack = new Messages.HelloAck();
                ack.ok = true;
                ack.serverId = localInfo.deviceId;
                ack.name = localInfo.name;
                ack.sessionId = sessionId;
                ack.pinRequired = wantPin.length() > 0;
                ack.serverTimeMs = System.currentTimeMillis();
                String linkKind = normalizeLinkKind(hello.link, sessionLink != null ? sessionLink : inferLinkFromSocket(socket));
                if (hello.link == null || hello.link.trim().length() == 0) {
                    try {
                        if (socket != null && socket.getInetAddress() != null && socket.getInetAddress().isLoopbackAddress()) linkKind = "usb";
                    } catch (Throwable ignore) { }
                }
                // USB 网络共享（RNDIS）子网强制 USB，避免声明成 wifi 走错 Opus/调度策略
                try {
                    if (socket != null && socket.getInetAddress() != null
                            && com.dianxing.phonebridge.util.NetworkUtils.isUsbIpv4(socket.getInetAddress().getHostAddress())) linkKind = "usb";
                } catch (Throwable ignore) { }
                sessionLink = linkKind;
                BridgeConnection.this.link = linkKind;
                ack.config = localInfo.config;
                ack.opusAudio = hello.opusAudio && "bt".equals(linkKind);
                ack.link = linkKind;
                if ("bt".equals(linkKind)) {
                    Messages.BluetoothInfo bt = new Messages.BluetoothInfo();
                    bt.minSpec = "4.2";
                    bt.spec = "4.2";
                    bt.transport = "br-edr";
                    bt.profile = "spp";
                    bt.uuid = BT_SERVICE_UUID.toString();
                    bt.maxFrameBytes = 1013;
                    bt.encrypted = false;
                    ack.bluetooth = bt;
                    if (hello.bluetooth != null) {
                        log("蓝牙能力协商：对端 BT " + hello.bluetooth.spec + " / 本机 BT 4.2 基线，SPP RFCOMM");
                    }
                }
                sessionOpus = ack.opusAudio;
                // 同一物理链路的新会话替换旧会话（例如重连后旧 socket 尚未超时）
                java.util.List<Session> dupToClose = new java.util.ArrayList<Session>();
                synchronized (lock) {
                    for (Session other : listenerSessions) {
                        if (other != this && !other.aborted && !other.ended.get() && linkKind.equals(other.sessionLink)) {
                            dupToClose.add(other);
                        }
                    }
                }
                for (final Session dup : dupToClose) {
                    log("链路 " + linkKind + " 新会话接入，替换旧会话");
                    try { dup.closeGraceful("replaced", true); } catch (Throwable ignore) { }
                }
                sendAck(ack);
                handshakeDone = true;
                long now = System.currentTimeMillis();
                activeSinceMs = now;
                winStartMs = now;
                lastReceiveMs = now;
                lastStatsSentMs = now;
                lastHeartbeatSentMs = now;
                HandshakeInfo info = new HandshakeInfo();
                info.dialerSide = false;
                info.serverId = hello.deviceId;
                info.name = hello.name;
                info.sessionId = sessionId;
                info.pinRequired = wantPin.length() > 0;
                info.serverTimeMs = ack.serverTimeMs;
                info.config = hello.config;
                info.peerHello = hello;
                setState(STATE_ACTIVE, "active");
                cb.onHandshake(info);
            }
        }

        private Messages.HelloAck failAck(String code, String message) {
            Messages.HelloAck ack = new Messages.HelloAck();
            ack.ok = false;
            ack.code = code;
            ack.message = message;
            return ack;
        }

        private void sendAck(Messages.HelloAck ack) {
            enqueueControl(new Frame(Protocol.TYPE_HELLO_ACK, Protocol.CH_CONTROL, Protocol.FLAG_JSON, 0,
                    Messages.toBytes(ack.toJson())));
        }

        // ------------------------- 定时器 -------------------------

        void tick() {
            Socket s = socket;
            if (aborted || s == null || s.isClosed()) {
                return;
            }
            long now = System.currentTimeMillis();
            if (!handshakeDone) {
                if (pinWaiting) {
                    if (now > pinDeadlineMs) {
                        log("等待用户输入 PIN 超时");
                        abort("pin_timeout");
                    }
                } else if (now - handshakeStartMs > Protocol.HANDSHAKE_TIMEOUT_MS) {
                    log("握手超时");
                    abort("handshake_timeout");
                }
                return;
            }
            if (now - lastReceiveMs > Protocol.HEARTBEAT_TIMEOUT_MS) {
                log("心跳超时（10 秒未收到任何帧）");
                abort("heartbeat_timeout");
                return;
            }
            if (now - lastHeartbeatSentMs >= Protocol.HEARTBEAT_INTERVAL_MS) {
                lastHeartbeatSentMs = now;
                enqueueControl(new Frame(Protocol.TYPE_HEARTBEAT, Protocol.CH_HEARTBEAT, 0, 0,
                        FrameCodec.heartbeatPayload(now)));
            }
            if (now - lastStatsSentMs >= 1000) {
                lastStatsSentMs = now;
                StatsSnapshot snap = computeStats(now, true);
                enqueueControl(new Frame(Protocol.TYPE_STATS, Protocol.CH_CONTROL, Protocol.FLAG_JSON, 0,
                        Messages.toBytes(Messages.buildStats(snap.fps, snap.videoKbps, snap.audioKbps,
                                snap.droppedVideo, snap.droppedAudio, snap.rttMs, snap.mediaQueueMs))));
                cb.onStats(snap);
            }
        }

        StatsSnapshot computeStats(long now, boolean resetWindow) {
            StatsSnapshot snap = new StatsSnapshot();
            synchronized (qLock) {
                double elapsed = Math.max(0.001, (now - winStartMs) / 1000.0);
                snap.active = true;
                snap.fps = winVideoFrames / elapsed;
                snap.videoKbps = winVideoBytes * 8.0 / 1000.0 / elapsed;
                snap.audioKbps = winAudioBytes * 8.0 / 1000.0 / elapsed;
                snap.droppedVideo = droppedVideo;
                snap.droppedAudio = droppedAudio;
                snap.rttMs = rttMs;
                snap.mediaQueueMs = videoQ.size() * 33.0 + (micQ.size() + speakerQ.size()) * 20.0;
                snap.bytesSent = bytesSent;
                snap.bytesReceived = bytesReceived;
                if (resetWindow) {
                    winStartMs = now;
                    winVideoFrames = 0;
                    winVideoBytes = 0;
                    winAudioBytes = 0;
                }
            }
            snap.uptimeMs = activeSinceMs > 0 ? now - activeSinceMs : 0;
            return snap;
        }

        // ------------------------- 关闭 -------------------------

        /** 优雅关闭：丢弃媒体队列，写完剩余控制帧（可选 BYE）后由写线程关闭 socket。 */
        void closeGraceful(final String reason, boolean sendBye) {
            synchronized (qLock) {
                if (aborted || closing) {
                    return;
                }
                closing = true;
                if (closeReason == null) {
                    closeReason = reason;
                }
                videoQ.clear();
                micQ.clear();
                speakerQ.clear();
                if (sendBye) {
                    Frame bye = new Frame(Protocol.TYPE_BYE, Protocol.CH_CONTROL, Protocol.FLAG_JSON, 0,
                            Messages.toBytes(Messages.buildBye(reason)));
                    bye.seq = seq[Protocol.CH_CONTROL] & 0xFFFFFFFFL;
                    seq[Protocol.CH_CONTROL] = (seq[Protocol.CH_CONTROL] + 1) & 0xFFFFFFFFL;
                    while (controlQ.size() >= CTRL_QUEUE_CAP) {
                        controlQ.pollFirst();
                    }
                    controlQ.addLast(bye);
                }
                qLock.notifyAll();
            }
            scheduler.schedule(new Runnable() {
                @Override
                public void run() {
                    if (!ended.get()) {
                        abort(reason);
                    }
                }
            }, 1500, TimeUnit.MILLISECONDS);
        }

        /** 立即中止连接（幂等，可能来自任意线程）。 */
        void abort(String reason) {
            boolean first;
            synchronized (qLock) {
                first = !aborted;
                if (first) {
                    aborted = true;
                    closing = true;
                    if (closeReason == null) {
                        closeReason = reason;
                    }
                    controlQ.clear();
                    videoQ.clear();
                    micQ.clear();
                    speakerQ.clear();
                    qLock.notifyAll();
                }
            }
            if (first) {
                closeSocket();
            }
            if (ended.compareAndSet(false, true)) {
                String r = closeReason != null ? closeReason : reason;
                onSessionEnded(this, r);
            }
        }

        private void closeSocket() {
            closeQuietly(closer);
            if (socket != null && socket != closer) {
                closeQuietly(socket);
            }
        }
    }
}

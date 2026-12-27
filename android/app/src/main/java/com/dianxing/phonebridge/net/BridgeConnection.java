package com.dianxing.phonebridge.net;

import com.dianxing.phonebridge.protocol.Frame;
import com.dianxing.phonebridge.protocol.FrameCodec;
import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.protocol.Protocol;

import org.json.JSONObject;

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
 * - 独立读线程 + 写线程，每通道有界队列（视频 2 帧 / 音频 6 块 / 控制 64 条，满则丢最旧）；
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

    private static final int CTRL_QUEUE_CAP = 64;
    private static final int VIDEO_QUEUE_CAP = 2;
    private static final int AUDIO_QUEUE_CAP = 6;

    /** 蓝牙 RFCOMM 服务 UUID（与 Windows 端 RfcommServiceProvider 一致）。 */
    public static final UUID BT_SERVICE_UUID = UUID.fromString("a4f8e1b0-7c2d-4e35-9a10-6b5c0d8e2f41");

    /** 本端身份与期望初始配置（HELLO / HELLO_ACK 使用）。 */
    public static class LocalInfo {
        public String deviceId = "";
        public String name = "";
        public String model = "";
        public String osVersion = "";
        public int sdk;
        public String appVersion = "1.0.0";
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
    private volatile String lastPin = "";

    // guarded by lock
    private Session session;
    private ServerSocket serverSocket;
    private Thread acceptThread;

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
                Session s = session;
                if (s != null) {
                    try {
                        s.tick();
                    } catch (Throwable t) {
                        log("tick 异常: " + t);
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

    public void setLocalInfo(LocalInfo info) {
        if (info != null) {
            localInfo = info;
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
            running = true;
            reconnectAttempt = 0;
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

    private void bluetoothConnect(String initialPin) {
        if (!running || role != ROLE_DIALER) {
            return;
        }
        final Session s = new Session(ROLE_DIALER);
        Closeable sock = null;
        try {
            android.bluetooth.BluetoothAdapter adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                throw new IOException("蓝牙未开启");
            }
            android.bluetooth.BluetoothDevice device = adapter.getRemoteDevice(btAddress);
            android.bluetooth.BluetoothSocket bs = device.createRfcommSocketToServiceRecord(BT_SERVICE_UUID);
            sock = bs;
            bs.connect();
            synchronized (lock) {
                if (!running) {
                    closeQuietly(bs);
                    return;
                }
                session = s;
            }
            setState(STATE_HANDSHAKING, "bt handshake");
            s.attachStream(bs.getInputStream(), bs.getOutputStream(), bs, initialPin);
        } catch (Throwable t) {
            closeQuietly(sock);
            log("蓝牙连接失败: " + t.getMessage());
            if (!s.ended.get()) {
                onSessionEnded(s, "connect_failed");
            }
        }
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

    /** 拨号方在收到 pin_required / pin_invalid 后使用新 PIN 重发 HELLO（同一连接）。 */
    public void retryHello(String pin) {
        Session s;
        synchronized (lock) {
            s = session;
        }
        if (s != null && !s.aborted) {
            log("重发 HELLO（PIN 重试）");
            lastPin = pin == null ? "" : pin;
            s.sendHello(pin == null ? "" : pin);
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
            } catch (IOException ignore) {
                // 忽略设置失败
            }
            Session ns = new Session(ROLE_LISTENER);
            boolean busy;
            synchronized (lock) {
                busy = session != null;
                if (!busy) {
                    session = ns;
                }
            }
            if (busy) {
                log("已有活动会话，回复 busy 并关闭 " + sock.getRemoteSocketAddress());
                sendBusyAndClose(sock);
                continue;
            }
            log("接受连接: " + sock.getRemoteSocketAddress());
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
        Session s;
        synchronized (lock) {
            running = false;
            s = session;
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
        if (s != null) {
            s.abort("shutdown");
        }
        closeServerQuietly();
        scheduler.shutdownNow();
    }

    // ---------------------------------------------------------------------
    // 发送 API（线程安全）
    // ---------------------------------------------------------------------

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

    public boolean sendStreamState(Messages.StreamState st) {
        Session s = activeSession();
        if (s == null) {
            return false;
        }
        s.sendJson(Protocol.TYPE_STREAM_STATE, st.toJson());
        return true;
    }

    public boolean sendControl(JSONObject control) {
        Session s = activeSession();
        if (s == null) {
            return false;
        }
        s.sendJson(Protocol.TYPE_CONTROL, control);
        return true;
    }

    public boolean sendError(String code, String message) {
        Session s = activeSession();
        if (s == null) {
            return false;
        }
        s.sendJson(Protocol.TYPE_ERROR, Messages.buildError(code, message));
        return true;
    }

    /** 发送一帧 JPEG；队列上限 2 帧，满则丢最旧并计入 droppedVideo。 */
    public boolean sendVideoFrame(byte[] jpeg, long timestampUs) {
        Session s = activeSession();
        if (s == null || jpeg == null || jpeg.length == 0 || jpeg.length > Protocol.MAX_PAYLOAD) {
            return false;
        }
        Frame f = new Frame(Protocol.TYPE_VIDEO_FRAME, Protocol.CH_VIDEO, Protocol.FLAG_KEYFRAME, timestampUs, jpeg);
        s.enqueueMedia(Protocol.CH_VIDEO, f, s.videoQ, VIDEO_QUEUE_CAP);
        return true;
    }

    /** 发送麦克风 PCM16LE 块；队列上限 6 块，满则丢最旧并计入 droppedAudio。 */
    public boolean sendMicAudio(byte[] pcm, long timestampUs) {
        Frame f = new Frame(Protocol.TYPE_AUDIO_FRAME, Protocol.CH_MICROPHONE, 0, timestampUs, pcm);
        return sendMicAudioDirect(f);
    }

    /** 供 ChannelScheduler 直接投递已构造的视频/麦克风帧。 */
    public boolean sendVideoFrameDirect(Frame f) {
        Session s = activeSession();
        if (s == null || f == null || f.payload == null || f.payload.length == 0
                || f.payload.length > Protocol.MAX_PAYLOAD) {
            return false;
        }
        s.enqueueMedia(Protocol.CH_VIDEO, f, s.videoQ, VIDEO_QUEUE_CAP);
        return true;
    }

    public boolean sendMicAudioDirect(Frame f) {
        Session s = activeSession();
        if (s == null || f == null || f.payload == null || f.payload.length == 0
                || f.payload.length > Protocol.MAX_PAYLOAD) {
            return false;
        }
        s.enqueueMedia(Protocol.CH_MICROPHONE, f, s.micQ, AUDIO_QUEUE_CAP);
        return true;
    }

    public int pendingVideo() {
        Session s = activeSession();
        if (s == null) return 0;
        synchronized (s.qLock) { return s.videoQ.size(); }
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
        return s == null ? new StatsSnapshot() : s.computeStats(System.currentTimeMillis());
    }

    // ---------------------------------------------------------------------
    // 会话结束处理（拨号方重连 / 监听方继续 accept）
    // ---------------------------------------------------------------------

    private void onSessionEnded(Session s, String reason) {
        boolean isDialer = (s.srole == ROLE_DIALER);
        synchronized (lock) {
            if (session == s) {
                session = null;
            }
        }
        if (isDialer) {
            boolean retry = false;
            long delay = 0;
            synchronized (lock) {
                // 远端 BYE（例如电脑端“刷新连接”/重启监听）属于可恢复断开，应自动重连；
                // 只有本地用户主动断开、PIN 失败或握手不可重试错误才不重试。
                boolean retryable = !s.nonRetryable
                        && !"user_disconnect".equals(reason)
                        && !"pin_failed".equals(reason)
                        && !"pin_timeout".equals(reason);
                if (running && retryable && autoReconnect) {
                    retry = true;
                    int attempt = reconnectAttempt;
                    if (attempt <= 0) {
                        delay = 1000;
                    } else if (attempt == 1) {
                        delay = 2000;
                    } else if (attempt == 2) {
                        delay = 3000;
                    } else {
                        delay = 5000;
                    }
                    reconnectAttempt = attempt + 1;
                } else {
                    running = false;
                }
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
                setState(STATE_IDLE, reason);
                cb.onDisconnected(reason, false, 0);
            }
        } else {
            boolean stillRunning;
            synchronized (lock) {
                stillRunning = running;
            }
            if (stillRunning) {
                setState(STATE_LISTENING, "listening");
            } else {
                closeServerQuietly();
                setState(STATE_IDLE, reason);
            }
            cb.onDisconnected(reason, false, 0);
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
        volatile Socket socket;
        volatile Closeable closer;
        volatile InputStream in;
        volatile OutputStream out;
        volatile boolean aborted;
        volatile boolean closing;
        volatile boolean handshakeDone;
        volatile String closeReason;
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
        }

        void attach(Socket sock, String initialPin) {
            this.socket = sock;
            this.closer = sock;
            try {
                this.in = sock.getInputStream();
                this.out = sock.getOutputStream();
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

        void enqueueMedia(int ch, Frame f, ArrayDeque<Frame> q, int cap) {
            synchronized (qLock) {
                if (aborted || closing || !handshakeDone) {
                    return;
                }
                f.seq = seq[ch] & 0xFFFFFFFFL;
                seq[ch] = (seq[ch] + 1) & 0xFFFFFFFFL;
                while (q.size() >= cap) {
                    q.pollFirst();
                    if (ch == Protocol.CH_VIDEO) {
                        droppedVideo++;
                    } else {
                        droppedAudio++;
                    }
                }
                q.addLast(f);
                qLock.notifyAll();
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
                    FrameCodec.writeFrame(os, f);
                    int len;
                    synchronized (qLock) {
                        len = f.payload == null ? 0 : f.payload.length;
                        bytesSent += Protocol.HEADER_SIZE + len;
                        if (f.type == Protocol.TYPE_VIDEO_FRAME) {
                            winVideoFrames++;
                            winVideoBytes += len;
                        } else if (f.type == Protocol.TYPE_AUDIO_FRAME && f.channel == Protocol.CH_MICROPHONE) {
                            winAudioBytes += len;
                        }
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
                    nonRetryable = true;
                    cb.onBye(reason);
                    abort("remote_bye");
                    break;
                }
                case Protocol.TYPE_AUDIO_FRAME: {
                    if (f.channel == Protocol.CH_SPEAKER) {
                        cb.onSpeakerAudio(f.payload, f.timestamp);
                    }
                    // 其他通道音频（手机不接收麦克风/未知通道）忽略
                    break;
                }
                case Protocol.TYPE_VIDEO_FRAME:
                case Protocol.TYPE_STATS:
                    break; // 手机端不消费视频/对端统计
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
                    handshakeDone = true;
                    long now = System.currentTimeMillis();
                    activeSinceMs = now;
                    winStartMs = now;
                    lastReceiveMs = now;
                    lastStatsSentMs = now;
                    lastHeartbeatSentMs = now;
                    reconnectAttempt = 0;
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
                ack.config = localInfo.config;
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
                StatsSnapshot snap = computeStats(now);
                enqueueControl(new Frame(Protocol.TYPE_STATS, Protocol.CH_CONTROL, Protocol.FLAG_JSON, 0,
                        Messages.toBytes(Messages.buildStats(snap.fps, snap.videoKbps, snap.audioKbps,
                                snap.droppedVideo, snap.droppedAudio, snap.rttMs, snap.mediaQueueMs))));
                cb.onStats(snap);
            }
        }

        StatsSnapshot computeStats(long now) {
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
                winStartMs = now;
                winVideoFrames = 0;
                winVideoBytes = 0;
                winAudioBytes = 0;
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

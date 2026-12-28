package com.dianxing.phonebridge.net;

import android.content.Context;
import android.net.wifi.WifiManager;

import com.dianxing.phonebridge.protocol.Messages;
import com.dianxing.phonebridge.protocol.Protocol;
import com.dianxing.phonebridge.util.NetworkUtils;

import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 局域网设备发现（UDP 47810）：
 * - 探测模式：每 1.5s 广播 probe，收集 announce，按 serverId 去重，6s 过期；
 * - 宣告模式（监听模式）：收到 probe 单播回复 announce，同时每 2s 广播 announce。
 */
public class Discovery {
    public static final int MODE_STOPPED = 0;
    public static final int MODE_PROBING = 1;
    public static final int MODE_ANNOUNCING = 2;

    /** 发现到的监听方。 */
    public static class Peer {
        public String serverId = "";
        public String name = "";
        public String ip = "";
        public String listenerRole = "";
        public String appVersion = "";
        public int tcpPort = Protocol.TCP_PORT;
        public boolean pinRequired;
        public long lastSeenMs;
    }

    public interface Callback {
        void onPeersChanged(List<Peer> peers);

        void onLog(String msg);
    }

    private final Context appCtx;
    private final Callback cb;
    private final Object lock = new Object();
    private final Map<String, Peer> peers = new LinkedHashMap<String, Peer>();

    private volatile int mode = MODE_STOPPED;
    private volatile boolean running;
    private DatagramSocket socket;
    private Thread rxThread;
    private ScheduledExecutorService timer;
    private WifiManager.MulticastLock multicastLock;
    private String probeDeviceId = "";
    private JSONObject announceJson;
    private String announceIp = "";

    public Discovery(Context ctx, Callback cb) {
        this.appCtx = ctx.getApplicationContext();
        this.cb = cb;
    }

    public int getMode() {
        return mode;
    }

    public boolean isProbing() {
        return mode == MODE_PROBING;
    }

    /** 开始探测局域网内的监听方（仅 Windows 监听方；也接受其他 announce）。 */
    public void startProbing(String deviceId) {
        synchronized (lock) {
            stopInternal(false);
            probeDeviceId = deviceId == null ? "" : deviceId;
            mode = MODE_PROBING;
            if (!openSocket()) {
                mode = MODE_STOPPED;
                return;
            }
            running = true;
            startRxThread();
            startTimer();
            synchronized (peers) {
                peers.clear();
            }
            timer.scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    sendProbe();
                }
            }, 0, Protocol.DISCOVERY_PROBE_INTERVAL_MS, TimeUnit.MILLISECONDS);
            timer.scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    expirePeers();
                }
            }, 1000, 1000, TimeUnit.MILLISECONDS);
        }
        cb.onLog("开始局域网发现（UDP " + Protocol.UDP_PORT + "）");
    }

    /** 开始以监听方身份广播 announce。 */
    public void startAnnouncing(final String serverId, final String name, final String appVersion,
                                final boolean pinRequired, final String listenerRole) {
        synchronized (lock) {
            stopInternal(false);
            mode = MODE_ANNOUNCING;
            announceIp = NetworkUtils.getPrimaryIpv4();
            announceJson = Messages.buildAnnounce(listenerRole, serverId, name, announceIp, Protocol.TCP_PORT,
                    pinRequired, appVersion);
            if (!openSocket()) {
                mode = MODE_STOPPED;
                return;
            }
            running = true;
            startRxThread();
            startTimer();
            timer.scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    sendAnnounceBroadcast();
                }
            }, 0, Protocol.DISCOVERY_ANNOUNCE_INTERVAL_MS, TimeUnit.MILLISECONDS);
        }
        cb.onLog("开始广播本机监听服务（" + announceIp + ":" + Protocol.TCP_PORT + "，UDP " + Protocol.UDP_PORT + "）");
    }

    public void stop() {
        synchronized (lock) {
            stopInternal(true);
        }
    }

    private void stopInternal(boolean clearPeers) {
        running = false;
        mode = MODE_STOPPED;
        if (timer != null) {
            timer.shutdownNow();
            timer = null;
        }
        if (socket != null) {
            try {
                socket.close();
            } catch (Throwable ignore) {
                // 忽略
            }
            socket = null;
        }
        if (rxThread != null) {
            rxThread.interrupt();
            rxThread = null;
        }
        if (multicastLock != null) {
            try {
                multicastLock.release();
            } catch (Throwable ignore) {
                // 忽略
            }
            multicastLock = null;
        }
        announceJson = null;
        if (clearPeers) {
            boolean changed;
            synchronized (peers) {
                changed = !peers.isEmpty();
                peers.clear();
            }
            if (changed) {
                cb.onPeersChanged(getPeers());
            }
        }
    }

    private boolean openSocket() {
        try {
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(Protocol.UDP_PORT));
            socket = s;
        } catch (Throwable t) {
            cb.onLog("打开发现端口失败: " + t.getMessage());
            return false;
        }
        // 接收广播需要持有 MulticastLock
        try {
            WifiManager wm = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("phonebridge");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Throwable t) {
            cb.onLog("获取 MulticastLock 失败: " + t.getMessage());
        }
        return true;
    }

    private void startRxThread() {
        final DatagramSocket s = socket;
        rxThread = new Thread(new Runnable() {
            @Override
            public void run() {
                rxLoop(s);
            }
        }, "bridge-discovery-rx");
        rxThread.start();
    }

    private void startTimer() {
        timer = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "bridge-discovery-tx");
                t.setDaemon(true);
                return t;
            }
        });
    }

    private void rxLoop(DatagramSocket s) {
        byte[] buf = new byte[4096];
        while (running) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                String text = new String(p.getData(), p.getOffset(), p.getLength(), Messages.UTF8);
                JSONObject o;
                try {
                    o = new JSONObject(text);
                } catch (Exception e) {
                    continue; // 非 JSON 报文忽略
                }
                int m = mode;
                if (m == MODE_PROBING) {
                    handleAnnounce(o, p.getAddress().getHostAddress());
                } else if (m == MODE_ANNOUNCING) {
                    handleProbe(o, p.getAddress(), p.getPort());
                }
            } catch (SocketException se) {
                break; // socket 被关闭
            } catch (IOException e) {
                if (!running) {
                    break;
                }
            } catch (Throwable t) {
                cb.onLog("发现收包异常: " + t.getMessage());
            }
        }
    }

    private void handleAnnounce(JSONObject o, String sourceIp) {
        Messages.Announce a = Messages.Announce.fromJson(o);
        if (a == null || a.serverId.length() == 0) {
            return;
        }
        // 优先使用 UDP 包真实来源 IP：电脑装有 VPN/Clash/Docker 虚拟网卡时，announce JSON 里的 a.ip
        // 可能是虚拟网卡或错误网段的地址，手机去连必失败；回包真实源 IP 一定是与手机互通的网卡地址。
        String ip = (sourceIp != null && sourceIp.length() > 0 && !"0.0.0.0".equals(sourceIp)) ? sourceIp : a.ip;
        long now = System.currentTimeMillis();
        boolean changed = false;
        synchronized (peers) {
            Peer existing = peers.get(a.serverId);
            if (existing == null) {
                Peer p = new Peer();
                p.serverId = a.serverId;
                p.name = a.name.length() > 0 ? a.name : ip;
                p.ip = ip;
                p.tcpPort = a.tcpPort > 0 ? a.tcpPort : Protocol.TCP_PORT;
                p.listenerRole = a.listenerRole;
                p.appVersion = a.appVersion;
                p.pinRequired = a.pinRequired;
                p.lastSeenMs = now;
                peers.put(a.serverId, p);
                changed = true;
            } else {
                if (!eq(existing.ip, ip) || existing.tcpPort != a.tcpPort || existing.pinRequired != a.pinRequired
                        || !eq(existing.name, a.name)) {
                    changed = true;
                }
                existing.name = a.name.length() > 0 ? a.name : existing.name;
                existing.ip = ip;
                existing.tcpPort = a.tcpPort > 0 ? a.tcpPort : Protocol.TCP_PORT;
                existing.pinRequired = a.pinRequired;
                existing.listenerRole = a.listenerRole;
                existing.appVersion = a.appVersion;
                existing.lastSeenMs = now;
            }
        }
        if (changed) {
            cb.onLog("发现设备: " + a.name + " (" + ip + ":" + a.tcpPort + ")" + (a.pinRequired ? " 需要 PIN" : ""));
            cb.onPeersChanged(getPeers());
        }
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private void handleProbe(JSONObject o, InetAddress src, int srcPort) {
        Messages.Probe p = Messages.Probe.fromJson(o);
        if (p == null) {
            return;
        }
        JSONObject ann = announceJson;
        if (ann == null) {
            return;
        }
        try {
            byte[] data = Messages.toBytes(ann);
            DatagramPacket reply = new DatagramPacket(data, data.length, src, srcPort);
            DatagramSocket s = socket;
            if (s != null && !s.isClosed()) {
                synchronized (lock) {
                    s.send(reply);
                }
            }
        } catch (Throwable t) {
            cb.onLog("回复 probe 失败: " + t.getMessage());
        }
    }

    private void sendProbe() {
        if (!running || mode != MODE_PROBING) {
            return;
        }
        JSONObject probe = Messages.buildProbe(Protocol.ROLE_ANDROID, probeDeviceId);
        broadcast(Messages.toBytes(probe));
    }

    private void sendAnnounceBroadcast() {
        if (!running || mode != MODE_ANNOUNCING) {
            return;
        }
        JSONObject ann = announceJson;
        if (ann == null) {
            return;
        }
        // ip 可能因网络切换变化，每次刷新
        String ip = NetworkUtils.getPrimaryIpv4();
        if (ip.length() > 0 && !ip.equals(announceIp)) {
            announceIp = ip;
            try {
                ann.put("ip", ip);
            } catch (Exception ignore) {
                // 忽略
            }
        }
        broadcast(Messages.toBytes(ann));
    }

    private void broadcast(byte[] data) {
        List<String> addrs = NetworkUtils.getBroadcastAddresses();
        DatagramSocket s = socket;
        if (s == null || s.isClosed()) {
            return;
        }
        for (int i = 0; i < addrs.size(); i++) {
            try {
                InetAddress target = InetAddress.getByName(addrs.get(i));
                DatagramPacket p = new DatagramPacket(data, data.length, target, Protocol.UDP_PORT);
                synchronized (lock) {
                    s.send(p);
                }
            } catch (Throwable ignore) {
                // 单个广播地址失败不影响其他地址
            }
        }
    }

    private void expirePeers() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        synchronized (peers) {
            Iterator<Map.Entry<String, Peer>> it = peers.entrySet().iterator();
            while (it.hasNext()) {
                Peer p = it.next().getValue();
                if (now - p.lastSeenMs > Protocol.DISCOVERY_PEER_TTL_MS) {
                    it.remove();
                    changed = true;
                }
            }
        }
        if (changed) {
            cb.onPeersChanged(getPeers());
        }
    }

    public List<Peer> getPeers() {
        List<Peer> list;
        synchronized (peers) {
            list = new ArrayList<Peer>(peers.values());
        }
        Collections.sort(list, new Comparator<Peer>() {
            @Override
            public int compare(Peer a, Peer b) {
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return list;
    }
}

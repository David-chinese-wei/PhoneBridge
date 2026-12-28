package com.dianxing.phonebridge.net;

import com.dianxing.phonebridge.media.OpusAudioCodec;
import com.dianxing.phonebridge.protocol.Protocol;
import com.dianxing.phonebridge.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WiFi 低延迟 UDP 音频桥（与 PC UdpAudioLink 协议一致，24B 大端头 + 单帧 Opus）：
 * - 扬声器（PC → 手机）：收 UDP Opus 解码为 48k/2ch PCM 回调；UDP 活跃时上层忽略重复 TCP 音频。
 * - 麦克风（手机 → PC）：发 UDP Opus（保留原 TCP 发送作为兜底，PC 端做去重与 1.2s 超时回退）。
 */
public class UdpAudioBridge {
    private static final String TAG = "UdpAudio";
    private static final int HEADER = 24;
    private static final byte[] MAGIC = new byte[]{0x50, 0x42, 0x41, 0x55};

    public interface Callback {
        void onSpeakerPcm(byte[] pcm48k, long timestampUs, String remoteIp);
    }

    private final Object lock = new Object();
    private final Callback cb;
    private DatagramSocket socket;
    private Thread rxThread;
    private volatile boolean running;
    private final AtomicInteger micSeq = new AtomicInteger(0);
    private final AtomicInteger spkSeq = new AtomicInteger(0);
    private final OpusAudioCodec micEnc = new OpusAudioCodec();
    private final OpusAudioCodec spkDec = new OpusAudioCodec();

    private long lastSpeakerUdpMs;
    private volatile String lastPeerIp = "";
    private long spkMaxSeq = -1;
    private long spkSeqMask;

    public UdpAudioBridge(Callback cb) {
        this.cb = cb;
    }

    public boolean start() {
        synchronized (lock) {
            if (running) return true;
            try {
                DatagramSocket s = new DatagramSocket(null);
                s.setReuseAddress(true);
                s.setReceiveBufferSize(2 * 1024 * 1024);
                s.setSendBufferSize(1024 * 1024);
                s.bind(new InetSocketAddress(Protocol.UDP_AUDIO_PORT));
                socket = s;
                running = true;
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        rxLoop(s);
                    }
                }, "udp-audio-rx");
                rxThread = t;
                t.start();
                Log.i(TAG, "UDP 低延迟音频已监听端口 " + Protocol.UDP_AUDIO_PORT);
                return true;
            } catch (Throwable t) {
                running = false;
                closeQuietly();
                Log.w(TAG, "UDP 音频端口绑定失败（自动仅走 TCP 音频）: " + t.getMessage());
                return false;
            }
        }
    }

    private void rxLoop(DatagramSocket s) {
        byte[] buf = new byte[4096];
        while (running) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                int len = p.getLength();
                if (len < HEADER || buf[0] != MAGIC[0] || buf[1] != MAGIC[1] || buf[2] != MAGIC[2] || buf[3] != MAGIC[3]) continue;
                if (buf[4] != 1 || buf[5] != 1 || (buf[6] & 0x01) == 0) continue; // 仅消费扬声器包
                ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN);
                long seq = Integer.toUnsignedLong(bb.getInt(8));
                long tsUs = bb.getLong(12);
                int opusLen = Short.toUnsignedInt(bb.getShort(22));
                if (opusLen <= 0 || HEADER + opusLen != len) continue;
                if (!acceptSpkSeq(seq)) continue;
                byte[] opus = new byte[opusLen];
                System.arraycopy(buf, HEADER, opus, 0, opusLen);
                byte[] pcm = spkDec.decode(opus, 48000, 2, 2);
                if (pcm == null || pcm.length == 0) continue;
                lastSpeakerUdpMs = System.currentTimeMillis();
                if (p.getAddress() != null) lastPeerIp = p.getAddress().getHostAddress();
                Callback c = cb;
                if (c != null) c.onSpeakerPcm(pcm, tsUs, lastPeerIp);
            } catch (java.net.SocketException se) {
                break;
            } catch (Throwable t) {
                if (!running) break;
            }
        }
    }

    private synchronized boolean acceptSpkSeq(long seq) {
        if (spkMaxSeq < 0) {
            spkMaxSeq = seq;
            spkSeqMask = 1L;
            return true;
        }
        int diff = (int) (seq - (spkMaxSeq & 0xFFFFFFFFL));
        if (diff > 0) {
            spkSeqMask = diff >= 64 ? 1L : ((spkSeqMask << diff) | 1L);
            spkMaxSeq = seq;
            return true;
        }
        int behind = -diff;
        if (behind <= 0 || behind >= 64) return false;
        long bit = 1L << behind;
        if ((spkSeqMask & bit) != 0) return false;
        spkSeqMask |= bit;
        return true;
    }

    public String getLastSpeakerPeerIp() { return lastPeerIp; }

    /** 距上次收到扬声器 UDP 包 < 1.2s 视为 UDP 通道正常，用于抑制重复 TCP 音频。 */
    public boolean isSpeakerFresh() {
        return running && (System.currentTimeMillis() - lastSpeakerUdpMs) < 1200L;
    }

    /** 向目标电脑 WiFi IP 列表发送一帧麦克风 Opus UDP（非阻塞，调用方自行决定是否同时走 TCP）。 */
    public void sendMic(byte[] pcm, int srcRate, long tsUs, List<String> targetIps) {
        DatagramSocket s = socket;
        if (!running || s == null || pcm == null || pcm.length == 0 || targetIps == null || targetIps.isEmpty()) return;
        byte[] opus;
        try {
            opus = micEnc.encode(pcm, srcRate, 1, 1);
        } catch (Throwable t) {
            return;
        }
        if (opus == null || opus.length == 0) return;
        int seq = micSeq.incrementAndGet();
        byte[] pkt = ByteBuffer.allocate(HEADER + opus.length).order(ByteOrder.BIG_ENDIAN)
                .put(MAGIC).put((byte) 1).put((byte) 0).put((byte) 0x01).put((byte) 0)
                .putInt(seq).putLong(tsUs).putShort((short) 0).putShort((short) opus.length)
                .array();
        // 头部写入后填入 opus
        ByteBuffer wrap = ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN);
        wrap.position(0);
        wrap.put(MAGIC).put((byte) 1).put((byte) 0).put((byte) 0x01).put((byte) 0);
        wrap.putInt(seq).putLong(tsUs).putShort((short) 0).putShort((short) opus.length);
        System.arraycopy(opus, 0, pkt, HEADER, opus.length);

        for (String ip : new ArrayList<String>(targetIps)) {
            if (ip == null || ip.length() == 0 || ip.startsWith("127.")) continue;
            try {
                DatagramPacket dp = new DatagramPacket(pkt, pkt.length, new java.net.InetSocketAddress(ip, Protocol.UDP_AUDIO_PORT));
                s.send(dp);
            } catch (Throwable ignore) {
                // 单目标发送失败忽略
            }
        }
    }

    private void closeQuietly() {
        DatagramSocket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    public void stop() {
        running = false;
        closeQuietly();
        Thread t = rxThread;
        rxThread = null;
        if (t != null) {
            try { t.join(300); } catch (InterruptedException ignore) { Thread.currentThread().interrupt(); }
        }
        micEnc.reset();
        spkDec.reset();
    }
}

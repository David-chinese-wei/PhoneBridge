package com.dianxing.phonebridge.media;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;

import com.dianxing.phonebridge.util.Log;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * 扬声器播放：AudioTrack 流式 PCM16LE，低延迟抖动缓冲。
 * 核心模型：AudioTrack 自身阻塞写入就是精确播放节拍，队列水位维持在 ~40ms 目标缓冲；
 * - 绝不把“尚未到期的正常音频块”当迟到丢弃（旧版 isDueLocked 在 late<0 返回 false 被直接丢块，导致断续）；
 * - 绝不使用跨设备墙钟硬对齐（时钟漂移会周期性触发清队列爆音）；
 * - 队列满时丢最旧防延迟膨胀；乱序块按时间戳真实插入正确位置，绝不误删队尾好块；
 * - 队列欠载时填充少量静音保持输出连续，避免 AudioTrack 欠载爆音，并重新预缓冲后恢复。
 */
public class SpeakerPlayer {
    private static final String TAG = "Speaker";
    /** 最大队列 6 块 × 20ms = 120ms 上限，满则丢最旧。 */
    // 预缓冲加大：之前 40ms 启动水位在跨链路抖动下极易欠载 → 反复静音重缓冲（爆音/卡顿）。
    // 120ms 启动 + 最多 800ms 队列，宁可晚几十毫秒也不丢数据。
    private static final int MAX_QUEUE = 40;
    /** 启动 / 欠载恢复预缓冲：2 块 × 20ms = 40ms。 */
    private static final int PREBUFFER_BLOCKS = 6;

    private static final class Block {
        final byte[] pcm;
        final long timestampUs;
        byte[] converted; // 已重采样到 AudioTrack 格式后的缓存，避免部分写时重复转换导致偏移错位

        Block(byte[] pcm, long timestampUs) {
            this.pcm = pcm;
            this.timestampUs = timestampUs;
        }
    }

    private final Object lock = new Object();
    private final ArrayDeque<Block> queue = new ArrayDeque<Block>();
    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private int sampleRate;
    private int channels;
    private int sourceRate = 48000;
    private int sourceChannels = 2;
    private float volume = 0.8f;

    private boolean prebuffering = true;
    private long receivedBlocks;
    private long droppedBlocks;
    private long playedBlocks;
    private long underrunBlocks;

    public int getSampleRate() {
        synchronized (lock) {
            return sampleRate;
        }
    }

    public int getChannels() {
        synchronized (lock) {
            return channels;
        }
    }

    public boolean isPlaying() {
        synchronized (lock) {
            return running && track != null;
        }
    }

    /** 设置对端发来的 PCM 格式（用于回放前重采样到 AudioTrack 实际格式）。 */
    public void setInputFormat(int rate, int ch) {
        synchronized (lock) {
            if (rate > 0) sourceRate = rate;
            if (ch == 1 || ch == 2) sourceChannels = ch;
        }
    }

    /**
     * 按请求格式启动播放；请求格式初始化失败时回退到 48000/2 或 44100/2。
     */
    public boolean start(int requestedRate, int requestedChannels) {
        stop();
        int rate = requestedRate > 0 ? requestedRate : 48000;
        int ch = requestedChannels == 1 ? 1 : 2;
        synchronized (lock) {
            if (tryInit(rate, ch)) {
                startThreadLocked();
                return true;
            }
            int alt = rate == 48000 ? 44100 : 48000;
            if (tryInit(alt, 2)) {
                startThreadLocked();
                Log.w(TAG, "按请求格式 " + requestedRate + "/" + requestedChannels + " 初始化失败，已回退到 " + alt + "/2（启用重采样）");
                return true;
            }
            if (ch != 2 && tryInit(rate, 2)) {
                startThreadLocked();
                Log.w(TAG, "按请求声道 " + requestedChannels + " 初始化失败，已回退到 " + rate + "/2");
                return true;
            }
            Log.e(TAG, "AudioTrack 初始化失败: " + requestedRate + "/" + requestedChannels);
            return false;
        }
    }

    private boolean tryInit(int rate, int ch) {
        int channelMask = ch == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
        int minBuf;
        try {
            minBuf = AudioTrack.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        } catch (Throwable t) {
            minBuf = -1;
        }
        if (minBuf <= 0) {
            return false;
        }
        int frameBytes = (rate / 50) * 2 * ch; // 20ms
        int bufSize = Math.max(minBuf, frameBytes * 3); // 60ms 原生缓冲，留足抗调度抖动空间
        AudioTrack t = null;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                t = new AudioTrack.Builder()
                        .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(rate)
                                .setChannelMask(channelMask)
                                .build())
                        .setBufferSizeInBytes(bufSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build();
            } else {
                t = new AudioTrack(AudioManager.STREAM_MUSIC, rate, channelMask, AudioFormat.ENCODING_PCM_16BIT,
                        bufSize, AudioTrack.MODE_STREAM);
            }
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                t.release();
                return false;
            }
            t.setVolume(volume * volume);
            t.play();
            if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                t.stop();
                t.release();
                return false;
            }
        } catch (Throwable e) {
            Log.e(TAG, "AudioTrack 初始化异常: " + e);
            if (t != null) {
                try { t.release(); } catch (Throwable ignore) { }
            }
            return false;
        }
        track = t;
        sampleRate = rate;
        channels = ch;
        return true;
    }

    private void startThreadLocked() {
        queue.clear();
        prebuffering = true;
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                writeLoop();
            }
        }, "speaker-player");
        thread = t;
        t.start();
        Log.i(TAG, "扬声器已启动: " + sampleRate + "Hz/" + channels + "ch（低延迟水位抖动缓冲）");
    }

    private void writeLoop() {
        Block cur = null;
        byte[] curConverted = null;
        int off = 0;
        byte[] silence = null;
        try {
            while (true) {
                AudioTrack t;
                synchronized (lock) {
                    while (running) {
                        if (cur != null) break;
                        if (prebuffering) {
                            if (queue.size() >= PREBUFFER_BLOCKS) {
                                prebuffering = false;
                            } else {
                                lock.wait(10);
                                continue;
                            }
                        }
                        Block next = queue.pollFirst();
                        if (next != null) {
                            cur = next;
                            curConverted = convertIfNeededLocked(cur.pcm);
                            off = 0;
                            break;
                        }
                        // 队列已空：欠载，重新预缓冲并写一小段静音保持输出连续，避免突然清缓冲爆音
                        underrunBlocks++;
                        prebuffering = true;
                        if (silence == null) silence = new byte[(sampleRate / 50) * 2 * channels];
                        t = track;
                        if (t != null) {
                            // 先退出 synchronized 外写静音？为简洁直接在锁外写，见下方分支
                        }
                        break;
                    }
                    if (!running) break;
                    if (cur != null) {
                        t = track;
                    } else {
                        // 欠载静音写出在锁外执行
                        t = track;
                        byte[] fill = silence != null ? silence : new byte[960 * 2 * 2];
                        if (t != null) {
                            try {
                                t.write(fill, 0, fill.length);
                            } catch (Throwable ignore) {
                                // 忽略静音写入异常
                            }
                        }
                        continue;
                    }
                }

                if (cur == null || curConverted == null) continue;
                t = track;
                if (t == null) break;
                int remaining = curConverted.length - off;
                if (remaining <= 0) {
                    synchronized (lock) {
                        cur = null;
                        playedBlocks++;
                    }
                    continue;
                }
                int n = t.write(curConverted, off, remaining);
                if (n < 0) {
                    Log.w(TAG, "AudioTrack.write 返回 " + n);
                    synchronized (lock) {
                        cur = null;
                        droppedBlocks++;
                    }
                    continue;
                }
                if (n == 0) {
                    try { Thread.sleep(2); } catch (InterruptedException ignore) { }
                }
                off += n;
                if (off >= curConverted.length) {
                    cur = null;
                    curConverted = null;
                    synchronized (lock) {
                        playedBlocks++;
                    }
                }
            }
        } catch (Throwable e) {
            if (running) {
                Log.w(TAG, "播放线程异常: " + e);
            }
        }
    }

    private byte[] convertIfNeededLocked(byte[] pcm) {
        if (sourceRate == sampleRate && sourceChannels == channels) {
            return pcm;
        }
        return PcmResampler.convert(pcm, sourceRate, sourceChannels, sampleRate, channels);
    }

    /** 收到一块 PCM（20ms）；按时间戳有序插入，队列满时丢最旧块防延迟膨胀。 */
    public void offer(byte[] pcm, long timestampUs) {
        if (pcm == null || pcm.length == 0) return;
        synchronized (lock) {
            receivedBlocks++;
            if (!running) {
                droppedBlocks++;
                return;
            }
            Block b = new Block(pcm, timestampUs);
            if (queue.isEmpty()) {
                queue.addLast(b);
            } else {
                long lastTs = queue.peekLast().timestampUs;
                long firstTs = queue.peekFirst().timestampUs;
                if (timestampUs >= lastTs || (timestampUs <= 0 || lastTs <= 0)) {
                    queue.addLast(b);
                } else if (timestampUs <= firstTs) {
                    // 比队列里最早的块还早很多：属于跨链路迟到残余旧帧，直接丢弃防重音
                    if (firstTs - timestampUs > 40000L) {
                        droppedBlocks++;
                        return;
                    }
                    queue.addFirst(b);
                } else {
                    // 真实按时间戳插入正确位置（绝不删除队尾好块）
                    Iterator<Block> it = queue.descendingIterator();
                    while (it.hasNext()) {
                        Block prev = it.next();
                        if (prev.timestampUs <= timestampUs) {
                            // 找到第一个 <= 新块的位置，插到它后面
                            insertAfter(prev, b);
                            break;
                        }
                    }
                }
            }
            // 队列超限时只丢最旧块，保持低延迟且不中断后续帧
            while (queue.size() > MAX_QUEUE) {
                queue.pollFirst();
                droppedBlocks++;
            }
            lock.notifyAll();
        }
    }

    private void insertAfter(Block anchor, Block item) {
        ArrayDeque<Block> rebuilt = new ArrayDeque<Block>(queue.size() + 1);
        boolean added = false;
        for (Block b : queue) {
            rebuilt.addLast(b);
            if (!added && b == anchor) {
                rebuilt.addLast(item);
                added = true;
            }
        }
        if (!added) rebuilt.addLast(item);
        queue.clear();
        queue.addAll(rebuilt);
    }

    /** 调节音量（0.0 ~ 1.0）。 */
    public void setVolume(float v) {
        if (v < 0f) v = 0f;
        if (v > 1f) v = 1f;
        synchronized (lock) {
            volume = v;
            if (track != null) {
                try { track.setVolume(v * v); } catch (Throwable ignore) { }
            }
        }
    }

    public float getVolume() {
        synchronized (lock) {
            return volume;
        }
    }

    public void stop() {
        AudioTrack t;
        Thread th;
        synchronized (lock) {
            running = false;
            prebuffering = true;
            lock.notifyAll();
            t = track;
            track = null;
            th = thread;
            thread = null;
            queue.clear();
        }
        if (t != null) {
            try { t.pause(); } catch (Throwable ignore) { }
            try { t.flush(); } catch (Throwable ignore) { }
            try { t.stop(); } catch (Throwable ignore) { }
        }
        if (th != null && th != Thread.currentThread()) {
            try { th.join(500); } catch (InterruptedException ignore) { Thread.currentThread().interrupt(); }
        }
        if (t != null) {
            try { t.release(); } catch (Throwable ignore) { }
            Log.i(TAG, "扬声器已停止");
        }
    }

    public long getReceivedBlocks() {
        synchronized (lock) { return receivedBlocks; }
    }

    public long getDroppedBlocks() {
        synchronized (lock) { return droppedBlocks; }
    }

    public long getPlayedBlocks() {
        synchronized (lock) { return playedBlocks; }
    }

    public long getQueuedBlocks() {
        synchronized (lock) { return queue.size(); }
    }

    public long getQueuedMs() {
        synchronized (lock) { return queue.size() * 20L; }
    }
}

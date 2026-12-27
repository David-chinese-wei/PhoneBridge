package com.dianxing.phonebridge.media;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import com.dianxing.phonebridge.util.Log;

import java.util.ArrayDeque;

/**
 * 扬声器播放：AudioTrack 流式 PCM16LE（默认 48000/2 立体声，初始化失败回退 44100/2）；
 * 接收队列上限 6 块（120ms），满则丢最旧；写线程逐块写入；支持 0..1 音量。
 */
public class SpeakerPlayer {
    private static final String TAG = "Speaker";
    private static final int MAX_QUEUE = 6;

    private final Object lock = new Object();
    private final ArrayDeque<byte[]> queue = new ArrayDeque<byte[]>();
    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private int sampleRate;
    private int channels;
    private float volume = 0.8f;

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

    /**
     * 按请求格式启动播放；请求格式初始化失败时回退到 48000/2 或 44100/2。
     * 返回是否成功（成功后可用 getSampleRate()/getChannels() 取实际格式）。
     */
    public boolean start(int requestedRate, int requestedChannels) {
        stop();
        int rate = requestedRate;
        int ch = requestedChannels == 1 ? 1 : 2;
        synchronized (lock) {
            if (tryInit(rate, ch)) {
                startThreadLocked();
                return true;
            }
            int alt = rate == 48000 ? 44100 : 48000;
            if (alt != rate && tryInit(alt, 2)) {
                startThreadLocked();
                Log.w(TAG, "按请求格式 " + requestedRate + "/" + requestedChannels + " 初始化失败，已回退到 " + alt + "/2");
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
        int bufSize = Math.max(minBuf, frameBytes * 4);
        AudioTrack t = null;
        try {
            t = new AudioTrack(AudioManager.STREAM_MUSIC, rate, channelMask, AudioFormat.ENCODING_PCM_16BIT,
                    bufSize, AudioTrack.MODE_STREAM);
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                t.release();
                return false;
            }
            t.setVolume(volume);
            t.play();
            if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                t.stop();
                t.release();
                return false;
            }
        } catch (Throwable e) {
            Log.e(TAG, "AudioTrack 初始化异常: " + e);
            if (t != null) {
                try {
                    t.release();
                } catch (Throwable ignore) {
                    // 忽略
                }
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
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                writeLoop();
            }
        }, "speaker-player");
        thread = t;
        t.start();
        Log.i(TAG, "扬声器已启动: " + sampleRate + "Hz/" + channels + "ch");
    }

    private void writeLoop() {
        byte[] cur = null;
        int off = 0;
        try {
            while (true) {
                AudioTrack t;
                synchronized (lock) {
                    while (running && cur == null && queue.isEmpty()) {
                        lock.wait();
                    }
                    if (!running) {
                        break;
                    }
                    if (cur == null) {
                        cur = queue.pollFirst();
                        off = 0;
                    }
                    t = track;
                }
                if (t == null || cur == null) {
                    break;
                }
                int n = t.write(cur, off, cur.length - off);
                if (n < 0) {
                    Log.w(TAG, "AudioTrack.write 返回 " + n);
                    break;
                }
                off += n;
                if (off >= cur.length) {
                    cur = null;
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

    /** 收到一块 PCM（20ms）；队列满时丢最旧块并累计 dropped。 */
    public void offer(byte[] pcm, long timestampUs) {
        if (pcm == null || pcm.length == 0) {
            return;
        }
        synchronized (lock) {
            receivedBlocks++;
            if (!running) {
                droppedBlocks++;
                return;
            }
            if (queue.size() >= MAX_QUEUE) {
                queue.pollFirst();
                droppedBlocks++;
            }
            queue.addLast(pcm);
            lock.notifyAll();
        }
    }

    /** 调节音量（0.0 ~ 1.0）。 */
    public void setVolume(float v) {
        if (v < 0f) {
            v = 0f;
        }
        if (v > 1f) {
            v = 1f;
        }
        synchronized (lock) {
            volume = v;
            if (track != null) {
                try {
                    track.setVolume(v);
                } catch (Throwable ignore) {
                    // 忽略
                }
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
            lock.notifyAll();
            t = track;
            track = null;
            th = thread;
            thread = null;
            queue.clear();
        }
        if (t != null) {
            try {
                t.pause();
            } catch (Throwable ignore) {
                // 忽略
            }
            try {
                t.flush();
            } catch (Throwable ignore) {
                // 忽略
            }
            try {
                t.stop(); // 解除阻塞的 write()
            } catch (Throwable ignore) {
                // 忽略
            }
        }
        if (th != null && th != Thread.currentThread()) {
            try {
                th.join(500);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        }
        if (t != null) {
            try {
                t.release();
            } catch (Throwable ignore) {
                // 忽略
            }
            Log.i(TAG, "扬声器已停止");
        }
    }

    public long getReceivedBlocks() {
        synchronized (lock) {
            return receivedBlocks;
        }
    }

    public long getDroppedBlocks() {
        synchronized (lock) {
            return droppedBlocks;
        }
    }

    public long getPlayedBlocks() {
        synchronized (lock) {
            return playedBlocks;
        }
    }

    public long getQueuedBlocks() {
        synchronized (lock) {
            return queue.size();
        }
    }

    /** 队列积压时长估计（毫秒）。 */
    public long getQueuedMs() {
        synchronized (lock) {
            return queue.size() * 20L;
        }
    }
}

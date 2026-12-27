package com.dianxing.phonebridge.media;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;

import com.dianxing.phonebridge.util.Log;

/**
 * 麦克风采集：AudioRecord(MIC) 单声道 PCM16，16000 / 44100 / 48000 Hz；
 * 每块固定 20ms（sampleRate / 50 个采样），阻塞读满一块后回调。
 */
public class MicStreamer {
    private static final String TAG = "Mic";

    public interface Callback {
        void onFrame(byte[] pcm, long timestampUs);

        void onError(String code, String message);
    }

    private volatile boolean running;
    private AudioRecord record;
    private Thread thread;
    private int sampleRate;
    private int frameBytes;
    private volatile Callback cb;
    private AcousticEchoCanceler aec;
    private NoiseSuppressor noiseSuppressor;
    private boolean enableAec = true;
    private boolean enableNs = true;

    public void setAudioEffectsEnabled(boolean aecOn, boolean nsOn) {
        this.enableAec = aecOn;
        this.enableNs = nsOn;
    }

    public int getSampleRate() {
        return sampleRate;
    }

    public boolean isRunning() {
        return running;
    }

    /** 启动采集；成功返回 true，失败返回 false 并通过回调 onError 报告。 */
    @SuppressLint("MissingPermission")
    public boolean start(int rate, Callback callback) {
        stop();
        this.cb = callback;
        int minBuf;
        try {
            minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        } catch (Throwable t) {
            minBuf = -1;
        }
        if (minBuf <= 0) {
            Log.e(TAG, "不支持的采样率: " + rate + " (minBuf=" + minBuf + ")");
            if (callback != null) {
                callback.onError("mic_failed", "不支持的麦克风采样率 " + rate);
            }
            return false;
        }
        int bytesPerFrame = (rate / 50) * 2; // 20ms 单声道 PCM16
        int bufSize = Math.max(minBuf, bytesPerFrame * 4);
        AudioRecord r = null;
        try {
            r = new AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufSize);
            if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord 初始化失败 (state=" + r.getState() + ")");
                try {
                    r.release();
                } catch (Throwable ignore) {
                    // 忽略
                }
                if (callback != null) {
                    callback.onError("mic_failed", "麦克风初始化失败");
                }
                return false;
            }
            applyEffects(r.getAudioSessionId());
            r.startRecording();
            if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                Log.e(TAG, "AudioRecord 启动录音失败");
                releaseEffects();
                try {
                    r.release();
                } catch (Throwable ignore) {
                    // 忽略
                }
                if (callback != null) {
                    callback.onError("mic_failed", "麦克风启动失败");
                }
                return false;
            }
        } catch (Throwable t) {
            Log.e(TAG, "AudioRecord 异常: " + t);
            releaseEffects();
            if (r != null) {
                try {
                    r.release();
                } catch (Throwable ignore) {
                    // 忽略
                }
            }
            if (callback != null) {
                callback.onError("mic_failed", String.valueOf(t.getMessage()));
            }
            return false;
        }
        this.record = r;
        this.sampleRate = rate;
        this.frameBytes = bytesPerFrame;
        this.running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "mic-streamer");
        this.thread = t;
        t.start();
        Log.i(TAG, "麦克风已启动: " + rate + "Hz mono, 20ms=" + bytesPerFrame + "B");
        return true;
    }

    private void applyEffects(int sessionId) {
        // 可选音效：仅设备支持时启用，失败忽略
        try {
            if (enableNs && NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId);
                if (noiseSuppressor != null) {
                    noiseSuppressor.setEnabled(true);
                }
            }
        } catch (Throwable t) {
            noiseSuppressor = null;
        }
        try {
            if (enableAec && AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId);
                if (aec != null) {
                    aec.setEnabled(true);
                }
            }
        } catch (Throwable t) {
            aec = null;
        }
    }

    private void releaseEffects() {
        if (noiseSuppressor != null) {
            try {
                noiseSuppressor.setEnabled(false);
                noiseSuppressor.release();
            } catch (Throwable ignore) {
                // 忽略
            }
            noiseSuppressor = null;
        }
        if (aec != null) {
            try {
                aec.setEnabled(false);
                aec.release();
            } catch (Throwable ignore) {
                // 忽略
            }
            aec = null;
        }
    }

    private void readLoop() {
        int frame = frameBytes;
        while (running) {
            AudioRecord r = record;
            if (r == null) {
                break;
            }
            byte[] buf = new byte[frame];
            int off = 0;
            while (off < frame && running) {
                int n;
                try {
                    n = r.read(buf, off, frame - off);
                } catch (Throwable t) {
                    n = -1;
                }
                if (n <= 0) {
                    if (running) {
                        Log.w(TAG, "AudioRecord.read 返回 " + n + "，停止采集");
                        running = false;
                        Callback c = cb;
                        if (c != null) {
                            c.onError("mic_failed", "麦克风读取失败");
                        }
                    }
                    break;
                }
                off += n;
            }
            if (!running || off < frame) {
                break;
            }
            // 时间戳取该块首采样采集时刻的近似值（读取完成时刻 - 20ms）
            long tsUs = System.currentTimeMillis() * 1000L - 20000L;
            Callback c = cb;
            if (c != null) {
                c.onFrame(buf, tsUs);
            }
        }
    }

    /** 停止并释放麦克风（阻塞直到读线程退出）。 */
    public void stop() {
        boolean wasRunning = running;
        running = false;
        AudioRecord r = record;
        Thread t = thread;
        if (r != null) {
            if (wasRunning) {
                try {
                    r.stop(); // 解除阻塞的 read()
                } catch (Throwable ignore) {
                    // 忽略
                }
            }
            if (t != null && t != Thread.currentThread()) {
                try {
                    t.join(600);
                } catch (InterruptedException ignore) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                r.release();
            } catch (Throwable ignore) {
                // 忽略
            }
        }
        record = null;
        thread = null;
        releaseEffects();
        cb = null;
        if (wasRunning) {
            Log.i(TAG, "麦克风已停止");
        }
    }
}

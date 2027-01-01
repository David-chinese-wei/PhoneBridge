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
    /** 手机麦克风经过 VOICE_COMMUNICATION 时增益偏低；固定提升 2 倍并限幅，避免远处小声完全收不到。 */
    private static final float INPUT_GAIN = 2.0f;

    public interface Callback {
        void onFrame(byte[] pcm, long timestampUs);

        void onError(String code, String message);
    }

    private volatile boolean running;
    private AudioRecord record;
    private Thread thread;
    private int sampleRate;
    private int frameBytes;
    private long wallClockOffsetUs = System.currentTimeMillis() * 1000L - System.nanoTime() / 1000L;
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
        // 优先 VOICE_COMMUNICATION（硬件 AEC/AGC，避免扬声器回采），失败回退 MIC；
        // 采样率按请求优先，逐个回退，避免部分设备不支持 44.1k/48k 时麦克风完全不可用。
        int[] rates = { rate, 48000, 44100, 16000 };
        int[] sources = { MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC };
        String lastError = "麦克风初始化失败";
        for (int src : sources) {
            for (int candidate : rates) {
                if (candidate <= 0) continue;
                AudioRecord r = null;
                try {
                    int minBuf = AudioRecord.getMinBufferSize(candidate, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT);
                    if (minBuf <= 0) {
                        lastError = "不支持的麦克风采样率 " + candidate;
                        continue;
                    }
                    int bytesPerFrame = (candidate / 50) * 2; // 20ms 单声道 PCM16
                    int bufSize = Math.max(minBuf, bytesPerFrame * 2); // 减小缓冲，降低采集延迟
                    r = new AudioRecord(src, candidate, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, bufSize);
                    if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                        lastError = "AudioRecord 初始化失败 (state=" + r.getState() + ")";
                        continue;
                    }
                    applyEffects(r.getAudioSessionId(), src == MediaRecorder.AudioSource.VOICE_COMMUNICATION);
                    r.startRecording();
                    if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                        lastError = "AudioRecord 启动录音失败";
                        releaseEffects();
                        continue;
                    }
                    this.record = r;
                    this.sampleRate = candidate;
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
                    Log.i(TAG, "麦克风已启动: " + candidate + "Hz mono, 20ms=" + bytesPerFrame + "B, source="
                            + (src == MediaRecorder.AudioSource.VOICE_COMMUNICATION ? "VOICE_COMMUNICATION" : "MIC"));
                    return true;
                } catch (Throwable t) {
                    lastError = String.valueOf(t.getMessage());
                    Log.w(TAG, "麦克风尝试失败 src=" + src + " rate=" + candidate + ": " + t.getMessage());
                } finally {
                    if (record != r) {
                        releaseEffects();
                        if (r != null) {
                            try {
                                r.release();
                            } catch (Throwable ignore) {
                                // 忽略
                            }
                        }
                    }
                }
            }
        }
        releaseEffects();
        Log.e(TAG, "麦克风所有格式尝试均失败: " + lastError);
        if (callback != null) {
            callback.onError("mic_failed", lastError);
        }
        return false;
    }

    private void applyEffects(int sessionId, boolean hardwareAec) {
        // 可选音效：仅设备支持时启用，失败忽略；VOICE_COMMUNICATION 已有硬件 AEC 时不重复叠加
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
            if (enableAec && !hardwareAec && AcousticEchoCanceler.isAvailable()) {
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
            // 用单调时钟 + 固定墙钟偏移得到 Unix 微秒时间戳，避免系统时间跳变导致抖动
            applyInputGain(buf, frame);
            long tsUs = (System.nanoTime() / 1000L) + wallClockOffsetUs - 20000L;
            Callback c = cb;
            if (c != null) {
                c.onFrame(buf, tsUs);
            }
        }
    }

    private static void applyInputGain(byte[] pcm, int length) {
        for (int i = 0; i + 1 < length; i += 2) {
            int v = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int boosted = Math.round(v * INPUT_GAIN);
            if (boosted > 32767) boosted = 32767;
            else if (boosted < -32768) boosted = -32768;
            pcm[i] = (byte) (boosted & 0xFF);
            pcm[i + 1] = (byte) ((boosted >> 8) & 0xFF);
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

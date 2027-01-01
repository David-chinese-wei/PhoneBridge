using System.Diagnostics;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace PhoneBridge.Audio;

/// <summary>一块 20ms 的回传音频（PCM16LE）。TimestampUs 为该块首采样的采集时刻（Unix 微秒）。</summary>
public sealed class AudioChunk
{
    public byte[] Data { get; init; } = Array.Empty<byte>();
    public int Frames { get; init; }
    public int SampleRate { get; init; }
    public int Channels { get; init; }
    public long TimestampUs { get; init; }
}

/// <summary>
/// 系统声音回环捕获（WASAPI Loopback，默认输出设备）：
/// DataAvailable 中把缓冲转为 PCM16、重采样为目标格式（默认 48000/2，可被 set_speaker_config 修改），
/// 按 20ms 切块回调 ChunkReady（带首采样采集时间戳）。
/// 注意：
/// - 不在 DataAvailable 回调里调用 StopRecording（会死锁），Stop 仅从外部线程调用；
/// - 系统静音时 WASAPI loopback 不产生数据属正常，不伪造静音块。
/// </summary>
public sealed class SystemAudioLoopback : IDisposable
{
    private readonly object _sync = new();
    private readonly object _levelSync = new();

    private IWaveIn? _capture;
    private MMDevice? _captureDevice;
    private PcmChunker? _chunker;
    private volatile bool _stopRequested;
    private volatile bool _active;
    private int _targetRate = 48000;
    private int _targetChannels = 2;
    private int _sourceRate;
    private int _sourceChannels;
    private double _level;
    private long _lastLevelTick;

    private long _chunksEmitted;
    private long _sourceBytes;
    private long _callbacks;
    private long _errorCount;

    public bool IsActive => _active;
    public string CaptureDeviceName { get; private set; } = "-";
    /// <summary>当前捕获是否走了进程回环（排除 PhoneBridge 自身，因此不包含手机麦克风）。</summary>
    public bool ProcessLoopbackActive { get; private set; }
    public string StatusText { get; private set; } = "未启动";
    public string SourceFormatText { get; private set; } = "-";
    public int TargetSampleRate => _targetRate;
    public int TargetChannels => _targetChannels;
    public long ChunksEmitted => Interlocked.Read(ref _chunksEmitted);
    public long SourceBytes => Interlocked.Read(ref _sourceBytes);
    public long Callbacks => Interlocked.Read(ref _callbacks);
    public long ErrorCount => Interlocked.Read(ref _errorCount);
    public string LastError { get; private set; } = string.Empty;

    /// <summary>系统输出电平（RMS 0..1，约 0.35s 衰减）。</summary>
    public double Level
    {
        get
        {
            lock (_levelSync)
            {
                double elapsed = (Stopwatch.GetTimestamp() - _lastLevelTick) / (double)Stopwatch.Frequency;
                return Math.Clamp(_level * Math.Exp(-elapsed / 0.35), 0, 1);
            }
        }
    }

    /// <summary>每凑满一块 20ms PCM 触发一次（在 WASAPI 捕获线程上）。</summary>
    public event Action<AudioChunk>? ChunkReady;

    public event Action? StatusChanged;

    /// <summary>启动/重配捕获。返回是否成功进入捕获状态。</summary>
    public bool Start(int sampleRate = 48000, int channels = 2)
    {
        int rate = sampleRate is 16000 or 44100 or 48000 ? sampleRate : 48000;
        int chs = channels is 1 or 2 ? channels : 2;

        if (_active && _capture != null && _targetRate == rate && _targetChannels == chs)
        {
            return true;
        }

        // 先停掉旧捕获（外部线程安全）
        StopInternal(resetStatus: false);

        MMDevice? captureDevice;
        string captureDeviceName;
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            captureDevice = SelectLoopbackDevice(enumerator);
            if (captureDevice == null)
            {
                _active = false;
                StatusText = "未找到可用的系统输出设备用于回传（请检查 Windows 声音设置是否有可用的播放设备）";
                RaiseStatusChanged();
                return false;
            }

            captureDeviceName = captureDevice.FriendlyName ?? string.Empty;
        }
        catch (Exception ex)
        {
            _active = false;
            StatusText = $"无法枚举系统输出设备：{ex.Message}";
            RaiseStatusChanged();
            return false;
        }

        IWaveIn capture;
        bool processLoopback = false;
        ProcessLoopbackCapture? processCapture = null;
        if (ProcessLoopbackCapture.IsSupported)
        {
            try
            {
                processCapture = new ProcessLoopbackCapture();
            }
            catch (Exception ex)
            {
                LastError = ex.Message;
                Debug.WriteLine($"[SystemAudioLoopback] 进程回环初始化失败，回退默认设备回环: {ex.Message}");
            }
        }

        if (processCapture != null)
        {
            capture = processCapture;
            processLoopback = true;
            // 进程回环与默认端点无关；仍保留已选设备用于释放，界面使用明确描述。
            try
            {
                captureDevice?.Dispose();
            }
            catch
            {
                // ignore
            }
            captureDevice = null;
            captureDeviceName = "系统声音（进程回环，排除 PhoneBridge 自身）";
        }
        else
        {
            try
            {
                capture = new WasapiLoopbackCapture(captureDevice!);
            }
            catch (Exception ex)
            {
                try
                {
                    captureDevice?.Dispose();
                }
                catch
                {
                    // ignore
                }

                _active = false;
                StatusText = $"无法初始化系统声音回环捕获（输出设备 {captureDeviceName}）：{ex.Message}";
                RaiseStatusChanged();
                return false;
            }
        }

        CaptureDeviceName = captureDeviceName;

        WaveFormat format = capture.WaveFormat;
        SourceFormatText = WaveFormatHelper.Describe(format);
        _sourceRate = format.SampleRate;
        _sourceChannels = format.Channels;
        _targetRate = rate;
        _targetChannels = chs;
        _chunker = new PcmChunker(rate, chs, 20);
        _stopRequested = false;
        LastError = string.Empty;
        Interlocked.Exchange(ref _chunksEmitted, 0);
        Interlocked.Exchange(ref _sourceBytes, 0);
        Interlocked.Exchange(ref _callbacks, 0);
        Interlocked.Exchange(ref _errorCount, 0);

        lock (_sync)
        {
            _capture = capture;
            _captureDevice = captureDevice;
        }
        ProcessLoopbackActive = processLoopback;

        capture.DataAvailable += OnDataAvailable;
        capture.RecordingStopped += OnRecordingStopped;
        try
        {
            capture.StartRecording();
        }
        catch (Exception ex)
        {
            capture.DataAvailable -= OnDataAvailable;
            capture.RecordingStopped -= OnRecordingStopped;
            try
            {
                capture.Dispose();
            }
            catch
            {
                // ignore
            }

            lock (_sync)
            {
                _capture = null;
                try
                {
                    _captureDevice?.Dispose();
                }
                catch
                {
                    // ignore
                }

                _captureDevice = null;
            }

            _chunker = null;
            ProcessLoopbackActive = false;
            _active = false;
            StatusText = $"启动系统声音捕获失败（设备 {captureDeviceName}）：{ex.Message}";
            LastError = ex.Message;
            RaiseStatusChanged();
            return false;
        }

        _active = true;
        StatusText = $"正在捕获系统声音 [{CaptureDeviceName}]（{SourceFormatText} → {rate}Hz/{chs}ch PCM16）";
        RaiseStatusChanged();
        return true;
    }

    /// <summary>
    /// 选择回环捕获设备：始终为 Windows 默认输出设备（用户实际听到的声音就在那里）。
    /// 若默认输出恰好是 VB-CABLE（CABLE Input），BridgeEngine 会启用 NLMS 回声消除来去掉其中的手机麦克风分量。
    /// 返回的设备由调用方负责释放。
    /// </summary>
    internal static MMDevice? SelectLoopbackDevice(MMDeviceEnumerator enumerator)
    {
        try
        {
            MMDevice def = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
            if (def != null)
            {
                return def;
            }
        }
        catch
        {
            // 没有默认设备时兜底枚举
        }

        try
        {
            foreach (MMDevice device in enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
            {
                string name;
                try
                {
                    name = device.FriendlyName ?? string.Empty;
                }
                catch
                {
                    device.Dispose();
                    continue;
                }

                if (IsSafeLoopbackDevice(name))
                {
                    return device;
                }

                device.Dispose();
            }
        }
        catch
        {
            // ignore
        }

        return null;
    }

    public static bool IsSafeLoopbackDevice(string friendlyName)
        => VirtualMicOutput.VirtualCableMatchScore(friendlyName) < 0;

    /// <summary>可选：回声消除器。仅当回环设备是 VB-CABLE 时由 BridgeEngine 启用。</summary>
    public EchoCancelFilter? EchoCanceller { get; set; }

    /// <summary>停止捕获并释放资源。必须从非 DataAvailable 的外部线程调用。</summary>
    public void Stop()
    {
        bool wasActive = _active;
        StopInternal(resetStatus: true);
        if (wasActive)
        {
            RaiseStatusChanged();
        }
    }

    private void StopInternal(bool resetStatus)
    {
        IWaveIn? capture;
        MMDevice? device;
        lock (_sync)
        {
            capture = _capture;
            _capture = null;
            device = _captureDevice;
            _captureDevice = null;
        }

        _stopRequested = true;
        _active = false;
        ProcessLoopbackActive = false;
        _chunker = null;

        if (capture != null)
        {
            capture.DataAvailable -= OnDataAvailable;
            capture.RecordingStopped -= OnRecordingStopped;
            try
            {
                // 外部线程调用 StopRecording：不会与 DataAvailable 回调互相等待
                capture.StopRecording();
            }
            catch
            {
                // ignore
            }

            try
            {
                capture.Dispose();
            }
            catch
            {
                // ignore
            }
        }

        try
        {
            device?.Dispose();
        }
        catch
        {
            // ignore
        }

        if (resetStatus)
        {
            StatusText = "已停止";
        }
    }

    private void OnDataAvailable(object? sender, WaveInEventArgs e)
    {
        if (e.BytesRecorded <= 0)
        {
            return;
        }

        PcmChunker? chunker = _chunker;
        if (chunker == null || !_active)
        {
            return;
        }

        try
        {
            int rate = _sourceRate;
            int srcChannels = _sourceChannels;
            int dstRate = _targetRate;
            int dstChannels = _targetChannels;
            if (rate <= 0 || srcChannels <= 0)
            {
                return;
            }

            Interlocked.Increment(ref _callbacks);
            Interlocked.Add(ref _sourceBytes, e.BytesRecorded);

            IWaveIn? capture = sender as IWaveIn ?? _capture;
            WaveFormat? format = capture?.WaveFormat;
            if (format == null)
            {
                return;
            }

            PcmSampleFormat sampleFormat = WaveFormatHelper.Resolve(format);
            int bytesPerFrame = srcChannels * (format.BitsPerSample / 8);
            if (bytesPerFrame <= 0)
            {
                return;
            }

            int usableBytes = e.BytesRecorded - (e.BytesRecorded % bytesPerFrame);
            if (usableBytes <= 0)
            {
                return;
            }

            float[] decoded = PcmConvert.DecodeToFloat(e.Buffer.AsSpan(0, usableBytes), sampleFormat);
            int frames = decoded.Length / srcChannels;
            if (frames <= 0)
            {
                return;
            }

            // 默认输出为 VB-CABLE 时：用写入 CABLE Input 的手机麦克风参考信号做 NLMS 回声消除
            EchoCancelFilter? aec = EchoCanceller;
            if (aec != null && aec.Enabled)
            {
                for (int f = 0; f < frames; f++)
                {
                    int idx = f * srcChannels;
                    float l = decoded[idx];
                    float r = srcChannels > 1 ? decoded[idx + 1] : l;
                    aec.ProcessFrame(ref l, ref r);
                    decoded[idx] = l;
                    if (srcChannels > 1)
                    {
                        decoded[idx + 1] = r;
                    }
                }
            }

            double rms = PcmConvert.ComputeRms(decoded);
            lock (_levelSync)
            {
                double elapsed = (Stopwatch.GetTimestamp() - _lastLevelTick) / (double)Stopwatch.Frequency;
                double decayed = _level * Math.Exp(-elapsed / 0.35);
                _level = Math.Clamp(0.55 * decayed + 0.45 * rms, 0, 1);
                _lastLevelTick = Stopwatch.GetTimestamp();
            }

            float[] converted = PcmConvert.ConvertChannels(decoded, srcChannels, dstChannels);
            float[] resampled = PcmConvert.ResampleLinear(converted, rate, dstRate, dstChannels);
            byte[] pcm16 = PcmConvert.FloatToPcm16Bytes(resampled);
            if (pcm16.Length == 0)
            {
                return;
            }

            int carryBytesBefore = chunker.PendingBytes;
            List<byte[]> chunks = chunker.Append(pcm16);
            if (chunks.Count == 0)
            {
                return;
            }

            // 首采样采集时间 ≈ 当前时刻 - 本次缓冲时长；再减去上一次残留的前导时长
            long nowUs = (DateTime.UtcNow.Ticks - DateTime.UnixEpoch.Ticks) / 10;
            long bufferDurationUs = (long)(frames * 1_000_000.0 / rate);
            long carryUs = (long)(carryBytesBefore / (double)(2 * dstChannels) * 1_000_000.0 / dstRate);
            long baseUs = nowUs - bufferDurationUs - carryUs;
            int chunkFrames = chunker.ChunkFrames;
            long chunkDurationUs = (long)(chunker.BlockMs * 1000.0);

            Action<AudioChunk>? handler = ChunkReady;
            for (int i = 0; i < chunks.Count; i++)
            {
                Interlocked.Increment(ref _chunksEmitted);
                var chunk = new AudioChunk
                {
                    Data = chunks[i],
                    Frames = chunkFrames,
                    SampleRate = dstRate,
                    Channels = dstChannels,
                    TimestampUs = baseUs + i * chunkDurationUs,
                };

                if (handler != null)
                {
                    try
                    {
                        handler(chunk);
                    }
                    catch (Exception ex)
                    {
                        Interlocked.Increment(ref _errorCount);
                        LastError = ex.Message;
                    }
                }
            }
        }
        catch (Exception ex)
        {
            // 绝不能把异常抛回 WASAPI 捕获线程
            Interlocked.Increment(ref _errorCount);
            LastError = ex.Message;
            Debug.WriteLine($"[SystemAudioLoopback] DataAvailable 处理异常: {ex}");
        }
    }

    private void OnRecordingStopped(object? sender, StoppedEventArgs e)
    {
        // 不可在此处调用 StopRecording/Dispose（会在捕获线程上死锁）
        if (_stopRequested)
        {
            return;
        }

        _active = false;
        string message = e.Exception != null
            ? $"系统声音捕获意外停止：{e.Exception.Message}"
            : "系统声音捕获已停止（默认输出设备可能已失效）";
        LastError = e.Exception?.Message ?? LastError;
        StatusText = message;
        RaiseStatusChanged();
    }

    private void RaiseStatusChanged()
    {
        try
        {
            StatusChanged?.Invoke();
        }
        catch
        {
            // ignore
        }
    }

    public void Dispose()
    {
        try
        {
            StopInternal(resetStatus: true);
        }
        catch
        {
            // ignore
        }
    }
}

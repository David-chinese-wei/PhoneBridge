using System.Diagnostics;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace PhoneBridge.Audio;

/// <summary>音频输出（Render）设备信息。</summary>
public sealed class AudioDeviceInfo
{
    public string Id { get; init; } = string.Empty;
    public string FriendlyName { get; init; } = string.Empty;
    public override string ToString() => FriendlyName;
}

/// <summary>
/// 虚拟麦克风输出：把手机麦克风 PCM16LE（单声道、任意采样率）写入 VB-CABLE 的 "CABLE Input" 播放设备，
/// 系统录音端即可从 "CABLE Output" 采集到手机声音。
/// - 目标设备 = 设置指定，否则自动匹配 FriendlyName 含 "CABLE Input"（忽略大小写）；
/// - 找不到时状态为 NoDevice（绝不假装可用）；
/// - 使用 WasapiOut(Shared, eventSync, 100ms) + BufferedWaveProvider，格式跟随设备 MixFormat（不可用时退 48000/2/16bit）。
/// </summary>
public sealed class VirtualMicOutput : IDisposable
{
    private readonly object _sync = new();
    private readonly object _levelSync = new();

    private MMDevice? _device;
    private WaveFormat? _deviceFormat;
    private PcmSampleFormat _deviceSampleFormat;
    private WasapiOut? _wasapi;
    private BufferedWaveProvider? _buffer;
    private bool _hasWritten;
    private bool _disposing;

    private double _level;
    private long _lastLevelTick;

    public bool IsActive { get; private set; }
    public bool DeviceAvailable { get; private set; }
    public string DeviceName { get; private set; } = string.Empty;
    public string StatusText { get; private set; } = "未启动";
    public string TargetDeviceName { get; private set; } = string.Empty;
    public long BytesWritten { get; private set; }
    public long UnderrunCount { get; private set; }
    public long BlocksWritten { get; private set; }
    public int DeviceSampleRate { get; private set; }
    public int DeviceChannels { get; private set; }
    public PcmSampleFormat DeviceSampleFormat => _deviceSampleFormat;
    public string DeviceFormatText => _deviceFormat == null ? "-" : WaveFormatHelper.Describe(_deviceFormat);

    public event Action? StatusChanged;

    /// <summary>当前输出电平（RMS 0..1，约 0.35s 时间常数衰减）。</summary>
    public double Level
    {
        get
        {
            lock (_levelSync)
            {
                double elapsed = (Stopwatch.GetTimestamp() - _lastLevelTick) / (double)Stopwatch.Frequency;
                double decayed = _level * Math.Exp(-elapsed / 0.35);
                return Math.Clamp(decayed, 0, 1);
            }
        }
    }

    /// <summary>枚举所有活动 Render（播放）设备。</summary>
    public static IReadOnlyList<AudioDeviceInfo> EnumerateRenderDevices()
    {
        var result = new List<AudioDeviceInfo>();
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            MMDeviceCollection devices = enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
            foreach (MMDevice device in devices)
            {
                try
                {
                    result.Add(new AudioDeviceInfo { Id = device.ID, FriendlyName = device.FriendlyName });
                }
                catch
                {
                    // 单个设备枚举失败忽略
                }
                finally
                {
                    try
                    {
                        device.Dispose();
                    }
                    catch
                    {
                        // ignore
                    }
                }
            }
        }
        catch
        {
            // 无音频设备时返回空列表
        }

        return result;
    }

    /// <summary>
    /// 自动匹配 VB-CABLE 播放端设备：
    /// 旧版驱动/常见命名是 "CABLE Input (VB-Audio Virtual Cable)"；Pack45 新版直接叫 "VB-Audio Virtual Cable"。
    /// 返回分数越低越优先，&lt; 0 表示不匹配。
    /// </summary>
    public static int VirtualCableMatchScore(string friendlyName)
    {
        if (string.IsNullOrEmpty(friendlyName))
        {
            return -1;
        }

        if (friendlyName.Contains("CABLE Input", StringComparison.OrdinalIgnoreCase))
        {
            return 0;
        }

        bool looksLikeVbCable = friendlyName.Contains("VB-Audio Virtual Cable", StringComparison.OrdinalIgnoreCase)
                                || friendlyName.Contains("VB-Audio Cable", StringComparison.OrdinalIgnoreCase)
                                || friendlyName.Contains("VB-Audio Point", StringComparison.OrdinalIgnoreCase);
        if (!looksLikeVbCable)
        {
            return -1;
        }

        // 同时存在 16ch 变体时优先普通立体声输入端点
        return friendlyName.Contains("16ch", StringComparison.OrdinalIgnoreCase) ? 2 : 1;
    }

    /// <summary>启动输出。preferredDeviceName 为空时自动匹配 VB-CABLE 输入端点（CABLE Input / VB-Audio Virtual Cable）。</summary>
    public bool Start(string? preferredDeviceName = null)
    {
        lock (_sync)
        {
            StopLocked();
            TargetDeviceName = (preferredDeviceName ?? string.Empty).Trim();
            try
            {
                using var enumerator = new MMDeviceEnumerator();
                MMDeviceCollection devices = enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
                MMDevice? matched = null;
                int bestScore = int.MaxValue;
                foreach (MMDevice device in devices)
                {
                    string friendly;
                    try
                    {
                        friendly = device.FriendlyName ?? string.Empty;
                    }
                    catch
                    {
                        device.Dispose();
                        continue;
                    }

                    int score;
                    if (TargetDeviceName.Length > 0)
                    {
                        bool hit = string.Equals(friendly, TargetDeviceName, StringComparison.OrdinalIgnoreCase)
                                   || friendly.Contains(TargetDeviceName, StringComparison.OrdinalIgnoreCase);
                        score = hit ? 0 : -1;
                    }
                    else
                    {
                        score = VirtualCableMatchScore(friendly);
                    }

                    if (score >= 0 && score < bestScore)
                    {
                        matched?.Dispose();
                        matched = device;
                        bestScore = score;
                    }
                    else
                    {
                        device.Dispose();
                    }
                }

                if (matched == null)
                {
                    DeviceAvailable = false;
                    IsActive = false;
                    DeviceName = string.Empty;
                    StatusText = TargetDeviceName.Length > 0
                        ? $"未找到指定输出设备：{TargetDeviceName}"
                        : "未检测到 VB-CABLE（CABLE Input / VB-Audio Virtual Cable）";
                    RaiseStatusChanged();
                    return false;
                }

                _device = matched;
                DeviceName = matched.FriendlyName ?? string.Empty;

                WaveFormat format;
                try
                {
                    format = matched.AudioClient.MixFormat;
                }
                catch
                {
                    format = new WaveFormat(48000, 16, 2);
                }

                PcmSampleFormat sampleFormat;
                try
                {
                    sampleFormat = WaveFormatHelper.Resolve(format);
                }
                catch
                {
                    format = new WaveFormat(48000, 16, 2);
                    sampleFormat = PcmSampleFormat.Int16;
                }

                try
                {
                    _deviceFormat = format;
                    _deviceSampleFormat = sampleFormat;
                    DeviceSampleRate = format.SampleRate;
                    DeviceChannels = format.Channels;
                    _buffer = new BufferedWaveProvider(format)
                    {
                        BufferDuration = TimeSpan.FromMilliseconds(500),
                        DiscardOnBufferOverflow = true,
                        ReadFully = true,
                    };
                    _wasapi = new WasapiOut(matched, AudioClientShareMode.Shared, true, 30);
                    _wasapi.PlaybackStopped += OnPlaybackStopped;
                    _wasapi.Init(_buffer);
                    _wasapi.Play();
                    _hasWritten = false;
                    BytesWritten = 0;
                    UnderrunCount = 0;
                    BlocksWritten = 0;
                    IsActive = true;
                    DeviceAvailable = true;
                    StatusText = $"输出到 {DeviceName}（{DeviceFormatText}）";
                    RaiseStatusChanged();
                    return true;
                }
                catch (Exception ex)
                {
                    DisposeEngineLocked();
                    IsActive = false;
                    DeviceAvailable = false;
                    StatusText = $"打开虚拟麦克风输出失败：{ex.Message}";
                    RaiseStatusChanged();
                    return false;
                }
            }
            catch (Exception ex)
            {
                DisposeEngineLocked();
                DeviceAvailable = false;
                IsActive = false;
                DeviceName = string.Empty;
                StatusText = $"枚举音频设备失败：{ex.Message}";
                RaiseStatusChanged();
                return false;
            }
        }
    }

    /// <summary>可选：把写入设备的麦克风样本（48kHz 单声道 float）送入回声消除器作为参考信号。</summary>
    public EchoCancelFilter? EchoReference { get; set; }

    /// <summary>写入手机麦克风 PCM16LE（可为单声道/双声道、任意采样率），内部转换为设备格式。</summary>
    public void WritePcm(byte[] pcm16Le, int sampleRate, int channels)
    {
        if (pcm16Le == null || pcm16Le.Length < 2 || sampleRate <= 0 || channels <= 0)
        {
            return;
        }

        lock (_sync)
        {
            if (!IsActive || _buffer == null || _deviceFormat == null)
            {
                return;
            }

            try
            {
                int targetChannels = _deviceFormat.Channels;
                int targetRate = _deviceFormat.SampleRate;

                float[] decoded = PcmConvert.DecodeToFloat(pcm16Le, PcmSampleFormat.Int16);
                if (decoded.Length == 0) return;
                float[] converted = PcmConvert.ConvertChannels(decoded, channels, targetChannels);
                float[] resampled = PcmConvert.ResampleLinear(converted, sampleRate, targetRate, targetChannels);
                byte[] deviceBytes = PcmConvert.EncodeFromFloat(resampled, _deviceSampleFormat);
                if (deviceBytes.Length == 0) return;

                // 回声消除参考：写入 CABLE Input 的正是 resampled（设备采样率/声道），取单声道平均送入 AEC
                EchoCancelFilter? echoRef = EchoReference;
                if (echoRef != null && targetRate == 48000)
                {
                    int frames = resampled.Length / targetChannels;
                    var monoRef = new float[frames];
                    if (targetChannels == 1)
                    {
                        Array.Copy(resampled, monoRef, frames);
                    }
                    else
                    {
                        for (int f = 0; f < frames; f++)
                        {
                            float sum = 0f;
                            int baseIdx = f * targetChannels;
                            for (int c = 0; c < targetChannels; c++)
                            {
                                sum += resampled[baseIdx + c];
                            }

                            monoRef[f] = sum / targetChannels;
                        }
                    }

                    echoRef.Feed(monoRef, frames);
                }

                if (_hasWritten && _buffer.BufferedBytes == 0)
                {
                    UnderrunCount++;
                }

                _buffer.AddSamples(deviceBytes, 0, deviceBytes.Length);
                // 限制积压：麦克风延迟保持在 ~60ms 内（有利于通话低延迟与回声消除对齐）
                if (_buffer.BufferedDuration.TotalMilliseconds > 60.0)
                {
                    _buffer.ClearBuffer();
                }

                _hasWritten = true;
                BytesWritten += deviceBytes.Length;
                BlocksWritten++;

                double rms = PcmConvert.ComputeRms(resampled);
                lock (_levelSync)
                {
                    double elapsed = (Stopwatch.GetTimestamp() - _lastLevelTick) / (double)Stopwatch.Frequency;
                    double decayed = _level * Math.Exp(-elapsed / 0.35);
                    _level = Math.Clamp(0.55 * decayed + 0.45 * rms, 0, 1);
                    _lastLevelTick = Stopwatch.GetTimestamp();
                }
            }
            catch
            {
                // 单块转换/写入失败不影响后续数据
            }
        }
    }

    public void Stop()
    {
        lock (_sync)
        {
            StopLocked();
        }
    }

    private void StopLocked()
    {
        bool wasActive = IsActive;
        IsActive = false;
        DisposeEngineLocked();
        if (wasActive)
        {
            StatusText = DeviceAvailable ? "已停止" : StatusText;
            RaiseStatusChanged();
        }
    }

    private void DisposeEngineLocked()
    {
        if (_wasapi != null)
        {
            try
            {
                _wasapi.PlaybackStopped -= OnPlaybackStopped;
                _wasapi.Stop();
            }
            catch
            {
                // ignore
            }

            try
            {
                _wasapi.Dispose();
            }
            catch
            {
                // ignore
            }

            _wasapi = null;
        }

        _buffer = null;
        if (_device != null)
        {
            try
            {
                _device.Dispose();
            }
            catch
            {
                // ignore
            }

            _device = null;
        }

        _deviceFormat = null;
        DeviceSampleRate = 0;
        DeviceChannels = 0;
    }

    private void OnPlaybackStopped(object? sender, StoppedEventArgs e)
    {
        if (_disposing) return;
        bool unexpected = false;
        string message = string.Empty;
        lock (_sync)
        {
            if (IsActive && _wasapi != null && ReferenceEquals(sender, _wasapi) && e.Exception != null)
            {
                unexpected = true;
                message = $"虚拟麦克风输出已停止：{e.Exception.Message}";
            }
        }

        if (unexpected)
        {
            IsActive = false;
            StatusText = message;
            RaiseStatusChanged();
        }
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
        lock (_sync)
        {
            _disposing = true;
            StopLocked();
        }
    }
}

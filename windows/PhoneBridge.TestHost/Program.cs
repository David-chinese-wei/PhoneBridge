using System.Globalization;
using System.Text;
using PhoneBridge.Audio;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Discovery;
using PhoneBridge.Core.Net;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Session;
using PhoneBridge.Core.Settings;
using PhoneBridge.Video;

namespace PhoneBridge.TestHost;

/// <summary>
/// PhoneBridge 无 UI 联调宿主：启动与 Desktop 相同的 TCP 服务端 + UDP 发现响应器 + 媒体处理管线，
/// 用于自动化验证协议与虚拟设备。参数：
///   --port 47811 --seconds 30 --pin 1234 --out-dir &lt;dir&gt;
///   --enable-vcam --enable-vmic --enable-speaker --log &lt;file&gt;
/// 运行结束打印并写出统计（视频帧数、音频块数、平均 fps/码率、通道状态、虚拟设备使用情况），
/// 并把收到的前几帧 JPEG 存盘、把收到的手机麦克风 PCM 存为 microphone.pcm。
/// </summary>
internal static class Program
{
    private sealed class Options
    {
        public int Port { get; set; } = ProtocolConstants.DefaultTcpPort;
        public int Seconds { get; set; } = 30;
        public string Pin { get; set; } = string.Empty;
        public string OutDir { get; set; } = string.Empty;
        public string LogFile { get; set; } = string.Empty;
        public bool EnableVcam { get; set; }
        public bool EnableVmic { get; set; }
        public bool EnableSpeaker { get; set; }
        public bool Help { get; set; }
    }

    private const int MaxSavedFrames = 5;
    private const int MicSampleRate = 44100;
    private const int SpeakerSampleRate = 48000;
    private const int SpeakerChannels = 2;
    private const int VideoWidth = 1280;
    private const int VideoHeight = 720;
    private const int VideoFps = 30;

    private static readonly object LogLock = new();
    private static readonly object FileLock = new();
    private static string _logFilePath = string.Empty;

    // ---- 统计数据（多线程写入） ----
    private static int _sessionsStarted;
    private static int _sessionsEnded;
    private static long _videoFrames;
    private static long _videoBytes;
    private static int _framesSaved;
    private static long _micBlocks;
    private static long _micBytes;
    private static long _speakerBlocksSent;
    private static long _speakerBytesSent;
    private static long _micLevelBits;
    private static long _firstSessionTick;
    private static long _lastSessionActivityTick;
    private static long _activeTicks; // 累计会话活跃时长（Stopwatch ticks）
    private static long _currentSessionStartTick;

    // ---- 虚拟设备 ----
    private static SoftcamVirtualCamera? _vcam;
    private static bool _vcamLibLoaded;
    private static string _vcamLibStatus = "未启用";
    private static long _vcamFramesSent;
    private static long _vcamDecodeErrors;
    private static string _vcamLastError = string.Empty;
    private static int _vcamOpenLogged;
    private static VirtualMicOutput? _vmic;
    private static SystemAudioLoopback? _loopback;
    private static readonly EchoCancelFilter _echoCanceller = new EchoCancelFilter();
    private static FileStream? _micPcmStream;
    private static Session? _currentSession;
    private static string _outDir = string.Empty;
    private static bool _enableVcam;
    private static bool _enableVmic;
    private static bool _enableSpeaker;
    private static CancellationTokenSource? _cts;

    private static async Task<int> Main(string[] args)
    {
        Console.OutputEncoding = Encoding.UTF8;
        Options options = ParseArgs(args);
        if (options.Help)
        {
            PrintUsage();
            return 0;
        }

        _enableVcam = options.EnableVcam;
        _enableVmic = options.EnableVmic;
        _enableSpeaker = options.EnableSpeaker;

        _outDir = Path.GetFullPath(string.IsNullOrEmpty(options.OutDir)
            ? Path.Combine(Environment.CurrentDirectory, "phonebridge-testhost-out")
            : options.OutDir);
        Directory.CreateDirectory(_outDir);
        _logFilePath = Path.GetFullPath(string.IsNullOrEmpty(options.LogFile)
            ? Path.Combine(_outDir, "testhost.log")
            : options.LogFile);
        string? logDir = Path.GetDirectoryName(_logFilePath);
        if (!string.IsNullOrEmpty(logDir))
        {
            Directory.CreateDirectory(logDir);
        }

        AppLog.Initialize(Path.Combine(_outDir, "logs"));
        _cts = new CancellationTokenSource();
        Console.CancelKeyPress += (_, e) =>
        {
            e.Cancel = true;
            _cts.Cancel();
        };

        Log($"PhoneBridge TestHost {ProtocolConstants.AppVersion} 启动");
        Log($"输出目录: {_outDir}");
        Log($"参数: port={options.Port}, seconds={options.Seconds}, pin={(options.Pin.Length > 0 ? "已设置" : "未设置")}, vcam={options.EnableVcam}, vmic={options.EnableVmic}, speaker={options.EnableSpeaker}");

        PhoneBridgeServer? server = null;
        DiscoveryResponder? responder = null;
        int exitCode = 0;

        try
        {
            // ---- 虚拟设备准备 ----
            if (_enableVcam)
            {
                _vcamLibLoaded = SoftcamRegistration.TryLoad(out string? loadError);
                _vcamLibStatus = _vcamLibLoaded ? "已加载（softcam.dll 可用）" : $"未加载（{loadError}）";
                _vcam = new SoftcamVirtualCamera();
                Log($"虚拟摄像头: {_vcamLibStatus}；softcam 设备名 \"Softcam\"（需先以管理员运行 softcam_installer.exe register）");
            }

            if (_enableVmic)
            {
                _vmic = new VirtualMicOutput();
                _vmic.EchoReference = _echoCanceller;
                Log("虚拟麦克风: 已创建输出对象（CABLE Input 检测在麦克风通道开启时进行）");
            }

            // ---- TCP 服务端 ----
            var serverOptions = new ServerOptions
            {
                Port = options.Port,
                Pin = options.Pin ?? string.Empty,
                ServerName = Environment.MachineName,
                ServerId = IdentityStore.GetOrCreateServerId(),
                AppVersion = ProtocolConstants.AppVersion,
                VideoConfig = new VideoConfig { Width = VideoWidth, Height = VideoHeight, Fps = VideoFps, Format = "mjpeg" },
                MicConfig = new AudioConfig { SampleRate = MicSampleRate, Channels = 1, Format = "pcm_s16le" },
                SpeakerConfig = new AudioConfig { SampleRate = SpeakerSampleRate, Channels = SpeakerChannels, Format = "pcm_s16le" },
            };
            server = new PhoneBridgeServer(serverOptions);
            server.SessionStarted += OnSessionStarted;
            server.SessionEnded += OnSessionEnded;
            await server.StartAsync();
            Log($"TCP 服务监听 0.0.0.0:{server.BoundPort}（单活动会话，PIN {(serverOptions.Pin.Length > 0 ? "已启用" : "未启用")}）");

            // ---- UDP 发现响应器 ----
            responder = new DiscoveryResponder(() => new DiscoveryAnnounce
            {
                ListenerRole = "windows",
                ServerId = serverOptions.ServerId,
                Name = serverOptions.ServerName,
                Ip = LocalNetwork.GetPrimaryAddress(),
                TcpPort = server.BoundPort,
                PinRequired = serverOptions.Pin.Length > 0,
                AppVersion = ProtocolConstants.AppVersion,
            });
            try
            {
                await responder.StartAsync();
                Log($"UDP 发现响应器监听 0.0.0.0:{responder.BoundPort}（每 2s 广播 announce，单播应答 probe）");
            }
            catch (Exception ex)
            {
                Log($"UDP 发现响应器启动失败: {ex.Message}");
            }

            // ---- 等待运行时长结束 ----
            try
            {
                await Task.Delay(TimeSpan.FromSeconds(Math.Max(1, options.Seconds)), _cts.Token);
            }
            catch (OperationCanceledException)
            {
                Log("收到中断信号，提前结束");
            }
        }
        catch (Exception ex)
        {
            Log($"运行异常: {ex.GetType().Name}: {ex.Message}");
            exitCode = 1;
        }
        finally
        {
            if (_currentSession != null && !_currentSession.IsClosed)
            {
                try
                {
                    await _currentSession.CloseAsync("testhost_shutdown", sendBye: true);
                }
                catch
                {
                    // ignore
                }
            }

            if (server != null)
            {
                try
                {
                    await server.StopAsync();
                }
                catch
                {
                    // ignore
                }
            }

            responder?.Dispose();
            CleanupVirtualDevices();

            if (server != null)
            {
                PrintSummary(server, responder, options);
            }
        }

        return exitCode;
    }

    // ------------------------------------------------------------------
    // 会话与媒体管线
    // ------------------------------------------------------------------

    private static void OnSessionStarted(Session session)
    {
        Interlocked.Increment(ref _sessionsStarted);
        _currentSession = session;
        _currentSessionStartTick = System.Diagnostics.Stopwatch.GetTimestamp();
        if (Interlocked.Read(ref _firstSessionTick) == 0)
        {
            Interlocked.Exchange(ref _firstSessionTick, _currentSessionStartTick);
        }

        Log($"会话已建立: {session.RemoteName}（{session.RemoteDeviceId}）来自 {session.RemoteEndPoint}，会话 {session.SessionShortId}");

        session.VideoFrameReceived += OnVideoFrame;
        session.MicrophoneFrameReceived += OnMicFrame;
        session.ChannelChanged += OnChannelChanged;
        session.ControlReceived += (_, c) =>
        {
            if (!string.Equals(c.Command, "set_speaker_config", StringComparison.Ordinal))
            {
                Log($"收到控制命令: {c.Command}");
            }
        };
        session.ErrorReceived += (_, err) => Log($"对端 ERROR: {err.Code} {err.Message}");
        session.RemoteStatsReceived += (_, stats) =>
        {
            // 每秒一次，只记录到 AppLog 调试级，避免刷屏
            AppLog.Debug($"[TestHost] 远端 STATS fps={stats.Fps:0.0} videoKbps={stats.VideoKbps:0.0} audioKbps={stats.AudioKbps:0.0}");
        };

        // 按开关以本地切换方式请求开启各通道（发送 STREAM_STATE）
        if (_enableVcam)
        {
            bool changed = session.SetLocalChannelState(StreamChannel.Video, true, new VideoConfig
            {
                Width = VideoWidth,
                Height = VideoHeight,
                Fps = VideoFps,
                Format = "mjpeg",
            });
            Log($"请求开启视频通道（STREAM_STATE video on {VideoWidth}x{VideoHeight}@{VideoFps}）: {(changed ? "已发送" : "未变化")}");
        }

        if (_enableVmic)
        {
            bool changed = session.SetLocalChannelState(StreamChannel.Microphone, true, audio: new AudioConfig
            {
                SampleRate = MicSampleRate,
                Channels = 1,
                Format = "pcm_s16le",
            });
            Log($"请求开启麦克风通道（STREAM_STATE microphone on {MicSampleRate}Hz/1ch）: {(changed ? "已发送" : "未变化")}");
        }

        if (_enableSpeaker)
        {
            bool changed = session.SetLocalChannelState(StreamChannel.Speaker, true, audio: new AudioConfig
            {
                SampleRate = SpeakerSampleRate,
                Channels = SpeakerChannels,
                Format = "pcm_s16le",
            });
            Log($"请求开启扬声器通道（STREAM_STATE speaker on {SpeakerSampleRate}Hz/{SpeakerChannels}ch）: {(changed ? "已发送" : "未变化")}");
        }
    }

    private static void OnSessionEnded(Session session, string reason)
    {
        Interlocked.Increment(ref _sessionsEnded);
        if (_currentSession == session)
        {
            AccumulateActiveTicks();
            _currentSession = null;
        }

        // 会话结束：所有通道回到 off，停止采集与输出
        try
        {
            _loopback?.Stop();
            _vmic?.Stop();
            _vcam?.Close();
        }
        catch (Exception ex)
        {
            Log($"会话结束清理虚拟设备异常: {ex.Message}");
        }

        Log($"会话结束: {session.RemoteName}，原因={reason}，会话 {session.SessionShortId}");
    }

    private static void OnChannelChanged(Session session, StreamChannel channel, ChannelState state, bool fromRemote)
    {
        string source = fromRemote ? "对端" : "本地";
        Log($"[{source}] 通道 {channel.ToProtocolName()} -> {(state.IsOn ? "on" : "off")} {state.DescribeConfig()}");

        if (channel == StreamChannel.Speaker)
        {
            if (state.IsOn)
            {
                if (_enableSpeaker)
                {
                    StartLoopback(session, state);
                }
            }
            else
            {
                try
                {
                    _loopback?.Stop();
                }
                catch (Exception ex)
                {
                    Log($"停止系统声音回环异常: {ex.Message}");
                }
            }
        }
        else if (channel == StreamChannel.Microphone)
        {
            if (state.IsOn)
            {
                if (_enableVmic && _vmic != null)
                {
                    bool ok = _vmic.Start(null);
                    if (ok)
                    {
                        Log($"虚拟麦克风输出已启动: {_vmic.StatusText}");
                    }
                    else
                    {
                        Log($"虚拟麦克风输出未启动: {_vmic.StatusText}（继续接收麦克风音频并统计，但不会输出）");
                    }
                }
            }
            else
            {
                _vmic?.Stop();
            }
        }
        else if (channel == StreamChannel.Video)
        {
            if (state.IsOn && _vcam != null && _vcamLibLoaded)
            {
                Log("等待手机视频帧；收到帧后将解码并送往 softcam 虚拟摄像头");
            }
        }
    }

    private static void StartLoopback(Session session, ChannelState state)
    {
        try
        {
            _loopback ??= new SystemAudioLoopback();
            _loopback.ChunkReady -= OnLoopbackChunk;
            _loopback.ChunkReady += OnLoopbackChunk;
            _loopback.EchoCanceller = _echoCanceller;
            int rate = state.Audio?.SampleRate ?? SpeakerSampleRate;
            int channels = state.Audio?.Channels ?? SpeakerChannels;
            bool started = _loopback.Start(rate, channels);
            if (started)
            {
                bool vbCapture = VirtualMicOutput.VirtualCableMatchScore(_loopback.CaptureDeviceName) >= 0;
                _echoCanceller.Reset();
                _echoCanceller.Enabled = vbCapture;
                Log($"WASAPI 回环捕获已启动: {_loopback.StatusText}（目标 {rate}Hz/{channels}ch，20ms 块）");
                if (vbCapture)
                {
                    Log("检测到默认输出为 VB-CABLE（CABLE Input）：已启用软件回声消除（NLMS），手机麦克风不会回传");
                }
            }
            else
            {
                Log($"WASAPI 回环捕获未启动: {_loopback.StatusText}");
            }
        }
        catch (Exception ex)
        {
            Log($"启动系统声音回环异常: {ex.Message}");
        }
    }

    private static void OnLoopbackChunk(AudioChunk chunk)
    {
        Session? session = _currentSession;
        if (session == null || session.IsClosed)
        {
            return;
        }

        bool sent = session.SendAudioFrame(StreamChannel.Speaker, chunk.Data, chunk.TimestampUs);
        if (sent)
        {
            Interlocked.Increment(ref _speakerBlocksSent);
            Interlocked.Add(ref _speakerBytesSent, chunk.Data.Length);
        }
    }

    private static void OnVideoFrame(Session session, Frame frame)
    {
        byte[] jpeg = frame.Payload;
        Interlocked.Increment(ref _videoFrames);
        Interlocked.Add(ref _videoBytes, jpeg.Length);
        Volatile.Write(ref _lastSessionActivityTick, System.Diagnostics.Stopwatch.GetTimestamp());

        // 保存前几帧 JPEG 作为验证产物
        int saved = Volatile.Read(ref _framesSaved);
        if (saved < MaxSavedFrames)
        {
            lock (FileLock)
            {
                if (_framesSaved < MaxSavedFrames)
                {
                    string path = Path.Combine(_outDir, $"frame-{_framesSaved:D3}.jpg");
                    try
                    {
                        File.WriteAllBytes(path, jpeg);
                        Log($"已保存视频帧 #{_framesSaved}（{jpeg.Length} 字节，timestamp={frame.Timestamp}us）-> {path}");
                    }
                    catch (Exception ex)
                    {
                        Log($"保存视频帧失败: {ex.Message}");
                    }

                    _framesSaved++;
                }
            }
        }

        if (!_enableVcam || _vcam == null || !_vcamLibLoaded)
        {
            return;
        }

        try
        {
            // 按通道实际生效的 rotation / mirror 变换后输出到虚拟摄像头
            ChannelState videoState = session.GetChannelState(StreamChannel.Video);
            int rotation = videoState.Video?.Rotation ?? 0;
            bool mirror = videoState.Video?.Mirror ?? false;
            if (!JpegFrameDecoder.TryDecodeToDisplay(jpeg, rotation, mirror, out DecodedFrame decoded, out string? decodeError))
            {
                long errors = Interlocked.Increment(ref _vcamDecodeErrors);
                if (errors == 1 || errors % 30 == 0)
                {
                    Log($"JPEG 解码失败（累计 {errors} 次）: {decodeError}");
                }

                return;
            }

            if (!_vcam.IsOpen)
            {
                bool opened = _vcam.Open(decoded.Width, decoded.Height);
                if (!opened)
                {
                    _vcamLastError = _vcam.LastError;
                    if (Interlocked.Exchange(ref _vcamOpenLogged, 1) == 0)
                    {
                        Log($"打开 softcam 虚拟摄像头失败: {_vcam.LastError}");
                    }

                    return;
                }

                if (Interlocked.Exchange(ref _vcamOpenLogged, 2) != 2)
                {
                    Log($"softcam 虚拟摄像头已开启: {_vcam.OutputDescription}，消费者连接={_vcam.IsConnected}");
                }
            }

            if (_vcam.SendFrame(decoded.Bgra32, decoded.Width, decoded.Height))
            {
                Interlocked.Increment(ref _vcamFramesSent);
            }
            else
            {
                _vcamLastError = _vcam.LastError;
            }
        }
        catch (Exception ex)
        {
            _vcamLastError = ex.Message;
            AppLog.Debug($"[TestHost] 虚拟摄像头送帧异常: {ex.Message}");
        }
    }

    private static void OnMicFrame(Session session, Frame frame)
    {
        byte[] pcm = frame.Payload;
        Interlocked.Increment(ref _micBlocks);
        Interlocked.Add(ref _micBytes, pcm.Length);
        Volatile.Write(ref _lastSessionActivityTick, System.Diagnostics.Stopwatch.GetTimestamp());

        double rms = PcmConvert.ComputeRms(pcm);
        Interlocked.Exchange(ref _micLevelBits, BitConverter.DoubleToInt64Bits(rms));

        // 保存手机麦克风 PCM16LE，供后续离线验证
        lock (FileLock)
        {
            try
            {
                _micPcmStream ??= new FileStream(Path.Combine(_outDir, "microphone.pcm"), FileMode.Create, FileAccess.Write, FileShare.Read);
                _micPcmStream.Write(pcm, 0, pcm.Length);
                _micPcmStream.Flush();
            }
            catch (Exception ex)
            {
                Log($"写入 microphone.pcm 失败: {ex.Message}");
            }
        }

        if (_enableVmic && _vmic != null && _vmic.IsActive)
        {
            int sampleRate = session.GetChannelState(StreamChannel.Microphone).Audio?.SampleRate ?? MicSampleRate;
            _vmic.WritePcm(pcm, sampleRate, 1);
        }
    }

    // ------------------------------------------------------------------
    // 统计与清理
    // ------------------------------------------------------------------

    private static void AccumulateActiveTicks()
    {
        if (_currentSessionStartTick > 0)
        {
            long now = System.Diagnostics.Stopwatch.GetTimestamp();
            long delta = Math.Max(0, now - _currentSessionStartTick);
            Interlocked.Add(ref _activeTicks, delta);
            _currentSessionStartTick = 0;
        }
    }

    private static double GetEffectiveActiveSeconds()
    {
        long ticks = Interlocked.Read(ref _activeTicks);
        if (_currentSession != null && _currentSessionStartTick > 0)
        {
            ticks += Math.Max(0, System.Diagnostics.Stopwatch.GetTimestamp() - _currentSessionStartTick);
        }

        return ticks / (double)System.Diagnostics.Stopwatch.Frequency;
    }

    private static void PrintSummary(PhoneBridgeServer server, DiscoveryResponder? responder, Options options)
    {
        double activeSeconds = GetEffectiveActiveSeconds();
        double elapsedDenominator = activeSeconds > 0.05 ? activeSeconds : Math.Max(0.05, options.Seconds);
        long videoFrames = Interlocked.Read(ref _videoFrames);
        long videoBytes = Interlocked.Read(ref _videoBytes);
        double avgFps = activeSeconds > 0.05 ? videoFrames / activeSeconds : 0;
        double avgVideoKbps = activeSeconds > 0.05 ? videoBytes * 8.0 / 1000.0 / activeSeconds : 0;
        long micBlocks = Interlocked.Read(ref _micBlocks);
        long micBytes = Interlocked.Read(ref _micBytes);
        double micKbps = activeSeconds > 0.05 ? micBytes * 8.0 / 1000.0 / activeSeconds : 0;
        long spkBlocks = Interlocked.Read(ref _speakerBlocksSent);
        long spkBytes = Interlocked.Read(ref _speakerBytesSent);
        double spkKbps = activeSeconds > 0.05 ? spkBytes * 8.0 / 1000.0 / activeSeconds : 0;
        Session? session = _currentSession;

        string videoState = session != null && !session.IsClosed ? FormatChannel(session.GetChannelState(StreamChannel.Video)) : "无会话";
        string micState = session != null && !session.IsClosed ? FormatChannel(session.GetChannelState(StreamChannel.Microphone)) : "无会话";
        string speakerState = session != null && !session.IsClosed ? FormatChannel(session.GetChannelState(StreamChannel.Speaker)) : "无会话";

        var sb = new StringBuilder();
        sb.AppendLine("===== PhoneBridge TestHost 统计 =====");
        sb.AppendLine($"运行时长: {options.Seconds}s（会话活跃时长 {activeSeconds:0.00}s）");
        sb.AppendLine($"TCP 端口: {server.BoundPort}（运行中={server.IsRunning}）   UDP 端口: {(responder != null ? responder.BoundPort.ToString() : "未启动")}");
        sb.AppendLine($"接受连接次数: {server.TotalConnections}  握手成功会话: {Volatile.Read(ref _sessionsStarted)}  会话结束: {Volatile.Read(ref _sessionsEnded)}");
        sb.AppendLine($"收到视频帧数: {videoFrames}，视频字节: {videoBytes}，平均 FPS: {avgFps:0.00}，平均视频码率: {avgVideoKbps:0.0} kbps");
        double micLevel = BitConverter.Int64BitsToDouble(Interlocked.Read(ref _micLevelBits));
        sb.AppendLine($"收到麦克风音频块数: {micBlocks}（{micBlocks * 20} ms），字节: {micBytes}，平均码率: {micKbps:0.0} kbps，当前电平 RMS: {micLevel:0.000}");
        sb.AppendLine($"发送扬声器音频块数: {spkBlocks}（{spkBlocks * 20} ms），字节: {spkBytes}，平均码率: {spkKbps:0.0} kbps");
        sb.AppendLine($"已保存 JPEG 帧数: {Volatile.Read(ref _framesSaved)}（{Path.Combine(_outDir, "frame-*.jpg")}）");
        sb.AppendLine($"麦克风 PCM 文件: {Path.Combine(_outDir, "microphone.pcm")}（{micBytes} 字节）");
        sb.AppendLine($"通道状态: video={videoState} | microphone={micState} | speaker={speakerState}");
        if (session != null && !session.IsClosed)
        {
            SessionMetrics metrics = session.GetMetrics();
            sb.AppendLine($"会话指标: RTT={metrics.RttMs:0.0}ms droppedVideo={metrics.DroppedVideo} droppedAudio={metrics.DroppedAudio} mediaQueueMs={metrics.MediaQueueMs:0.0}");
            StatsMessage? remote = metrics.RemoteStats;
            if (remote != null)
            {
                sb.AppendLine($"远端 STATS: fps={remote.Fps:0.0} videoKbps={remote.VideoKbps:0.0} audioKbps={remote.AudioKbps:0.0} droppedVideo={remote.DroppedVideo} droppedAudio={remote.DroppedAudio} rttMs={remote.RttMs:0.0} mediaQueueMs={remote.MediaQueueMs:0.0}");
            }
        }

        sb.AppendLine("----- 虚拟设备使用情况 -----");
        if (_enableVcam && _vcam != null)
        {
            bool open = _vcam.IsOpen;
            bool connected = open && _vcam.IsConnected;
            sb.AppendLine($"虚拟摄像头: softcam.dll={_vcamLibStatus}；开启={open}；输出状态={_vcam.OutputDescription}；送帧={Interlocked.Read(ref _vcamFramesSent)}；解码失败={Interlocked.Read(ref _vcamDecodeErrors)}；消费者连接={connected}；错误={(string.IsNullOrEmpty(_vcamLastError) ? _vcam.LastError : _vcamLastError)}");
        }
        else
        {
            sb.AppendLine("虚拟摄像头: 未启用（--enable-vcam 未指定）");
        }

        if (_enableVmic && _vmic != null)
        {
            sb.AppendLine($"虚拟麦克风: 设备=\"{_vmic.DeviceName}\"；设备可用={_vmic.DeviceAvailable}；活动={_vmic.IsActive}；写入字节={_vmic.BytesWritten}；块数={_vmic.BlocksWritten}；欠载={_vmic.UnderrunCount}；状态={_vmic.StatusText}");
        }
        else
        {
            sb.AppendLine("虚拟麦克风: 未启用（--enable-vmic 未指定）");
        }

        if (_loopback != null)
        {
            sb.AppendLine($"系统声音回环: 活动={_loopback.IsActive}；源格式={_loopback.SourceFormatText}；目标={_loopback.TargetSampleRate}Hz/{_loopback.TargetChannels}ch；块数={_loopback.ChunksEmitted}；状态={_loopback.StatusText}；错误={_loopback.LastError}");
        }
        else
        {
            sb.AppendLine($"系统声音回环: {(_enableSpeaker ? "未启动（扬声器通道未开启或启动失败）" : "未启用（--enable-speaker 未指定）")}");
        }

        string summary = sb.ToString();
        Console.WriteLine();
        Console.WriteLine(summary);
        Log(summary);
        try
        {
            File.WriteAllText(Path.Combine(_outDir, "summary.txt"), summary, new UTF8Encoding(false));
        }
        catch (Exception ex)
        {
            Console.WriteLine($"写入 summary.txt 失败: {ex.Message}");
        }
    }

    private static string FormatChannel(ChannelState state)
    {
        return state.IsOn ? $"on({state.DescribeConfig()})" : "off";
    }

    private static void CleanupVirtualDevices()
    {
        try
        {
            if (_loopback != null)
            {
                _loopback.ChunkReady -= OnLoopbackChunk;
                _loopback.Dispose();
            }
        }
        catch
        {
            // ignore
        }

        try
        {
            _vmic?.Dispose();
        }
        catch
        {
            // ignore
        }

        try
        {
            _vcam?.Dispose();
        }
        catch
        {
            // ignore
        }

        lock (FileLock)
        {
            try
            {
                _micPcmStream?.Flush();
                _micPcmStream?.Dispose();
                _micPcmStream = null;
            }
            catch
            {
                // ignore
            }
        }
    }

    // ------------------------------------------------------------------
    // 参数解析与日志
    // ------------------------------------------------------------------

    private static Options ParseArgs(string[] args)
    {
        var opt = new Options();
        for (int i = 0; i < args.Length; i++)
        {
            string arg = args[i];
            string? NextValue()
            {
                if (i + 1 < args.Length)
                {
                    return args[++i];
                }

                return null;
            }

            switch (arg.ToLowerInvariant())
            {
                case "--port":
                    if (int.TryParse(NextValue(), out int port) && port >= 0 && port <= 65535) opt.Port = port;
                    break;
                case "--seconds":
                    if (int.TryParse(NextValue(), out int seconds)) opt.Seconds = Math.Clamp(seconds, 1, 3600);
                    break;
                case "--pin":
                    opt.Pin = NextValue() ?? string.Empty;
                    break;
                case "--out-dir":
                    opt.OutDir = NextValue() ?? string.Empty;
                    break;
                case "--log":
                    opt.LogFile = NextValue() ?? string.Empty;
                    break;
                case "--enable-vcam":
                    opt.EnableVcam = true;
                    break;
                case "--enable-vmic":
                    opt.EnableVmic = true;
                    break;
                case "--enable-speaker":
                    opt.EnableSpeaker = true;
                    break;
                case "--help":
                case "-h":
                case "/?":
                    opt.Help = true;
                    break;
                default:
                    Console.WriteLine($"忽略未知参数: {arg}");
                    break;
            }
        }

        return opt;
    }

    private static void PrintUsage()
    {
        Console.WriteLine("PhoneBridge.TestHost —— 无 UI 联调宿主");
        Console.WriteLine("用法: PhoneBridge.TestHost.exe [--port 47811] [--seconds 30] [--pin 1234] [--out-dir <dir>]");
        Console.WriteLine("                              [--enable-vcam] [--enable-vmic] [--enable-speaker] [--log <file>]");
        Console.WriteLine("  --port             TCP 监听端口（默认 47811；UDP 发现固定 47810）");
        Console.WriteLine("  --seconds          运行秒数（默认 30）");
        Console.WriteLine("  --pin              连接 PIN（默认未设置）");
        Console.WriteLine("  --out-dir          输出目录（JPEG 帧、microphone.pcm、summary.txt、日志）");
        Console.WriteLine("  --enable-vcam      请求开启视频通道，并把解码后的帧送往 softcam 虚拟摄像头");
        Console.WriteLine("  --enable-vmic      请求开启麦克风通道，并把收到的 PCM 写入 VB-CABLE CABLE Input");
        Console.WriteLine("  --enable-speaker   请求开启扬声器通道，WASAPI Loopback 捕获系统声音回传手机");
        Console.WriteLine("  --log              日志文件路径（默认 <out-dir>/testhost.log）");
    }

    private static void Log(string message)
    {
        string line = $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} {message}";
        Console.WriteLine(line);
        lock (LogLock)
        {
            try
            {
                if (!string.IsNullOrEmpty(_logFilePath))
                {
                    File.AppendAllText(_logFilePath, line + Environment.NewLine, new UTF8Encoding(false));
                }
            }
            catch
            {
                // 日志失败不影响主流程
            }
        }

        try
        {
            AppLog.Info(message);
        }
        catch
        {
            // ignore
        }
    }
}

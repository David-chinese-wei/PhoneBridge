using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;
using NAudio.Wave;
using NAudio.Wasapi.CoreAudioApi.Interfaces;

namespace PhoneBridge.Audio;

/// <summary>
/// Windows 11（build 20348+）进程回环捕获：
/// 通过 ActivateAudioInterfaceAsync("VAD\Process_Loopback") 捕获除本进程树以外的所有系统音频。
/// PhoneBridge 自己把手机麦克风写入 CABLE Input，但本类会把本进程及其子进程排除，
/// 因此回传链只包含电脑上其它应用的声音，不会把手机麦克风再播放回手机。
/// </summary>
public sealed class ProcessLoopbackCapture : IWaveIn
{
    private const string VirtualAudioDeviceProcessLoopback = "VAD\\Process_Loopback";
    private static readonly Guid IidAudioClient = new("1cb9ad4c-dbfa-4c32-b178-c2f568a703b2");
    private const int ProcessLoopbackModeExcludeTargetProcessTree = 1;

    private readonly object _sync = new();
    private AudioClient? _client;
    private AudioCaptureClient? _captureClient;
    private EventWaitHandle? _event;
    private Thread? _thread;
    private volatile bool _running;

    /// <summary>Windows 11 build 20348+ 才支持进程回环。</summary>
    public static bool IsSupported => Environment.OSVersion.Version.Build >= 20348;

    public WaveFormat WaveFormat { get; set; } = new WaveFormat(44100, 16, 2);

    public event EventHandler<WaveInEventArgs>? DataAvailable;
    public event EventHandler<StoppedEventArgs>? RecordingStopped;

    /// <summary>启动排除本进程树（含 PhoneBridge 自己）的系统声音捕获。</summary>
    public void StartRecording()
    {
        lock (_sync)
        {
            if (_client != null) throw new InvalidOperationException("进程回环捕获已在运行");

            AudioClient client = CreateClient(WaveFormat);
            try
            {
                // 与微软 ApplicationLoopback 示例一致：事件驱动 + 回环 + 自动格式转换
                client.Initialize(
                    AudioClientShareMode.Shared,
                    AudioClientStreamFlags.EventCallback | AudioClientStreamFlags.Loopback
                        | AudioClientStreamFlags.AutoConvertPcm | AudioClientStreamFlags.SrcDefaultQuality,
                    1_000_000, // 100ms
                    0,
                    WaveFormat,
                    Guid.Empty);
                _event = new EventWaitHandle(false, EventResetMode.AutoReset);
                client.SetEventHandle(_event.SafeWaitHandle.DangerousGetHandle());
                _captureClient = client.AudioCaptureClient;
                _client = client;
                _running = true;
                client.Start();
                _thread = new Thread(CaptureThread)
                {
                    Name = "phonebridge-process-loopback",
                    IsBackground = true,
                };
                _thread.Start();
            }
            catch
            {
                try { client.Stop(); } catch { }
                try { client.Dispose(); } catch { }
                _client = null;
                _captureClient = null;
                _event?.Dispose();
                _event = null;
                throw;
            }
        }
    }

    private static AudioClient CreateClient(WaveFormat format)
    {
        IAudioClient? audioClient = ActivateProcessLoopback();
        if (audioClient == null)
        {
            throw new InvalidOperationException("系统未返回进程回环音频客户端");
        }

        return new AudioClient(audioClient);
    }

    private static IAudioClient? ActivateProcessLoopback()
    {
        IAudioClient? result = null;
        Exception? error = null;

        // ActivateAudioInterfaceAsync 的完成回调要求调用线程位于 MTA；
        // 这里固定开一条 MTA 线程，捕获线程本身则是普通后台线程。
        Thread activator = new(() =>
        {
            try
            {
                result = ActivateOnCurrentThread();
            }
            catch (Exception ex)
            {
                error = ex;
            }
        })
        {
            Name = "phonebridge-loopback-activate",
            IsBackground = true,
        };
        activator.SetApartmentState(ApartmentState.MTA);
        activator.Start();
        if (!activator.Join(8000))
        {
            throw new TimeoutException("激活进程回环音频设备超时");
        }
        if (error != null)
        {
            System.Runtime.ExceptionServices.ExceptionDispatchInfo.Capture(error).Throw();
        }
        return result;
    }

    private static IAudioClient ActivateOnCurrentThread()
    {
        ActivationParams activation = new()
        {
            ActivationType = 1, // AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK
            TargetProcessId = (uint)Environment.ProcessId,
            ProcessLoopbackMode = ProcessLoopbackModeExcludeTargetProcessTree,
        };
        IntPtr pActivation = Marshal.AllocHGlobal(Marshal.SizeOf<ActivationParams>());
        IntPtr pVariant = Marshal.AllocHGlobal(Marshal.SizeOf<PropVariantBlob>());
        IActivateAudioInterfaceAsyncOperation? operation = null;
        try
        {
            Marshal.StructureToPtr(activation, pActivation, false);
            PropVariantBlob variant = new()
            {
                vt = 65, // VT_BLOB
                blobSize = (uint)Marshal.SizeOf<ActivationParams>(),
                blobData = pActivation,
            };
            Marshal.StructureToPtr(variant, pVariant, false);

            ActivationHandler handler = new();
            Guid iid = IidAudioClient;
            int hr = ActivateAudioInterfaceAsync(
                VirtualAudioDeviceProcessLoopback,
                ref iid,
                pVariant,
                handler,
                out operation);
            if (hr < 0) Marshal.ThrowExceptionForHR(hr);
            return handler.Wait(8000);
        }
        finally
        {
            if (operation != null)
            {
                try { Marshal.ReleaseComObject(operation); } catch { }
            }
            Marshal.FreeHGlobal(pVariant);
            Marshal.FreeHGlobal(pActivation);
        }
    }

    private void CaptureThread()
    {
        Exception? error = null;
        AudioClient? client = _client;
        AudioCaptureClient? capture = _captureClient;
        EventWaitHandle? wait = _event;
        byte[] buffer = new byte[64 * 1024];
        try
        {
            while (_running && client != null && capture != null && wait != null)
            {
                if (!wait.WaitOne(200))
                {
                    continue;
                }

                int packet = capture.GetNextPacketSize();
                while (_running && packet > 0)
                {
                    IntPtr ptr = capture.GetBuffer(out int frames, out AudioClientBufferFlags flags);
                    int bytes = frames * WaveFormat.BlockAlign;
                    if (bytes > 0)
                    {
                        if (bytes > buffer.Length)
                        {
                            buffer = new byte[bytes];
                        }
                        if ((flags & AudioClientBufferFlags.Silent) != 0)
                        {
                            Array.Clear(buffer, 0, bytes);
                        }
                        else
                        {
                            Marshal.Copy(ptr, buffer, 0, bytes);
                        }
                        DataAvailable?.Invoke(this, new WaveInEventArgs(buffer, bytes));
                    }
                    capture.ReleaseBuffer(frames);
                    packet = capture.GetNextPacketSize();
                }
            }
        }
        catch (Exception ex)
        {
            error = ex;
        }
        finally
        {
            try { client?.Stop(); } catch { }
            _running = false;
            RecordingStopped?.Invoke(this, new StoppedEventArgs(error));
        }
    }

    public void StopRecording()
    {
        AudioClient? client;
        EventWaitHandle? wait;
        Thread? thread;
        lock (_sync)
        {
            _running = false;
            client = _client;
            wait = _event;
            thread = _thread;
        }
        try { client?.Stop(); } catch { }
        try { wait?.Set(); } catch { }
        if (thread != null && thread != Thread.CurrentThread)
        {
            try { thread.Join(1500); } catch { }
        }
    }

    public void Dispose()
    {
        AudioClient? client;
        EventWaitHandle? wait;
        lock (_sync)
        {
            StopRecording();
            client = _client;
            _client = null;
            _captureClient = null;
            wait = _event;
            _event = null;
            _thread = null;
        }
        try { client?.Dispose(); } catch { }
        try { wait?.Dispose(); } catch { }
    }

    // ------------------------------------------------------------------
    // COM activation
    // ------------------------------------------------------------------

    [StructLayout(LayoutKind.Sequential)]
    private struct ActivationParams
    {
        public int ActivationType;
        public uint TargetProcessId;
        public int ProcessLoopbackMode;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PropVariantBlob
    {
        public ushort vt;
        public ushort reserved1;
        public ushort reserved2;
        public ushort reserved3;
        public uint blobSize;
        public IntPtr blobData;
    }

    [ComImport]
    [Guid("94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90")]
    [InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAgileObjectMarker
    {
    }

    [ComVisible(true)]
    [ClassInterface(ClassInterfaceType.None)]
    private sealed class ActivationHandler : IActivateAudioInterfaceCompletionHandler, IAgileObjectMarker
    {
        private readonly ManualResetEventSlim _done = new(false);
        private IAudioClient? _client;
        private Exception? _error;

        public void ActivateCompleted(IActivateAudioInterfaceAsyncOperation activateOperation)
        {
            try
            {
                activateOperation.GetActivateResult(out int hr, out object unknown);
                if (hr < 0) Marshal.ThrowExceptionForHR(hr);
                _client = (IAudioClient)unknown;
            }
            catch (Exception ex)
            {
                _error = ex;
            }
            finally
            {
                _done.Set();
            }
        }

        public IAudioClient Wait(int timeoutMs)
        {
            if (!_done.Wait(timeoutMs))
            {
                throw new TimeoutException("等待进程回环激活回调超时");
            }
            if (_error != null)
            {
                System.Runtime.ExceptionServices.ExceptionDispatchInfo.Capture(_error).Throw();
            }
            return _client ?? throw new InvalidOperationException("进程回环激活结果为空");
        }
    }

    [DllImport("Mmdevapi.dll", ExactSpelling = true, CharSet = CharSet.Unicode)]
    private static extern int ActivateAudioInterfaceAsync(
        [MarshalAs(UnmanagedType.LPWStr)] string deviceInterfacePath,
        ref Guid riid,
        IntPtr activationParams,
        IActivateAudioInterfaceCompletionHandler completionHandler,
        out IActivateAudioInterfaceAsyncOperation activationOperation);
}

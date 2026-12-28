using NAudio.Wave;

namespace PhoneBridge.Audio;

/// <summary>
/// 带启动预缓冲与欠载重缓冲迟滞的 IWaveProvider（参考 scrcpy/AudioRelay 抖动缓冲思路）：
/// - 未就绪（!_primed）时只输出静音，直到缓冲攒够 TargetPrebufferMs 才一次性切入真实声音；
/// - 播放中一旦队列被读空（欠载），立即回到重缓冲状态，攒够预缓冲再恢复，杜绝“边下边播”造成的密集咔咔断音；
/// - 超过 MaxBufferMs 只丢最旧多余部分，缓慢时钟漂移不会造成延迟无限增大。
/// </summary>
public sealed class WatermarkWaveProvider : IWaveProvider
{
    private readonly object _lock = new();
    private readonly Queue<byte[]> _chunks = new();
    private long _bufferedBytes;
    private int _headOffset;
    private bool _primed;
    private long _underrunEvents;
    private long _overflowDrops;

    public WatermarkWaveProvider(WaveFormat format, double prebufferMs = 60, double maxBufferMs = 260)
    {
        WaveFormat = format;
        TargetPrebufferMs = prebufferMs;
        MaxBufferMs = maxBufferMs;
    }

    public WaveFormat WaveFormat { get; }
    public double TargetPrebufferMs { get; set; }
    public double MaxBufferMs { get; }
    public long UnderrunEvents => Interlocked.Read(ref _underrunEvents);
    public long OverflowDrops => Interlocked.Read(ref _overflowDrops);

    private double BytesToMs(long bytes) => bytes * 1000.0 / (WaveFormat.AverageBytesPerSecond <= 0 ? 96000 : WaveFormat.AverageBytesPerSecond);

    public long BufferedBytes { get { lock (_lock) return _bufferedBytes; } }
    public TimeSpan BufferedDuration => TimeSpan.FromMilliseconds(BytesToMs(BufferedBytes));
    public bool IsPrimed { get { lock (_lock) return _primed; } }

    public void AddSamples(byte[] buffer, int offset, int count)
    {
        if (buffer == null || count <= 0 || offset < 0 || offset + count > buffer.Length) return;
        var copy = new byte[count];
        Buffer.BlockCopy(buffer, offset, copy, 0, count);
        lock (_lock)
        {
            _chunks.Enqueue(copy);
            _bufferedBytes += count;

            long maxBytes = (long)(MaxBufferMs * WaveFormat.AverageBytesPerSecond / 1000.0);
            long keepBytes = (long)(TargetPrebufferMs * WaveFormat.AverageBytesPerSecond / 1000.0);
            if (_bufferedBytes > maxBytes)
            {
                long excess = _bufferedBytes - keepBytes;
                long before = _bufferedBytes;
                DropOldestLocked(excess);
                Interlocked.Add(ref _overflowDrops, before - _bufferedBytes);
            }

            if (!_primed && BytesToMs(_bufferedBytes) >= TargetPrebufferMs)
            {
                _primed = true;
            }
        }
    }

    private void DropOldestLocked(long bytesToDrop)
    {
        while (bytesToDrop > 0 && _chunks.Count > 0)
        {
            byte[] head = _chunks.Peek();
            int remaining = head.Length - _headOffset;
            if (remaining <= bytesToDrop)
            {
                _chunks.Dequeue();
                _headOffset = 0;
                _bufferedBytes -= remaining;
                bytesToDrop -= remaining;
            }
            else
            {
                _headOffset += (int)bytesToDrop;
                _bufferedBytes -= bytesToDrop;
                bytesToDrop = 0;
            }
        }
    }

    public int Read(byte[] buffer, int offset, int count)
    {
        lock (_lock)
        {
            Array.Clear(buffer, offset, count);
            int copied = 0;
            if (_primed)
            {
                while (copied < count && _chunks.Count > 0)
                {
                    byte[] head = _chunks.Peek();
                    int avail = head.Length - _headOffset;
                    int take = Math.Min(avail, count - copied);
                    Buffer.BlockCopy(head, _headOffset, buffer, offset + copied, take);
                    _headOffset += take;
                    copied += take;
                    _bufferedBytes -= take;
                    if (_headOffset >= head.Length)
                    {
                        _chunks.Dequeue();
                        _headOffset = 0;
                    }
                }
                if (copied < count)
                {
                    // 欠载：立即回到预缓冲状态，绝不紧贴网络到达节奏边到边播
                    _primed = false;
                    Interlocked.Increment(ref _underrunEvents);
                    _bufferedBytes = 0;
                    _chunks.Clear();
                    _headOffset = 0;
                }
            }
            else if (BytesToMs(_bufferedBytes) >= TargetPrebufferMs)
            {
                _primed = true;
            }

            return count;
        }
    }
}

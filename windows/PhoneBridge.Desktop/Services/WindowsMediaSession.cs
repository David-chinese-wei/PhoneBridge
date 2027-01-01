using System.IO;
using System.Security.Cryptography;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Windows.Media.Control;
using Windows.Storage.Streams;

namespace PhoneBridge.Desktop.Services;

/// <summary>
/// Windows 系统媒体会话（GSMTC / SMTC）：读取当前正在播放的媒体信息（曲名、艺术家、进度、时长、播放状态），
/// 并支持拖动进度（media_seek）。没有媒体会话时返回 HasSession=false（前端如实显示“电脑未在播放/无曲目信息”）。
/// </summary>
public sealed class WindowsMediaSession
{
    public sealed class MediaSessionInfo
    {
        public bool HasSession { get; init; }
        public string Title { get; init; } = string.Empty;
        public string Artist { get; init; } = string.Empty;
        public long PositionMs { get; init; }
        public long DurationMs { get; init; }
        public bool IsPlaying { get; init; }
        /// <summary>当前曲目专辑封面（缩小后的 JPEG，约 320px）；无封面为 null。仅曲目变化时重新读取。</summary>
        public byte[]? Artwork { get; init; }
        /// <summary>封面内容哈希（无封面为 none），手机端据此判断是否需要重新解码。</summary>
        public string ArtworkHash { get; init; } = "none";
    }

    private readonly object _sync = new();
    private GlobalSystemMediaTransportControlsSessionManager? _manager;
    private DateTime _managerTime;
    private string _artworkKey = string.Empty;
    private byte[]? _artworkCache;
    private string _artworkHash = "none";
    private long _artworkAttemptTick;

    private GlobalSystemMediaTransportControlsSessionManager? GetManagerLocked()
    {
        if (_manager != null && (DateTime.UtcNow - _managerTime).TotalSeconds < 15)
        {
            return _manager;
        }

        try
        {
            _manager = GlobalSystemMediaTransportControlsSessionManager.RequestAsync().AsTask().GetAwaiter().GetResult();
            _managerTime = DateTime.UtcNow;
        }
        catch
        {
            _manager = null;
        }

        return _manager;
    }

    public MediaSessionInfo Query()
    {
        lock (_sync)
        {
            try
            {
                GlobalSystemMediaTransportControlsSessionManager? mgr = GetManagerLocked();
                GlobalSystemMediaTransportControlsSession? session = mgr?.GetCurrentSession();
                if (session == null)
                {
                    return new MediaSessionInfo();
                }

                GlobalSystemMediaTransportControlsSessionMediaProperties? props =
                    session.TryGetMediaPropertiesAsync().AsTask().GetAwaiter().GetResult();
                GlobalSystemMediaTransportControlsSessionTimelineProperties tl = session.GetTimelineProperties();
                GlobalSystemMediaTransportControlsSessionPlaybackInfo? info = session.GetPlaybackInfo();

                long durationMs = 0;
                try
                {
                    durationMs = Math.Max(0, (long)(tl.EndTime - tl.StartTime).TotalMilliseconds);
                }
                catch
                {
                    // ignore
                }

                long posMs = 0;
                try
                {
                    posMs = Math.Max(0, (long)(tl.Position - tl.StartTime).TotalMilliseconds);
                }
                catch
                {
                    // ignore
                }

                string title = props?.Title ?? string.Empty;
                string artist = props?.Artist ?? string.Empty;
                string album = props?.AlbumTitle ?? string.Empty;
                string artworkKey = title + "\u001f" + artist + "\u001f" + album;
                long nowTick = Environment.TickCount64;
                if (!string.Equals(artworkKey, _artworkKey, StringComparison.Ordinal)
                    || (_artworkCache == null && nowTick - _artworkAttemptTick > 3000))
                {
                    _artworkKey = artworkKey;
                    _artworkAttemptTick = nowTick;
                    _artworkCache = TryReadArtwork(props?.Thumbnail);
                    _artworkHash = _artworkCache != null && _artworkCache.Length > 0
                        ? Convert.ToHexString(SHA256.HashData(_artworkCache).AsSpan(0, 8)).ToLowerInvariant()
                        : "none";
                }

                return new MediaSessionInfo
                {
                    HasSession = true,
                    Title = title,
                    Artist = artist,
                    PositionMs = posMs,
                    DurationMs = durationMs,
                    IsPlaying = info?.PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing,
                    Artwork = _artworkCache,
                    ArtworkHash = _artworkHash,
                };
            }
            catch
            {
                return new MediaSessionInfo();
            }
        }
    }

    /// <summary>从系统媒体会话的 Thumbnail 读取专辑封面，并压成最长边 320px 的 JPEG。</summary>
    private static byte[]? TryReadArtwork(IRandomAccessStreamReference? thumbnail)
    {
        if (thumbnail == null) return null;
        try
        {
            using IRandomAccessStreamWithContentType stream =
                thumbnail.OpenReadAsync().AsTask().GetAwaiter().GetResult();
            if (stream.Size == 0 || stream.Size > 16 * 1024 * 1024)
            {
                return null;
            }

            int length = (int)stream.Size;
            byte[] raw = new byte[length];
            using (DataReader reader = new DataReader(stream.GetInputStreamAt(0)))
            {
                uint loaded = reader.LoadAsync((uint)length).AsTask().GetAwaiter().GetResult();
                if (loaded == 0)
                {
                    return null;
                }

                reader.ReadBytes(raw);
            }

            return ResizeJpeg(raw, 320);
        }
        catch
        {
            return null;
        }
    }

    /// <summary>只缩小不放大，保持比例；输出 JPEG 供 base64 传输（比原图小得多）。</summary>
    private static byte[]? ResizeJpeg(byte[] source, int maxSide)
    {
        try
        {
            using MemoryStream input = new(source, writable: false);
            BitmapDecoder decoder = BitmapDecoder.Create(
                input, BitmapCreateOptions.IgnoreColorProfile, BitmapCacheOption.OnLoad);
            if (decoder.Frames.Count == 0) return null;
            BitmapFrame frame = decoder.Frames[0];
            BitmapSource sourceBitmap = frame;
            double scale = Math.Min(1.0, maxSide / (double)Math.Max(frame.PixelWidth, frame.PixelHeight));
            if (scale < 0.999)
            {
                TransformedBitmap resized = new(frame, new ScaleTransform(scale, scale));
                resized.Freeze();
                sourceBitmap = resized;
            }

            JpegBitmapEncoder encoder = new() { QualityLevel = 82 };
            encoder.Frames.Add(BitmapFrame.Create(sourceBitmap));
            using MemoryStream output = new();
            encoder.Save(output);
            return output.ToArray();
        }
        catch
        {
            return null;
        }
    }

    /// <summary>拖动进度：请求当前媒体会话跳转到 positionMs（需要会话支持 Seek，否则返回 false）。</summary>
    public bool Seek(long positionMs)
    {
        if (positionMs < 0)
        {
            positionMs = 0;
        }

        lock (_sync)
        {
            try
            {
                GlobalSystemMediaTransportControlsSession? session = GetManagerLocked()?.GetCurrentSession();
                if (session == null)
                {
                    return false;
                }

                long ticks = positionMs * TimeSpan.TicksPerMillisecond;
                return session.TryChangePlaybackPositionAsync(ticks).AsTask().GetAwaiter().GetResult();
            }
            catch
            {
                return false;
            }
        }
    }
}

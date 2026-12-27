using System.Runtime.InteropServices;
using Windows.Media.Control;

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
    }

    private readonly object _sync = new();
    private GlobalSystemMediaTransportControlsSessionManager? _manager;
    private DateTime _managerTime;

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

                return new MediaSessionInfo
                {
                    HasSession = true,
                    Title = props?.Title ?? string.Empty,
                    Artist = props?.Artist ?? string.Empty,
                    PositionMs = posMs,
                    DurationMs = durationMs,
                    IsPlaying = info?.PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing,
                };
            }
            catch
            {
                return new MediaSessionInfo();
            }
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

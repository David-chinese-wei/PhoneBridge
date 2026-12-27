using System.Text;

namespace PhoneBridge.Core.Diagnostics;

public enum LogLevel
{
    Debug = 0,
    Info = 1,
    Warn = 2,
    Error = 3,
}

public sealed class LogEntry
{
    public DateTime Timestamp { get; init; }
    public LogLevel Level { get; init; }
    public string Message { get; init; } = string.Empty;

    public string LevelTag => Level switch
    {
        LogLevel.Debug => "DEBUG",
        LogLevel.Info => "INFO",
        LogLevel.Warn => "WARN",
        LogLevel.Error => "ERROR",
        _ => "INFO",
    };

    public string Format() => $"{Timestamp:yyyy-MM-dd HH:mm:ss.fff} [{LevelTag}] {Message}";
}

/// <summary>
/// 应用日志：内存环形缓冲（最近 1000 条）+ 文件 %APPDATA%\PhoneBridge\logs\phonebridge-yyyyMMdd.log。
/// 线程安全；写文件失败不影响业务。
/// </summary>
public static class AppLog
{
    private const int RingCapacity = 1000;
    private static readonly object Sync = new();
    private static readonly Queue<LogEntry> Ring = new();
    private static StreamWriter? _writer;
    private static DateTime _writerDate;
    private static string? _logDir;

    public static event Action<LogEntry>? EntryAdded;

    public static void Initialize(string? logDirectory = null)
    {
        lock (Sync)
        {
            _logDir = logDirectory ?? AppPaths.LogsDirectory;
            try
            {
                Directory.CreateDirectory(_logDir);
            }
            catch
            {
                // 目录不可用时仅写内存环形缓冲
            }
        }
    }

    public static string? LogDirectory
    {
        get
        {
            lock (Sync)
            {
                if (_logDir == null)
                {
                    _logDir = AppPaths.LogsDirectory;
                }

                return _logDir;
            }
        }
    }

    public static string CurrentLogFilePath
    {
        get
        {
            string dir = LogDirectory!;
            return Path.Combine(dir, $"phonebridge-{DateTime.Now:yyyyMMdd}.log");
        }
    }

    public static void Debug(string message) => Write(LogLevel.Debug, message);

    public static void Info(string message) => Write(LogLevel.Info, message);

    public static void Warn(string message) => Write(LogLevel.Warn, message);

    public static void Error(string message) => Write(LogLevel.Error, message);

    public static void Error(string message, Exception ex) => Write(LogLevel.Error, $"{message}: {ex.GetType().Name}: {ex.Message}");

    public static void Write(LogLevel level, string message)
    {
        var entry = new LogEntry
        {
            Timestamp = DateTime.Now,
            Level = level,
            Message = message ?? string.Empty,
        };

        lock (Sync)
        {
            Ring.Enqueue(entry);
            while (Ring.Count > RingCapacity)
            {
                Ring.Dequeue();
            }

            AppendToFile(entry);
        }

        try
        {
            EntryAdded?.Invoke(entry);
        }
        catch
        {
            // 订阅方异常不影响日志
        }
    }

    public static IReadOnlyList<LogEntry> GetEntries()
    {
        lock (Sync)
        {
            return Ring.ToArray();
        }
    }

    /// <summary>清空内存环形缓冲（文件日志保留）。</summary>
    public static void Clear()
    {
        lock (Sync)
        {
            Ring.Clear();
        }
    }

    private static void AppendToFile(LogEntry entry)
    {
        try
        {
            if (string.IsNullOrEmpty(_logDir))
            {
                _logDir = AppPaths.LogsDirectory;
            }

            Directory.CreateDirectory(_logDir);
            DateTime today = DateTime.Now.Date;
            if (_writer == null || _writerDate != today)
            {
                _writer?.Dispose();
                string path = Path.Combine(_logDir, $"phonebridge-{today:yyyyMMdd}.log");
                var stream = new FileStream(path, FileMode.Append, FileAccess.Write, FileShare.ReadWrite);
                _writer = new StreamWriter(stream, new UTF8Encoding(encoderShouldEmitUTF8Identifier: false)) { AutoFlush = true };
                _writerDate = today;
            }

            _writer.WriteLine(entry.Format());
        }
        catch
        {
            // 磁盘/权限问题不影响业务
        }
    }
}

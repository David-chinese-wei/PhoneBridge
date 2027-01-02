namespace PhoneBridge.Desktop.Services;

/// <summary>一条剪贴板历史记录（全部来自真实剪贴板收发，不生成任何示例数据）。</summary>
public sealed class ClipboardHistoryItem
{
    /// <summary>文本内容。</summary>
    public string Text { get; init; } = string.Empty;
    /// <summary>入队时间（Unix 毫秒）。</summary>
    public long Ts { get; init; }
    /// <summary>来源：pc = 电脑复制，phone = 手机复制。</summary>
    public string Source { get; init; } = "pc";
}

/// <summary>
/// 剪贴板历史环形缓冲：只保留最近 <see cref="Capacity"/> 条纯文本，重复内容去重并提到最新位置。
/// 线程安全（剪贴板轮询线程与协议线程同时访问）。
/// </summary>
public sealed class ClipboardHistory
{
    public const int Capacity = 20;
    /// <summary>单条最长保留字符数，超出截断，避免异常大文本撑爆协议负载。</summary>
    public const int MaxTextLength = 4000;

    private readonly object _lock = new();
    private readonly LinkedList<ClipboardHistoryItem> _items = new();

    /// <summary>记录一条剪贴板文本；空白或与最新一条相同则忽略。</summary>
    public void Add(string? text, string source)
    {
        if (string.IsNullOrWhiteSpace(text))
        {
            return;
        }

        string t = text.Length > MaxTextLength ? text.Substring(0, MaxTextLength) : text;
        lock (_lock)
        {
            if (_items.First != null && string.Equals(_items.First.Value.Text, t, StringComparison.Ordinal))
            {
                return;
            }

            // 去重：同一内容只保留最新位置
            for (LinkedListNode<ClipboardHistoryItem>? node = _items.First; node != null; node = node.Next)
            {
                if (string.Equals(node.Value.Text, t, StringComparison.Ordinal))
                {
                    _items.Remove(node);
                    break;
                }
            }

            _items.AddFirst(new ClipboardHistoryItem
            {
                Text = t,
                Ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                Source = string.IsNullOrEmpty(source) ? "pc" : source,
            });

            while (_items.Count > Capacity)
            {
                _items.RemoveLast();
            }
        }
    }

    /// <summary>按时间倒序返回快照（最新在前）。</summary>
    public IReadOnlyList<ClipboardHistoryItem> Snapshot()
    {
        lock (_lock)
        {
            return _items.ToArray();
        }
    }

    public int Count
    {
        get
        {
            lock (_lock)
            {
                return _items.Count;
            }
        }
    }

    public void Clear()
    {
        lock (_lock)
        {
            _items.Clear();
        }
    }
}

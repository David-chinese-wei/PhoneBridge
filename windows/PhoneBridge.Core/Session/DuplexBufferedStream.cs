namespace PhoneBridge.Core.Session;

/// <summary>
/// 全双工缓冲流：读、写各用一个独立的 BufferedStream。
/// .NET 的单个 BufferedStream 不支持在不可寻址流上读写交错（读缓冲非空时写入会抛
/// "Cannot write to a BufferedStream while the read buffer is not empty..."）。
/// PBCP 会话的接收循环与发送循环是全双工并发的，因此必须把读缓冲与写缓冲分开。
/// </summary>
internal sealed class DuplexBufferedStream : Stream
{
    private readonly Stream _inner;
    private readonly BufferedStream _reader;
    private readonly BufferedStream _writer;

    public DuplexBufferedStream(Stream inner, int bufferSize = 64 * 1024)
    {
        _inner = inner ?? throw new ArgumentNullException(nameof(inner));
        _reader = new BufferedStream(inner, bufferSize);
        _writer = new BufferedStream(inner, bufferSize);
    }

    public override bool CanRead => _reader.CanRead;
    public override bool CanSeek => false;
    public override bool CanWrite => _writer.CanWrite;
    public override long Length => throw new NotSupportedException();
    public override long Position
    {
        get => throw new NotSupportedException();
        set => throw new NotSupportedException();
    }

    public override void Flush() => _writer.Flush();
    public override Task FlushAsync(CancellationToken cancellationToken) => _writer.FlushAsync(cancellationToken);
    public override int Read(byte[] buffer, int offset, int count) => _reader.Read(buffer, offset, count);
    public override int Read(Span<byte> buffer) => _reader.Read(buffer);
    public override Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken)
        => _reader.ReadAsync(buffer, offset, count, cancellationToken);
    public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        => _reader.ReadAsync(buffer, cancellationToken);
    public override void Write(byte[] buffer, int offset, int count) => _writer.Write(buffer, offset, count);
    public override void Write(ReadOnlySpan<byte> buffer) => _writer.Write(buffer);
    public override Task WriteAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken)
        => _writer.WriteAsync(buffer, offset, count, cancellationToken);
    public override ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken cancellationToken = default)
        => _writer.WriteAsync(buffer, cancellationToken);
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            try { _reader.Dispose(); } catch { }
            try { _writer.Dispose(); } catch { }
            try { _inner.Dispose(); } catch { }
        }
        base.Dispose(disposing);
    }
}

using System.IO;
using PhoneBridge.Core.Session;
using Xunit;

namespace PhoneBridge.Tests;

/// <summary>
/// 回归测试：1.2.16 把整个 NetworkStream 包进单个 BufferedStream 后，
/// 读缓冲里还有预读数据时发送线程一写入就报 "Cannot write to a BufferedStream..." →
/// 握手成功后立刻 send_failed → 无限重连。读写必须各自使用独立的缓冲。
/// </summary>
public class DuplexBufferedStreamTests
{
    private sealed class NonSeekableDuplexStream : Stream
    {
        private readonly byte[] _readData;
        private int _readPos;
        private readonly MemoryStream _written = new();

        public NonSeekableDuplexStream(byte[] readData) => _readData = readData;
        public byte[] Written => _written.ToArray();

        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => true;
        public override long Length => throw new NotSupportedException();
        public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
        public override void Flush() { }
        public override int Read(byte[] buffer, int offset, int count)
        {
            int n = Math.Min(count, _readData.Length - _readPos);
            Array.Copy(_readData, _readPos, buffer, offset, n);
            _readPos += n;
            return n;
        }
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
        {
            int n = Math.Min(buffer.Length, _readData.Length - _readPos);
            _readData.AsSpan(_readPos, n).CopyTo(buffer.Span);
            _readPos += n;
            return ValueTask.FromResult(n);
        }
        public override void Write(byte[] buffer, int offset, int count) => _written.Write(buffer, offset, count);
        public override ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken ct = default)
        {
            _written.Write(buffer.Span);
            return ValueTask.CompletedTask;
        }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
    }

    [Fact]
    public async Task ReadAhead_ThenWrite_DoesNotThrow_AndDataIsFlushed()
    {
        var inner = new NonSeekableDuplexStream(new byte[1024]);
        using var stream = new DuplexBufferedStream(inner, 4096);

        var one = new byte[1];
        Assert.Equal(1, await stream.ReadAsync(one));

        await stream.WriteAsync(new byte[] { 1, 2, 3 });
        await stream.FlushAsync();

        Assert.Equal(new byte[] { 1, 2, 3 }, inner.Written);
    }

    [Fact]
    public async Task Duplex_ReadAfterWrite_StillWorks()
    {
        var inner = new NonSeekableDuplexStream(new byte[] { 10, 20, 30, 40 });
        using var stream = new DuplexBufferedStream(inner, 2);

        var one = new byte[1];
        await stream.ReadAsync(one);
        await stream.WriteAsync(new byte[] { 99 });
        await stream.FlushAsync();
        Assert.Equal(10, one[0]);

        var rest = new byte[3];
        int filled = 0;
        while (filled < rest.Length)
        {
            int n = await stream.ReadAsync(rest.AsMemory(filled));
            Assert.True(n > 0);
            filled += n;
        }
        Assert.Equal(new byte[] { 20, 30, 40 }, rest);
        Assert.Equal(new byte[] { 99 }, inner.Written);
    }
}

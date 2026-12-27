using System.Buffers.Binary;
using System.IO;
using System.Text;
using PhoneBridge.Core.Protocol;
using Xunit;

namespace PhoneBridge.Tests;

public class FrameCodecTests
{
    /// <summary>每次 Read/ReadAsync 最多返回 maxChunk 字节，用于模拟 TCP 半包。</summary>
    private sealed class ChunkedReadStream : Stream
    {
        private readonly byte[] _data;
        private readonly int _maxChunk;
        private int _position;

        public ChunkedReadStream(byte[] data, int maxChunk)
        {
            _data = data;
            _maxChunk = Math.Max(1, maxChunk);
        }

        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => _data.Length;
        public override long Position { get => _position; set => throw new NotSupportedException(); }
        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

        public override int Read(byte[] buffer, int offset, int count)
        {
            int remaining = _data.Length - _position;
            if (remaining <= 0) return 0;
            int n = Math.Min(Math.Min(count, _maxChunk), remaining);
            Buffer.BlockCopy(_data, _position, buffer, offset, n);
            _position += n;
            return n;
        }

        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            int remaining = _data.Length - _position;
            if (remaining <= 0) return ValueTask.FromResult(0);
            int n = Math.Min(Math.Min(buffer.Length, _maxChunk), remaining);
            _data.AsSpan(_position, n).CopyTo(buffer.Span);
            _position += n;
            return ValueTask.FromResult(n);
        }
    }

    [Fact]
    public void Encode_GoldenBytes_MatchProtocolHeaderLayout()
    {
        var frame = new Frame
        {
            Type = MessageTypes.VideoFrame,     // 0x20
            Channel = Channels.Video,           // 1
            Flags = FrameFlags.Keyframe,        // 0x01
            Seq = 0x01020304,
            Timestamp = 0x0102030405060708,
            Payload = new byte[] { 0xAA, 0xBB, 0xCC },
        };

        byte[] bytes = FrameCodec.Encode(frame);

        byte[] expected =
        {
            0x50, 0x42, 0x52, 0x47,                         // magic "PBRG"
            0x01,                                           // version
            0x20,                                           // type VIDEO_FRAME
            0x01,                                           // channel VIDEO
            0x01,                                           // flags KEYFRAME
            0x01, 0x02, 0x03, 0x04,                         // seq u32 BE
            0x00, 0x00, 0x00, 0x03,                         // length u32 BE
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, // timestamp i64 BE
            0xAA, 0xBB, 0xCC,                               // payload
        };

        Assert.Equal(expected, bytes);
        Assert.Equal(24 + 3, bytes.Length);
    }

    [Fact]
    public void Encode_EmptyPayload_Is24BytesHeaderOnly()
    {
        var frame = new Frame
        {
            Type = MessageTypes.Heartbeat,
            Channel = Channels.Heartbeat,
            Flags = FrameFlags.None,
            Seq = 0,
            Timestamp = 0,
        };

        byte[] bytes = FrameCodec.Encode(frame);
        Assert.Equal(24, bytes.Length);
        Assert.Equal(Encoding.ASCII.GetBytes("PBRG"), bytes[..4]);
        Assert.Equal(0, bytes[12]);
        Assert.Equal(0, bytes[13]);
        Assert.Equal(0, bytes[14]);
        Assert.Equal(0, bytes[15]);
    }

    [Fact]
    public void ParseHeader_MatchesEncodedFields()
    {
        var frame = new Frame
        {
            Type = MessageTypes.Stats,
            Channel = Channels.Control,
            Flags = FrameFlags.Json,
            Seq = 42,
            Timestamp = 1798265236000000,
            Payload = Encoding.UTF8.GetBytes("{}"),
        };

        byte[] bytes = FrameCodec.Encode(frame);
        FrameHeader header = FrameCodec.ParseHeader(bytes);

        Assert.Equal(1, header.Version);
        Assert.Equal(MessageTypes.Stats, header.Type);
        Assert.Equal(Channels.Control, header.Channel);
        Assert.Equal(FrameFlags.Json, header.Flags);
        Assert.Equal(42u, header.Seq);
        Assert.Equal(2, header.Length);
        Assert.Equal(1798265236000000, header.Timestamp);
    }

    [Fact]
    public void ReadFrame_RoundTripsAllFields()
    {
        var original = new Frame
        {
            Type = MessageTypes.AudioFrame,
            Channel = Channels.Speaker,
            Flags = FrameFlags.None,
            Seq = 7,
            Timestamp = 1234567890123,
            Payload = new byte[] { 1, 2, 3, 4, 5, 6, 7, 8 },
        };
        byte[] bytes = FrameCodec.Encode(original);

        using var ms = new MemoryStream(bytes);
        Frame? decoded = FrameCodec.ReadFrame(ms);

        Assert.NotNull(decoded);
        Assert.Equal(original.Type, decoded!.Type);
        Assert.Equal(original.Channel, decoded.Channel);
        Assert.Equal(original.Flags, decoded.Flags);
        Assert.Equal(original.Seq, decoded.Seq);
        Assert.Equal(original.Timestamp, decoded.Timestamp);
        Assert.Equal(original.Payload, decoded.Payload);
        Assert.Null(FrameCodec.ReadFrame(ms)); // 帧边界处 EOF → null
    }

    [Fact]
    public async Task ReadFrameAsync_HandlesHalfPackets_OneByteAtATime()
    {
        var original = new Frame
        {
            Type = MessageTypes.VideoFrame,
            Channel = Channels.Video,
            Flags = FrameFlags.Keyframe,
            Seq = 0,
            Timestamp = 99,
            Payload = Enumerable.Range(0, 300).Select(i => (byte)i).ToArray(),
        };
        byte[] bytes = FrameCodec.Encode(original);

        using var stream = new ChunkedReadStream(bytes, 1);
        Frame? decoded = await FrameCodec.ReadFrameAsync(stream);

        Assert.NotNull(decoded);
        Assert.Equal(original.Type, decoded!.Type);
        Assert.Equal(original.Payload, decoded.Payload);
        Assert.Equal(original.Timestamp, decoded.Timestamp);
        Assert.Null(await FrameCodec.ReadFrameAsync(stream));
    }

    [Fact]
    public async Task ReadFrameAsync_HandlesArbitraryChunkSizesAndStickyFrames()
    {
        var f1 = new Frame { Type = MessageTypes.VideoFrame, Channel = Channels.Video, Flags = FrameFlags.Keyframe, Seq = 0, Timestamp = 1, Payload = new byte[] { 0xFF, 0xD8, 0xFF, 0xD9 } };
        var f2 = new Frame { Type = MessageTypes.AudioFrame, Channel = Channels.Microphone, Flags = FrameFlags.None, Seq = 0, Timestamp = 2, Payload = new byte[1764] };
        var f3 = new Frame { Type = 0x7E, Channel = 0, Flags = 0, Seq = 5, Timestamp = 0, Payload = Array.Empty<byte>() }; // 未知 type 必须能按 length 正确跳过

        byte[] concatenated = FrameCodec.Encode(f1).Concat(FrameCodec.Encode(f2)).Concat(FrameCodec.Encode(f3)).ToArray();

        foreach (int chunk in new[] { 2, 7, 23, 24, 25, 100, 1777 })
        {
            using var stream = new ChunkedReadStream(concatenated, chunk);
            var r1 = await FrameCodec.ReadFrameAsync(stream);
            var r2 = await FrameCodec.ReadFrameAsync(stream);
            var r3 = await FrameCodec.ReadFrameAsync(stream);
            var r4 = await FrameCodec.ReadFrameAsync(stream);

            Assert.NotNull(r1);
            Assert.NotNull(r2);
            Assert.NotNull(r3);
            Assert.Null(r4);
            Assert.Equal(f1.Payload, r1!.Payload);
            Assert.Equal(f2.Payload, r2!.Payload);
            Assert.Equal(1764, r2.Payload.Length);
            Assert.Equal(f3.Type, r3!.Type);
            Assert.Equal(5u, r3.Seq);
            Assert.Empty(r3.Payload);
        }
    }

    [Fact]
    public async Task ReadFrameAsync_SyncReadAlsoHandlesPartialReads()
    {
        var f1 = new Frame { Type = MessageTypes.Heartbeat, Channel = Channels.Heartbeat, Flags = FrameFlags.None, Seq = 1, Timestamp = 0, Payload = new byte[8] };
        byte[] bytes = FrameCodec.Encode(f1);
        using var stream = new ChunkedReadStream(bytes, 3);
        Frame? decoded = await FrameCodec.ReadFrameAsync(stream);
        Assert.NotNull(decoded);
        Assert.Equal(8, decoded!.Payload.Length);
        Assert.Equal(1u, decoded.Seq);
    }

    [Fact]
    public async Task ReadFrameAsync_TruncatedHeaderOrPayload_ThrowsEndOfStream()
    {
        var frame = new Frame { Type = MessageTypes.VideoFrame, Channel = Channels.Video, Flags = FrameFlags.Keyframe, Seq = 1, Timestamp = 0, Payload = new byte[10] };
        byte[] bytes = FrameCodec.Encode(frame);

        using var truncatedHeader = new MemoryStream(bytes[..10]);
        await Assert.ThrowsAsync<EndOfStreamException>(() => FrameCodec.ReadFrameAsync(truncatedHeader));

        using var truncatedPayload = new MemoryStream(bytes[..28]);
        await Assert.ThrowsAsync<EndOfStreamException>(() => FrameCodec.ReadFrameAsync(truncatedPayload));
    }

    [Fact]
    public async Task ReadFrameAsync_EmptyStream_ReturnsNull()
    {
        using var ms = new MemoryStream(Array.Empty<byte>());
        Assert.Null(await FrameCodec.ReadFrameAsync(ms));
    }

    [Fact]
    public void ParseHeader_BadMagic_ThrowsProtocolError()
    {
        byte[] header = new byte[24];
        Encoding.ASCII.GetBytes("XXXX").CopyTo(header, 0);
        header[4] = 1;

        var ex = Assert.Throws<ProtocolException>(() => FrameCodec.ParseHeader(header));
        Assert.Equal("protocol_error", ex.Code);
    }

    [Fact]
    public void ParseHeader_UnsupportedVersion_ThrowsVersionUnsupported()
    {
        byte[] header = new byte[24];
        Encoding.ASCII.GetBytes("PBRG").CopyTo(header, 0);
        header[4] = 2;

        var ex = Assert.Throws<ProtocolException>(() => FrameCodec.ParseHeader(header));
        Assert.Equal("version_unsupported", ex.Code);
    }

    [Fact]
    public void ParseHeader_LengthAboveLimit_ThrowsProtocolError()
    {
        byte[] header = new byte[24];
        Encoding.ASCII.GetBytes("PBRG").CopyTo(header, 0);
        header[4] = 1;
        BinaryPrimitives.WriteUInt32BigEndian(header.AsSpan(12, 4), 8388609);

        var ex = Assert.Throws<ProtocolException>(() => FrameCodec.ParseHeader(header));
        Assert.Equal("protocol_error", ex.Code);
    }

    [Fact]
    public void ParseHeader_LengthAtExactLimit_IsAccepted()
    {
        byte[] header = new byte[24];
        Encoding.ASCII.GetBytes("PBRG").CopyTo(header, 0);
        header[4] = 1;
        BinaryPrimitives.WriteUInt32BigEndian(header.AsSpan(12, 4), 8388608);

        FrameHeader parsed = FrameCodec.ParseHeader(header);
        Assert.Equal(8388608, parsed.Length);
    }

    [Fact]
    public async Task ReadFrameAsync_BadMagic_ThrowsProtocolError()
    {
        byte[] bytes = new byte[24];
        Encoding.ASCII.GetBytes("XXXX").CopyTo(bytes, 0);
        bytes[4] = 1;
        using var ms = new MemoryStream(bytes);

        var ex = await Assert.ThrowsAsync<ProtocolException>(() => FrameCodec.ReadFrameAsync(ms));
        Assert.Equal("protocol_error", ex.Code);
    }

    [Fact]
    public void Encode_PayloadTooLarge_Throws()
    {
        var frame = new Frame { Type = MessageTypes.VideoFrame, Channel = Channels.Video, Payload = new byte[8388609] };
        Assert.Throws<ArgumentOutOfRangeException>(() => FrameCodec.Encode(frame));
    }

    [Fact]
    public async Task WriteFrameAsync_ThenReadFrame_RoundTrips()
    {
        var original = new Frame
        {
            Type = MessageTypes.HelloAck,
            Channel = Channels.Control,
            Flags = FrameFlags.Json,
            Seq = 3,
            Timestamp = 0,
            Payload = Encoding.UTF8.GetBytes("{\"ok\":true}"),
        };

        using var ms = new MemoryStream();
        await FrameCodec.WriteFrameAsync(ms, original);
        ms.Position = 0;

        Frame? decoded = await FrameCodec.ReadFrameAsync(ms);
        Assert.NotNull(decoded);
        Assert.Equal(original.Type, decoded!.Type);
        Assert.Equal(original.Seq, decoded.Seq);
        Assert.Equal(original.Flags, decoded.Flags);
        Assert.Equal(original.Payload, decoded.Payload);
    }
}

using System.Buffers.Binary;

namespace PhoneBridge.Core.Protocol;

/// <summary>一条 PBCP 帧（24 字节大端帧头 + 负载）。</summary>
public sealed class Frame
{
    public byte Version { get; init; } = ProtocolConstants.ProtocolVersion;
    public byte Type { get; init; }
    public byte Channel { get; init; }
    public byte Flags { get; init; }
    public uint Seq { get; init; }
    public long Timestamp { get; init; }
    public byte[] Payload { get; init; } = Array.Empty<byte>();
}

/// <summary>24 字节帧头解析结果。</summary>
public readonly record struct FrameHeader(
    byte Version,
    byte Type,
    byte Channel,
    byte Flags,
    uint Seq,
    int Length,
    long Timestamp);

/// <summary>协议错误。Code 取协议 ERROR 的 code 值：protocol_error / version_unsupported。</summary>
public sealed class ProtocolException : Exception
{
    public string Code { get; }

    public ProtocolException(string code, string message) : base(message)
    {
        Code = code;
    }
}

/// <summary>
/// PBCP v1 帧编解码。帧头固定 24 字节大端：
/// magic "PBRG" | version(1) | type(1) | channel(1) | flags(1) | seq(u32) | length(u32) | timestamp(i64 微秒) | payload。
/// 异步读取完整处理 TCP 半包/粘包；magic 错误或超长负载抛 ProtocolException(protocol_error)，
/// 版本不匹配抛 ProtocolException(version_unsupported)。
/// </summary>
public static class FrameCodec
{
    public static byte[] Encode(Frame frame)
    {
        ArgumentNullException.ThrowIfNull(frame);
        byte[] payload = frame.Payload ?? Array.Empty<byte>();
        if (payload.Length > ProtocolConstants.MaxPayloadLength)
        {
            throw new ArgumentOutOfRangeException(nameof(frame), $"负载超过上限 {ProtocolConstants.MaxPayloadLength} 字节");
        }

        var buffer = new byte[ProtocolConstants.HeaderSize + payload.Length];
        WriteHeader(buffer, frame.Type, frame.Channel, frame.Flags, frame.Seq, payload.Length, frame.Timestamp);
        if (payload.Length > 0)
        {
            Buffer.BlockCopy(payload, 0, buffer, ProtocolConstants.HeaderSize, payload.Length);
        }

        return buffer;
    }

    internal static void WriteHeader(Span<byte> dest, byte type, byte channel, byte flags, uint seq, int length, long timestamp)
    {
        dest[0] = 0x50; // 'P'
        dest[1] = 0x42; // 'B'
        dest[2] = 0x52; // 'R'
        dest[3] = 0x47; // 'G'
        dest[4] = ProtocolConstants.ProtocolVersion;
        dest[5] = type;
        dest[6] = channel;
        dest[7] = flags;
        BinaryPrimitives.WriteUInt32BigEndian(dest.Slice(8, 4), seq);
        BinaryPrimitives.WriteUInt32BigEndian(dest.Slice(12, 4), (uint)length);
        BinaryPrimitives.WriteInt64BigEndian(dest.Slice(16, 8), timestamp);
    }

    /// <summary>解析 24 字节帧头。校验顺序：magic → version → length。</summary>
    public static FrameHeader ParseHeader(ReadOnlySpan<byte> header)
    {
        if (header.Length < ProtocolConstants.HeaderSize)
        {
            throw new ProtocolException("protocol_error", $"帧头长度不足: {header.Length}");
        }

        if (header[0] != 0x50 || header[1] != 0x42 || header[2] != 0x52 || header[3] != 0x47)
        {
            throw new ProtocolException("protocol_error", "帧 magic 不是 PBRG");
        }

        byte version = header[4];
        if (version != ProtocolConstants.ProtocolVersion)
        {
            throw new ProtocolException("version_unsupported", $"不支持的协议版本: {version}");
        }

        byte type = header[5];
        byte channel = header[6];
        byte flags = header[7];
        uint seq = BinaryPrimitives.ReadUInt32BigEndian(header.Slice(8, 4));
        uint length = BinaryPrimitives.ReadUInt32BigEndian(header.Slice(12, 4));
        long timestamp = BinaryPrimitives.ReadInt64BigEndian(header.Slice(16, 8));

        if (length > ProtocolConstants.MaxPayloadLength)
        {
            throw new ProtocolException("protocol_error", $"帧负载超长: {length} > {ProtocolConstants.MaxPayloadLength}");
        }

        return new FrameHeader(version, type, channel, flags, seq, (int)length, timestamp);
    }

    /// <summary>同步读取一帧。帧边界处遇到 EOF 返回 null；帧中途截断抛 EndOfStreamException。</summary>
    public static Frame? ReadFrame(Stream stream)
    {
        ArgumentNullException.ThrowIfNull(stream);
        var header = new byte[ProtocolConstants.HeaderSize];
        int got = stream.Read(header, 0, header.Length);
        if (got == 0)
        {
            return null;
        }

        while (got < header.Length)
        {
            int n = stream.Read(header, got, header.Length - got);
            if (n == 0)
            {
                throw new EndOfStreamException("连接在帧头读取完成前关闭");
            }

            got += n;
        }

        FrameHeader h = ParseHeader(header);
        byte[] payload = h.Length == 0 ? Array.Empty<byte>() : new byte[h.Length];
        int offset = 0;
        while (offset < payload.Length)
        {
            int n = stream.Read(payload, offset, payload.Length - offset);
            if (n == 0)
            {
                throw new EndOfStreamException("连接在负载读取完成前关闭");
            }

            offset += n;
        }

        return new Frame
        {
            Version = h.Version,
            Type = h.Type,
            Channel = h.Channel,
            Flags = h.Flags,
            Seq = h.Seq,
            Timestamp = h.Timestamp,
            Payload = payload,
        };
    }

    /// <summary>异步读取一帧，正确处理 TCP 半包/粘包。帧边界处遇到 EOF 返回 null。</summary>
    public static async Task<Frame?> ReadFrameAsync(Stream stream, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(stream);
        var header = new byte[ProtocolConstants.HeaderSize];
        int filled = 0;
        while (filled < header.Length)
        {
            int n = await stream.ReadAsync(header.AsMemory(filled, header.Length - filled), cancellationToken).ConfigureAwait(false);
            if (n == 0)
            {
                if (filled == 0)
                {
                    return null;
                }

                throw new EndOfStreamException("连接在帧头读取完成前关闭");
            }

            filled += n;
        }

        FrameHeader h = ParseHeader(header);
        byte[] payload = h.Length == 0 ? Array.Empty<byte>() : new byte[h.Length];
        int offset = 0;
        while (offset < payload.Length)
        {
            int n = await stream.ReadAsync(payload.AsMemory(offset, payload.Length - offset), cancellationToken).ConfigureAwait(false);
            if (n == 0)
            {
                throw new EndOfStreamException("连接在负载读取完成前关闭");
            }

            offset += n;
        }

        return new Frame
        {
            Version = h.Version,
            Type = h.Type,
            Channel = h.Channel,
            Flags = h.Flags,
            Seq = h.Seq,
            Timestamp = h.Timestamp,
            Payload = payload,
        };
    }

    public static void WriteFrame(Stream stream, Frame frame)
    {
        ArgumentNullException.ThrowIfNull(stream);
        byte[] bytes = Encode(frame);
        stream.Write(bytes, 0, bytes.Length);
        stream.Flush();
    }

    public static async Task WriteFrameAsync(Stream stream, Frame frame, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(stream);
        byte[] bytes = Encode(frame);
        await stream.WriteAsync(bytes.AsMemory(), cancellationToken).ConfigureAwait(false);
        await stream.FlushAsync(cancellationToken).ConfigureAwait(false);
    }
}

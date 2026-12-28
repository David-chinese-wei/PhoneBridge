using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using PhoneBridge.Core.Diagnostics;

namespace PhoneBridge.Core.Audio;

/// <summary>
/// WiFi 低延迟 UDP 音频通道（参考 AudioRelay / scrcpy：音频不与大视频帧挤 TCP，避免队头阻塞卡顿）：
/// 每个 UDP 包只装一个 20ms Opus 帧（约 150~400B，远低于 MTU，无 IP 分片），带 64 位滑动窗口 seq 去重。
/// 发送端同时保留 TCP 音频作兜底；接收端在 UDP 活跃（1.2s 内收到过包）时忽略重复 TCP 音频。
/// 包格式（24B 大端头）：magic "PBAU"(4) | ver(1)=1 | channel(1: 0=mic,1=speaker) | flags(1: 0x01=Opus) | rsv(1)
///                      | seq(u32) | timestampUs(i64) | rsv(u16) | opusLen(u16) | opusData。
/// </summary>
public sealed class UdpAudioLink : IDisposable
{
    public const int DefaultPort = 47812;
    public const byte ChannelMic = 0;
    public const byte ChannelSpeaker = 1;

    private const int HeaderSize = 24;
    private static readonly byte[] Magic = { 0x50, 0x42, 0x41, 0x55 }; // PBAU

    private readonly int _port;
    private UdpClient? _udp;
    private CancellationTokenSource? _cts;
    private OpusAudioCodec? _micEnc;
    private OpusAudioCodec? _spkEnc;
    private OpusAudioCodec? _decMic;
    private OpusAudioCodec? _decSpk;
    private readonly SeqWindow _rxMicSeq = new();
    private readonly SeqWindow _rxSpkSeq = new();
    private int _txMicSeq;
    private int _txSpkSeq;
    private int _disposed;

    /// <summary>解码后的 PCM 回调：(pcm, sampleRate, channels, timestampUs, channel, remoteIp)。</summary>
    public event Action<byte[], int, int, long, byte, string>? AudioReceived;

    public bool IsRunning { get; private set; }

    public UdpAudioLink(int port = DefaultPort)
    {
        _port = port;
    }

    public void Start()
    {
        if (Volatile.Read(ref _disposed) != 0) return;
        if (IsRunning) return;
        try
        {
            var client = new UdpClient();
            client.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            client.Client.ReceiveBufferSize = 2 * 1024 * 1024;
            client.Client.SendBufferSize = 1024 * 1024;
            client.Client.Bind(new IPEndPoint(IPAddress.Any, _port));
            _udp = client;
            _cts = new CancellationTokenSource();
            _decMic = new OpusAudioCodec();
            _decSpk = new OpusAudioCodec();
            IsRunning = true;
            _ = Task.Run(() => ReceiveLoopAsync(client, _cts.Token));
            AppLog.Info($"UDP 低延迟音频通道已启动 (0.0.0.0:{_port})");
        }
        catch (Exception ex)
        {
            IsRunning = false;
            AppLog.Warn("UDP 音频通道启动失败（将仅使用 TCP 音频）: " + ex.Message);
        }
    }

    private async Task ReceiveLoopAsync(UdpClient client, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            UdpReceiveResult res;
            try
            {
                res = await client.ReceiveAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (Exception) { if (ct.IsCancellationRequested) break; continue; }

            try
            {
                if (!TryParsePacket(res.Buffer, out byte ch, out uint seq, out long tsUs, out byte[] opus)) continue;
                if (ch == ChannelMic)
                {
                    if (!_rxMicSeq.Accept(seq)) continue;
                    byte[]? pcm = _decMic?.Decode(opus, OpusAudioCodec.OpusRate, 1, 1);
                    if (pcm == null || pcm.Length == 0) continue;
                    AudioReceived?.Invoke(pcm, OpusAudioCodec.OpusRate, 1, tsUs, ch, res.RemoteEndPoint.Address.ToString());
                }
                else
                {
                    if (!_rxSpkSeq.Accept(seq)) continue;
                    byte[]? pcm = _decSpk?.Decode(opus, OpusAudioCodec.OpusRate, 2, 2);
                    if (pcm == null || pcm.Length == 0) continue;
                    AudioReceived?.Invoke(pcm, OpusAudioCodec.OpusRate, 2, tsUs, ch, res.RemoteEndPoint.Address.ToString());
                }
            }
            catch (Exception ex)
            {
                AppLog.Debug("UDP 音频包处理异常: " + ex.Message);
            }
        }
    }

    public void Send(string remoteIp, byte channel, byte[] pcm, int srcRate, int srcChannels, long tsUs)
    {
        UdpClient? client = _udp;
        if (!IsRunning || client == null || string.IsNullOrWhiteSpace(remoteIp)) return;
        try
        {
            byte[]? opus;
            if (channel == ChannelMic)
            {
                _micEnc ??= new OpusAudioCodec();
                opus = _micEnc.Encode(pcm, srcRate, srcChannels, 1);
            }
            else
            {
                _spkEnc ??= new OpusAudioCodec();
                opus = _spkEnc.Encode(pcm, srcRate, srcChannels, 2);
            }
            if (opus == null || opus.Length == 0 || opus.Length > 60000) return;
            uint seq = channel == ChannelMic
                ? (uint)Interlocked.Increment(ref _txMicSeq)
                : (uint)Interlocked.Increment(ref _txSpkSeq);
            byte[] pkt = BuildPacket(channel, seq, tsUs, opus);
            client.Send(pkt, pkt.Length, new IPEndPoint(IPAddress.Parse(remoteIp), _port));
        }
        catch
        {
            // 单包失败忽略，下一包 20ms 后重试
        }
    }

    public static byte[] BuildPacket(byte channel, uint seq, long timestampUs, byte[] opus)
    {
        var pkt = new byte[HeaderSize + opus.Length];
        Buffer.BlockCopy(Magic, 0, pkt, 0, 4);
        pkt[4] = 1;
        pkt[5] = channel;
        pkt[6] = 0x01;
        pkt[7] = 0;
        BinaryPrimitives.WriteUInt32BigEndian(pkt.AsSpan(8, 4), seq);
        BinaryPrimitives.WriteInt64BigEndian(pkt.AsSpan(12, 8), timestampUs);
        BinaryPrimitives.WriteUInt16BigEndian(pkt.AsSpan(20, 2), 0);
        BinaryPrimitives.WriteUInt16BigEndian(pkt.AsSpan(22, 2), (ushort)opus.Length);
        Buffer.BlockCopy(opus, 0, pkt, HeaderSize, opus.Length);
        return pkt;
    }

    public static bool TryParsePacket(ReadOnlySpan<byte> data, out byte channel, out uint seq, out long timestampUs, out byte[] opus)
    {
        channel = 0; seq = 0; timestampUs = 0; opus = Array.Empty<byte>();
        if (data.Length < HeaderSize) return false;
        if (data[0] != Magic[0] || data[1] != Magic[1] || data[2] != Magic[2] || data[3] != Magic[3]) return false;
        if (data[4] != 1) return false;
        byte ch = data[5];
        if (ch != ChannelMic && ch != ChannelSpeaker) return false;
        if ((data[6] & 0x01) == 0) return false;
        int len = BinaryPrimitives.ReadUInt16BigEndian(data.Slice(22, 2));
        if (len <= 0 || HeaderSize + len != data.Length) return false;
        seq = BinaryPrimitives.ReadUInt32BigEndian(data.Slice(8, 4));
        timestampUs = BinaryPrimitives.ReadInt64BigEndian(data.Slice(12, 8));
        opus = data.Slice(HeaderSize, len).ToArray();
        channel = ch;
        return true;
    }

    /// <summary>64 位滑动窗口去重（防重包/乱序小包重复播放），支持 uint 回绕。</summary>
    public sealed class SeqWindow
    {
        private long _max = -1;
        private ulong _mask;
        private readonly object _gate = new();

        public bool Accept(uint seq)
        {
            lock (_gate)
            {
                if (_max < 0)
                {
                    _max = seq;
                    _mask = 1;
                    return true;
                }
                int diff = (int)(seq - (uint)_max);
                if (diff > 0)
                {
                    _mask = diff >= 64 ? 1UL : (_mask << diff) | 1UL;
                    _max = seq;
                    return true;
                }
                int behind = -diff;
                if (behind <= 0 || behind >= 64) return false;
                ulong bit = 1UL << behind;
                if ((_mask & bit) != 0) return false;
                _mask |= bit;
                return true;
            }
        }
    }

    public void Dispose()
    {
        Volatile.Write(ref _disposed, 1);
        IsRunning = false;
        try { _cts?.Cancel(); } catch { }
        try { _udp?.Close(); } catch { }
        try { _micEnc?.Dispose(); } catch { }
        try { _spkEnc?.Dispose(); } catch { }
        try { _decMic?.Dispose(); } catch { }
        try { _decSpk?.Dispose(); } catch { }
        _micEnc = _spkEnc = _decMic = _decSpk = null;
    }
}

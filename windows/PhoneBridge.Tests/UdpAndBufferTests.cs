using System.Linq;
using System.Threading.Tasks;
using Xunit;
using PhoneBridge.Core.Audio;
using PhoneBridge.Audio;

namespace PhoneBridge.Tests;

public class UdpAndBufferTests
{
    [Fact]
    public void UdpPacket_RoundTripsAndRejectsGarbage()
    {
        byte[] opus = { 1, 2, 3, 4, 5, 6, 7 };
        byte[] pkt = UdpAudioLink.BuildPacket(UdpAudioLink.ChannelMic, 123456u, 987654321L, opus);
        Assert.Equal(24 + opus.Length, pkt.Length);
        Assert.True(UdpAudioLink.TryParsePacket(pkt, out byte ch, out uint seq, out long ts, out byte[] decoded));
        Assert.Equal(UdpAudioLink.ChannelMic, ch);
        Assert.Equal(123456u, seq);
        Assert.Equal(987654321L, ts);
        Assert.Equal(opus, decoded);

        pkt[0] = 0x00;
        Assert.False(UdpAudioLink.TryParsePacket(pkt, out _, out _, out _, out _));
    }

    [Fact]
    public void SeqWindow_DedupsAndHandlesReorderingAndWrap()
    {
        var w = new UdpAudioLink.SeqWindow();
        Assert.True(w.Accept(10));
        Assert.False(w.Accept(10)); // duplicate
        Assert.True(w.Accept(12));
        Assert.True(w.Accept(11)); // out of order within window, accepted once
        Assert.False(w.Accept(11));
        Assert.True(w.Accept(5));   // late but unseen packet within window: accepted once
        Assert.False(w.Accept(5));  // duplicate rejected
        Assert.True(w.Accept(100)); // jump > window

        var wrap = new UdpAudioLink.SeqWindow();
        Assert.True(wrap.Accept(uint.MaxValue - 1));
        Assert.True(wrap.Accept(2)); // wrapped forward
        Assert.False(wrap.Accept(2));
        Assert.False(wrap.Accept(uint.MaxValue - 1)); // already seen (behind=4, bit set)
        Assert.True(wrap.Accept(uint.MaxValue)); // unseen in-order gap packet, accepted once
        Assert.False(wrap.Accept(uint.MaxValue));
    }

    [Fact]
    public void WatermarkProvider_PrebufferHysteresisAndOverflowDropOldest()
    {
        var fmt = new NAudio.Wave.WaveFormat(48000, 16, 1); // 96000 bytes/sec
        // prebuffer 60ms => 5760 bytes; max 200ms => 19200 bytes
        var wp = new WatermarkWaveProvider(fmt, prebufferMs: 60, maxBufferMs: 200);
        byte[] dst = new byte[960];

        // Not primed yet: reads silence even with 30ms buffered
        wp.AddSamples(new byte[2880], 0, 2880);
        wp.Read(dst, 0, dst.Length);
        Assert.True(dst.All(b => b == 0));
        Assert.False(wp.IsPrimed);

        // Reach prebuffer (>=60ms): buffered total = 2880(silence)+4000(0x5A); first read gets oldest silence,
        // subsequent reads must reach the 0x5A samples (proves real audio is delivered after priming)
        byte[] loud = new byte[4000];
        for (int i = 0; i < loud.Length; i++) loud[i] = 0x5A;
        wp.AddSamples(loud, 0, loud.Length);
        bool sawLoud = false;
        for (int k = 0; k < 10 && wp.IsPrimed; k++)
        {
            int n = wp.Read(dst, 0, dst.Length);
            Assert.Equal(dst.Length, n);
            if (dst.Any(b => b == 0x5A)) sawLoud = true;
            if (sawLoud) break;
        }
        Assert.True(sawLoud);
        Assert.True(wp.IsPrimed);

        // Overflow test: push lots of marked chunks, buffered bytes never exceed max
        byte[] block = new byte[4800]; // 50ms per block
        for (int i = 0; i < 20; i++)
        {
            block[0] = (byte)(i + 1);
            wp.AddSamples(block, 0, block.Length);
        }
        long maxBytes = 200L * 96000 / 1000;
        Assert.True(wp.BufferedBytes <= maxBytes, $"BufferedBytes={wp.BufferedBytes} should <= {maxBytes}");

        // Drain completely -> triggers underrun and returns to unprimed
        byte[] drain = new byte[65536];
        while (wp.BufferedBytes > 0) wp.Read(drain, 0, drain.Length);
        wp.Read(drain, 0, 960);
        Assert.False(wp.IsPrimed);
        Assert.True(wp.UnderrunEvents >= 1);
    }
}

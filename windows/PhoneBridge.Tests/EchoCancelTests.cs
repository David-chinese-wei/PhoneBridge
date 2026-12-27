using PhoneBridge.Audio;
using Xunit;

namespace PhoneBridge.Tests;

/// <summary>NLMS 回声消除合成测试：参考正弦经固定延迟+衰减后作为“回环”，验证被显著抵消。</summary>
public class EchoCancelTests
{
    [Fact]
    public void Cancels_delayed_attenuated_reference_tone()
    {
        var f = new EchoCancelFilter { Enabled = true };
        const int rate = 48000;
        const int delaySamples = 1440; // 30ms
        var hist = new float[delaySamples];
        int h = 0;
        double outE = 0, yE = 0;
        int n = 0, total = 0;
        const int blockLen = 960;
        var chunk = new float[blockLen];
        for (int block = 0; block < 250; block++)
        {
            for (int i = 0; i < blockLen; i++)
            {
                chunk[i] = (float)(0.5 * Math.Sin(2 * Math.PI * 440 * (n + i) / rate));
            }

            f.Feed(chunk, blockLen);
            for (int i = 0; i < blockLen; i++)
            {
                float rv = chunk[i];
                float delayed = hist[h];
                hist[h] = rv;
                h = (h + 1) % delaySamples;
                float y = delayed * 0.8f;
                float l = y, r = y;
                f.ProcessFrame(ref l, ref r);
                if (n > 96000)
                {
                    outE += l * l;
                    yE += y * y;
                }
            }

            n += blockLen;
            total += blockLen;
        }

        double yRms = Math.Sqrt(yE / (total - 96000));
        double outRms = Math.Sqrt(outE / (total - 96000));
        double reductionDb = 20 * Math.Log10((yRms + 1e-9) / (outRms + 1e-9));
        Assert.True(yRms > 0.05, $"echo signal should be non-trivial, got {yRms}");
        Assert.True(reductionDb > 15.0, $"expected >15dB echo reduction, got {reductionDb:F1}dB (y={yRms:F4}, out={outRms:F4}, frames={f.FramesProcessed})");
    }
}

using PhoneBridge.Core.Input;
using Xunit;

namespace PhoneBridge.Tests;

public class TouchpadEngineTests
{
    [Fact]
    public void Wire_format_matches_java_fixture()
    {
        var bytes = TouchpadWire.Encode(new List<TouchContact>
        {
            new TouchContact(1, 0.5f, 0.25f),
            new TouchContact(3, 1.0f, 0.0f),
        });
        Assert.Equal("010102010000000080004003000000ffff0000", Convert.ToHexString(bytes).ToLowerInvariant());

        Assert.True(TouchpadWire.TryDecode(bytes, out var back));
        Assert.Equal(2, back.Count);
        Assert.Equal(1, back[0].Id);
        Assert.Equal(0.5f, back[0].X, 4);
        Assert.Equal(0.25f, back[0].Y, 4);
        Assert.Equal(3, back[1].Id);
        Assert.Equal(1.0f, back[1].X, 4);
        Assert.Equal(0f, back[1].Y, 4);
    }

    [Fact]
    public void Wire_decode_rejects_bad_or_oversized_payloads()
    {
        Assert.False(TouchpadWire.TryDecode(Array.Empty<byte>(), out _));
        Assert.False(TouchpadWire.TryDecode(new byte[] { 1, 1, 3, 0 }, out _));
        Assert.False(TouchpadWire.TryDecode(new byte[] { 2, 1, 0 }, out _));
        Assert.False(TouchpadWire.TryDecode(new byte[] { 1, 9, 0 }, out _));
        // count > 5
        Assert.False(TouchpadWire.TryDecode(new byte[] { 1, 1, 6, 0, 0, 0 }, out _));
    }

    [Fact]
    public void Engine_processes_multitouch_and_release_safely()
    {
        using var engine = new TouchpadEngine(enabled: true, cursorSensitivity: 1.5);
        // 未开启触控板时收到数据不应报错
        engine.UpdateSettings(false);
        engine.HandleWirePacket(TouchpadWire.Encode(new List<TouchContact> { new TouchContact(0, 0.5f, 0.5f) }));

        engine.UpdateSettings(true, cursor: 2.0);
        Assert.Equal(2.0, engine.CursorSensitivity);
        // 单指移动 → 抬起 → 双指 → 五指 → 全部抬起，均不应抛异常
        engine.HandleWirePacket(TouchpadWire.Encode(new List<TouchContact> { new TouchContact(0, 0.2f, 0.2f) }));
        engine.HandleWirePacket(TouchpadWire.Encode(new List<TouchContact> { new TouchContact(0, 0.3f, 0.3f) }));
        engine.HandleWirePacket(TouchpadWire.Encode(Array.Empty<TouchContact>()));
        engine.HandleWirePacket(TouchpadWire.Encode(new List<TouchContact>
        {
            new TouchContact(0, 0.4f, 0.4f), new TouchContact(1, 0.6f, 0.4f)
        }));
        engine.HandleWirePacket(TouchpadWire.Encode(new List<TouchContact>
        {
            new TouchContact(0, 0.1f, 0.1f), new TouchContact(1, 0.2f, 0.1f),
            new TouchContact(2, 0.3f, 0.3f), new TouchContact(3, 0.4f, 0.3f), new TouchContact(4, 0.5f, 0.5f)
        }));
        engine.ReleaseAll();
        Assert.False(string.IsNullOrEmpty(engine.Mode));
    }

    [Fact]
    public void Settings_sensitivity_clamped_to_reasonable_range()
    {
        using var engine = new TouchpadEngine();
        engine.UpdateSettings(true, cursor: 999, scroll: -5, pinch: double.NaN);
        Assert.True(engine.CursorSensitivity <= 8.0);
        Assert.True(engine.ScrollSensitivity >= 0.25);
        Assert.False(double.IsNaN(engine.PinchSensitivity));
    }
}

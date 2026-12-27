using System.Text.Json;
using PhoneBridge.Core.Session;
using Xunit;

namespace PhoneBridge.Tests;

/// <summary>多链路并行调度：链路标识、分流计划解析、空链路安全行为。</summary>
public class MultiLinkTests
{
    [Theory]
    [InlineData("wifi", LinkKinds.Wifi)]
    [InlineData("LAN", LinkKinds.Wifi)]
    [InlineData("usb", LinkKinds.Usb)]
    [InlineData("adb", LinkKinds.Usb)]
    [InlineData("bt", LinkKinds.Bt)]
    [InlineData("Bluetooth", LinkKinds.Bt)]
    [InlineData(null, LinkKinds.Wifi)]
    public void Normalizes_link_kinds(string? input, string expected)
    {
        Assert.Equal(expected, LinkKinds.Normalize(input));
    }

    [Fact]
    public void Link_bandwidth_reflects_physical_capacity()
    {
        Assert.True(LinkKinds.ReferenceMbps(LinkKinds.Usb) > LinkKinds.ReferenceMbps(LinkKinds.Wifi));
        Assert.True(LinkKinds.ReferenceMbps(LinkKinds.Wifi) > LinkKinds.ReferenceMbps(LinkKinds.Bt));
    }

    [Fact]
    public void Parses_multi_link_plan_with_camera_on_all_links()
    {
        const string json = """
        {
          "audio_priority": true,
          "routes": {
            "video": { "links": ["wifi", "usb", "bt"], "quota": 95 },
            "microphone": { "links": ["usb"], "quota": 20 },
            "speaker": { "links": ["wifi", "usb"], "quota": 20 }
          },
          "link_mbps": { "wifi": 15, "usb": 40, "bt": 1.0 }
        }
        """;
        using var doc = JsonDocument.Parse(json);
        LinkPlan plan = LinkPlan.FromJson(doc.RootElement);

        Assert.True(plan.AudioPriority);
        Assert.Equal(3, plan.Routes["video"].Links.Count);
        Assert.Equal(95, plan.Routes["video"].Quota);
        Assert.Equal(new[] { "usb" }, plan.Routes["microphone"].Links);
        Assert.Equal(new[] { "wifi", "usb" }, plan.Routes["speaker"].Links);
        Assert.Equal(40, plan.LinkMbps["usb"]);
        Assert.Equal(1.0, plan.LinkMbps["bt"]);
    }

    [Fact]
    public void Default_plan_enables_audio_priority()
    {
        LinkPlan plan = LinkPlan.Default();
        Assert.True(plan.AudioPriority);
        Assert.Equal(3, plan.Routes.Count);
        Assert.Equal(3, plan.LinkMbps.Count);
    }

    [Fact]
    public void Scheduler_without_links_returns_empty_snapshots_and_safe_false()
    {
        var scheduler = new ChannelScheduler();
        Assert.Empty(scheduler.GetLinkSnapshots());
        Assert.Equal(3, scheduler.GetChannelSnapshots().Count);
        Assert.False(scheduler.SendVideoFrame(new byte[] { 1, 2, 3 }, 123));
        Assert.False(scheduler.SendAudioFrame(StreamChannel.Speaker, new byte[] { 1, 2 }, 123));
        Assert.False(scheduler.SendControl(new PhoneBridge.Core.Protocol.ControlMessage { Command = "test" }));
    }

    [Fact]
    public void Apply_plan_json_updates_camera_quota()
    {
        var scheduler = new ChannelScheduler();
        scheduler.ApplyPlanJson("""
        {"audio_priority":false,"routes":{"video":{"links":["wifi","usb","bt"],"quota":100}}}
        """);
        Assert.False(scheduler.Plan.AudioPriority);
        Assert.Equal(100, scheduler.Plan.Routes["video"].Quota);
        Assert.Equal(3, scheduler.Plan.Routes["video"].Links.Count);
    }
}

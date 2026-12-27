namespace PhoneBridge.Core.Protocol;

/// <summary>UDP 发现探测包（协议 §8）。</summary>
public sealed class DiscoveryProbe
{
    public string Pb { get; set; } = "discover";
    public int Protocol { get; set; } = ProtocolConstants.ProtocolVersion;
    public string Kind { get; set; } = "probe";
    public string? Role { get; set; }
    public string? DeviceId { get; set; }
}

/// <summary>UDP 发现宣告/应答包（协议 §8）。</summary>
public sealed class DiscoveryAnnounce
{
    public string Pb { get; set; } = "discover";
    public int Protocol { get; set; } = ProtocolConstants.ProtocolVersion;
    public string Kind { get; set; } = "announce";
    public string ListenerRole { get; set; } = "windows";
    public string ServerId { get; set; } = string.Empty;
    public string Name { get; set; } = string.Empty;
    public string Ip { get; set; } = string.Empty;
    public int TcpPort { get; set; } = ProtocolConstants.DefaultTcpPort;
    public bool PinRequired { get; set; }
    public string? AppVersion { get; set; } = ProtocolConstants.AppVersion;
}

/// <summary>发现报文的解析/校验辅助。</summary>
public static class DiscoveryProtocol
{
    public const string DiscoverTag = "discover";

    public static DiscoveryProbe CreateProbe(string role, string deviceId) => new()
    {
        Pb = DiscoverTag,
        Protocol = ProtocolConstants.ProtocolVersion,
        Kind = "probe",
        Role = role,
        DeviceId = deviceId,
    };

    public static bool TryParseProbe(ReadOnlySpan<byte> utf8, out DiscoveryProbe probe)
    {
        probe = null!;
        if (!ProtocolJson.TryDeserialize<DiscoveryProbe>(utf8, out var parsed) || parsed == null)
        {
            return false;
        }

        if (parsed.Pb != DiscoverTag || parsed.Kind != "probe" || parsed.Protocol != ProtocolConstants.ProtocolVersion)
        {
            return false;
        }

        probe = parsed;
        return true;
    }

    public static bool TryParseAnnounce(ReadOnlySpan<byte> utf8, out DiscoveryAnnounce announce)
    {
        announce = null!;
        if (!ProtocolJson.TryDeserialize<DiscoveryAnnounce>(utf8, out var parsed) || parsed == null)
        {
            return false;
        }

        if (parsed.Pb != DiscoverTag || parsed.Kind != "announce" || parsed.Protocol != ProtocolConstants.ProtocolVersion)
        {
            return false;
        }

        if (string.IsNullOrEmpty(parsed.ServerId) || string.IsNullOrEmpty(parsed.Ip) || parsed.TcpPort <= 0)
        {
            return false;
        }

        if (parsed.ListenerRole != "windows" && parsed.ListenerRole != "android")
        {
            return false;
        }

        announce = parsed;
        return true;
    }
}

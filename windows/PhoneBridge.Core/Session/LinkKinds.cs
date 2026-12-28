namespace PhoneBridge.Core.Session;

/// <summary>
/// 物理链路类型。三条链路可任意组合并行，不被业务通道一一绑定：
/// wifi = 局域网 TCP，usb = adb reverse / USB 网络（本机回环 TCP），bt = 蓝牙 RFCOMM。
/// </summary>
public static class LinkKinds
{
    public const string Wifi = "wifi";
    public const string Usb = "usb";
    public const string Bt = "bt";

    public static readonly string[] All = { Wifi, Usb, Bt };

    /// <summary>参考带宽上限（Mbps），用于调度器估算链路压力；实际速率由实时统计修正。</summary>
    public static double ReferenceMbps(string kind) => kind switch
    {
        Usb => 200.0,
        Wifi => 80.0,
        Bt => 1.2,
        _ => 10.0,
    };

    public static string Normalize(string? kind)
    {
        if (string.IsNullOrWhiteSpace(kind)) return Wifi;
        string k = kind.Trim().ToLowerInvariant();
        if (k is "lan" or "tcp" or "wifi" or "wi-fi") return Wifi;
        if (k is "adb" or "wire" or "usb") return Usb;
        if (k is "bluetooth" or "rfcomm" or "bt") return Bt;
        return Wifi;
    }

    public static string DisplayName(string kind) => Normalize(kind) switch
    {
        Wifi => "局域网 Wi-Fi",
        Usb => "有线 USB",
        Bt => "蓝牙 RFCOMM",
        _ => "未知链路",
    };
}

using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace PhoneBridge.Core.Net;

/// <summary>本机网络信息与配对 URI 生成。</summary>
public static class LocalNetwork
{
    /// <summary>本机所有非回环 IPv4 地址（局域网私网地址、无线/有线网卡优先；198.18.0.0/15 等代理 TUN 假地址排后）。</summary>
    public static IReadOnlyList<string> GetIPv4Addresses()
    {
        var result = new List<string>();
        try
        {
            var candidates = new List<(int priority, string address)>();
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up)
                {
                    continue;
                }

                if (nic.NetworkInterfaceType == NetworkInterfaceType.Loopback || nic.NetworkInterfaceType == NetworkInterfaceType.Tunnel)
                {
                    continue;
                }

                string nicName = (nic.Name ?? "") + " " + (nic.Description ?? "");
                bool isUsbRndis = nicName.IndexOf("RNDIS", StringComparison.OrdinalIgnoreCase) >= 0
                    || nicName.IndexOf("USB", StringComparison.OrdinalIgnoreCase) >= 0;
                int priority = nic.NetworkInterfaceType switch
                {
                    NetworkInterfaceType.Wireless80211 => 0,
                    NetworkInterfaceType.Ethernet or NetworkInterfaceType.GigabitEthernet or NetworkInterfaceType.FastEthernetT => 1,
                    _ => 2,
                };

                foreach (var ua in nic.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork)
                    {
                        continue;
                    }

                    if (IPAddress.IsLoopback(ua.Address) || ua.Address.ToString().StartsWith("169.254.", StringComparison.Ordinal))
                    {
                        continue;
                    }

                    string ip = ua.Address.ToString();
                    byte[] b = ua.Address.GetAddressBytes();
                    bool isLanPrivate = b[0] == 10 || (b[0] == 172 && b[1] >= 16 && b[1] <= 31) || (b[0] == 192 && b[1] == 168);
                    bool isBenchmarkRange = b[0] == 198 && (b[1] == 18 || b[1] == 19); // 代理 TUN（Clash/Meta 等）常用假地址段
                    int score = priority + (isLanPrivate ? 0 : 3) + (isBenchmarkRange ? 20 : 0) + (isUsbRndis ? 12 : 0);
                    if (!candidates.Any(c => c.address == ip))
                    {
                        candidates.Add((score, ip));
                    }
                }
            }

            result.AddRange(candidates.OrderBy(c => c.priority).Select(c => c.address));
        }
        catch
        {
            // 枚举失败时走默认路由兜底
        }

        if (result.Count == 0)
        {
            try
            {
                using var socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
                socket.Connect(new IPEndPoint(IPAddress.Parse("8.8.8.8"), 65530));
                if (socket.LocalEndPoint is IPEndPoint local && !IPAddress.IsLoopback(local.Address))
                {
                    result.Add(local.Address.ToString());
                }
            }
            catch
            {
                // 无默认路由
            }
        }

        if (result.Count == 0)
        {
            result.Add("127.0.0.1");
        }

        return result;
    }

    /// <summary>本机首选 IPv4 地址（优先局域网私网地址，避免被代理 TUN 假地址抢占）；无网络时为 127.0.0.1。</summary>
    public static string GetPrimaryAddress()
    {
        IReadOnlyList<string> list = GetIPv4Addresses();
        return list.Count > 0 ? list[0] : "127.0.0.1";
    }

    /// <summary>发现广播目标：受限广播 255.255.255.255 + 各 IPv4 网卡的子网定向广播地址。</summary>
    public static IReadOnlyList<IPAddress> GetBroadcastAddresses()
    {
        var list = new List<IPAddress> { IPAddress.Broadcast };
        try
        {
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up || nic.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                {
                    continue;
                }

                foreach (var ua in nic.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork || ua.IPv4Mask == null)
                    {
                        continue;
                    }

                    byte[] ip = ua.Address.GetAddressBytes();
                    byte[] mask = ua.IPv4Mask.GetAddressBytes();
                    if (mask.Length != 4)
                    {
                        continue;
                    }

                    var broadcast = new byte[4];
                    bool hasHostBits = false;
                    for (int i = 0; i < 4; i++)
                    {
                        broadcast[i] = (byte)(ip[i] | (byte)~mask[i]);
                        if (mask[i] != 255)
                        {
                            hasHostBits = true;
                        }
                    }

                    if (!hasHostBits)
                    {
                        continue;
                    }

                    var addr = new IPAddress(broadcast);
                    if (!list.Contains(addr))
                    {
                        list.Add(addr);
                    }
                }
            }
        }
        catch
        {
            // 仅使用 255.255.255.255
        }

        return list;
    }

    /// <summary>把 WinRT 蓝牙地址（ulong，低 48 位）格式化为 AA:BB:CC:DD:EE:FF；0 返回空串。</summary>
    public static string FormatBluetoothAddress(ulong address)
    {
        if (address == 0) return string.Empty;
        var parts = new string[6];
        for (int i = 0; i < 6; i++)
        {
            parts[5 - i] = ((address >> (8 * i)) & 0xFF).ToString("X2");
        }
        return string.Join(":", parts);
    }

    /// <summary>
    /// 二维码配对 URI：phonebridge://pair?ip=...&amp;port=...&amp;pin=...&amp;id=...&amp;name=...[&amp;bt=...&amp;btn=...]
    /// （pin 为空省略，name/btn 做 URL 编码；bt=电脑蓝牙适配器 MAC，btn=电脑蓝牙名称，手机扫码后可选择 Wi-Fi 局域网或蓝牙连接）。
    /// </summary>
    public static string BuildPairingUri(string ip, int port, string? pin, string serverId, string name,
        string? btMac = null, string? btName = null)
    {
        var sb = new System.Text.StringBuilder(160);
        sb.Append("phonebridge://pair?ip=").Append(Uri.EscapeDataString(ip ?? string.Empty));
        sb.Append("&port=").Append(port);
        if (!string.IsNullOrEmpty(pin))
        {
            sb.Append("&pin=").Append(Uri.EscapeDataString(pin));
        }

        sb.Append("&id=").Append(Uri.EscapeDataString(serverId ?? string.Empty));
        sb.Append("&name=").Append(Uri.EscapeDataString(name ?? string.Empty));
        if (!string.IsNullOrEmpty(btMac))
        {
            sb.Append("&bt=").Append(Uri.EscapeDataString(btMac));
        }

        if (!string.IsNullOrEmpty(btName))
        {
            sb.Append("&btn=").Append(Uri.EscapeDataString(btName));
        }

        return sb.ToString();
    }
}

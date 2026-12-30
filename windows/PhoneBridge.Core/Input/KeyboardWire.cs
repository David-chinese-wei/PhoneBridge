using System.Buffers.Binary;
using System.Text;

namespace PhoneBridge.Core.Input;

public enum KeyboardAction : byte
{
    Text = 1,
    KeyDown = 2,
    KeyUp = 3,
    KeyTap = 4,
}

/// <summary>
/// 电脑键盘线协议 v1（小端，与 Android trackpad/KeyboardPacket.java 严格一致）：
/// byte0 = 1 (version)
/// byte1 = kind：1=Text（UTF-8 提交文本），2=KeyDown，3=KeyUp，4=KeyTap
/// byte2 = mods：bit0 Ctrl(1)、bit1 Shift(2)、bit2 Alt(4)、bit3 Win(8)，用于快捷键/粘滞修饰键一次性组合
/// byte3 = 0 (reserved)
/// byte4..7 = int32 LE vkCode：Windows 虚拟键码 VK（0x01..0xFE，如 VK_BACK=0x08、VK_RETURN=0x0D、字母 'A'=0x41）；Text 帧为 0
/// kind=1 时 byte8..end 为 UTF-8 编码文本（单帧 ≤ 2048 字节，超出由手机端按 Unicode 码点安全分片）。
/// 帧类型 MessageTypes.Keyboard (0x62)，channel = Channels.Control (0)。
/// </summary>
public static class KeyboardWire
{
    public const byte Version = 1;
    public const int HeaderSize = 8;
    public const int MaxTextBytes = 2048;

    public const byte ModCtrl = 1;
    public const byte ModShift = 2;
    public const byte ModAlt = 4;
    public const byte ModWin = 8;

    // 常用 Windows 虚拟键码（供调用方与测试引用）
    public const int VkBack = 0x08;
    public const int VkTab = 0x09;
    public const int VkReturn = 0x0D;
    public const int VkShift = 0x10;
    public const int VkControl = 0x11;
    public const int VkMenu = 0x12;
    public const int VkEscape = 0x1B;
    public const int VkSpace = 0x20;
    public const int VkPrior = 0x21;
    public const int VkNext = 0x22;
    public const int VkEnd = 0x23;
    public const int VkHome = 0x24;
    public const int VkLeft = 0x25;
    public const int VkUp = 0x26;
    public const int VkRight = 0x27;
    public const int VkDown = 0x28;
    public const int VkDelete = 0x2E;
    public const int VkLWin = 0x5B;

    private static readonly UTF8Encoding StrictUtf8 = new(encoderShouldEmitUTF8Identifier: false, throwOnInvalidBytes: true);

    public static byte[] EncodeText(string text)
    {
        if (string.IsNullOrEmpty(text)) throw new ArgumentException("文本不能为空", nameof(text));
        byte[] utf8 = Encoding.UTF8.GetBytes(text);
        if (utf8.Length > MaxTextBytes) throw new ArgumentException($"单帧文本超过 {MaxTextBytes} 字节", nameof(text));

        byte[] data = new byte[HeaderSize + utf8.Length];
        WriteHeader(data, (byte)KeyboardAction.Text, 0, 0);
        utf8.CopyTo(data.AsSpan(HeaderSize));
        return data;
    }

    public static byte[] EncodeKey(KeyboardAction kind, int vkCode, byte mods = 0)
    {
        if (kind == KeyboardAction.Text || (byte)kind < 2 || (byte)kind > 4)
            throw new ArgumentOutOfRangeException(nameof(kind));
        if (vkCode < 1 || vkCode > 0xFE) throw new ArgumentOutOfRangeException(nameof(vkCode));

        byte[] data = new byte[HeaderSize];
        WriteHeader(data, (byte)kind, mods, vkCode);
        return data;
    }

    private static void WriteHeader(Span<byte> data, byte kind, byte mods, int vkCode)
    {
        data[0] = Version;
        data[1] = kind;
        data[2] = (byte)(mods & 0x0F);
        data[3] = 0;
        BinaryPrimitives.WriteInt32LittleEndian(data.Slice(4, 4), vkCode);
    }

    public static bool TryDecode(ReadOnlySpan<byte> data, out KeyboardEvent evt)
    {
        evt = default;
        if (data.Length < HeaderSize || data[0] != Version) return false;
        byte kindByte = data[1];
        if (kindByte < 1 || kindByte > 4) return false;
        byte mods = (byte)(data[2] & 0x0F);
        int vk = BinaryPrimitives.ReadInt32LittleEndian(data.Slice(4, 4));

        if (kindByte == (byte)KeyboardAction.Text)
        {
            if (data.Length <= HeaderSize || data.Length > HeaderSize + MaxTextBytes) return false;
            try
            {
                string text = StrictUtf8.GetString(data.Slice(HeaderSize));
                if (text.Length == 0) return false;
                evt = new KeyboardEvent(KeyboardAction.Text, mods, 0, text);
                return true;
            }
            catch (DecoderFallbackException)
            {
                return false;
            }
        }

        if (vk < 1 || vk > 0xFE) return false;
        evt = new KeyboardEvent((KeyboardAction)kindByte, mods, vk, "");
        return true;
    }
}

public readonly record struct KeyboardEvent(KeyboardAction Action, byte Mods, int VkCode, string Text);

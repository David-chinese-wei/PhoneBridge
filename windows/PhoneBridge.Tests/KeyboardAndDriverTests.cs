using System.Text;
using PhoneBridge.Core.Input;
using Xunit;

namespace PhoneBridge.Tests;

public class KeyboardAndDriverTests
{
    [Fact]
    public void Keyboard_wire_text_utf8_matches_java_fixture()
    {
        byte[] bytes = KeyboardWire.EncodeText("你好");
        Assert.Equal("0101000000000000e4bda0e5a5bd", Convert.ToHexString(bytes).ToLowerInvariant());

        Assert.True(KeyboardWire.TryDecode(bytes, out KeyboardEvent back));
        Assert.Equal(KeyboardAction.Text, back.Action);
        Assert.Equal("你好", back.Text);
        Assert.Equal((byte)0, back.Mods);
        Assert.Equal(0, back.VkCode);

        Assert.Equal("010100000000000061", Convert.ToHexString(KeyboardWire.EncodeText("a")).ToLowerInvariant());
    }

    [Fact]
    public void Keyboard_wire_key_events_match_java_fixture()
    {
        // Ctrl + C (0x43) 一次性快捷键
        byte[] ctrlC = KeyboardWire.EncodeKey(KeyboardAction.KeyTap, 0x43, KeyboardWire.ModCtrl);
        Assert.Equal("0104010043000000", Convert.ToHexString(ctrlC).ToLowerInvariant());
        Assert.True(KeyboardWire.TryDecode(ctrlC, out KeyboardEvent back));
        Assert.Equal(KeyboardAction.KeyTap, back.Action);
        Assert.Equal(0x43, back.VkCode);
        Assert.Equal(KeyboardWire.ModCtrl, back.Mods);

        // 退格 VK_BACK = 0x08 KeyTap
        Assert.Equal("0104000008000000", Convert.ToHexString(KeyboardWire.EncodeKey(KeyboardAction.KeyTap, 0x08)).ToLowerInvariant());
        // Esc 0x1B KeyDown / KeyUp
        Assert.Equal("010200001b000000", Convert.ToHexString(KeyboardWire.EncodeKey(KeyboardAction.KeyDown, 0x1B)).ToLowerInvariant());
        Assert.Equal("010300001b000000", Convert.ToHexString(KeyboardWire.EncodeKey(KeyboardAction.KeyUp, 0x1B)).ToLowerInvariant());
        // Alt(4) + Left(0x25) 后退
        Assert.Equal("0104040025000000", Convert.ToHexString(KeyboardWire.EncodeKey(KeyboardAction.KeyTap, 0x25, KeyboardWire.ModAlt)).ToLowerInvariant());
    }

    [Fact]
    public void Keyboard_wire_rejects_malformed_packets()
    {
        Assert.False(KeyboardWire.TryDecode(Array.Empty<byte>(), out _));
        Assert.False(KeyboardWire.TryDecode(new byte[] { 2, 1, 0, 0, 0, 0, 0, 0, 0x61 }, out _)); // version != 1
        Assert.False(KeyboardWire.TryDecode(new byte[] { 1, 9, 0, 0, 0, 0, 0, 0 }, out _));         // unknown kind
        Assert.False(KeyboardWire.TryDecode(new byte[] { 1, 4, 0, 0, 0, 0, 0, 0 }, out _));         // vk = 0 invalid for key
        Assert.False(KeyboardWire.TryDecode(new byte[] { 1, 1, 0, 0, 0, 0, 0, 0 }, out _));         // empty text
        Assert.False(KeyboardWire.TryDecode(new byte[] { 1, 1, 0, 0, 0, 0, 0, 0, 0xFF, 0xFE }, out _)); // invalid UTF-8
        Assert.False(KeyboardWire.TryDecode(new byte[] { 1, 4, 0, 0, 0xFF, 0xFF, 0xFF, 0x7F }, out _)); // huge vk
    }

    [Fact]
    public void Ptp_input_report_layout_matches_hid_descriptor()
    {
        var contacts = new List<(int Slot, float X, float Y)>
        {
            (0, 0.5f, 0.25f),
            (2, 1.0f, 0f),
        };
        byte[] r = TouchpadDriverClient.BuildPtpReport(contacts, out ushort scan);
        Assert.Equal(35, r.Length);
        Assert.Equal(1, r[0]); // Report ID 1

        // 槽位 0：flags=TipSwitch(1), contactId=0, X=32768 (0x8000), Y=16384 (0x4000)
        Assert.Equal(0x01, r[1]);
        Assert.Equal(0, r[2]);
        Assert.Equal(0x00, r[3]);
        Assert.Equal(0x80, r[4]);
        Assert.Equal(0x00, r[5]);
        Assert.Equal(0x40, r[6]);

        // 槽位 1 未按下，全零
        for (int i = 7; i < 13; i++) Assert.Equal(0, r[i]);

        // 槽位 2：flags=1, contactId=2, X=65535, Y=0
        Assert.Equal(0x01, r[13]);
        Assert.Equal(2, r[14]);
        Assert.Equal(0xFF, r[15]);
        Assert.Equal(0xFF, r[16]);
        Assert.Equal(0x00, r[17]);
        Assert.Equal(0x00, r[18]);

        // 31..32 Scan Time，33 Contact Count = 2，34 Button1 = 0
        Assert.Equal((byte)(scan & 0xFF), r[31]);
        Assert.Equal((byte)(scan >> 8), r[32]);
        Assert.Equal(2, r[33]);
        Assert.Equal(0, r[34]);

        // 全部抬起：ContactCount=0，槽位全部清零
        byte[] empty = TouchpadDriverClient.BuildPtpReport(Array.Empty<(int, float, float)>(), out _);
        Assert.Equal(0, empty[33]);
        Assert.All(empty.Skip(1).Take(30), b => Assert.Equal(0, b));
    }

    [Fact]
    public void Linux_vk_to_key_mapping_covers_common_shortcuts()
    {
        Assert.True(LinuxInputBackendReflection.Map(0x43, out ushort lkC, out _)); // 'C'
        Assert.Equal((ushort)46, lkC);
        Assert.True(LinuxInputBackendReflection.Map(0x11, out ushort lkCtrl, out _)); // VK_CONTROL
        Assert.Equal((ushort)29, lkCtrl);
        Assert.True(LinuxInputBackendReflection.Map(0x1B, out ushort lkEsc, out _));
        Assert.Equal((ushort)1, lkEsc);
    }

    // 通过公开键码映射测试辅助（Internal 类经 InternalsVisibleTo 可访问）
    private static class LinuxInputBackendReflection
    {
        public static bool Map(int vk, out ushort linuxKey, out uint keysym)
        {
            var m = typeof(KeyboardEngine).Assembly.GetType("PhoneBridge.Core.Input.LinuxInputBackend")!
                .GetMethod("TryMapVkToLinux")!;
            object?[] args = { vk, null, null };
            bool ok = (bool)m.Invoke(null, args)!;
            linuxKey = (ushort)(ushort)args[1]!;
            keysym = (uint)args[2]!;
            return ok;
        }
    }

    [Fact]
    public void Engines_initialize_safely_on_current_os()
    {
        using var kb = new KeyboardEngine(enabled: false);
        kb.HandleWirePacket(KeyboardWire.EncodeText("测试"));
        kb.HandleWirePacket(KeyboardWire.EncodeKey(KeyboardAction.KeyTap, 0x43, KeyboardWire.ModCtrl));
        kb.ReleaseAll();
        Assert.False(string.IsNullOrEmpty(kb.ModeDisplayName));

        using var tp = new TouchpadEngine(enabled: false);
        tp.HandleWirePacket(TouchpadWire.Encode(new List<TouchContact> { new(0, 0.2f, 0.2f) }));
        tp.ReleaseAll();
        Assert.False(string.IsNullOrEmpty(tp.ModeDisplayName));
    }
}

using System.Runtime.InteropServices;

namespace PhoneBridge.Core.Input;

/// <summary>
/// PhoneBridge UMDF2 虚拟精确式触控板驱动（PhoneBridgeTP.dll + 系统 VHF）的用户态客户端。
/// 通过 SetupAPI 枚举 GUID_DEVINTERFACE_PHONEBRIDGE_TP 接口并 CreateFile 打开控制句柄。
/// 按驱动协议：打开句柄后先 ATTACH 取得本句柄独占的虚拟触控板所有权（进程退出/句柄关闭时驱动自动 DETACH 并清理触点），
/// 随后通过 IOCTL_PBTP_SUBMIT 提交 35 字节 PTP Input Report（Report ID 1）。
/// 非 Windows 平台所有方法安全返回失败，不抛 DllNotFoundException。
/// </summary>
public sealed class TouchpadDriverClient : IDisposable
{
    public const uint ProtocolVersion = 1;
    public const uint ExpectedDriverVersion = 0x01020400;
    public const int InputReportLength = 35;
    public const int MaxContacts = 5;

    private const uint IOCTL_PBTP_GET_INFO = 0x0022A100;   // CTL_CODE(0x22, 0x840, BUFFERED, WRITE)
    private const uint IOCTL_PBTP_ATTACH = 0x0022A104;     // 0x841
    private const uint IOCTL_PBTP_SUBMIT = 0x0022A108;     // 0x842
    private const uint IOCTL_PBTP_DETACH = 0x0022A10C;     // 0x843
    private const uint IOCTL_PBTP_RELEASE = 0x0022A110;    // 0x844

    public const int PbTpslotReady = 1;

    private static readonly Guid InterfaceGuid = new(0xb7e4c2a1, 0x3d59, 0x4f68, 0x9c, 0x21, 0x8a, 0x6e, 0x5d, 0x0f, 0x1b, 0x23);

    private IntPtr _handle = InvalidHandleValue;
    private bool _attached;
    private ushort _scanTime;

    private static readonly IntPtr InvalidHandleValue = new(-1);

    public bool IsOpen => _handle != IntPtr.Zero && _handle != InvalidHandleValue;
    public bool IsAttached => _attached && IsOpen;
    public uint DriverVersion { get; private set; }
    public uint DeviceState { get; private set; }
    public uint InputMode { get; private set; }

    /// <summary>仅探测驱动控制接口是否可访问（会临时打开并关闭句柄，不抢占触控板所有权）。</summary>
    public static bool Probe(out string detail)
    {
        detail = "";
        if (!OperatingSystem.IsWindows())
        {
            detail = "非 Windows 系统";
            return false;
        }

        if (!TryOpenInterfaceHandle(out IntPtr h, out string path, out int openErr))
        {
            detail = $"未找到驱动控制接口（Win32 {openErr}）";
            return false;
        }

        try
        {
            if (!QueryInfo(h, out uint proto, out uint drv, out uint state, out uint mode, out int err))
            {
                detail = $"GET_INFO 失败（Win32 {err}）";
                return false;
            }
            detail = $"协议 v{proto}，驱动 0x{drv:X8}，状态 {state}，InputMode={mode}";
            return proto == ProtocolVersion;
        }
        finally
        {
            NativeMethods.CloseHandle(h);
        }
    }

    public bool OpenAndAttach(out string error)
    {
        error = "";
        Close();
        if (!OperatingSystem.IsWindows())
        {
            error = "非 Windows 系统，不使用虚拟触控板驱动";
            return false;
        }

        if (!TryOpenInterfaceHandle(out IntPtr h, out _, out int openErr))
        {
            error = $"未找到触控板驱动接口（错误码 {openErr}）";
            return false;
        }

        if (!QueryInfo(h, out uint proto, out uint drv, out uint state, out uint mode, out int qerr))
        {
            error = $"读取驱动信息失败（错误码 {qerr}）";
            NativeMethods.CloseHandle(h);
            return false;
        }

        if (proto != ProtocolVersion)
        {
            error = $"驱动协议版本不兼容（{proto} != {ProtocolVersion}）";
            NativeMethods.CloseHandle(h);
            return false;
        }

        uint slotState = 0;
        IntPtr outBuf = Marshal.AllocHGlobal(8);
        try
        {
            if (!NativeMethods.DeviceIoControl(h, IOCTL_PBTP_ATTACH, IntPtr.Zero, 0, outBuf, 8, out uint written, IntPtr.Zero) || written < 8)
            {
                error = $"ATTACH IOCTL 调用失败（Win32 {Marshal.GetLastWin32Error()}）";
                NativeMethods.CloseHandle(h);
                return false;
            }

            slotState = (uint)Marshal.ReadInt32(outBuf, 0);
            int status = Marshal.ReadInt32(outBuf, 4);
            if (slotState != PbTpslotReady || status < 0)
            {
                error = $"驱动拒绝挂载触控板（状态 {slotState}，NTSTATUS 0x{(uint)status:X8}，可能被其他实例占用）";
                NativeMethods.CloseHandle(h);
                return false;
            }
        }
        finally
        {
            Marshal.FreeHGlobal(outBuf);
        }

        _handle = h;
        _attached = true;
        DriverVersion = drv;
        DeviceState = slotState;
        InputMode = mode;
        _scanTime = (ushort)(Environment.TickCount & 0xFFFF);
        return true;
    }

    public bool QueryInfoLive(out uint state, out uint inputMode)
    {
        state = inputMode = 0;
        if (!IsOpen) return false;
        if (!QueryInfo(_handle, out _, out _, out state, out inputMode, out _)) return false;
        return true;
    }

    private static bool QueryInfo(IntPtr h, out uint proto, out uint drv, out uint state, out uint mode, out int err)
    {
        proto = drv = state = mode = 0;
        err = 0;
        IntPtr outBuf = Marshal.AllocHGlobal(16);
        try
        {
            for (int i = 0; i < 16; i++) Marshal.WriteByte(outBuf, i, 0);
            if (!NativeMethods.DeviceIoControl(h, IOCTL_PBTP_GET_INFO, IntPtr.Zero, 0, outBuf, 16, out uint written, IntPtr.Zero) || written < 16)
            {
                err = Marshal.GetLastWin32Error();
                return false;
            }
            proto = (uint)Marshal.ReadInt32(outBuf, 0);
            drv = (uint)Marshal.ReadInt32(outBuf, 4);
            state = (uint)Marshal.ReadInt32(outBuf, 8);
            mode = (uint)Marshal.ReadInt32(outBuf, 12);
            return true;
        }
        finally
        {
            Marshal.FreeHGlobal(outBuf);
        }
    }

    /// <summary>
    /// 从归一化触点（0..1，最多 5 点，使用稳定槽位索引 slot 0..4）构造并提交 PTP 输入报告。
    /// contacts：每项 (Slot, X, Y)，只包含当前屏幕上的触点；未在列表中的槽位发送全零抬起槽位。
    /// </summary>
    public bool SubmitContacts(IReadOnlyList<(int Slot, float X, float Y)> contacts)
    {
        if (!IsAttached) return false;
        byte[] report = BuildPtpReport(contacts, out ushort scan);
        _scanTime = scan;
        return SubmitRawReport(report);
    }

    public bool ReleaseContacts()
    {
        if (!IsAttached) return false;
        // 先发一帧所有触点释放报告，再请求驱动发中性帧，双保险避免卡触
        SubmitRawReport(BuildPtpReport(Array.Empty<(int, float, float)>(), out ushort scan));
        _scanTime = scan;
        return NativeMethods.DeviceIoControl(_handle, IOCTL_PBTP_RELEASE, IntPtr.Zero, 0, IntPtr.Zero, 0, out _, IntPtr.Zero);
    }

    public bool SubmitRawReport(byte[] report35)
    {
        if (!IsOpen || report35.Length != InputReportLength) return false;
        byte[] req = new byte[8 + 512]; // sizeof(PBTP_SUBMIT_REQUEST) with #pragma pack(1) = 520
        BitConverter.GetBytes(ProtocolVersion).CopyTo(req, 0);
        BitConverter.GetBytes((uint)report35.Length).CopyTo(req, 4);
        Buffer.BlockCopy(report35, 0, req, 8, report35.Length);

        IntPtr inBuf = Marshal.AllocHGlobal(req.Length);
        try
        {
            Marshal.Copy(req, 0, inBuf, req.Length);
            return NativeMethods.DeviceIoControl(_handle, IOCTL_PBTP_SUBMIT, inBuf, (uint)req.Length, IntPtr.Zero, 0, out _, IntPtr.Zero);
        }
        finally
        {
            Marshal.FreeHGlobal(inBuf);
        }
    }

    /// <summary>
    /// 纯函数：构造 35 字节 PTP Input Report（字节布局与 tools/gen_ptp_descriptor.py 完全一致）。
    /// byte0=ReportId(1)；每槽位 6B：flags(TipSwitch=bit0)、ContactId、X uint16 LE、Y uint16 LE；
    /// byte31..32=ScanTime uint16 LE（非 0 且单调递增由调用方/驱动保证）；byte33=ContactCount；byte34=Button1(0)。
    /// </summary>
    public static byte[] BuildPtpReport(IReadOnlyList<(int Slot, float X, float Y)> contacts, out ushort scanTime)
    {
        byte[] r = new byte[InputReportLength];
        r[0] = 1;

        int active = 0;
        bool[] usedSlot = new bool[MaxContacts];
        foreach (var (slot, x, y) in contacts)
        {
            if (slot < 0 || slot >= MaxContacts || usedSlot[slot]) continue;
            usedSlot[slot] = true;
            int off = 1 + slot * 6;
            r[off] = 0x01; // TipSwitch=1, Confidence=0
            r[off + 1] = (byte)slot;
            ushort ux = (ushort)Math.Clamp((int)Math.Round(Clamp01(x) * 65535.0, MidpointRounding.AwayFromZero), 0, 65535);
            ushort uy = (ushort)Math.Clamp((int)Math.Round(Clamp01(y) * 65535.0, MidpointRounding.AwayFromZero), 0, 65535);
            r[off + 2] = (byte)(ux & 0xFF);
            r[off + 3] = (byte)(ux >> 8);
            r[off + 4] = (byte)(uy & 0xFF);
            r[off + 5] = (byte)(uy >> 8);
            active++;
        }

        r[33] = (byte)active;
        ushort next = (ushort)(Environment.TickCount & 0xFFFF);
        if (next == 0) next = 1;
        r[31] = (byte)(next & 0xFF);
        r[32] = (byte)(next >> 8);
        scanTime = next;
        return r;
    }

    private static float Clamp01(float v) => float.IsNaN(v) ? 0f : Math.Clamp(v, 0f, 1f);

    private static bool TryOpenInterfaceHandle(out IntPtr handle, out string path, out int error)
    {
        handle = InvalidHandleValue;
        path = "";
        error = 0;

        Guid guid = InterfaceGuid;
        IntPtr set = NativeMethods.SetupDiGetClassDevs(ref guid, IntPtr.Zero, IntPtr.Zero,
            NativeMethods.DIGCF_PRESENT | NativeMethods.DIGCF_DEVICEINTERFACE);
        if (set == IntPtr.Zero || set == InvalidHandleValue)
        {
            error = Marshal.GetLastWin32Error();
            return false;
        }

        try
        {
            for (uint i = 0; ; i++)
            {
                var iface = NativeMethods.SP_DEVICE_INTERFACE_DATA.Create();
                if (!NativeMethods.SetupDiEnumDeviceInterfaces(set, IntPtr.Zero, ref guid, i, ref iface))
                {
                    error = Marshal.GetLastWin32Error();
                    break;
                }

                NativeMethods.SetupDiGetDeviceInterfaceDetail(set, ref iface, IntPtr.Zero, 0, out uint reqSize, IntPtr.Zero);
                if (reqSize == 0 || reqSize > 65536) continue;

                IntPtr detail = Marshal.AllocHGlobal((int)reqSize);
                try
                {
                    Marshal.WriteInt32(detail, IntPtr.Size == 8 ? 8 : 5);
                    if (!NativeMethods.SetupDiGetDeviceInterfaceDetail(set, ref iface, detail, reqSize, out _, IntPtr.Zero))
                        continue;

                    path = Marshal.PtrToStringUni(IntPtr.Add(detail, 4)) ?? "";
                    IntPtr h = NativeMethods.CreateFile(path,
                        NativeMethods.GENERIC_READ | NativeMethods.GENERIC_WRITE,
                        NativeMethods.FILE_SHARE_READ | NativeMethods.FILE_SHARE_WRITE,
                        IntPtr.Zero, NativeMethods.OPEN_EXISTING, 0, IntPtr.Zero);
                    if (h != IntPtr.Zero && h != InvalidHandleValue)
                    {
                        handle = h;
                        return true;
                    }
                    error = Marshal.GetLastWin32Error();
                }
                finally
                {
                    Marshal.FreeHGlobal(detail);
                }
            }
            return false;
        }
        finally
        {
            NativeMethods.SetupDiDestroyDeviceInfoList(set);
        }
    }

    public void DetachAndClose()
    {
        if (IsOpen)
        {
            if (_attached)
            {
                try { ReleaseContacts(); } catch { }
                try { NativeMethods.DeviceIoControl(_handle, IOCTL_PBTP_DETACH, IntPtr.Zero, 0, IntPtr.Zero, 0, out _, IntPtr.Zero); } catch { }
            }
            try { NativeMethods.CloseHandle(_handle); } catch { }
        }
        _handle = IntPtr.Zero;
        _attached = false;
    }

    public void Close() => DetachAndClose();

    public void Dispose() => Close();

    private static class NativeMethods
    {
        public const uint DIGCF_PRESENT = 0x02;
        public const uint DIGCF_DEVICEINTERFACE = 0x10;
        public const uint GENERIC_READ = 0x80000000;
        public const uint GENERIC_WRITE = 0x40000000;
        public const uint FILE_SHARE_READ = 0x01;
        public const uint FILE_SHARE_WRITE = 0x02;
        public const uint OPEN_EXISTING = 3;

        [StructLayout(LayoutKind.Sequential)]
        public struct SP_DEVICE_INTERFACE_DATA
        {
            public uint cbSize;
            public Guid InterfaceClassGuid;
            public uint Flags;
            public IntPtr Reserved;
            public static SP_DEVICE_INTERFACE_DATA Create() => new() { cbSize = (uint)Marshal.SizeOf<SP_DEVICE_INTERFACE_DATA>() };
        }

        [DllImport("setupapi.dll", SetLastError = true)]
        public static extern IntPtr SetupDiGetClassDevs(ref Guid ClassGuid, IntPtr Enumerator, IntPtr hwndParent, uint Flags);

        [DllImport("setupapi.dll", SetLastError = true)]
        public static extern bool SetupDiEnumDeviceInterfaces(IntPtr DeviceInfoSet, IntPtr DeviceInfoData, ref Guid InterfaceClassGuid, uint MemberIndex, ref SP_DEVICE_INTERFACE_DATA DeviceInterfaceData);

        [DllImport("setupapi.dll", SetLastError = true)]
        public static extern bool SetupDiGetDeviceInterfaceDetail(IntPtr DeviceInfoSet, ref SP_DEVICE_INTERFACE_DATA DeviceInterfaceData, IntPtr DeviceInterfaceDetailData, uint DeviceInterfaceDetailDataSize, out uint RequiredSize, IntPtr DeviceInfoData);

        [DllImport("setupapi.dll", SetLastError = true)]
        public static extern bool SetupDiDestroyDeviceInfoList(IntPtr DeviceInfoSet);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        public static extern IntPtr CreateFile(string lpFileName, uint dwDesiredAccess, uint dwShareMode, IntPtr lpSecurityAttributes, uint dwCreationDisposition, uint dwFlagsAndAttributes, IntPtr hTemplateFile);

        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern bool DeviceIoControl(IntPtr hDevice, uint dwIoControlCode, IntPtr lpInBuffer, uint nInBufferSize, IntPtr lpOutBuffer, uint nOutBufferSize, out uint lpBytesReturned, IntPtr lpOverlapped);

        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern bool CloseHandle(IntPtr hObject);
    }
}

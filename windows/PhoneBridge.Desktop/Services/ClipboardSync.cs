using System.Runtime.InteropServices;

namespace PhoneBridge.Desktop.Services;

/// <summary>
/// Win32 剪贴板纯文本读写（OpenClipboard/GetClipboardData/SetClipboardData）。
/// 不依赖 UI 线程或 STA，可在任意后台线程调用；带重试应对剪贴板被其它程序短暂占用。
/// </summary>
public static class ClipboardSync
{
    private const uint CF_UNICODETEXT = 13;
    private const uint GMEM_MOVEABLE = 0x0002;

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool OpenClipboard(IntPtr hWndNewOwner);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool CloseClipboard();

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool EmptyClipboard();

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr GetClipboardData(uint uFormat);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr SetClipboardData(uint uFormat, IntPtr hMem);

    [DllImport("user32.dll")]
    private static extern bool IsClipboardFormatAvailable(uint format);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr GlobalAlloc(uint uFlags, UIntPtr dwBytes);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr GlobalLock(IntPtr hMem);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GlobalUnlock(IntPtr hMem);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr GlobalFree(IntPtr hMem);

    /// <summary>读取系统剪贴板文本；没有文本或读取失败返回 null。</summary>
    public static string? TryGetText()
    {
        for (int attempt = 0; attempt < 5; attempt++)
        {
            if (!OpenClipboard(IntPtr.Zero))
            {
                Thread.Sleep(15);
                continue;
            }

            try
            {
                if (!IsClipboardFormatAvailable(CF_UNICODETEXT))
                {
                    return null;
                }

                IntPtr h = GetClipboardData(CF_UNICODETEXT);
                if (h == IntPtr.Zero)
                {
                    return null;
                }

                IntPtr p = GlobalLock(h);
                if (p == IntPtr.Zero)
                {
                    return null;
                }

                try
                {
                    return Marshal.PtrToStringUni(p);
                }
                finally
                {
                    GlobalUnlock(h);
                }
            }
            finally
            {
                CloseClipboard();
            }
        }

        return null;
    }

    /// <summary>把文本写入系统剪贴板（会覆盖剪贴板现有内容）。</summary>
    public static bool TrySetText(string text)
    {
        if (text == null)
        {
            return false;
        }

        for (int attempt = 0; attempt < 5; attempt++)
        {
            if (!OpenClipboard(IntPtr.Zero))
            {
                Thread.Sleep(15);
                continue;
            }

            try
            {
                if (!EmptyClipboard())
                {
                    return false;
                }

                int bytes = (text.Length + 1) * 2;
                IntPtr h = GlobalAlloc(GMEM_MOVEABLE, (UIntPtr)bytes);
                if (h == IntPtr.Zero)
                {
                    return false;
                }

                IntPtr p = GlobalLock(h);
                if (p == IntPtr.Zero)
                {
                    GlobalFree(h);
                    return false;
                }

                try
                {
                    if (text.Length > 0)
                    {
                        Marshal.Copy(text.ToCharArray(), 0, p, text.Length);
                    }

                    Marshal.WriteInt16(p, text.Length * 2, 0);
                }
                finally
                {
                    GlobalUnlock(h);
                }

                if (SetClipboardData(CF_UNICODETEXT, h) == IntPtr.Zero)
                {
                    GlobalFree(h);
                    return false;
                }

                // 成功后内存所有权归系统，不能再 GlobalFree
                return true;
            }
            finally
            {
                CloseClipboard();
            }
        }

        return false;
    }
}

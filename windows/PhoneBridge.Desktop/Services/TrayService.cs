using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;
using PhoneBridge.Core.Diagnostics;

namespace PhoneBridge.Desktop.Services;

/// <summary>
/// 系统托盘（WinForms NotifyIcon + ContextMenuStrip）：显示主窗口 / 断开连接 / 退出；
/// 连接与断开时 ShowBalloonTip 气泡提示。
/// </summary>
public sealed class TrayService : IDisposable
{
    private readonly BridgeEngine _engine;
    private readonly MainWindow _window;
    private readonly App _app;
    private readonly NotifyIcon _notifyIcon;
    private readonly ContextMenuStrip _menu;
    private readonly ToolStripMenuItem _disconnectItem;
    private readonly Icon _icon;
    private bool _lastConnected;
    private bool _minimizedTipShown;
    private bool _disposed;

    public TrayService(BridgeEngine engine, MainWindow window, App app)
    {
        _engine = engine;
        _window = window;
        _app = app;

        _menu = new ContextMenuStrip();
        var showItem = new ToolStripMenuItem("显示主窗口");
        showItem.Click += (_, _) => _window.ShowFromTray();
        _disconnectItem = new ToolStripMenuItem("断开连接") { Enabled = false };
        _disconnectItem.Click += async (_, _) =>
        {
            try
            {
                await _engine.DisconnectAsync();
            }
            catch (Exception ex)
            {
                AppLog.Warn($"断开连接失败: {ex.Message}");
            }
        };
        var exitItem = new ToolStripMenuItem("退出");
        exitItem.Click += (_, _) => _app.RequestExit();

        _menu.Items.Add(showItem);
        _menu.Items.Add(_disconnectItem);
        _menu.Items.Add(new ToolStripSeparator());
        _menu.Items.Add(exitItem);

        _icon = CreateTrayIcon();
        _notifyIcon = new NotifyIcon
        {
            Icon = _icon,
            Text = "PhoneBridge",
            Visible = true,
            ContextMenuStrip = _menu,
        };
        _notifyIcon.DoubleClick += (_, _) => _window.ShowFromTray();

        _lastConnected = _engine.IsConnected;
        _engine.StateChanged += OnEngineStateChanged;
        UpdateVisualState(_lastConnected);
    }

    private void OnEngineStateChanged()
    {
        if (_disposed)
        {
            return;
        }

        _window.Dispatcher.BeginInvoke(new Action(() =>
        {
            if (_disposed)
            {
                return;
            }

            bool connected = _engine.IsConnected;
            string name = _engine.RemoteDeviceName;
            string mode = _engine.ConnectionMode;
            if (connected != _lastConnected)
            {
                _lastConnected = connected;
                if (connected)
                {
                    ShowBalloon("已连接", $"已连接 {name}（{mode}）", ToolTipIcon.Info);
                }
                else
                {
                    ShowBalloon("连接已断开", "与手机的会话已结束，继续等待连接", ToolTipIcon.Warning);
                }
            }

            UpdateVisualState(connected);
        }));
    }

    private void UpdateVisualState(bool connected)
    {
        try
        {
            _disconnectItem.Enabled = connected;
            string text = connected ? $"PhoneBridge · 已连接 {_engine.RemoteDeviceName}" : "PhoneBridge · 监听中";
            if (text.Length > 63)
            {
                text = text[..63];
            }

            _notifyIcon.Text = text;
        }
        catch
        {
            // ignore
        }
    }

    private void ShowBalloon(string title, string text, ToolTipIcon icon)
    {
        try
        {
            _notifyIcon.ShowBalloonTip(2800, title, text, icon);
        }
        catch
        {
            // ignore
        }
    }

    /// <summary>关闭窗口最小化到托盘时的首次提示。</summary>
    public void ShowMinimizedToTrayTip()
    {
        if (_minimizedTipShown)
        {
            return;
        }

        _minimizedTipShown = true;
        ShowBalloon("PhoneBridge 仍在后台运行", "点击托盘图标可重新打开主窗口；右键菜单可退出", ToolTipIcon.Info);
    }

    private static Icon CreateTrayIcon()
    {
        using var bitmap = new Bitmap(32, 32);
        using (Graphics g = Graphics.FromImage(bitmap))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.Clear(Color.Transparent);
            using var path = RoundedRect(new RectangleF(1.5f, 1.5f, 29f, 29f), 9f);
            using var brush = new LinearGradientBrush(new Rectangle(0, 0, 32, 32), Color.FromArgb(34, 211, 238), Color.FromArgb(59, 130, 246), 45f);
            g.FillPath(brush, path);
            using var font = new Font("Segoe UI", 12f, FontStyle.Bold, GraphicsUnit.Pixel);
            using var format = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center };
            g.DrawString("PB", font, Brushes.White, new RectangleF(0f, 0.5f, 32f, 32f), format);
        }

        return Icon.FromHandle(bitmap.GetHicon());
    }

    private static GraphicsPath RoundedRect(RectangleF rect, float radius)
    {
        float d = radius * 2f;
        var path = new GraphicsPath();
        path.AddArc(rect.X, rect.Y, d, d, 180, 90);
        path.AddArc(rect.Right - d, rect.Y, d, d, 270, 90);
        path.AddArc(rect.Right - d, rect.Bottom - d, d, d, 0, 90);
        path.AddArc(rect.X, rect.Bottom - d, d, d, 90, 90);
        path.CloseFigure();
        return path;
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        try
        {
            _engine.StateChanged -= OnEngineStateChanged;
        }
        catch
        {
            // ignore
        }

        try
        {
            _notifyIcon.Visible = false;
            _notifyIcon.Dispose();
            _menu.Dispose();
            _icon.Dispose();
        }
        catch
        {
            // ignore
        }
    }
}

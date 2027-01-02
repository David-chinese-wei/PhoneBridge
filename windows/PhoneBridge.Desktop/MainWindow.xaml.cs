using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Desktop.Pages;
using PhoneBridge.Desktop.Services;

namespace PhoneBridge.Desktop;

public partial class MainWindow : Window
{
    private readonly BridgeEngine _engine;
    private readonly OverviewPage _overviewPage;
    private readonly DevicesPage _devicesPage;
    private readonly ProcessesPage _processesPage;
    private readonly SettingsPage _settingsPage;
    private readonly LogsPage _logsPage;
    private readonly MiJiaPage _mijiaPage;
    private readonly UserControl[] _pages;
    private bool _forceClose;

    public MainWindow(BridgeEngine engine)
    {
        _engine = engine;
        InitializeComponent();
        VersionText.Text = "版本 " + PhoneBridge.Core.Protocol.ProtocolConstants.AppVersion;

        _overviewPage = new OverviewPage(engine);
        _devicesPage = new DevicesPage(engine);
        _processesPage = new ProcessesPage(engine);
        _settingsPage = new SettingsPage(engine);
        _logsPage = new LogsPage();
        _mijiaPage = new MiJiaPage(engine);
        _pages = new UserControl[] { _overviewPage, _devicesPage, _processesPage, _settingsPage, _logsPage, _mijiaPage };

        SourceInitialized += OnSourceInitialized;
        Closing += OnWindowClosing;
        NavOverview.IsChecked = true;
    }

    private void OnSourceInitialized(object? sender, EventArgs e)
    {
        try
        {
            IntPtr hwnd = new WindowInteropHelper(this).Handle;
            int dark = 1;
            DwmSetWindowAttribute(hwnd, 20, ref dark, sizeof(int)); // DWMWA_USE_IMMERSIVE_DARK_MODE
            DwmSetWindowAttribute(hwnd, 19, ref dark, sizeof(int)); // 兼容旧版 Windows 10
        }
        catch
        {
            // 非关键外观增强
        }
    }

    [DllImport("dwmapi.dll", PreserveSig = true)]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

    private void Nav_Checked(object sender, RoutedEventArgs e)
    {
        if (PageHost == null || _pages == null)
        {
            return;
        }

        int index = ReferenceEquals(sender, NavDevices) ? 1
            : ReferenceEquals(sender, NavProcess) ? 2
            : ReferenceEquals(sender, NavSettings) ? 3
            : ReferenceEquals(sender, NavLogs) ? 4
            : ReferenceEquals(sender, NavMijia) ? 5
            : 0;
        ShowPage(index);
    }

    private void ShowPage(int index)
    {
        UserControl page = _pages[index];
        PageHost.Content = page;
        try
        {
            switch (page)
            {
                case OverviewPage overview:
                    overview.OnNavigatedTo();
                    break;
                case DevicesPage devices:
                    devices.OnNavigatedTo();
                    break;
                case ProcessesPage processes:
                    processes.OnNavigatedTo();
                    break;
                case SettingsPage settings:
                    settings.OnNavigatedTo();
                    break;
                case LogsPage logs:
                    logs.OnNavigatedTo();
                    break;
                case MiJiaPage mijia:
                    mijia.OnNavigatedTo();
                    break;
            }
        }
        catch (Exception ex)
        {
            AppLog.Warn($"页面切换异常: {ex.Message}");
        }
    }

    /// <summary>从托盘恢复并激活主窗口。</summary>
    public void ShowFromTray()
    {
        try
        {
            if (!IsVisible)
            {
                Show();
            }

            if (WindowState == WindowState.Minimized)
            {
                WindowState = WindowState.Normal;
            }

            Activate();
            Topmost = true;
            Topmost = false;
            Focus();
        }
        catch (Exception ex)
        {
            AppLog.Warn($"恢复主窗口失败: {ex.Message}");
        }
    }

    private void OnWindowClosing(object? sender, CancelEventArgs e)
    {
        if (_forceClose || App.IsExiting)
        {
            return;
        }

        if (_engine.Settings.MinimizeToTrayOnClose)
        {
            e.Cancel = true;
            Hide();
            App.Instance?.OnWindowHiddenToTray();
        }
        else
        {
            e.Cancel = true;
            App.Instance?.RequestExit();
        }
    }

    /// <summary>真正退出时绕过最小化到托盘逻辑。</summary>
    public void ForceClose()
    {
        _forceClose = true;
        try
        {
            Close();
        }
        catch
        {
            // ignore
        }
    }
}

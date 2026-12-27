using System.Windows;
using System.Windows.Threading;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Core.Protocol;
using PhoneBridge.Core.Settings;
using PhoneBridge.Desktop.Services;

namespace PhoneBridge.Desktop;

public partial class App : Application
{
    public static bool IsExiting { get; private set; }

    public static App Instance => (App)Current;

    public BridgeEngine Engine { get; private set; } = null!;

    private TrayService? _tray;
    private MainWindow? _mainWindow;
    private Mutex? _singleInstanceMutex;
    private EventWaitHandle? _showWindowEvent;

    protected override async void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        // 单实例：重复启动时唤醒已运行实例的主窗口（避免两个进程抢同一个端口导致“监听失败”的假象）
        _singleInstanceMutex = new Mutex(true, @"Local\PhoneBridge.SingleInstance", out bool createdNew);
        if (!createdNew)
        {
            try
            {
                using EventWaitHandle? existing = EventWaitHandle.OpenExisting(@"Local\PhoneBridge.ShowWindow");
                existing.Set();
            }
            catch
            {
                // 已运行实例尚未创建唤醒事件时忽略
            }

            try
            {
                _singleInstanceMutex.Dispose();
            }
            catch
            {
                // ignore
            }

            Shutdown();
            return;
        }

        _showWindowEvent = new EventWaitHandle(false, EventResetMode.AutoReset, @"Local\PhoneBridge.ShowWindow");
        var showThread = new Thread(() =>
        {
            while (true)
            {
                try
                {
                    if (!_showWindowEvent.WaitOne())
                    {
                        continue;
                    }
                }
                catch
                {
                    break;
                }

                try
                {
                    Dispatcher.BeginInvoke(new Action(() => _mainWindow?.ShowFromTray()));
                }
                catch
                {
                    // 退出过程中忽略
                }
            }
        })
        {
            IsBackground = true,
            Name = "PhoneBridge-SingleInstance",
        };
        showThread.Start();

        DispatcherUnhandledException += OnDispatcherUnhandledException;
        AppDomain.CurrentDomain.UnhandledException += (_, args) =>
        {
            try
            {
                AppLog.Error("未处理的域异常", args.ExceptionObject as Exception ?? new Exception(args.ExceptionObject?.ToString() ?? "unknown"));
            }
            catch
            {
                // ignore
            }
        };
        TaskScheduler.UnobservedTaskException += (_, args) =>
        {
            try
            {
                AppLog.Error("未观察的任务异常", args.Exception);
            }
            catch
            {
                // ignore
            }

            args.SetObserved();
        };

        try
        {
            AppLog.Initialize();
            AppPaths.EnsureDataDirectory();
            AppLog.Info($"===== PhoneBridge {ProtocolConstants.AppVersion} 启动（{Environment.MachineName} / {Environment.OSVersion}）=====");

            var settingsStore = new SettingsStore();
            AppSettings settings = settingsStore.Load();
            AppLog.Info($"设置已加载: 端口={settings.Port}，PIN={(settings.Pin.Length > 0 ? "已启用" : "未启用")}，本机名称={settings.ServerName}，视频={settings.VideoWidth}x{settings.VideoHeight}@{settings.VideoFps}，麦克风={settings.MicSampleRate}Hz，扬声器回传={settings.SpeakerSampleRate}Hz，虚拟摄像头输出={(settings.VirtualCameraEnabled ? "开" : "关")}");

            var history = new DeviceHistoryStore();
            Engine = new BridgeEngine(settingsStore, settings, history);
            await Engine.StartAsync();

            _mainWindow = new MainWindow(Engine);
            MainWindow = _mainWindow;
            _tray = new TrayService(Engine, _mainWindow, this);
            _mainWindow.Show();
            AppLog.Info("主窗口已显示，托盘图标就绪");
        }
        catch (Exception ex)
        {
            AppLog.Error("应用启动失败", ex);
            try
            {
                MessageBox.Show($"PhoneBridge 启动失败：{ex.Message}\n\n详细信息已写入日志：\n{AppLog.CurrentLogFilePath}", "PhoneBridge", MessageBoxButton.OK, MessageBoxImage.Error);
            }
            catch
            {
                // ignore
            }

            RequestExit();
        }
    }

    private void OnDispatcherUnhandledException(object sender, DispatcherUnhandledExceptionEventArgs e)
    {
        AppLog.Error("未处理的 UI 异常", e.Exception);
        e.Handled = true;
    }

    public void OnWindowHiddenToTray()
    {
        _tray?.ShowMinimizedToTrayTip();
    }

    public void RequestExit()
    {
        if (IsExiting)
        {
            return;
        }

        IsExiting = true;
        try
        {
            _tray?.Dispose();
        }
        catch
        {
            // ignore
        }

        try
        {
            Engine?.StopAsync().Wait(TimeSpan.FromSeconds(5));
        }
        catch
        {
            // ignore
        }

        try
        {
            _mainWindow?.ForceClose();
        }
        catch
        {
            // ignore
        }

        Shutdown();
    }
}

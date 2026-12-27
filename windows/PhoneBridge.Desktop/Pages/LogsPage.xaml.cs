using System.Windows;
using System.Windows.Controls;
using PhoneBridge.Core.Diagnostics;

namespace PhoneBridge.Desktop.Pages;

/// <summary>日志页：查看内存环形日志（最近 1000 条），支持级别筛选、自动滚动、复制与清空。</summary>
public partial class LogsPage : UserControl
{
    private static readonly string[] LevelNames = { "全部", "DEBUG", "INFO", "WARN", "ERROR" };

    public LogsPage()
    {
        InitializeComponent();
        LevelCombo.ItemsSource = LevelNames;
        LevelCombo.SelectedIndex = 0;
        PathText.Text = $"日志文件：{AppLog.CurrentLogFilePath}";
        Loaded += (_, _) => RefreshAll();
        Unloaded += (_, _) => AppLog.EntryAdded -= OnEntryAdded;
    }

    public void OnNavigatedTo()
    {
        AppLog.EntryAdded -= OnEntryAdded;
        AppLog.EntryAdded += OnEntryAdded;
        RefreshAll();
    }

    private void OnEntryAdded(LogEntry entry)
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.BeginInvoke(new Action(() => OnEntryAdded(entry)));
            return;
        }

        if (!PassFilter(entry))
        {
            return;
        }

        LogBox.AppendText(entry.Format() + Environment.NewLine);
        UpdateCount();
        if (AutoScrollCheck.IsChecked == true)
        {
            LogBox.ScrollToEnd();
        }
    }

    private bool PassFilter(LogEntry entry)
    {
        int idx = LevelCombo.SelectedIndex;
        return idx <= 0 || (int)entry.Level == idx - 1;
    }

    private void RefreshAll()
    {
        IReadOnlyList<LogEntry> entries = AppLog.GetEntries();
        var lines = entries.Where(PassFilter).Select(e => e.Format());
        LogBox.Text = string.Join(Environment.NewLine, lines);
        UpdateCount();
        if (AutoScrollCheck.IsChecked == true)
        {
            LogBox.ScrollToEnd();
        }
    }

    private void UpdateCount()
    {
        int shown = LogBox.Text.Length == 0 ? 0 : LogBox.Text.Split('\n').Length;
        CountText.Text = $"显示 {shown} 条 / 缓冲 {AppLog.GetEntries().Count} 条";
    }

    private void Filter_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (IsLoaded)
        {
            RefreshAll();
        }
    }

    private void Copy_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            Clipboard.SetText(LogBox.Text ?? string.Empty);
        }
        catch (Exception ex)
        {
            AppLog.Warn($"复制日志失败: {ex.Message}");
        }
    }

    private void Clear_Click(object sender, RoutedEventArgs e)
    {
        AppLog.Clear();
        LogBox.Clear();
        UpdateCount();
    }
}

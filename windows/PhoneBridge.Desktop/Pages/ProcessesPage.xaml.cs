using System.Collections.ObjectModel;
using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Threading;
using PhoneBridge.Core.Diagnostics;
using PhoneBridge.Desktop.Services;

namespace PhoneBridge.Desktop.Pages;

/// <summary>
/// 进程页：直接复用引擎里的 ProcessSampler（与手机端同一份真实采样），
/// 进入页面后每 2 秒按需刷新一次，离开页面立即停止采样。
/// </summary>
public partial class ProcessesPage : UserControl
{
    private static readonly string[] SortKeys = { "cpu", "mem", "name", "pid" };

    private readonly BridgeEngine _engine;
    private readonly ObservableCollection<ProcessRow> _rows = new();
    private readonly DispatcherTimer _timer;
    private bool _active;
    private bool _sampling;

    public ProcessesPage(BridgeEngine engine)
    {
        _engine = engine;
        InitializeComponent();
        ProcGrid.ItemsSource = _rows;

        SortCombo.Items.Add("CPU 占用");
        SortCombo.Items.Add("内存占用");
        SortCombo.Items.Add("应用名称");
        SortCombo.Items.Add("PID");
        SortCombo.SelectedIndex = 0;

        LimitCombo.Items.Add("50 条");
        LimitCombo.Items.Add("80 条");
        LimitCombo.Items.Add("150 条");
        LimitCombo.Items.Add("300 条");
        LimitCombo.SelectedIndex = 1;

        _timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2) };
        _timer.Tick += (_, _) => RefreshOnce();

        ProcGrid.MouseDoubleClick += (_, _) => ShowDetail();
        Unloaded += (_, _) => StopAuto();
    }

    /// <summary>页面切进来时由主窗口调用。</summary>
    public void OnNavigatedTo()
    {
        _active = true;
        RefreshOnce();
        if (AutoRefreshCheck.IsChecked == true)
        {
            _timer.Start();
        }
    }

    private void StopAuto()
    {
        _active = false;
        _timer.Stop();
    }

    private string CurrentSort => SortKeys[Math.Clamp(SortCombo.SelectedIndex, 0, SortKeys.Length - 1)];

    private int CurrentLimit => LimitCombo.SelectedIndex switch
    {
        0 => 50,
        2 => 150,
        3 => 300,
        _ => 80,
    };

    private void RefreshOnce()
    {
        if (!_active || _sampling)
        {
            return;
        }
        _sampling = true;
        try
        {
            ProcessSampleResult res = _engine.SampleProcesses(CurrentSort, CurrentLimit);
            var selectedPid = (ProcGrid.SelectedItem as ProcessRow)?.Pid;
            _rows.Clear();
            foreach (ProcessEntryDto p in res.Items)
            {
                _rows.Add(new ProcessRow(p));
            }
            if (selectedPid is int pid)
            {
                foreach (ProcessRow r in _rows)
                {
                    if (r.Pid == pid)
                    {
                        ProcGrid.SelectedItem = r;
                        break;
                    }
                }
            }
            SummaryText.Text = $"{res.Items.Count} / {res.Total} 个进程 · {DateTime.Now:HH:mm:ss}";
        }
        catch (Exception ex)
        {
            AppLog.Warn("进程采样失败: " + ex.Message);
            SummaryText.Text = "采样失败：" + ex.Message;
        }
        finally
        {
            _sampling = false;
        }
    }

    private void Sort_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (_active)
        {
            RefreshOnce();
        }
    }

    private void Limit_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (_active)
        {
            RefreshOnce();
        }
    }

    private void Refresh_Click(object sender, RoutedEventArgs e) => RefreshOnce();

    private void Kill_Click(object sender, RoutedEventArgs e)
    {
        if (ProcGrid.SelectedItem is not ProcessRow row)
        {
            MessageBox.Show("请先在列表中选择一个进程。", "结束进程", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        if (row.Protected)
        {
            MessageBox.Show($"「{row.App}」是关键系统进程或 PhoneBridge 自身，已拒绝结束。", "受保护进程",
                MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }
        MessageBoxResult confirm = MessageBox.Show(
            $"确定要结束「{row.App}」（{row.Name}，PID {row.Pid}）吗？\n未保存的数据可能丢失。",
            "结束进程", MessageBoxButton.OKCancel, MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.OK)
        {
            return;
        }
        (bool Ok, string? Error, string Name) r = _engine.KillProcess(row.Pid);
        if (!r.Ok)
        {
            MessageBox.Show(r.Error ?? "结束进程失败", "结束进程", MessageBoxButton.OK, MessageBoxImage.Error);
        }
        else
        {
            AppLog.Info($"结束进程 {r.Name} (PID {row.Pid}) 成功");
        }
        RefreshOnce();
    }

    private void ShowDetail()
    {
        if (ProcGrid.SelectedItem is not ProcessRow row)
        {
            return;
        }
        string started = row.StartedAt > 0
            ? DateTimeOffset.FromUnixTimeSeconds(row.StartedAt).ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss", CultureInfo.CurrentCulture)
            : "未知";
        string msg = $"应用：{row.App}\n进程：{row.Name}\nPID：{row.Pid}\nCPU：{row.CpuText}\n内存：{row.MemText}\n启动：{started}\n状态：{row.StateText}";
        if (!string.IsNullOrWhiteSpace(row.Window))
        {
            msg += "\n窗口：" + row.Window;
        }
        MessageBox.Show(msg, "进程详情", MessageBoxButton.OK, MessageBoxImage.Information);
    }
}

/// <summary>DataGrid 行数据（只做展示格式化，数值全部来自真实采样）。</summary>
public sealed class ProcessRow
{
    public ProcessRow(ProcessEntryDto dto)
    {
        Pid = dto.Pid;
        Name = dto.Name;
        App = string.IsNullOrWhiteSpace(dto.App) ? dto.Name : dto.App;
        Cpu = dto.Cpu;
        MemMb = dto.MemMb;
        StartedAt = dto.StartedAt;
        Window = dto.Window ?? string.Empty;
        Protected = dto.Protected;
    }

    public int Pid { get; }
    public string Name { get; }
    public string App { get; }
    public double Cpu { get; }
    public double MemMb { get; }
    public long StartedAt { get; }
    public string Window { get; }
    public bool Protected { get; }

    public string CpuText => Cpu.ToString("0.0", CultureInfo.CurrentCulture) + "%";

    public string MemText => MemMb >= 1024
        ? (MemMb / 1024.0).ToString("0.00", CultureInfo.CurrentCulture) + " GB"
        : MemMb.ToString("0", CultureInfo.CurrentCulture) + " MB";

    public string StateText => Protected ? "受保护" : "可结束";
}

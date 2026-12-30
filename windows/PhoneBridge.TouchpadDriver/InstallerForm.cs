using System.Diagnostics;

namespace PhoneBridge.TouchpadDriver;

public sealed class InstallerForm : Form
{
    private readonly string? _explicitDriverDir;
    private readonly Label _statusTitle;
    private readonly TextBox _details;
    private readonly Button _btnInstall;
    private readonly Button _btnRepair;
    private readonly Button _btnUninstall;
    private readonly Button _btnRefresh;

    public InstallerForm(string? explicitDriverDir)
    {
        _explicitDriverDir = explicitDriverDir;
        Text = "PhoneBridge 虚拟触控板驱动";
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath) ?? SystemIcons.Application;
        ClientSize = new Size(640, 470);
        MinimumSize = new Size(640, 470);
        StartPosition = FormStartPosition.CenterScreen;
        Font = new Font("Microsoft YaHei UI", 9F, FontStyle.Regular, GraphicsUnit.Point);
        BackColor = Color.FromArgb(16, 20, 17);
        ForeColor = Color.FromArgb(235, 245, 230);

        _statusTitle = new Label
        {
            Text = "正在检查驱动状态…",
            Font = new Font("Microsoft YaHei UI", 12F, FontStyle.Bold),
            AutoSize = false,
            Dock = DockStyle.Top,
            Height = 44,
            TextAlign = ContentAlignment.MiddleLeft,
            Padding = new Padding(16, 0, 0, 0),
            BackColor = Color.FromArgb(28, 36, 30),
        };

        _details = new TextBox
        {
            Multiline = true,
            ReadOnly = true,
            ScrollBars = ScrollBars.Vertical,
            Dock = DockStyle.Fill,
            BackColor = Color.FromArgb(24, 30, 26),
            ForeColor = Color.FromArgb(205, 235, 175),
            BorderStyle = BorderStyle.None,
            Font = new Font("Consolas", 9.5F),
        };
        var detailsHost = new Panel
        {
            Dock = DockStyle.Fill,
            Padding = new Padding(16, 12, 16, 12),
            BackColor = BackColor,
        };
        detailsHost.Controls.Add(_details);

        var bottom = new FlowLayoutPanel
        {
            Dock = DockStyle.Bottom,
            Height = 56,
            FlowDirection = FlowDirection.LeftToRight,
            BackColor = Color.FromArgb(22, 28, 24),
            Padding = new Padding(12, 10, 12, 8),
        };

        _btnInstall = MakeButton("安装驱动", Color.FromArgb(201, 243, 106), Color.FromArgb(16, 24, 14));
        _btnRepair = MakeButton("重新安装 / 修复", Color.FromArgb(55, 70, 60), ForeColor);
        _btnUninstall = MakeButton("卸载驱动", Color.FromArgb(120, 48, 48), ForeColor);
        _btnRefresh = MakeButton("刷新状态", Color.FromArgb(45, 56, 49), ForeColor);

        _btnInstall.Click += (_, _) => RunAction("install");
        _btnRepair.Click += (_, _) => RunAction("repair");
        _btnUninstall.Click += (_, _) => RunAction("uninstall");
        _btnRefresh.Click += (_, _) => RefreshStatus();

        bottom.Controls.AddRange(new Control[] { _btnInstall, _btnRepair, _btnUninstall, _btnRefresh });

        Controls.Add(detailsHost);
        Controls.Add(bottom);
        Controls.Add(_statusTitle);

        Shown += (_, _) => RefreshStatus();
    }

    private static Button MakeButton(string text, Color back, Color fore) => new()
    {
        Text = text,
        Size = new Size(132, 34),
        BackColor = back,
        ForeColor = fore,
        FlatStyle = FlatStyle.Flat,
        Margin = new Padding(4, 0, 4, 0),
        Cursor = Cursors.Hand,
        Font = new Font("Microsoft YaHei UI", 9F, FontStyle.Bold),
    };

    private void RunAction(string mode)
    {
        string verb = mode == "install" ? "安装" : mode == "uninstall" ? "卸载" : "重新安装/修复";
        if (mode != "install")
        {
            var confirm = MessageBox.Show(this,
                mode == "uninstall"
                    ? "确定要卸载 PhoneBridge 虚拟触控板驱动并清理驱动包与证书吗？"
                    : "将先卸载现有驱动包再重新安装，确定继续吗？",
                "确认操作", MessageBoxButtons.OKCancel, MessageBoxIcon.Question);
            if (confirm != DialogResult.OK) return;
        }

        SetButtonsEnabled(false);
        _statusTitle.Text = $"正在{verb}驱动（如需管理员权限请在 UAC 弹窗中允许）…";
        Application.DoEvents();

        string flag = mode == "install" ? "--install" : mode == "uninstall" ? "--uninstall" : "--repair";
        string args = flag;
        if (!string.IsNullOrWhiteSpace(_explicitDriverDir))
            args += $" --driver-dir \"{_explicitDriverDir}\"";

        Task.Run(() => DriverInstaller.RunElevatedSelf(args, out string? err)).ContinueWith(t =>
        {
            if (InvokeRequired)
            {
                BeginInvoke(new Action(() => OnActionDone(t.Result, verb)));
            }
            else
            {
                OnActionDone(t.Result, verb);
            }
        });
    }

    private void OnActionDone(int exitCode, string verb)
    {
        RefreshStatus();
        SetButtonsEnabled(true);
        MessageBox.Show(this,
            exitCode == 0
                ? $"驱动{verb}完成！现在可在 PhoneBridge 手机端开启“电脑触控板”体验多指手势。"
                : exitCode == 1223
                    ? $"{verb}已取消（未授予管理员权限）。"
                    : $"驱动{verb}未完成，退出码 {exitCode}。\n详细日志位于：%ProgramData%\\PhoneBridge\\Logs\\ 下对应的日志文件。",
            "PhoneBridge 驱动",
            MessageBoxButtons.OK,
            exitCode == 0 ? MessageBoxIcon.Information : MessageBoxIcon.Warning);
    }

    private void SetButtonsEnabled(bool enabled)
    {
        _btnInstall.Enabled = enabled;
        _btnRepair.Enabled = enabled;
        _btnUninstall.Enabled = enabled;
        _btnRefresh.Enabled = enabled;
    }

    private void RefreshStatus()
    {
        try
        {
            var installer = new DriverInstaller();
            var st = installer.GetStatus(AppContext.BaseDirectory, _explicitDriverDir);

            _statusTitle.Text = st.IsFullyInstalled
                ? "● 驱动已安装并就绪"
                : st.RootDevNodePresent
                    ? "● 设备已创建，但驱动接口尚未就绪"
                    : "○ 触控板驱动未安装（将使用兼容模式）";
            _statusTitle.ForeColor = st.IsFullyInstalled
                ? Color.FromArgb(201, 243, 106)
                : Color.FromArgb(255, 196, 96);

            string mode = !st.IsSupportedOs
                ? "当前系统不支持该驱动（仅支持 Windows 10 19041+ x64）"
                : st.InterfaceReachable
                    ? $"驱动模式正常（InputMode={st.InputMode}，协议 v{st.ProtocolVersion}）"
                    : st.RootDevNodePresent
                        ? $"驱动接口未就绪：{st.InterfaceError}（请尝试“重新安装 / 修复”）"
                        : "未安装驱动 → 电脑端自动使用 Win11 原生触控注入（Win11）或鼠标模拟（Win10/全平台）";

            _details.Text =
                $"当前工作模式建议：{mode}\r\n" +
                $"------------------------------------------------------------------\r\n" +
                $"操作系统：{st.OsDescription}（支持该驱动：{(st.IsSupportedOs ? "是" : "否")}）\r\n" +
                $"当前权限：{(st.IsAdministrator ? "管理员" : "普通用户（安装时会请求 UAC 提权）")}\r\n" +
                $"驱动包文件：{(st.DriverPackageFound ? $"已找到（{st.DriverDir}）" : "未找到！请确认 touchpad-driver 目录完整")}\r\n" +
                $"签名证书 Root：{(st.CertInRoot ? "已信任" : "未导入")}\r\n" +
                $"签名证书 TrustedPublisher：{(st.CertInTrustedPublisher ? "已信任" : "未导入")}\r\n" +
                $"Root 设备节点：{(st.RootDevNodePresent ? (st.RootDevNodeOk ? "正常" : $"异常（问题码 {st.RootDevNodeProblem}）") : "不存在")}\r\n" +
                $"控制接口 IOCTL：{(st.InterfaceReachable ? $"正常（驱动版本 0x{st.DriverVersion:X8}）" : $"不可用（{st.InterfaceError}）")}\r\n\r\n" +
                "技术说明：\r\n" +
                "• 本驱动为 UMDF2 用户态虚拟 HID 驱动，配合 Windows 自带 VHF（vhf.sys）模拟真正的精确式触控板，支持五指多点触控与系统手势。\r\n" +
                "• 不需要关闭 Secure Boot，也不需要开启测试模式（testsinging）。\r\n" +
                "• 证书为 PhoneBridge 项目自签名证书，安装时会导入“本地计算机→受信任的根证书颁发机构”和“受信任的发布者”，卸载时自动移除。\r\n" +
                "• 安装或卸载后若设备管理器仍有旧设备残留，可点击“重新安装 / 修复”或重启电脑。";
        }
        catch (Exception ex)
        {
            _statusTitle.Text = "检查状态出错";
            _details.Text = ex.ToString();
        }
    }
}

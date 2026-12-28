using System.ComponentModel;

namespace NwtfInstaller;

internal sealed class SetupForm : Form
{
    private readonly ListView disks = new() { Dock = DockStyle.Fill, View = View.Details, FullRowSelect = true, MultiSelect = false, HideSelection = false };
    private readonly Label details = new() { AutoSize = true, Dock = DockStyle.Fill, Margin = new Padding(0, 12, 0, 8) };
    private readonly Label status = new() { AutoSize = true, Dock = DockStyle.Fill, Margin = new Padding(0, 10, 0, 6) };
    private readonly ProgressBar bar = new() { Dock = DockStyle.Fill, Height = 8, Maximum = 100 };
    private readonly RadioButton usb = new() { AutoSize = true, Text = "制作 U 盘（Ventoy）", Margin = new Padding(0, 9, 18, 6) };
    private readonly RadioButton local = new() { AutoSize = true, Text = "本机硬盘（Windows 启动菜单）", Margin = new Padding(0, 9, 12, 6) };
    private readonly Button source = new() { AutoSize = true, Text = "选择本地 ISO…", MinimumSize = new Size(116, 30) };
    private readonly Label hint = new() { AutoSize = true, Margin = new Padding(0, 6, 0, 4) };
    private string? localIso;
    private readonly Button refresh = new() { Text = "刷新", AutoSize = true, MinimumSize = new Size(86, 32) };
    private readonly Button install = new() { Text = "继续…", AutoSize = true, MinimumSize = new Size(144, 32), Enabled = false };
    private bool busy;
    private Disk[] inventory = [];

    public SetupForm(bool startLocal = false)
    {
        Text = "NWTF 社区 PE  ·  Windows 安装器  ·  Beta 3";
        Icon = Icon.ExtractAssociatedIcon(Program.Executable);
        Font = new Font("Microsoft YaHei UI", 9F);
        AutoScaleMode = AutoScaleMode.Dpi;
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = new Size(790, 505);
        MinimumSize = new Size(760, 495);
        local.Checked = startLocal;
        usb.Checked = !startLocal;
        var grid = new TableLayoutPanel { ColumnCount = 1, RowCount = 7, Padding = new Padding(20, 16, 20, 16), Dock = DockStyle.Fill };
        grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        for (int row = 0; row < 7; row++) grid.RowStyles.Add(new RowStyle(row == 2 ? SizeType.Percent : SizeType.AutoSize, row == 2 ? 100 : 0));
        var modes = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true, Margin = Padding.Empty };
        modes.Controls.AddRange([usb, local, source]);
        grid.Controls.Add(modes, 0, 0);
        grid.Controls.Add(hint, 0, 1);
        disks.Margin = new Padding(0, 8, 0, 0);
        grid.Controls.Add(disks, 0, 2);
        grid.Controls.Add(details, 0, 3);
        grid.Controls.Add(status, 0, 4);
        grid.Controls.Add(bar, 0, 5);
        var actions = new FlowLayoutPanel { FlowDirection = FlowDirection.RightToLeft, AutoSize = true, Dock = DockStyle.Fill, WrapContents = false, Padding = new Padding(0, 10, 0, 0) };
        actions.Controls.Add(install);
        actions.Controls.Add(refresh);
        grid.Controls.Add(actions, 0, 6);
        Controls.Add(grid);
        details.MaximumSize = new Size(700, 0);
        status.MaximumSize = new Size(700, 0);
        local.CheckedChanged += async (_, _) => await RefreshDisks();
        source.Click += (_, _) =>
        {
            if (localIso == null)
            {
                using var dialog = new OpenFileDialog { Title = "选择官方 NWTF PE 镜像", Filter = "ISO 镜像|*.iso" };
                if (dialog.ShowDialog(this) != DialogResult.OK) return;
                localIso = dialog.FileName;
            }
            else localIso = null;
            UpdateSelection();
        };
        disks.SelectedIndexChanged += (_, _) => UpdateSelection();
        disks.DoubleClick += (_, _) => { if (install.Enabled) install.PerformClick(); };
        refresh.Click += async (_, _) => await RefreshDisks();
        install.Click += async (_, _) => await BeginInstall();
        Shown += async (_, _) => await RefreshDisks();
        FormClosing += (_, args) => { if (busy) args.Cancel = true; };
        disks.AccessibleName = "部署目标";
        bar.AccessibleName = "安装进度";
    }

    private Disk? Selected => disks.SelectedItems.Count == 1 ? disks.SelectedItems[0].Tag as Disk : null;
    private LocalTarget? Volume => disks.SelectedItems.Count == 1 ? disks.SelectedItems[0].Tag as LocalTarget : null;

    private async Task RefreshDisks()
    {
        SetBusy(true);
        inventory = [];
        Populate();
        ShowProgress(new("正在读取磁盘…"));
        try
        {
            bool checkEncryption = local.Checked && Program.Elevated;
            inventory = await Task.Run(() => Storage.Read(checkEncryption));
            Populate();
            ShowProgress(new(disks.Items.Count > 0 ? "就绪" : local.Checked
                ? "没有可用的本机 NTFS 分区。" : "未找到 U 盘。也可选择上方的「本机硬盘」。", 0));
        }
        catch (Exception error)
        {
            inventory = [];
            Populate();
            if (!Program.Elevated)
                ShowProgress(new("读取磁盘需要管理员权限。请点击右下角的按钮继续。", 0));
            else
            {
                ShowProgress(new("读取磁盘失败", 0));
                MessageBox.Show(this, error.Message, Text, MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }
        finally { SetBusy(false); }
    }

    private void Populate()
    {
        disks.BeginUpdate();
        disks.Clear();
        disks.Columns.Add(local.Checked ? "分区" : "磁盘", 195);
        disks.Columns.Add("总线", 66);
        disks.Columns.Add(local.Checked ? "可用空间" : "容量", 102);
        disks.Columns.Add(local.Checked ? "文件系统" : "盘符", 84);
        disks.Columns.Add("操作", 265);
        if (local.Checked)
        {
            foreach (var target in LocalTarget.Candidates(inventory))
            {
                var part = target.Part;
                string action = target.Installed ? "已安装，可移除" : target.Problem ?? "添加 PE，保留现有文件";
                var item = new ListViewItem([$"{target.Drive}  {part.Label}", target.Disk.Bus,
                    $"{part.Free / 1073741824d:0.0} GiB", part.FileSystem, action]) { Tag = target };
                if (!target.Installed && target.Problem != null) item.ForeColor = SystemColors.GrayText;
                disks.Items.Add(item);
            }
        }
        else foreach (var disk in inventory.Where(disk => disk.IsUsb))
        {
            var item = new ListViewItem([$"{disk.Number} · {disk.Name}", disk.Bus, disk.Capacity, disk.Letters, disk.State]) { Tag = disk };
            if (disk.Problem is not null) item.ForeColor = SystemColors.GrayText;
            disks.Items.Add(item);
        }
        disks.EndUpdate();
        UpdateSelection();
    }

    private void UpdateSelection()
    {
        source.Visible = local.Checked && Program.Elevated;
        source.Text = localIso == null ? "选择本地 ISO…" : "改用在线下载";
        if (local.Checked)
        {
            hint.Text = "在现有 NTFS 分区添加启动文件，保留 Windows 默认启动项。不会格式化或重新分区。";
            var volume = Volume;
            bool installed = volume?.Installed == true;
            string image = localIso == null ? "在线下载官方镜像，约 1.5 GiB" : Path.GetFileName(localIso);
            details.Text = !Program.Elevated ? "请以管理员身份继续，以检查分区加密状态和管理启动项。" :
                volume == null ? $"请选择本机分区。镜像来源：{image}" :
                volume + "\r\n" + (installed ? "移除本机启动项并清理未修改的部署文件。" : volume.Problem ??
                    $"镜像来源：{image}\r\n将创建 {volume.Root}NWTF-PE 和 {volume.Root}Programs。");
            install.Enabled = !busy && (!Program.Elevated || installed || volume is { Problem: null });
            install.Text = !Program.Elevated ? "以管理员身份继续…" : installed ? "移除本机 PE…" : "添加启动项…";
            return;
        }
        hint.Text = "仅显示 USB 磁盘。首次安装 Ventoy 会清空整块目标盘，已有 Ventoy 的磁盘可保留其他文件。";
        var disk = Selected;
        details.Text = disk is null
            ? "尚未选择目标磁盘。"
            : disk.Identity + "\r\n安装时联网读取最新 Release，下载约 1.5 GiB 镜像并校验 SHA-256；安装器本身不内嵌 ISO。";
        install.Enabled = !busy && (!Program.Elevated || disk is { Problem: null });
        install.Text = !Program.Elevated ? "以管理员身份继续…" : disk?.HasVentoy == true ? "添加 v4-preview…" : "安装到此磁盘…";
    }

    private async Task BeginInstall()
    {
        if (!Program.Elevated)
        {
            try { Program.RestartAsAdmin(local.Checked); Close(); }
            catch (Win32Exception error) when (error.NativeErrorCode == 1223) { ShowProgress(new("已取消管理员授权。", 0)); }
            catch (Exception error) { MessageBox.Show(this, error.Message, Text, MessageBoxButtons.OK, MessageBoxIcon.Error); }
            return;
        }

        if (local.Checked)
        {
            if (Volume is not { } target) return;
            bool remove = target.Installed;
            if (!remove && target.Problem != null) return;
            string action = remove ? "移除本机 PE" : "添加本机启动项";
            string message = remove
                ? "从 Windows 启动菜单移除 NWTF PE，并清理此分区中未被修改的部署文件。"
                : $"将在 {target.Root}NWTF-PE 和 {target.Root}Programs 保存启动文件与工具。\r\n" +
                  "启动配置会先备份，再添加 NWTF PE。原超时为 0 秒时改为 8 秒，隐藏的启动菜单会启用。\r\n" +
                  "如系统使用 BitLocker，请先确认可用的恢复密钥。";
            if (MessageBox.Show(this, target + "\r\n\r\n" + message, action, MessageBoxButtons.OKCancel,
                MessageBoxIcon.Information, MessageBoxDefaultButton.Button2) != DialogResult.OK) return;
            await Execute(progress => LocalInstall.Run(target, localIso, remove, progress));
            return;
        }
        if (Selected is not { IsUsb: true, Problem: null } disk) return;
        if (disk.HasVentoy)
        {
            if (MessageBox.Show(this, disk.Identity + "\r\n\r\n联网下载最新镜像。同名 NWTF 镜像会在下载并校验成功后替换，其他文件保留。", "确认目标磁盘",
                MessageBoxButtons.OKCancel, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.OK) return;
        }
        else if (!ConfirmErase(disk)) return;
        await Execute(progress => Install.Run(disk, progress));
    }

    private async Task Execute(Func<IProgress<InstallProgress>, string> operation)
    {
        SetBusy(true);
        var progress = new Progress<InstallProgress>(ShowProgress);
        try
        {
            string result = await Task.Run(() => operation(progress));
            ShowProgress(new("已完成", 100));
            MessageBox.Show(this, result, Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
        }
        catch (Exception error)
        {
            ShowProgress(new("操作未完成", 0));
            MessageBox.Show(this, error.Message, Text, MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
        finally
        {
            SetBusy(false);
            await RefreshDisks();
        }
    }

    private bool ConfirmErase(Disk disk)
    {
        string phrase = $"ERASE {disk.Number}";
        using var form = new Form
        {
            Text = "确认清空整块磁盘", Font = Font, StartPosition = FormStartPosition.CenterParent,
            FormBorderStyle = FormBorderStyle.FixedDialog, MaximizeBox = false, MinimizeBox = false,
            ShowInTaskbar = false, ClientSize = new Size(550, 235), AutoScaleMode = AutoScaleMode.Dpi
        };
        var panel = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 4, Padding = new Padding(16) };
        panel.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        panel.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        panel.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        panel.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        panel.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        panel.Controls.Add(new Label { Text = disk.Identity, AutoSize = true, MaximumSize = new Size(505, 0), Margin = new Padding(0, 0, 0, 12) }, 0, 0);
        panel.Controls.Add(new Label { Text = $"这块磁盘的所有分区和文件都会删除。\r\n确认安装请输入：{phrase}", AutoSize = true, Margin = new Padding(0, 0, 0, 6) }, 0, 1);
        var input = new TextBox { Dock = DockStyle.Fill, AccessibleName = "清空磁盘确认文字" };
        panel.Controls.Add(input, 0, 2);
        var buttons = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft, WrapContents = false, Padding = new Padding(0, 10, 0, 0) };
        var cancel = new Button { Text = "取消", DialogResult = DialogResult.Cancel, AutoSize = true };
        var proceed = new Button { Text = "清空并安装", DialogResult = DialogResult.OK, Enabled = false, AutoSize = true };
        input.TextChanged += (_, _) => proceed.Enabled = input.Text.Equals(phrase, StringComparison.Ordinal);
        buttons.Controls.Add(cancel);
        buttons.Controls.Add(proceed);
        panel.Controls.Add(buttons, 0, 3);
        form.Controls.Add(panel);
        form.AcceptButton = proceed;
        form.CancelButton = cancel;
        form.ActiveControl = input;
        return form.ShowDialog(this) == DialogResult.OK && input.Text.Equals(phrase, StringComparison.Ordinal);
    }

    private void SetBusy(bool value)
    {
        busy = value;
        disks.Enabled = usb.Enabled = local.Enabled = source.Enabled = refresh.Enabled = !busy;
        UpdateSelection();
    }

    private void ShowProgress(InstallProgress progress)
    {
        status.Text = progress.Message;
        bar.Style = progress.Percent.HasValue ? ProgressBarStyle.Continuous : ProgressBarStyle.Marquee;
        if (progress.Percent is int percent) bar.Value = Math.Max(0, Math.Min(100, percent));
    }
}

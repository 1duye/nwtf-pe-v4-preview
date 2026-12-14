using System.ComponentModel;

namespace NwtfInstaller;

internal sealed class SetupForm : Form
{
    private readonly ListView disks = new() { Dock = DockStyle.Fill, View = View.Details, FullRowSelect = true, MultiSelect = false, HideSelection = false };
    private readonly Label details = new() { AutoSize = true, Dock = DockStyle.Fill, Margin = new Padding(0, 12, 0, 8) };
    private readonly Label status = new() { AutoSize = true, Dock = DockStyle.Fill, Margin = new Padding(0, 10, 0, 6) };
    private readonly ProgressBar bar = new() { Dock = DockStyle.Fill, Height = 8, Maximum = 100 };
    private readonly CheckBox internalDisks = new() { AutoSize = true, Text = "显示非系统内置硬盘", Padding = new Padding(0, 5, 0, 0) };
    private readonly Button refresh = new() { Text = "刷新", AutoSize = true, MinimumSize = new Size(86, 32) };
    private readonly Button install = new() { Text = "继续…", AutoSize = true, MinimumSize = new Size(144, 32), Enabled = false };
    private bool busy;
    private Disk[] inventory = [];

    public SetupForm()
    {
        Text = "NWTF 社区 PE v4-preview 安装器";
        Font = new Font("Microsoft YaHei UI", 9F);
        AutoScaleMode = AutoScaleMode.Dpi;
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = new Size(768, 450);
        MinimumSize = new Size(668, 450);
        var grid = new TableLayoutPanel { ColumnCount = 1, RowCount = 7, Padding = new Padding(20, 16, 20, 16), Dock = DockStyle.Fill };
        grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        for (int row = 0; row < 7; row++) grid.RowStyles.Add(new RowStyle(row == 2 ? SizeType.Percent : SizeType.AutoSize, row == 2 ? 100 : 0));
        var heading = new Label { Text = "安装 NWTF 社区 PE v4-preview", Font = new Font(Font, FontStyle.Bold), AutoSize = true, Margin = new Padding(0, 0, 0, 12) };
        grid.Controls.Add(heading, 0, 0);
        grid.Controls.Add(internalDisks, 0, 1);
        disks.Columns.Add("磁盘", 220);
        disks.Columns.Add("总线", 62);
        disks.Columns.Add("容量", 88);
        disks.Columns.Add("盘符", 74);
        disks.Columns.Add("操作", 218);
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
        internalDisks.CheckedChanged += (_, _) => Populate();
        disks.SelectedIndexChanged += (_, _) => UpdateSelection();
        disks.DoubleClick += (_, _) => { if (install.Enabled) install.PerformClick(); };
        refresh.Click += async (_, _) => await RefreshDisks();
        install.Click += async (_, _) => await BeginInstall();
        Shown += async (_, _) => await RefreshDisks();
        FormClosing += (_, args) => { if (busy) args.Cancel = true; };
        disks.AccessibleName = "目标磁盘";
        bar.AccessibleName = "安装进度";
    }

    private Disk? Selected => disks.SelectedItems.Count == 1 ? disks.SelectedItems[0].Tag as Disk : null;

    private async Task RefreshDisks()
    {
        SetBusy(true);
        ShowProgress(new("正在读取磁盘…"));
        try
        {
            inventory = await Task.Run(Storage.Read);
            Populate();
            ShowProgress(new(disks.Items.Count == 0 ? "未找到可显示的目标磁盘。" : "就绪", 0));
        }
        catch (Exception error)
        {
            inventory = [];
            Populate();
            ShowProgress(new("读取磁盘失败", 0));
            MessageBox.Show(this, error.Message, Text, MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
        finally { SetBusy(false); }
    }

    private void Populate()
    {
        disks.BeginUpdate();
        disks.Items.Clear();
        foreach (var disk in inventory.Where(disk => disk.IsUsb || internalDisks.Checked))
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
        var disk = Selected;
        details.Text = disk is null
            ? "尚未选择目标磁盘。"
            : disk.Identity + "\r\n安装时联网读取最新 Release，下载约 1.5 GiB 镜像并校验 SHA-256；安装器本身不内嵌 ISO。";
        install.Enabled = !busy && disk is { Problem: null };
        install.Text = !Program.Elevated ? "以管理员身份继续…" : disk?.HasVentoy == true ? "添加 v4-preview…" : "安装到此磁盘…";
    }

    private async Task BeginInstall()
    {
        if (Selected is not { Problem: null } disk) return;
        if (!Program.Elevated)
        {
            try { Program.RestartAsAdmin(); Close(); }
            catch (Win32Exception error) when (error.NativeErrorCode == 1223) { ShowProgress(new("已取消管理员授权。", 0)); }
            catch (Exception error) { MessageBox.Show(this, error.Message, Text, MessageBoxButtons.OK, MessageBoxIcon.Error); }
            return;
        }

        if (disk.HasVentoy)
        {
            if (MessageBox.Show(this, disk.Identity + "\r\n\r\n联网下载最新镜像。同名 NWTF 镜像会在下载并校验成功后替换，其他文件保留。", "确认目标磁盘",
                MessageBoxButtons.OKCancel, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.OK) return;
        }
        else if (!ConfirmErase(disk)) return;

        SetBusy(true);
        var progress = new Progress<InstallProgress>(ShowProgress);
        try
        {
            string result = await Task.Run(() => Install.Run(disk, progress));
            ShowProgress(new("已完成", 100));
            MessageBox.Show(this, result, Text, MessageBoxButtons.OK, MessageBoxIcon.Information);
        }
        catch (Exception error)
        {
            ShowProgress(new("安装未完成", 0));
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
        disks.Enabled = internalDisks.Enabled = refresh.Enabled = !busy;
        UpdateSelection();
    }

    private void ShowProgress(InstallProgress progress)
    {
        status.Text = progress.Message;
        bar.Style = progress.Percent.HasValue ? ProgressBarStyle.Continuous : ProgressBarStyle.Marquee;
        if (progress.Percent is int percent) bar.Value = Math.Max(0, Math.Min(100, percent));
    }
}

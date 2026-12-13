using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;

namespace NwtfInstaller;

internal sealed class InstallProgress(string message, int? percent = null)
{
    public string Message { get; } = message;
    public int? Percent { get; } = percent;
}

internal static class Install
{
    public static string Run(Disk chosen, IProgress<InstallProgress> progress)
    {
        if (!Program.Elevated) throw new UnauthorizedAccessException("请先以管理员身份打开安装器。");
        using var mutex = new Mutex(false, @"Global\NWTF-PE-v4-preview-Installer");
        bool acquired;
        try { acquired = mutex.WaitOne(0); }
        catch (AbandonedMutexException) { acquired = true; }
        if (!acquired) throw new IOException("另一个 NWTF 安装正在运行。");
        try
        {
            var current = Storage.Recheck(chosen);
            using var bundle = new Bundle(Program.Executable);
            progress.Report(new("正在校验内置 PE 镜像…", 0));
            bundle.VerifyImage(percent => progress.Report(new("正在校验内置 PE 镜像…", percent)));
            if (!current.HasVentoy)
            {
                RejectInstallerDisk(current);
                string installer = bundle.ExtractVentoy(NewWorkDirectory());
                if (VentoyIsRunning()) throw new IOException("请先关闭其他 Ventoy 窗口，再重新安装。");
                current = Storage.Recheck(chosen);
                RejectInstallerDisk(current);
                progress.Report(new("正在初始化目标磁盘并安装 Ventoy…"));
                RunVentoy(installer, current, progress);
                current = WaitForVentoy(current);
            }

            current = Storage.Recheck(current);
            var data = current.Data;
            if (!current.HasVentoy || data is null || !data.HasVolumePath)
                throw new IOException("未找到已确认的 Ventoy 数据分区；没有复制文件。");
            string target = Path.Combine(data.Path, Bundle.ImageName);
            string friendly = (data.Letter.Length == 1 ? data.Letter + @":\" : "磁盘 " + current.Number + " · Ventoy 数据分区 · ") + Bundle.ImageName;
            if (File.Exists(target))
            {
                progress.Report(new("正在核对已有的第四代镜像…"));
                if (Bundle.IsOfficialImage(target)) return "第四代已经在目标盘，无需重复安装。\r\n" + friendly;
                throw new IOException("目标盘已存在不同内容的 NWTF 社区 PE v4-preview 镜像。原文件未覆盖，请先手动重命名或移走它。");
            }
            if (data.Free < Bundle.ImageSize) throw new IOException("Ventoy 数据分区可用容量不足。");
            CopyImage(bundle, target, data.Path, progress);
            return "安装完成，镜像已从目标盘读回并通过 SHA-256 校验。\r\n" + friendly;
        }
        finally
        {
            mutex.ReleaseMutex();
        }
    }

    private static void CopyImage(Bundle bundle, string target, string volume, IProgress<InstallProgress> progress)
    {
        string temporary = Path.Combine(volume, ".nwtf-" + Guid.NewGuid().ToString("N") + ".partial");
        bool created = false;
        try
        {
            using (var stream = new FileStream(temporary, FileMode.CreateNew, FileAccess.Write, FileShare.None, 1024 * 1024, FileOptions.SequentialScan))
            {
                created = true;
                bundle.WriteImage(stream, percent => progress.Report(new("正在写入第四代 PE…", percent)));
                stream.Flush(flushToDisk: true);
            }
            progress.Report(new("正在从目标盘读回校验…"));
            if (!Bundle.IsOfficialImage(temporary)) throw new IOException("目标盘读回校验失败，镜像未发布。");
            File.Move(temporary, target);
            created = false;
        }
        finally
        {
            if (created)
            {
                try { File.Delete(temporary); }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
            }
        }
    }

    private static string NewWorkDirectory()
    {
        string path = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "NWTF-PE-Setup-" + Guid.NewGuid().ToString("N"));
        var security = new DirectorySecurity();
        security.SetAccessRuleProtection(isProtected: true, preserveInheritance: false);
        foreach (var sid in new[] { WellKnownSidType.LocalSystemSid, WellKnownSidType.BuiltinAdministratorsSid })
            security.AddAccessRule(new FileSystemAccessRule(new SecurityIdentifier(sid, null), FileSystemRights.FullControl,
                InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit, PropagationFlags.None, AccessControlType.Allow));
        Directory.CreateDirectory(path, security);
        return path;
    }

    private static void RejectInstallerDisk(Disk target)
    {
        var mount = new StringBuilder(32768);
        if (!GetVolumePathName(Program.Executable, mount, mount.Capacity))
            throw new IOException("无法确认安装器所在分区。请将 EXE 复制到本机系统盘再试。", new Win32Exception());
        string root = mount.ToString();
        var guid = new StringBuilder(80);
        if (!GetVolumeNameForVolumeMountPoint(root, guid, guid.Capacity))
            throw new IOException("无法确认安装器所在分区。请将 EXE 复制到本机系统盘再试。", new Win32Exception());
        if (target.Parts.Any(part => part.Path.Equals(guid.ToString(), StringComparison.OrdinalIgnoreCase) ||
            (part.Letter.Length == 1 && root.Equals(part.Letter + @":\", StringComparison.OrdinalIgnoreCase))))
            throw new IOException("不能清空安装器所在的磁盘。请从本机系统盘运行这个 EXE。");
    }

    private static bool VentoyIsRunning()
    {
        var processes = Process.GetProcesses();
        try { return processes.Any(process => process.ProcessName.StartsWith("Ventoy2Disk", StringComparison.OrdinalIgnoreCase)); }
        finally { foreach (var process in processes) process.Dispose(); }
    }

    private static void RunVentoy(string installer, Disk disk, IProgress<InstallProgress> progress)
    {
        string folder = Path.GetDirectoryName(installer)!;
        var start = new ProcessStartInfo(installer) { WorkingDirectory = folder, UseShellExecute = false, CreateNoWindow = true };
        start.Arguments = "VTOYCLI /I /PhyDrive:" + disk.Number.ToString(System.Globalization.CultureInfo.InvariantCulture);
        if (!disk.IsUsb) start.Arguments += " /NOUSBCheck";
        if (disk.Size >= 2L * 1024 * 1024 * 1024 * 1024 || disk.Style == "GPT") start.Arguments += " /GPT";
        using var process = Process.Start(start) ?? throw new IOException("无法启动 Ventoy。");
        string percentFile = Path.Combine(folder, "cli_percent.txt");
        while (!process.WaitForExit(1000))
        {
            int? percent = int.TryParse(ReadStatus(percentFile), out int value) && value is >= 0 and <= 100 ? value : null;
            progress.Report(new("正在初始化目标磁盘并安装 Ventoy…", percent));
        }
        if (process.ExitCode != 0 || ReadStatus(Path.Combine(folder, "cli_done.txt")) != "0")
            throw new IOException("Ventoy 没有报告安装成功。目标盘可能已修改，请检查磁盘。\r\n日志：" + Path.Combine(folder, "cli_log.txt"));
    }

    private static string? ReadStatus(string path)
    {
        try { return File.ReadAllText(path).Trim(); }
        catch (IOException) { return null; }
    }

    private static Disk WaitForVentoy(Disk target)
    {
        for (int attempt = 0; attempt < 12; attempt++)
        {
            var current = Storage.Read().SingleOrDefault(disk => target.SameDevice(disk));
            if (current is null) throw new IOException("安装后的磁盘身份无法确认。请重新连接磁盘后再打开安装器，勿再次格式化。");
            if (current.HasVentoy && current.Problem is null) return current;
            Thread.Sleep(1000);
        }
        throw new IOException("Ventoy 已报告完成，但 Windows 尚未识别到预期分区。请重新连接磁盘后再打开安装器，勿再次格式化。");
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetVolumePathName(string fileName, StringBuilder volumePathName, int bufferLength);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetVolumeNameForVolumeMountPoint(string mountPoint, StringBuilder volumeName, int bufferLength);
}

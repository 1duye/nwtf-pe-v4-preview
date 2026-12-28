using System.Security.Cryptography;
using System.Security.Principal;
using System.Web.Script.Serialization;

namespace NwtfInstaller;

internal sealed class LocalTarget(Disk disk, Partition partition)
{
    internal const long Required = 2L * 1024 * 1024 * 1024;
    internal Disk Disk { get; } = disk;
    internal Partition Part { get; } = partition;
    internal string Drive => Part.Letter + ":";
    internal string Root => Drive + @"\";
    internal bool Installed => File.Exists(Path.Combine(Root, LocalFiles.Folder, LocalFiles.Marker));
    private string? EncryptionProblem =>
        Part.Decrypted == false ? "此分区启用了 BitLocker，请选择未加密的 NTFS 分区。" :
        Program.Elevated && Part.Decrypted == null ? "未能确认此分区的加密状态，请检查 BitLocker 服务或选择其他分区。" : null;
    internal string? Problem => EncryptionProblem ?? (Part.Free < Required ? "请至少预留 2 GiB 可用空间。" : null);

    public override string ToString() =>
        $"{Drive}  {Part.Label}    ·    磁盘 {Disk.Number}  {Disk.Name}    ·    可用 {Part.Free / 1073741824d:0.0} GiB" +
        (Installed ? "    ·    已安装" : "");

    internal static IEnumerable<LocalTarget> Candidates(IEnumerable<Disk> devices) =>
        from disk in devices
        where disk.InternalBus && !disk.HasVentoy && disk.Style is "MBR" or "GPT"
        from part in disk.Parts
        where part.LocalWritable && part.HasVolumePath && !part.ReadOnly && !part.EfiPartition &&
            part.FileSystem == "NTFS" && part.Letter.Length == 1 && part.Letter[0] is >= 'A' and <= 'Z'
        select new LocalTarget(disk, part);

    internal void Recheck(bool removing, bool staged = false)
    {
        var current = Candidates(Storage.Read(true)).SingleOrDefault(t =>
            Disk.SameDevice(t.Disk) && Disk.SameLayout(t.Disk) && t.Part.Path == Part.Path && t.Drive == Drive);
        if (current == null) throw new IOException("目标分区已改变，请刷新后重新选择。");
        if (!removing && (staged ? current.EncryptionProblem : current.Problem) is string problem)
            throw new IOException(problem);
    }
}

internal static class LocalInstall
{
    internal static string Run(LocalTarget target, string? iso, bool remove, IProgress<InstallProgress> progress) =>
        Install.Exclusive(() =>
        {
            var menu = BootMenu.SystemStore();
            progress.Report(new("正在确认目标分区和启动菜单…"));
            target.Recheck(remove);
            if (remove)
            {
                var saved = LocalFiles.Read(target.Root, target.Part.Path);
                string copy = Backup(menu);
                BootMenu.Rehearse(copy, preview => preview.Remove(target.Drive, saved.Settings));
                progress.Report(new("正在移除 NWTF PE 启动项…"));
                menu.Remove(target.Drive, saved.Settings);
                progress.Report(new("正在核对并移除已安装文件…"));
                bool clean = LocalFiles.Remove(target.Root, saved);
                return "已移除 NWTF PE 启动项。" + (clean ? "已清理部署文件。" : "已保留新增、修改过或占用中的文件。") +
                    "\r\n启动配置备份：" + copy;
            }

            LocalFiles.CheckVacant(target.Root);
            bool uefi = BootMenu.IsUefi();
            var original = menu.Inspect();
            progress.Report(new("正在准备官方 PE 镜像…"));
            var image = iso == null ? ReleaseClient.GetLatest() : ReleaseClient.OfflineImage();
            iso ??= ImageCache.Ensure(image, (message, percent) => progress.Report(new(message, percent)));
            progress.Report(new("正在核验 ISO 的大小和 SHA-256…"));
            using var input = VerifiedInput(iso, image);
            target.Recheck(false);
            LocalFiles.CheckVacant(target.Root);
            string stage = Install.NewWorkDirectory(target.Root);
            bool published = false;
            try
            {
                var files = PeMedia.Extract(input, stage, value => progress.Report(new("正在解包并读回校验 PE 与工具…", value)));
                progress.Report(new("正在记录文件清单并备份启动配置…"));
                var saved = LocalFiles.Record(stage, target.Part.Path, image, original, files);
                target.Recheck(false, staged: true);
                string backup = Backup(menu);
                progress.Report(new("正在用启动配置副本检查兼容性…"));
                BootMenu.Rehearse(backup, preview => preview.Add(target.Drive, uefi, original));
                progress.Report(new("正在添加 NWTF PE 启动项…"));
                try
                {
                    LocalFiles.Publish(stage, target.Root, () => menu.Add(target.Drive, uefi, original));
                    published = true;
                }
                catch (Exception error)
                {
                    throw new IOException(error.Message + "\r\n启动配置备份：" + backup, error);
                }
                return $"已将 {saved.Release} 部署到 {target.Drive}（{(uefi ? "UEFI" : "BIOS")}）。\r\n" +
                    "重启后选择 NWTF PE 即可进入维护环境。\r\n启动配置备份：" + backup;
            }
            finally
            {
                if (!published && Directory.Exists(stage)) LocalFiles.DiscardStage(stage);
            }
        });

    private static string Backup(BootMenu menu)
    {
        string path = Path.Combine(Install.NewWorkDirectory(), "before.bcd");
        menu.Backup(path);
        return path;
    }

    // The very same handle remains open during extraction.
    internal static FileStream VerifiedInput(string path, RemoteImage expected)
    {
        var input = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 1024 * 1024);
        try
        {
            using var hash = SHA256.Create();
            if (input.Length != expected.Size || Bundle.Hex(hash.ComputeHash(input)) != expected.Sha256)
                throw new IOException($"镜像与官方 {expected.ReleaseTag} 不符。请检查文件或改用在线下载。");
            input.Position = 0;
            return input;
        }
        catch { input.Dispose(); throw; }
    }
}

internal static class LocalFiles
{
    internal const string Folder = "NWTF-PE";
    internal const string Marker = "install.json";
    private const string Tools = "Programs";
    private const string ToolMarker = ".nwtf-pe-id";

    internal sealed class Receipt
    {
        public string Volume { get; set; } = "";
        public string Release { get; set; } = "";
        public BootMenu.Settings Settings { get; set; } = new();
        public Dictionary<string, string> Files { get; set; } = new();
    }

    internal static void CheckVacant(string root)
    {
        foreach (string name in new[] { Folder, Tools })
        {
            string path = Path.Combine(root, name);
            if (Directory.Exists(path) || File.Exists(path))
                throw new IOException($"目标已存在 {path}。请先移除旧部署，或选择其他分区。");
        }
        if (Directory.EnumerateFiles(root, "PhoenixPE-UserConfig.*").Any())
            throw new IOException("此分区已有凤凰 PE 自定义启动配置，请选择其他分区。");
    }

    private static void CheckDirectory(string path)
    {
        if ((File.GetAttributes(path) & FileAttributes.ReparsePoint) != 0)
            throw new IOException("部署目录含有链接，已停止处理。");
    }

    private static string Hash(string path)
    {
        using var stream = File.OpenRead(path);
        using var hash = SHA256.Create();
        return Bundle.Hex(hash.ComputeHash(stream));
    }

    internal static Receipt Record(string stage, string volume, RemoteImage image, BootMenu.Settings settings,
        Dictionary<string, string> files)
    {
        var receipt = new Receipt { Volume = volume, Release = image.ReleaseTag, Settings = settings, Files = files };
        if (!receipt.Files.ContainsKey("boot.wim") || !receipt.Files.ContainsKey("boot.sdi") ||
            !receipt.Files.Keys.Any(k => k.StartsWith(Tools + @"\", StringComparison.OrdinalIgnoreCase) && !k.EndsWith(@"\")))
            throw new IOException("镜像缺少启动文件或配套工具。");
        string id = Path.Combine(Tools, ToolMarker);
        using (var marker = new FileStream(Path.Combine(stage, id), FileMode.CreateNew))
            marker.Write(Guid.NewGuid().ToByteArray(), 0, 16);
        files.Add(id, Hash(Path.Combine(stage, id)));
        using var output = new FileStream(Path.Combine(stage, Marker), FileMode.CreateNew);
        var bytes = System.Text.Encoding.UTF8.GetBytes(new JavaScriptSerializer().Serialize(receipt));
        output.Write(bytes, 0, bytes.Length);
        output.Flush(true);
        return receipt;
    }

    internal static Receipt Read(string root, string volume)
    {
        string folder = Path.Combine(root, Folder);
        CheckDirectory(folder);
        var acl = Directory.GetAccessControl(folder);
        if (!acl.AreAccessRulesProtected || !new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null)
            .Equals(acl.GetOwner(typeof(SecurityIdentifier))))
            throw new IOException("部署目录权限已变更，无法确认归属。");
        string path = Path.Combine(folder, Marker);
        if ((File.GetAttributes(path) & FileAttributes.ReparsePoint) != 0 || new FileInfo(path).Length > 2_000_000)
            throw new IOException("无法确认安装记录。");
        var saved = new JavaScriptSerializer().Deserialize<Receipt>(File.ReadAllText(path));
        if (saved == null || saved.Volume != volume || saved.Settings == null || saved.Files == null ||
            !saved.Files.ContainsKey("boot.wim") || !saved.Files.ContainsKey("boot.sdi"))
            throw new IOException("安装记录与目标分区不符。");
        return saved;
    }

    // Only this final step exposes a menu entry, after both directories have moved into place.
    internal static void Publish(string stage, string root, Action register)
    {
        CheckVacant(root);
        string boot = Path.Combine(root, Folder), tools = Path.Combine(root, Tools);
        string nested = Path.Combine(boot, Tools);
        Directory.Move(stage, boot);
        bool moved = false;
        try
        {
            Directory.Move(nested, tools);
            moved = true;
            register();
        }
        catch (BootCleanupException) { throw; } // Keep files if an entry could still point to them.
        catch
        {
            if (moved) Directory.Move(tools, nested);
            Directory.Move(boot, stage);
            throw;
        }
    }

    internal static bool Remove(string root, Receipt receipt)
    {
        string boot = Path.Combine(root, Folder), tools = Path.Combine(root, Tools);
        CheckDirectory(boot);
        if (Directory.Exists(tools))
        {
            CheckDirectory(tools);
            string marker = Path.Combine(tools, ToolMarker);
            if (File.Exists(marker) && (File.GetAttributes(marker) & FileAttributes.ReparsePoint) == 0 &&
                receipt.Files.TryGetValue(Path.Combine(Tools, ToolMarker), out var expected) && Hash(marker) == expected)
                Clean(tools, Tools + @"\", receipt);
        }
        foreach (var name in new[] { "boot.wim", "boot.sdi" })
            DeleteIfOwned(Path.Combine(boot, name), name, receipt);
        File.Delete(Path.Combine(boot, Marker));
        if (!Directory.EnumerateFileSystemEntries(boot).Any()) Directory.Delete(boot);
        return !Directory.Exists(boot) && !Directory.Exists(tools);
    }

    // Enumerate the actual tree. Never interpret a file name from a receipt as a path to delete.
    private static void Clean(string folder, string prefix, Receipt receipt)
    {
        CheckDirectory(folder);
        foreach (var item in new DirectoryInfo(folder).GetFileSystemInfos())
        {
            if ((item.Attributes & FileAttributes.ReparsePoint) != 0) continue;
            string relative = prefix + item.Name;
            if (item is DirectoryInfo)
            {
                if (receipt.Files.ContainsKey(relative + @"\"))
                    Clean(item.FullName, relative + @"\", receipt);
            }
            else DeleteIfOwned(item.FullName, relative, receipt);
        }
        if (!Directory.EnumerateFileSystemEntries(folder).Any()) Directory.Delete(folder);
    }

    private static void DeleteIfOwned(string path, string key, Receipt receipt)
    {
        if (!receipt.Files.TryGetValue(key, out var expected) || !File.Exists(path)) return;
        try
        {
            if ((File.GetAttributes(path) & FileAttributes.ReparsePoint) == 0 && Hash(path) == expected)
                File.Delete(path);
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    internal static void DiscardStage(string stage)
    {
        CheckDirectory(stage);
        foreach (var item in new DirectoryInfo(stage).GetFileSystemInfos())
        {
            if ((item.Attributes & FileAttributes.ReparsePoint) != 0) continue;
            if (item is DirectoryInfo) DiscardStage(item.FullName);
            else item.Delete();
        }
        Directory.Delete(stage);
    }
}

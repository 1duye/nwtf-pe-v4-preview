using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text.RegularExpressions;

namespace NwtfInstaller;

// Use our own two identifiers. Never copy {current}, edit {ramdiskoptions}, or set a new default.
internal sealed class BootMenu(Func<string, string> run)
{
    internal const string Loader = "{b4d90684-9351-46bb-a3d8-8ee39863f746}";
    internal const string Options = "{ce794304-54b7-4257-a60e-d07272317468}";
    internal const string Title = "NWTF PE";
    internal const string Wim = @"\NWTF-PE\boot.wim";
    internal const string Sdi = @"\NWTF-PE\boot.sdi";
    private const string Manager = "/enum {bootmgr} /v";
    private const int Wait = 8;

    internal static BootMenu SystemStore() => new(Execute);

    // Exercise the same edits against a disposable copy of the export first.
    // The original export is retained for recovery and is never imported automatically.
    internal static void Rehearse(string backup, Action<BootMenu> change)
    {
        string copy = Path.Combine(Path.GetDirectoryName(backup)!, "preview.bcd");
        File.Copy(backup, copy);
        try
        {
            var preview = new BootMenu(args => Execute($"/store \"{copy}\" {args}"));
            change(preview);
        }
        catch (Exception error)
        {
            throw new IOException("启动配置副本检查未通过，未更改系统启动菜单。\r\n" + error.Message, error);
        }
        finally
        {
            try { File.Delete(copy); } catch (IOException) { } catch (UnauthorizedAccessException) { }
        }
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetFirmwareType(out uint type);

    internal static bool IsUefi()
    {
        if (!GetFirmwareType(out var type) || type is not (1 or 2))
            throw new IOException("无法确认本机是 UEFI 还是传统 BIOS，已停止部署。");
        return type == 2;
    }

    private static string Execute(string args)
    {
        var start = new ProcessStartInfo(Path.Combine(Environment.SystemDirectory, "bcdedit.exe"), args)
        {
            WorkingDirectory = Environment.SystemDirectory, UseShellExecute = false,
            CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true
        };
        using var process = Process.Start(start) ?? throw new IOException("无法启动 Windows 启动配置工具。");
        var stdout = process.StandardOutput.ReadToEndAsync();
        var stderr = process.StandardError.ReadToEndAsync();
        if (!process.WaitForExit(30000))
        {
            process.Kill();
            process.WaitForExit();
            throw new IOException("Windows 启动配置工具超时，请检查启动菜单。");
        }
        string text = stdout.GetAwaiter().GetResult().Trim();
        string error = stderr.GetAwaiter().GetResult().Trim();
        if (process.ExitCode != 0) throw new IOException($"启动配置失败 ({args.Split(' ')[0]})。\r\n{text} {error}".Trim());
        return text;
    }

    private static bool Contains(string text, string expected) =>
        text.IndexOf(expected, StringComparison.OrdinalIgnoreCase) >= 0;

    private static string Field(string text, string name) =>
        Regex.Match(text, $@"(?im)^[ \t]*{name}[ \t]+(\S+)").Groups[1].Value;

    private static bool Matches(string text, string name, string value) =>
        Regex.IsMatch(text, $@"(?im)^[ \t]*{name}[ \t]+{Regex.Escape(value)}[ \t]*\r?$");

    private static bool Listed(string text) =>
        Contains(Regex.Match(text, @"(?im)^[ \t]*displayorder[ \t]+\{[\da-f-]+\}(?:\s+\{[\da-f-]+\})*").Value, Loader);

    private static string DefaultId(string manager)
    {
        string id = Field(manager, "default");
        if (!Guid.TryParseExact(id, "B", out _) || Contains(id, Loader) || Contains(id, Options))
            throw new IOException("无法确认原有默认启动项，或 NWTF PE 已被设为默认。请先将 Windows 设为默认启动项。");
        return id;
    }

    internal void Backup(string path)
    {
        run($"/export \"{path}\"");
        if (!File.Exists(path) || new FileInfo(path).Length < 4096)
            throw new IOException("Windows 启动配置未能备份，已停止。");
    }

    internal sealed class Settings
    {
        public string Default { get; set; } = "";
        public bool ExtendTimeout { get; set; }
        public bool ShowMenu { get; set; }
    }

    internal Settings Inspect()
    {
        string all = run("/enum all /v");
        if (Contains(all, Loader) || Contains(all, Options))
            throw new IOException("本机已有 NWTF PE 启动项。请先在原分区移除，再安装。");
        string manager = run(Manager);
        string visible = Field(manager, "displaybootmenu").ToLowerInvariant();
        if (!int.TryParse(Field(manager, "timeout"), out int timeout) || timeout < 0 ||
            visible is not ("" or "yes" or "no" or "是" or "否" or "true" or "false" or "0" or "1"))
            throw new IOException("无法读取 Windows 启动菜单设置，已停止部署。");
        return new Settings { Default = DefaultId(manager), ExtendTimeout = timeout == 0,
            ShowMenu = visible is "no" or "否" or "false" or "0" };
    }

    internal void Add(string drive, bool uefi, Settings original)
    {
        if (!Regex.IsMatch(drive, "^[A-Z]:$")) throw new ArgumentException(nameof(drive));
        var current = Inspect();
        if (current.Default != original.Default || current.ExtendTimeout != original.ExtendTimeout || current.ShowMenu != original.ShowMenu)
            throw new IOException("启动菜单刚刚发生变化，请重新操作。");
        bool options = false, loader = false, timeout = false, visible = false;
        try
        {
            run($"/create {Options} /device");
            options = true;
            run($"/set {Options} ramdisksdidevice partition={drive}");
            run($"/set {Options} ramdisksdipath {Sdi}");
            run($"/create {Loader} /d \"{Title}\" /application osloader");
            loader = true;
            string ramdisk = $"ramdisk=[{drive}]{Wim},{Options}";
            string path = @"\Windows\System32\Boot\winload." + (uefi ? "efi" : "exe");
            foreach (var value in new[] { $"device {ramdisk}", $"osdevice {ramdisk}", $"path {path}",
                @"systemroot \Windows", "winpe yes", "detecthal yes", "inherit {bootloadersettings}" })
                run($"/set {Loader} {value}");

            VerifyOwnership(drive, true, true);
            if (original.ExtendTimeout) { run($"/timeout {Wait}"); timeout = true; }
            if (original.ShowMenu) { run("/set {bootmgr} displaybootmenu yes"); visible = true; }
            run($"/displayorder {Loader} /addlast");
            string result = run(Manager);
            if (!Listed(result) || DefaultId(result) != original.Default ||
                (timeout && Field(result, "timeout") != Wait.ToString()))
                throw new IOException("启动菜单读回检查失败。");
        }
        catch (Exception failure)
        {
            try
            {
                if (loader) run($"/delete {Loader} /cleanup");
                if (options && Contains(run("/enum all /v"), Options)) run($"/delete {Options} /nocleanup");
                RestoreMenu(timeout, visible);
            }
            catch (Exception undo)
            {
                throw new BootCleanupException($"启动菜单未能完整回滚。{failure.Message}\r\n{undo.Message}");
            }
            throw;
        }
    }

    private void RestoreMenu(bool timeout, bool visible)
    {
        if (!timeout && !visible) return;
        string manager = run(Manager);
        if (timeout && Field(manager, "timeout") == Wait.ToString()) run("/timeout 0");
        if (visible && Field(manager, "displaybootmenu").ToLowerInvariant() is "yes" or "是" or "true" or "1")
            run("/set {bootmgr} displaybootmenu no");
    }

    private void VerifyOwnership(string drive, bool loader, bool options)
    {
        if (loader)
        {
            string entry = run($"/enum {Loader} /v");
            string ramdisk = $"ramdisk=[{drive}]{Wim},{Options}";
            if (!Matches(entry, "description", Title) || !Matches(entry, "device", ramdisk) ||
                !Matches(entry, "osdevice", ramdisk))
                throw new IOException("启动项不属于所选分区，已停止操作。");
        }
        if (options)
        {
            string entry = run($"/enum {Options} /v");
            if (!Matches(entry, "ramdisksdipath", Sdi) || !Matches(entry, "ramdisksdidevice", $"partition={drive}"))
                throw new IOException("引导文件指向其他分区，已停止操作。");
        }
    }

    internal void Remove(string drive, Settings original)
    {
        string all = run("/enum all /v");
        bool loader = Contains(all, Loader), options = Contains(all, Options);
        if (!loader && !options) return;
        DefaultId(run(Manager));
        VerifyOwnership(drive, loader, options);
        if (loader) run($"/delete {Loader} /cleanup");
        if (options && Contains(run("/enum all /v"), Options)) run($"/delete {Options} /nocleanup");
        RestoreMenu(original.ExtendTimeout, original.ShowMenu);
        all = run("/enum all /v");
        if (Contains(all, Loader) || Contains(all, Options))
            throw new IOException("仍发现 NWTF PE 启动项，已保留文件，请重新检查。");
    }
}

internal sealed class BootCleanupException(string message) : IOException(message);

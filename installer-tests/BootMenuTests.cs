using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using static NwtfInstaller.BootMenu;

namespace NwtfInstaller;

internal static class BootMenuTests
{
    private const string Windows = "{520af31e-0896-43b0-a35a-c99aca293540}";

    private sealed class Store
    {
        internal readonly Dictionary<string, string> Entries = new();
        internal string Default = Windows;
        internal int Timeout = 15;
        internal bool Visible = true, Listed, FailPublish;

        internal string Run(string command)
        {
            var parts = command.Split(' ');
            string id = parts[1];
            switch (parts[0])
            {
                case "/enum" when id == "all": return string.Join("\r\n", Entries.Values);
                case "/enum" when id == "{bootmgr}":
                    return $"default   {Default}\r\ndisplayorder   {Windows}" +
                        (Listed ? $"\r\n               {Loader}" : "") +
                        $"\r\ntimeout   {Timeout}\r\ndisplaybootmenu   {(Visible ? "是" : "否")}";
                case "/enum": return Entries[id];
                case "/create":
                    Entries.Add(id, $"identifier {id}\r\ndescription {command.Split('"').ElementAtOrDefault(1)}");
                    break;
                case "/set" when id == "{bootmgr}": Visible = parts[3] == "yes"; break;
                case "/set": Entries[id] += "\r\n" + string.Join(" ", parts.Skip(2)); break;
                case "/timeout": Timeout = int.Parse(id); break;
                case "/displayorder" when id == Loader && parts[2] == "/addlast":
                    if (FailPublish) throw new IOException("injected failure");
                    Listed = true;
                    break;
                case "/delete":
                    if (!Entries.Remove(id)) throw new Exception("Unexpected deletion");
                    if (id == Loader && parts[2] == "/cleanup") Listed = false;
                    break;
                default: throw new Exception("Unexpected BCD operation " + command);
            }
            return "";
        }
    }

    private static void Reject(Action action)
    {
        try { action(); }
        catch (IOException e) when (e is not BootCleanupException) { return; }
        throw new Exception("Unsafe BCD operation was accepted");
    }

    internal static void Run()
    {
        foreach (bool uefi in new[] { true, false })
        {
            var store = new Store { Timeout = uefi ? 15 : 0, Visible = uefi };
            var menu = new BootMenu(store.Run);
            var before = menu.Inspect();
            menu.Add("D:", uefi, before);
            if (!store.Listed || !store.Visible || store.Default != Windows || store.Timeout != (uefi ? 15 : 8) ||
                !store.Entries[Loader].Contains(uefi ? "winload.efi" : "winload.exe") ||
                !store.Entries[Loader].Contains($"\r\nosdevice ramdisk=[D:]{Wim},{Options}"))
                throw new Exception("Wrong boot menu or RAM disk");
            Reject(() => menu.Inspect());
            Reject(() => menu.Remove("C:", before));
            store.Default = Loader;
            Reject(() => menu.Remove("D:", before));
            store.Default = Windows;
            if (store.Entries.Count != 2 || !store.Listed) throw new Exception("Removed another entry");
            menu.Remove("D:", before);
            if (store.Entries.Count != 0 || store.Listed || store.Timeout != (uefi ? 15 : 0) || store.Visible != uefi)
                throw new Exception("Original menu not restored");
        }

        var failed = new Store { Timeout = 0, Visible = false, FailPublish = true };
        var subject = new BootMenu(failed.Run);
        var original = subject.Inspect();
        Reject(() => subject.Add("C:", true, original));
        if (failed.Entries.Count != 0 || failed.Visible || failed.Timeout != 0 || failed.Listed)
            throw new Exception("Incomplete rollback after publish failure");
    }

    // Run only on an elevated Windows test runner. Never address the active boot store.
    internal static void OfflineStore(string scratch)
    {
        string path = Path.Combine(scratch, "isolated.bcd");
        void Setup(string? change)
        {
            string args = change == null ? $"/createstore \"{path}\"" : $"/store \"{path}\" {change}";
            using var tool = Process.Start(new ProcessStartInfo(Path.Combine(Environment.SystemDirectory, "bcdedit.exe"), args)
                { UseShellExecute = false, CreateNoWindow = true })!;
            tool.WaitForExit();
            if (tool.ExitCode != 0) throw new Exception("Could not prepare isolated BCD: " + args);
        }
        Setup(null);
        Setup("/create {bootmgr}");
        Setup("/create {bootloadersettings}");
        Setup($"/create {Windows} /d Windows /application osloader");
        Setup($"/default {Windows}");
        Setup($"/displayorder {Windows}");
        Setup("/timeout 0");
        string drive = Environment.SystemDirectory.Substring(0, 2).ToUpperInvariant();
        Rehearse(path, preview =>
        {
            foreach (bool uefi in new[] { false, true })
            {
                var original = preview.Inspect();
                preview.Add(drive, uefi, original);
                preview.Remove(drive, original);
                var after = preview.Inspect();
                if (!after.ExtendTimeout || after.Default != original.Default)
                    throw new Exception("Failed to restore the isolated boot menu");
            }
        });
    }
}

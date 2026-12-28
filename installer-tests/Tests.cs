using System.Security.Cryptography;

namespace NwtfInstaller;

internal static class Tests
{
    private static void Check(bool condition, string message)
    {
        if (!condition) throw new Exception(message);
    }

    private static void Reject(Action action)
    {
        try { action(); }
        catch (IOException) { return; }
        throw new Exception("Unsafe operation accepted");
    }

    private static string Hash(byte[] content) => Bundle.Hex(SHA256.Create().ComputeHash(content));

    private static void Candidates()
    {
        var part = new Partition { FileSystem = "NTFS", Letter = "C", LocalWritable = true, Protected = true,
            Free = 5L << 30, Path = @"\\?\Volume" + Guid.NewGuid().ToString("B") + @"\", Decrypted = true };
        var disk = new Disk { Bus = "NVMe", Protected = true, Style = "GPT", Parts = [part] };
        Check(LocalTarget.Candidates([disk]).Single().Problem == null && disk.Problem != null, "System drive isolation");
        part.Decrypted = false;
        Check(LocalTarget.Candidates([disk]).Single().Problem != null, "BitLocker");
        part.EfiPartition = true;
        Check(!LocalTarget.Candidates([disk]).Any(), "EFI partition");
        part.EfiPartition = false;
        disk.Bus = "USB";
        Check(!LocalTarget.Candidates([disk]).Any(), "USB listed as internal");
    }

    private static void Cache(string root)
    {
        byte[] bytes = [1, 2, 3];
        var image = new RemoteImage("test", "test.iso", 3, Hash(bytes), "");
        string path = Path.Combine(root, "cached.iso");
        void Save(byte[] data) => ImageCache.StoreVerified(new MemoryStream(data), path, image, (_, _) => { });
        Save(bytes);
        Reject(() => Save([9, 9, 9]));
        Reject(() => Save([1, 2]));
        Reject(() => Save([1, 2, 3, 4]));
        Check(File.ReadAllBytes(path).SequenceEqual(bytes), "Failed download damaged the old cache");
        Reject(() => LocalInstall.VerifiedInput(path, ReleaseClient.OfflineImage()).Dispose());
    }

    private static void Files(string root, string? iso)
    {
        string stage = Directory.CreateDirectory(Path.Combine(root, "stage")).FullName;
        const string app = @"Programs\Demo\tool.exe";
        var image = ReleaseClient.OfflineImage();
        Dictionary<string, string> files = new();
        if (iso == null)
        {
            Directory.CreateDirectory(Path.Combine(stage, @"Programs\Demo"));
            files.Add(@"Programs\Demo\", "");
            foreach (string name in new[] { "boot.wim", "boot.sdi", app })
            {
                byte[] data = Guid.NewGuid().ToByteArray();
                File.WriteAllBytes(Path.Combine(stage, name), data);
                files.Add(name, Hash(data));
            }
        }
        else
        {
            using var input = LocalInstall.VerifiedInput(iso, image);
            files = PeMedia.Extract(input, stage, _ => { });
            if (image.Sha256 == "8DBE56232C07A8B44973CDDBBB4C32EDC0705EE4AAB689CCD11C1098BFC502EC")
            {
                Check(files["boot.wim"] == "5A7D43E5714DD1832BB0C813E24FF516CCCE20A56DCC6B595157076EE18A20F8" &&
                    files["boot.sdi"] == "CD2C00CE027687CE4A8BDC967F26A8AB82F651C9BECD703658BA282EC49702BD" &&
                    files.Count(x => x.Value.Length != 0) == 1154, "Extracted contents differ from reference media");
            }
            Console.WriteLine($"ISO verified. Extracted {files.Count(x => x.Value.Length != 0)} files.");
        }

        var saved = LocalFiles.Record(stage, "test-volume", image, new BootMenu.Settings(), files);
        string boot = Path.Combine(root, @"NWTF-PE\boot.wim");
        string userFile = Path.Combine(root, @"Programs\keep.txt");
        Directory.CreateDirectory(Path.Combine(root, "Programs"));
        Reject(() => LocalFiles.Publish(stage, root, () => throw new Exception("Registered over existing Programs")));
        Directory.Delete(Path.Combine(root, "Programs"));
        Reject(() => LocalFiles.Publish(stage, root, () => throw new IOException("Simulated boot failure")));
        Check(!File.Exists(boot) && Directory.Exists(stage), "Failed to roll back directory publication");
        LocalFiles.Publish(stage, root, () => Check(File.Exists(boot) && Directory.Exists(Path.Combine(root, "Programs")), "Published too early"));
        if (iso != null)
        {
            Check(LocalFiles.Remove(root, saved), "Incomplete clean uninstall");
            return;
        }
        File.WriteAllText(userFile, "keep");
        File.WriteAllText(Path.Combine(root, app), "updated");
        Check(!LocalFiles.Remove(root, saved) && !File.Exists(boot) && File.ReadAllText(userFile) == "keep" &&
            File.ReadAllText(Path.Combine(root, app)) == "updated", "Uninstall removed unrelated or changed files");
    }

    public static int Main(string[] args)
    {
        try { Run(args); return 0; }
        catch (Exception error)
        {
            Console.Error.WriteLine(error.GetType().Name + ": " + error.Message);
            Console.Error.WriteLine(error.StackTrace);
            return 1;
        }
    }

    private static void Run(string[] args)
    {
        BootMenuTests.Run();
        Candidates();
        string scratch = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), "nwtf-tests-" + Guid.NewGuid().ToString("N"))).FullName;
        try
        {
            Cache(scratch);
            Files(scratch, null);
            if (args.Length == 1 && args[0] == "--offline-bcd") BootMenuTests.OfflineStore(scratch);
            else if (args.Length == 1) Files(Directory.CreateDirectory(Path.Combine(scratch, "real")).FullName, args[0]);
            Console.WriteLine("PASS: boot menu model, disk isolation, cache integrity, publication, rollback and removal.");
        }
        finally { LocalFiles.DiscardStage(scratch); }
    }
}

using System.Diagnostics;
using System.Security.Principal;
using System.Runtime.InteropServices;

namespace NwtfInstaller;

internal static class Program
{
    internal static readonly string Executable = ExecutablePath();
    internal static bool Elevated
    {
        get
        {
            using var identity = WindowsIdentity.GetCurrent();
            return new WindowsPrincipal(identity).IsInRole(WindowsBuiltInRole.Administrator);
        }
    }

    [STAThread]
    private static int Main(string[] args)
    {
        if (args.Length == 2 && args[0] == "--check")
        {
            using var output = new StreamWriter(new FileStream(args[1], FileMode.CreateNew, FileAccess.Write));
            try
            {
                var latest = ReleaseClient.GetLatest();
                using var bundle = new Bundle(Executable);
                bundle.VerifyVentoy();
                output.WriteLine($"Latest release: {latest.ReleaseTag}");
                output.WriteLine($"ISO: {latest.AssetName} ({latest.Size} bytes)");
                output.WriteLine($"ISO SHA-256: {latest.Sha256}");
                output.WriteLine($"Ventoy SHA-256: {Bundle.VentoyHash}");
                foreach (var disk in Storage.Read())
                {
                    output.WriteLine($"{disk.Number}: {disk.Name}, {disk.Bus}, {disk.Letters}, {disk.State}");
                    if (disk.Problem is null && disk.HasVentoy && disk.Data is { } data)
                    {
                        string target = Path.Combine(data.Path, RemoteImage.ManagedFileName);
                        if (File.Exists(target))
                            output.WriteLine(RemoteImage.Matches(target, latest.Size, latest.Sha256)
                                ? "  Existing PE matches latest."
                                : "  Existing PE differs and will be replaced only during an explicit install.");
                    }
                }
                output.WriteLine("OK (read-only check; no disks written)");
                return 0;
            }
            catch (Exception error)
            {
                output.WriteLine(error.InnerException is null ? error.Message : error.Message + " " + error.InnerException.Message);
                return 1;
            }
        }

        SetProcessDpiAwarenessContext(new IntPtr(-4));
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        try
        {
            using var bundle = new Bundle(Executable);
            Application.Run(new SetupForm(args.Length == 1 && args[0] == "--local"));
            return 0;
        }
        catch (Exception error)
        {
            MessageBox.Show(error.Message, "NWTF 社区 PE v4-preview", MessageBoxButtons.OK, MessageBoxIcon.Error);
            return 1;
        }
    }

    internal static void RestartAsAdmin(bool local)
    {
        var start = new ProcessStartInfo(Executable, local ? "--local" : "") { UseShellExecute = true, Verb = "runas" };
        using var process = Process.Start(start) ?? throw new InvalidOperationException("未能启动管理员窗口。");
    }

    private static string ExecutablePath()
    {
        using var process = Process.GetCurrentProcess();
        return process.MainModule!.FileName;
    }

    [DllImport("user32.dll", ExactSpelling = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool SetProcessDpiAwarenessContext(IntPtr awarenessContext);
}

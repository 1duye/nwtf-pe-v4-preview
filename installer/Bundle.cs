using System.IO.Compression;
using System.Security.Cryptography;

namespace NwtfInstaller;

/// <summary>The only payload kept inside the EXE is Ventoy's 16 MiB bootstrap archive.</summary>
internal sealed class Bundle : IDisposable
{
    internal const string VentoyHash = "082C478E8C432E1AC653899FCF50E3A4077A2851BC6112B5DDD30545962164A9";
    internal const int VentoySize = 16680699;
    private static readonly byte[] Footer = System.Text.Encoding.ASCII.GetBytes("NWTFPE4V-BUNDLE-02");
    private readonly FileStream source;
    private readonly long ventoyOffset;

    public Bundle(string path)
    {
        source = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 1024 * 1024, FileOptions.SequentialScan);
        try
        {
            ventoyOffset = source.Length - Footer.Length - VentoySize;
            if (ventoyOffset <= 0) throw new IOException("安装器不完整，缺少 Ventoy 引导组件。");
            source.Position = source.Length - Footer.Length;
            var footer = new byte[Footer.Length];
            ReadExactly(source, footer, footer.Length);
            if (!footer.SequenceEqual(Footer)) throw new IOException("未找到内置 Ventoy 引导组件，请重新下载安装器。");
        }
        catch
        {
            source.Dispose();
            throw;
        }
    }

    public void VerifyVentoy() => ReadVentoy();

    public string ExtractVentoy(string destination)
    {
        using var archive = new ZipArchive(new MemoryStream(ReadVentoy(), writable: false));
        archive.ExtractToDirectory(destination);
        string[] matches = Directory.GetFiles(destination, "Ventoy2Disk.exe", SearchOption.AllDirectories);
        if (matches.Length != 1) throw new IOException("找不到内置 Ventoy 安装程序。");
        return matches[0];
    }

    private byte[] ReadVentoy()
    {
        source.Position = ventoyOffset;
        var bytes = new byte[VentoySize];
        ReadExactly(source, bytes, bytes.Length);
        using var hash = SHA256.Create();
        if (Hex(hash.ComputeHash(bytes)) != VentoyHash) throw new IOException("内置 Ventoy 校验失败。");
        return bytes;
    }

    internal static string Hex(byte[] bytes) => BitConverter.ToString(bytes).Replace("-", "");

    private static void ReadExactly(Stream stream, byte[] buffer, int count)
    {
        int offset = 0;
        while (offset < count)
        {
            int read = stream.Read(buffer, offset, count - offset);
            if (read == 0) throw new EndOfStreamException("安装器提前结束。");
            offset += read;
        }
    }

    public void Dispose() => source.Dispose();
}

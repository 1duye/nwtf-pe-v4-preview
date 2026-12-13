using System.IO.Compression;
using System.Security.Cryptography;

namespace NwtfInstaller;

internal sealed class Bundle : IDisposable
{
    internal const string ImageName = "NWTF社区PE-v4-preview.iso";
    internal const string ImageHash = "8DBE56232C07A8B44973CDDBBB4C32EDC0705EE4AAB689CCD11C1098BFC502EC";
    internal const string VentoyHash = "082C478E8C432E1AC653899FCF50E3A4077A2851BC6112B5DDD30545962164A9";
    internal const long ImageSize = 1615976448;
    internal const int VentoySize = 16680699;
    private static readonly byte[] Footer = System.Text.Encoding.ASCII.GetBytes("NWTFPE4P-BUNDLE-01");
    private readonly FileStream source;
    private readonly long imageOffset;

    public Bundle(string path)
    {
        source = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 1024 * 1024, FileOptions.SequentialScan);
        try
        {
            imageOffset = source.Length - Footer.Length - VentoySize - ImageSize;
            if (imageOffset <= 0) throw new IOException("安装包不完整。");
            source.Position = source.Length - Footer.Length;
            var footer = new byte[Footer.Length];
            ReadExactly(source, footer, footer.Length);
            if (!footer.SequenceEqual(Footer)) throw new IOException("未找到内置 PE 镜像，安装包可能不完整。");
        }
        catch
        {
            source.Dispose();
            throw;
        }
    }

    public void VerifyImage(Action<int>? progress) => TransferImage(null, progress);
    public void WriteImage(Stream target, Action<int>? progress) => TransferImage(target, progress);

    private void TransferImage(Stream? target, Action<int>? progress)
    {
        source.Position = imageOffset;
        using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        var buffer = new byte[1024 * 1024];
        long remaining = ImageSize;
        int lastPercent = -1;
        while (remaining > 0)
        {
            int count = (int)Math.Min(remaining, buffer.Length);
            ReadExactly(source, buffer, count);
            hash.AppendData(buffer, 0, count);
            target?.Write(buffer, 0, count);
            remaining -= count;
            int percent = (int)((ImageSize - remaining) * 100 / ImageSize);
            if (percent != lastPercent) progress?.Invoke(percent);
            lastPercent = percent;
        }
        if (Hex(hash.GetHashAndReset()) != ImageHash) throw new IOException("内置 PE 镜像校验失败。");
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
        source.Position = imageOffset + ImageSize;
        var bytes = new byte[VentoySize];
        ReadExactly(source, bytes, bytes.Length);
        using var hash = SHA256.Create();
        if (Hex(hash.ComputeHash(bytes)) != VentoyHash) throw new IOException("内置 Ventoy 校验失败。");
        return bytes;
    }

    public static bool IsOfficialImage(string path)
    {
        using var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 1024 * 1024, FileOptions.SequentialScan);
        using var hash = SHA256.Create();
        return file.Length == ImageSize && Hex(hash.ComputeHash(file)) == ImageHash;
    }

    private static string Hex(byte[] bytes) => BitConverter.ToString(bytes).Replace("-", "");

    private static void ReadExactly(Stream stream, byte[] buffer, int count)
    {
        int offset = 0;
        while (offset < count)
        {
            int read = stream.Read(buffer, offset, count - offset);
            if (read == 0) throw new EndOfStreamException("安装包提前结束。");
            offset += read;
        }
    }

    public void Dispose() => source.Dispose();
}

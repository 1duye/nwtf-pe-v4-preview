using System.Globalization;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;

namespace NwtfInstaller;

internal sealed class RemoteImage(string releaseTag, string assetName, long size, string sha256, string downloadUrl)
{
    internal const string ManagedFileName = "NWTF社区PE-v4-preview.iso";

    public string ReleaseTag { get; } = releaseTag;
    public string AssetName { get; } = assetName;
    public long Size { get; } = size;
    public string Sha256 { get; } = sha256.ToUpperInvariant();
    public string DownloadUrl { get; } = downloadUrl;

    public static bool Matches(string path, long size, string sha256)
    {
        var file = new FileInfo(path);
        if (!file.Exists || file.Length != size) return false;
        using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 1024 * 1024, FileOptions.SequentialScan);
        using var hash = SHA256.Create();
        return Bundle.Hex(hash.ComputeHash(stream)) == sha256.ToUpperInvariant();
    }
}

internal static class ReleaseClient
{
    private const string Repository = "1duye/nwtf-pe-v4-preview";
    private const string ManifestUrl = "https://github.com/" + Repository + "/releases/latest/download/latest-image.json";
    private const string ReleasesApi = "https://api.github.com/repos/" + Repository + "/releases?per_page=20";

    public static RemoteImage GetLatest()
    {
        ServicePointManager.SecurityProtocol |= SecurityProtocolType.Tls12;
        try
        {
            return ParseManifest(DownloadText(ManifestUrl));
        }
        catch
        {
            return ParseReleases(DownloadText(ReleasesApi));
        }
    }

    private static RemoteImage ParseManifest(string json)
    {
        var root = AsObject(new JavaScriptSerializer().DeserializeObject(json), "镜像清单格式错误。");
        return Create(RequiredString(root, "release"), RequiredString(root, "name"), RequiredLong(root, "size"),
            RequiredString(root, "sha256"), RequiredString(root, "url"));
    }

    private static RemoteImage ParseReleases(string json)
    {
        if (new JavaScriptSerializer().DeserializeObject(json) is not object?[] releases)
            throw new IOException("GitHub 返回了无法识别的版本信息。");
        foreach (var value in releases)
        {
            if (value is not Dictionary<string, object?> release || Bool(release, "draft")) continue;
            if (release.TryGetValue("assets", out var assetsValue) && assetsValue is object?[] assets)
            {
                foreach (var assetValue in assets)
                {
                    if (assetValue is not Dictionary<string, object?> asset) continue;
                    string name = String(asset, "name");
                    if (!name.EndsWith(".iso", StringComparison.OrdinalIgnoreCase)) continue;
                    string digest = String(asset, "digest");
                    if (!digest.StartsWith("sha256:", StringComparison.OrdinalIgnoreCase)) continue;
                    try
                    {
                        return Create(String(release, "tag_name"), name, Long(asset, "size"),
                            digest.Substring("sha256:".Length), String(asset, "browser_download_url"));
                    }
                    catch (IOException)
                    {
                        // Keep looking if a release contains an unrelated or malformed attachment.
                    }
                }
            }
        }
        throw new IOException("最新 Release 中没有带 SHA-256 的 PE 镜像。");
    }

    private static RemoteImage Create(string tag, string name, long size, string sha256, string url)
    {
        if (tag.Length == 0 || name.Length == 0 || size < 256L * 1024 * 1024 || size > 16L * 1024 * 1024 * 1024)
            throw new IOException("镜像清单中的内容无效。");
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || uri.Scheme != Uri.UriSchemeHttps)
            throw new IOException("镜像下载地址不安全。");
        if (sha256.Length != 64 || !sha256.All(Uri.IsHexDigit))
            throw new IOException("镜像清单缺少有效的 SHA-256。");
        return new RemoteImage(tag, name, size, sha256, url);
    }

    private static string DownloadText(string url)
    {
        var request = (HttpWebRequest)WebRequest.Create(url);
        request.UserAgent = "NWTF-PE-Installer/4.0";
        request.Accept = "application/json";
        request.Timeout = 20000;
        request.ReadWriteTimeout = 20000;
        request.AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate;
        try
        {
            using var response = request.GetResponse();
            using var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8);
            return reader.ReadToEnd();
        }
        catch (WebException error)
        {
            throw new IOException("无法查询最新 PE 版本，请检查网络后重试。", error);
        }
    }

    private static Dictionary<string, object?> AsObject(object? value, string message) =>
        value as Dictionary<string, object?> ?? throw new IOException(message);
    private static string RequiredString(Dictionary<string, object?> obj, string key) =>
        obj.TryGetValue(key, out var value) && value is string text && text.Length > 0 ? text : throw new IOException("镜像清单缺少 " + key + "。");
    private static long RequiredLong(Dictionary<string, object?> obj, string key) =>
        obj.TryGetValue(key, out var value) && long.TryParse(Convert.ToString(value, CultureInfo.InvariantCulture), out long number) ? number : throw new IOException("镜像清单缺少 " + key + "。");
    private static string String(Dictionary<string, object?> obj, string key) =>
        obj.TryGetValue(key, out var value) ? value as string ?? "" : "";
    private static long Long(Dictionary<string, object?> obj, string key) =>
        obj.TryGetValue(key, out var value) && long.TryParse(Convert.ToString(value, CultureInfo.InvariantCulture), out long number) ? number : 0;
    private static bool Bool(Dictionary<string, object?> obj, string key) =>
        obj.TryGetValue(key, out var value) && value is bool flag && flag;
}

internal static class ImageCache
{
    public static string Ensure(RemoteImage image, Action<string, int?> progress)
    {
        string folder = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "NWTF-PE", "images");
        Directory.CreateDirectory(folder);
        string target = Path.Combine(folder, "current.iso");
        if (File.Exists(target))
        {
            if (new FileInfo(target).Length == image.Size)
            {
                progress("正在校验已下载的 PE 镜像…", null);
                if (RemoteImage.Matches(target, image.Size, image.Sha256)) return target;
            }
            File.Delete(target);
        }

        string partial = target + ".partial";
        try
        {
            if (File.Exists(partial)) File.Delete(partial);
            progress($"正在下载 {image.ReleaseTag} 的最新镜像…", 0);
            var request = (HttpWebRequest)WebRequest.Create(image.DownloadUrl);
            request.UserAgent = "NWTF-PE-Installer/4.0";
            request.Timeout = 30000;
            request.ReadWriteTimeout = 30000;
            using var response = request.GetResponse();
            using var input = response.GetResponseStream();
            using var output = new FileStream(partial, FileMode.CreateNew, FileAccess.Write, FileShare.None, 1024 * 1024, FileOptions.SequentialScan);
            using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            var buffer = new byte[1024 * 1024];
            long done = 0;
            int lastPercent = -1;
            while (true)
            {
                int read = input.Read(buffer, 0, buffer.Length);
                if (read == 0) break;
                output.Write(buffer, 0, read);
                hash.AppendData(buffer, 0, read);
                done += read;
                if (done > image.Size) throw new IOException("下载内容超过清单声明的镜像大小。");
                int percent = (int)(done * 100 / image.Size);
                if (percent != lastPercent)
                {
                    progress($"正在下载 {image.ReleaseTag} 的最新镜像…", percent);
                    lastPercent = percent;
                }
            }
            output.Flush(flushToDisk: true);
            if (done != image.Size) throw new IOException("镜像下载不完整，目标盘未作修改。");
            if (Bundle.Hex(hash.GetHashAndReset()) != image.Sha256)
                throw new IOException("镜像 SHA-256 与最新 Release 不一致，目标盘未作修改。");
            File.Move(partial, target);
            return target;
        }
        catch (WebException error)
        {
            throw new IOException("下载最新 PE 镜像失败，请检查网络或代理后重试。", error);
        }
        finally
        {
            if (File.Exists(partial))
                try { File.Delete(partial); } catch (IOException) { } catch (UnauthorizedAccessException) { }
        }
    }
}

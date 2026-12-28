using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace NwtfInstaller;

// Read only the CDIMAGE UDF 1.02 layout used by the verified NWTF ISO.
// ECMA-167 offsets below are little-endian. Only the file names use OSTA CS0.
internal static class PeMedia
{
    public static Dictionary<string, string> Extract(Stream verifiedIso, string emptyDirectory, Action<int> percent)
    {
        var root = new DirectoryInfo(emptyDirectory);
        if (!root.Exists || root.EnumerateFileSystemInfos().Any())
            throw new IOException("PE 解包目录必须为空。");
        for (var dir = root; dir != null; dir = dir.Parent)
            Check((dir.Attributes & FileAttributes.ReparsePoint) == 0);

        var media = new Udf(verifiedIso);
        media.ReadLayout();
        return media.CopyTo(root.FullName, percent);
    }

    private static void Check(bool ok)
    {
        if (!ok) throw new InvalidDataException("PE 镜像布局、文件名或解包路径不受支持，已停止部署。");
    }

    private const int Sector = 2048;
    private static ushort U16(byte[] data, int pos) => BitConverter.ToUInt16(data, pos);
    private static uint U32(byte[] data, int pos) => BitConverter.ToUInt32(data, pos);
    private static readonly UnicodeEncoding BigEndian = new(true, false, true);
    private static readonly Regex Device = new(
        @"^(CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|(?:COM|LPT)[0-9¹²³]) *(?:\.|$)",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static string FileName(byte[] data, int pos, int size)
    {
        Check(size > 1);
        string name = data[pos] switch
        {
            16 => BigEndian.GetString(data, pos + 1, size - 1),
            8 => Encoding.GetEncoding(28591).GetString(data, pos + 1, size - 1),
            _ => throw new InvalidDataException("不支持的 UDF 文件名编码。")
        };
        Check(name.Length > 0 && name.IndexOfAny(Path.GetInvalidFileNameChars()) < 0 &&
            name[name.Length - 1] is not ('.' or ' ') && !Device.IsMatch(name));
        return name;
    }

    private sealed class Udf(Stream iso)
    {
        private long partition, partitionLength, total;
        private int entriesLeft = 20000, directoryBytesLeft = 8 * 1024 * 1024;
        private readonly HashSet<uint> directories = [];
        private readonly List<string> folders = [];
        private readonly List<(string Path, List<(long Offset, int Length)> Extents)> files = [];

        private void Read(long offset, byte[] buffer, int count)
        {
            if (iso.Position != offset) iso.Position = offset;
            int done = 0;
            while (done < count)
            {
                int n = iso.Read(buffer, done, count - done);
                if (n == 0) throw new EndOfStreamException("PE 镜像读取不完整。");
                done += n;
            }
        }

        private byte[] Descriptor(long offset, int type)
        {
            Check(offset >= 0 && offset <= iso.Length - Sector);
            var data = new byte[Sector];
            Read(offset, data, Sector);
            Check((type == 0 || U16(data, 0) == type) && U16(data, 2) == 2);
            return data;
        }

        // File entries and extents are addressed relative to the physical partition.
        private long Address(uint block, int count = Sector)
        {
            long offset = block * (long)Sector;
            Check(offset <= partitionLength - count);
            return partition + offset;
        }

        public void ReadLayout()
        {
            Check(iso.CanRead && iso.CanSeek && iso.Length <= 16L * 1024 * 1024 * 1024);
            var anchor = Descriptor(256 * Sector, 2);
            uint length = U32(anchor, 16);
            Check(length is > 0 and <= 64 * Sector && length % Sector == 0);
            long start = U32(anchor, 20) * (long)Sector;
            uint? fileSet = null;
            for (int i = 0; i < length; i += Sector)
            {
                var data = Descriptor(start + i, 0);
                int tag = U16(data, 0);
                if (tag == 8) break;
                if (tag == 5) // Partition descriptor
                {
                    Check(partitionLength == 0 && U16(data, 22) == 0);
                    partition = U32(data, 188) * (long)Sector;
                    partitionLength = U32(data, 192) * (long)Sector;
                    Check(partition > 0 && partition + partitionLength <= iso.Length);
                }
                if (tag == 6) // Logical volume descriptor with one type-1 partition map
                {
                    Check(fileSet == null && U32(data, 212) == Sector && U16(data, 240) == 0x102 &&
                        U16(data, 256) == 0 && U32(data, 264) == 6 && U32(data, 268) == 1 &&
                        data[440] == 1 && data[441] == 6 && U16(data, 444) == 0);
                    fileSet = U32(data, 252);
                }
            }
            Check(fileSet.HasValue && partitionLength > 0);
            var fsd = Descriptor(Address(fileSet.GetValueOrDefault()), 256);
            Check(U16(fsd, 408) == 0);
            var root = DirectoryEntries(U32(fsd, 404));
            AddFile("boot.wim", DirectoryEntries(Required(root, "sources", true)), "boot.wim");
            AddFile("boot.sdi", DirectoryEntries(Required(root, "boot", true)), "boot.sdi");
            AddPrograms("Programs", Required(root, "Programs", true), 0);
            Check(files.Count > 2);
        }

        private static uint Required(Dictionary<string, (uint Block, bool Folder)> entries, string name, bool folder)
        {
            if (!entries.TryGetValue(name, out var entry) || entry.Folder != folder)
                throw new InvalidDataException($"PE 镜像缺少 {name}。");
            return entry.Block;
        }

        private List<(long Offset, int Length)> Extents(uint block, bool folder, out long length)
        {
            var fe = Descriptor(Address(block), 261);
            Check(fe[27] == (folder ? 4 : 5));
            length = BitConverter.ToInt64(fe, 56);
            uint attrs = U32(fe, 168), ads = U32(fe, 172);
            Check(length >= 0 && length <= partitionLength && attrs <= Sector - 176 && ads <= Sector - 176 - attrs);
            int format = U16(fe, 34) & 7;
            if (format == 3 && ads == 0 && length == 0) return []; // Empty inline file.
            Check(format == 0 && ads % 8 == 0); // Short allocation descriptors, recorded extents only.
            var parts = new List<(long, int)>();
            long remaining = length;
            for (int p = 176 + (int)attrs; p < 176 + attrs + ads; p += 8)
            {
                int count = BitConverter.ToInt32(fe, p);
                Check(count is > 0 and < 0x40000000 && count <= remaining);
                parts.Add((Address(U32(fe, p + 4), count), count));
                remaining -= count;
            }
            Check(remaining == 0);
            return parts;
        }

        private Dictionary<string, (uint Block, bool Folder)> DirectoryEntries(uint block)
        {
            Check(directories.Add(block));
            var extents = Extents(block, true, out long length);
            Check(extents.Count == 1 && length <= directoryBytesLeft);
            directoryBytesLeft -= (int)length;
            var data = new byte[(int)length];
            Read(extents[0].Offset, data, data.Length);
            var entries = new Dictionary<string, (uint, bool)>(StringComparer.OrdinalIgnoreCase);
            for (int p = 0; p < data.Length;)
            {
                Check(--entriesLeft >= 0 && p + 38 <= data.Length && U16(data, p) == 257);
                int flags = data[p + 18], size = data[p + 19], namePos = p + 38 + U16(data, p + 36);
                int next = (namePos + size + 3) & ~3;
                Check(next <= data.Length && U16(data, p + 28) == 0);
                if ((flags & 12) == 0) // Ignore deleted entries and the parent pointer.
                {
                    string name = FileName(data, namePos, size);
                    Check(!entries.ContainsKey(name));
                    entries.Add(name, (U32(data, p + 24), (flags & 2) != 0));
                }
                p = next;
            }
            return entries;
        }

        private void AddPrograms(string path, uint block, int depth)
        {
            Check(depth <= 16);
            folders.Add(path);
            var entries = DirectoryEntries(block);
            foreach (var item in entries)
            {
                string child = Path.Combine(path, item.Key);
                if (item.Value.Folder) AddPrograms(child, item.Value.Block, depth + 1);
                else AddFile(child, entries, item.Key);
            }
        }

        private void AddFile(string path, Dictionary<string, (uint Block, bool Folder)> entries, string name)
        {
            var parts = Extents(Required(entries, name, false), false, out long length);
            total += length;
            Check(total <= iso.Length && (files.Count >= 2 || length > 0));
            files.Add((path, parts));
        }

        public Dictionary<string, string> CopyTo(string root, Action<int> percent)
        {
            var hashes = new Dictionary<string, string>();
            foreach (string folder in folders)
            {
                var created = Directory.CreateDirectory(Path.Combine(root, folder));
                Check((created.Attributes & FileAttributes.ReparsePoint) == 0);
                hashes.Add(folder + @"\", "");
            }
            var buffer = new byte[1024 * 1024];
            long done = 0;
            int last = 0;
            percent(0);
            foreach (var file in files)
            {
                using var dest = new FileStream(Path.Combine(root, file.Path), FileMode.CreateNew,
                    FileAccess.ReadWrite, FileShare.None, 65536, FileOptions.SequentialScan);
                using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
                foreach (var part in file.Extents)
                {
                    for (int pos = 0; pos < part.Length;)
                    {
                        int count = Math.Min(part.Length - pos, buffer.Length);
                        Read(part.Offset + pos, buffer, count);
                        hash.AppendData(buffer, 0, count);
                        dest.Write(buffer, 0, count);
                        pos += count;
                        done += count;
                        int value = (int)(done * 99 / total);
                        if (value > last) percent(last = value);
                    }
                }
                dest.Flush(flushToDisk: file.Extents.Count > 0 && dest.Length > 1024 * 1024);
                dest.Position = 0;
                using var verify = SHA256.Create();
                byte[] actual = verify.ComputeHash(dest);
                if (!actual.SequenceEqual(hash.GetHashAndReset()))
                    throw new IOException($"解包后读回校验失败，文件为 {file.Path}。");
                hashes.Add(file.Path, Bundle.Hex(actual));
            }
            percent(100);
            return hashes;
        }
    }
}

using System.Diagnostics;
using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;

namespace NwtfInstaller;

internal sealed class Partition
{
    public int Number { get; set; }
    public string Letter { get; set; } = "";
    public string Path { get; set; } = "";
    public string Label { get; set; } = "";
    public string FileSystem { get; set; } = "";
    public long Offset { get; set; }
    public long Size { get; set; }
    public long Free { get; set; }
    public bool ReadOnly { get; set; }
    public bool Protected { get; set; }
    public bool EfiPartition { get; set; }
    public bool EfiFile { get; set; }
    public bool LocalWritable { get; set; }
    public bool? Decrypted { get; set; }

    public bool HasVolumePath => Regex.IsMatch(Path, @"^\\\\\?\\Volume\{[0-9a-fA-F-]{36}\}\\$");
}

internal sealed class Disk
{
    public int Number { get; set; }
    public string Name { get; set; } = "";
    public string Bus { get; set; } = "";
    public string Serial { get; set; } = "";
    public string UniqueId { get; set; } = "";
    public string DevicePath { get; set; } = "";
    public string Style { get; set; } = "";
    public long Size { get; set; }
    public int LogicalSector { get; set; }
    public bool Protected { get; set; }
    public Partition[] Parts { get; set; } = [];

    public bool IsUsb => Bus.Equals("USB", StringComparison.OrdinalIgnoreCase);
    public bool InternalBus => Bus is "SATA" or "ATA" or "NVMe" or "SAS" or "RAID" or "SCSI" or "MMC";
    public Partition? Data => Parts.FirstOrDefault(part => part.Number == 1);
    public bool HasVentoy
    {
        get
        {
            var data = Data;
            var efi = Parts.FirstOrDefault(part => part.Number == 2);
            return Parts.Length == 2 && data is { HasVolumePath: true, Offset: 1048576 } &&
                data.FileSystem is "exFAT" or "NTFS" or "FAT32" or "UDF" &&
                efi is { Size: 33554432, EfiFile: true, HasVolumePath: true } &&
                efi.Label.Equals("VTOYEFI", StringComparison.OrdinalIgnoreCase) &&
                efi.Offset == data.Offset + data.Size;
        }
    }

    public string? Problem =>
        Protected || Parts.Any(part => part.Protected || part.ReadOnly) ? "系统、受保护或只读磁盘" :
        !IsUsb ? "请从「本机硬盘」安装" :
        string.IsNullOrWhiteSpace(DevicePath) || (string.IsNullOrWhiteSpace(Serial) && string.IsNullOrWhiteSpace(UniqueId)) ? "无法确认磁盘身份" :
        Size < 4_000_000_000 || LogicalSector is not (512 or 4096) ? "容量不足或扇区规格不支持" :
        !HasVentoy && Parts.Any(part => part.EfiPartition || part.Label.Equals("VTOYEFI", StringComparison.OrdinalIgnoreCase)) ? "已有 EFI 分区，不会清空" :
        null;

    public string State => Problem ?? (HasVentoy ? "保留数据，添加 PE" : "新装 Ventoy，清空整盘");
    public string Letters => string.Join("  ", Parts.Where(part => part.Letter.Length == 1).Select(part => part.Letter + ":"));
    public string Capacity => (Size / 1_000_000_000d).ToString("0.0", CultureInfo.InvariantCulture) + " GB";
    public string Identity => $"磁盘 {Number} · {Name} · {Capacity} · {Bus}\r\n盘符：{(Letters.Length == 0 ? "无" : Letters)}\r\n序列号：{(Serial.Length == 0 ? "未提供" : Serial)}";

    public bool SameDevice(Disk other) =>
        Number == other.Number && Size == other.Size && LogicalSector == other.LogicalSector &&
        Bus == other.Bus && Serial == other.Serial && UniqueId == other.UniqueId && DevicePath == other.DevicePath;

    public bool SameLayout(Disk other) => Style == other.Style && HasVentoy == other.HasVentoy &&
        Parts.Select(PinPartition).SequenceEqual(other.Parts.Select(PinPartition));

    private static object PinPartition(Partition part) =>
        (part.Number, part.Offset, part.Size, part.Path, part.Letter, part.Label, part.FileSystem);
}

internal static class Storage
{
    public static Disk[] Read() => Read(false);

    public static Disk[] Read(bool checkEncryption)
    {
        string command = Convert.ToBase64String(Encoding.Unicode.GetBytes(
            (checkEncryption ? "$checkEncryption = $true\n" : "$checkEncryption = $false\n") + Inventory));
        var start = new ProcessStartInfo(Path.Combine(Environment.SystemDirectory, @"WindowsPowerShell\v1.0\powershell.exe"))
        {
            Arguments = "-NoLogo -NoProfile -NonInteractive -EncodedCommand " + command,
            WorkingDirectory = Environment.SystemDirectory,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8
        };
        using var process = Process.Start(start) ?? throw new IOException("无法启动磁盘查询。");
        var output = process.StandardOutput.ReadToEndAsync();
        var errors = process.StandardError.ReadToEndAsync();
        if (!process.WaitForExit(40_000))
        {
            process.Kill();
            throw new IOException("磁盘查询超时。请重新连接目标磁盘后刷新。");
        }
        if (process.ExitCode != 0) throw new IOException("无法确认磁盘状态。\r\n" + errors.GetAwaiter().GetResult().Trim());
        return new JavaScriptSerializer().Deserialize<Disk[]>(output.GetAwaiter().GetResult())
            ?? throw new IOException("磁盘查询未返回有效结果。");
    }

    public static Disk Recheck(Disk selected)
    {
        var current = Read().SingleOrDefault(disk => selected.SameDevice(disk));
        if (current is null || current.Problem is not null || !selected.SameLayout(current))
            throw new IOException("目标磁盘的身份、状态或分区已变化。未继续写入，请重新选盘。");
        return current;
    }

    private const string Inventory = """
        $ErrorActionPreference = 'Stop'
        [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
        Import-Module -Name (Join-Path $PSHOME 'Modules\Storage\Storage.psd1') -ErrorAction Stop
        Import-Module -Name (Join-Path $PSHOME 'Modules\CimCmdlets\CimCmdlets.psd1') -ErrorAction Stop
        $systemLetter = ([string]$env:SystemDrive).TrimEnd(':')
        $system = Get-Partition -DriveLetter $systemLetter
        $pageFiles = @(Get-CimInstance Win32_PageFileUsage)
        $partitions = @(Get-Partition)
        $decrypted = @{}
        if ($checkEncryption) {
            try {
                $encryption = Get-CimInstance -Namespace 'root\CIMV2\Security\MicrosoftVolumeEncryption' -ClassName Win32_EncryptableVolume
                foreach ($item in $encryption) {
                    if ($item.DriveLetter) {
                        $decrypted[$item.DriveLetter] = ($item.ConversionStatus -eq 0)
                    }
                }
            } catch { }
        }
        $result = @(foreach ($disk in Get-Disk | Sort-Object Number) {
            $parts = @(foreach ($part in $partitions | Where-Object DiskNumber -eq $disk.Number | Sort-Object PartitionNumber) {
                $letter = [string]$part.DriveLetter
                if ($letter -notmatch '^[A-Za-z]$') { $letter = '' }
                $vol = $part | Get-Volume -ErrorAction SilentlyContinue
                $path = [string]$vol.Path
                if ($path -notmatch '^\\\\\?\\Volume\{[0-9a-fA-F-]{36}\}\\$') { $path = '' }
                $page = $false
                $mounts = @($part.AccessPaths | Where-Object { $_ -match '^[A-Za-z]:\\' })
                foreach ($file in $pageFiles) {
                    foreach ($mount in $mounts) {
                        if ($file.Name.StartsWith($mount,[StringComparison]::OrdinalIgnoreCase)) { $page = $true }
                    }
                }
                $efi = $path -and $vol.FileSystemLabel -eq 'VTOYEFI' -and [IO.File]::Exists($path + 'EFI\BOOT\BOOTX64.EFI')
                $windows = $path -and [IO.File]::Exists($path + 'Windows\System32\config\SYSTEM')
                $basic = ($part.GptType -eq '{ebd0a0a2-b9e5-4433-87c0-68b6b72699c7}' -or
                    ($disk.PartitionStyle -eq 'MBR' -and ($part.MbrType -eq 7 -or $part.MbrType -eq 'IFS')))
                [pscustomobject]@{
                    Number=[int]$part.PartitionNumber; Letter=$letter; Path=$path
                    Label=[string]$vol.FileSystemLabel; FileSystem=[string]$vol.FileSystem
                    Size=[long]$part.Size; Offset=[long]$part.Offset; Free=[long]$vol.SizeRemaining
                    ReadOnly=[bool]$part.IsReadOnly; Protected=[bool]($part.IsBoot -or $part.IsSystem -or $page -or $windows)
                    LocalWritable=[bool]($basic -and $vol.DriveType -eq 'Fixed' -and $vol.HealthStatus -eq 'Healthy' -and
                        -not ($disk.IsOffline -or $disk.IsReadOnly -or $disk.IsClustered -or $part.IsHidden -or $part.IsOffline -or $part.IsReadOnly))
                    Decrypted=$decrypted[($letter + ':')]
                    EfiPartition=[bool]($part.MbrType -eq 239 -or $part.GptType -eq '{c12a7328-f81f-11d2-ba4b-00a0c93ec93b}')
                    EfiFile=[bool]$efi
                }
            })
            [pscustomobject]@{
                Number=[int]$disk.Number; Name=([string]$disk.FriendlyName).Trim(); Bus=[string]$disk.BusType
                Serial=([string]$disk.SerialNumber).Trim(); UniqueId=([string]$disk.UniqueId).Trim(); DevicePath=([string]$disk.Path).Trim()
                Style=[string]$disk.PartitionStyle; Size=[long]$disk.Size; LogicalSector=[int]$disk.LogicalSectorSize
                Protected=[bool]($disk.Number -eq $system.DiskNumber -or $disk.IsBoot -or $disk.IsSystem -or $disk.IsOffline -or $disk.IsReadOnly -or $disk.IsClustered)
                Parts=$parts
            }
        })
        ConvertTo-Json -InputObject $result -Depth 5 -Compress
        """;
}

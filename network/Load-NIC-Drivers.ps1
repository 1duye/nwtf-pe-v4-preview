$ErrorActionPreference = 'Stop'

Add-Type -AssemblyName System.Windows.Forms

$dialog = New-Object System.Windows.Forms.FolderBrowserDialog
$dialog.Description = '选择已解压的网卡驱动文件夹'
$dialog.ShowNewFolderButton = $false
if ($dialog.ShowDialog() -ne [System.Windows.Forms.DialogResult]::OK) {
    exit 0
}

$infs = @(Get-ChildItem -LiteralPath $dialog.SelectedPath -Filter '*.inf' -File -Recurse)
if ($infs.Count -eq 0) {
    [System.Windows.Forms.MessageBox]::Show(
        '所选目录及其子目录中没有 INF 驱动文件。',
        'NWTF 网卡驱动恢复',
        [System.Windows.Forms.MessageBoxButtons]::OK,
        [System.Windows.Forms.MessageBoxIcon]::Warning
    ) | Out-Null
    exit 1
}

$confirm = [System.Windows.Forms.MessageBox]::Show(
    "找到 $($infs.Count) 个 INF 文件。现在尝试安装与本机设备匹配的驱动吗？",
    'NWTF 网卡驱动恢复',
    [System.Windows.Forms.MessageBoxButtons]::YesNo,
    [System.Windows.Forms.MessageBoxIcon]::Question
)
if ($confirm -ne [System.Windows.Forms.DialogResult]::Yes) {
    exit 0
}

$pattern = Join-Path $dialog.SelectedPath '*.inf'
& "$env:SystemRoot\System32\pnputil.exe" /add-driver $pattern /subdirs /install
$exitCode = $LASTEXITCODE
if ($exitCode -eq 0) {
    [System.Windows.Forms.MessageBox]::Show(
        '驱动导入命令已完成。请打开 PENetwork 刷新网络设备；仍无网络时，请确认驱动是否匹配。',
        'NWTF 网卡驱动恢复',
        [System.Windows.Forms.MessageBoxButtons]::OK,
        [System.Windows.Forms.MessageBoxIcon]::Information
    ) | Out-Null
} else {
    [System.Windows.Forms.MessageBox]::Show(
        "PnPUtil 返回错误代码 $exitCode。请检查驱动包与设备型号是否匹配。",
        'NWTF 网卡驱动恢复',
        [System.Windows.Forms.MessageBoxButtons]::OK,
        [System.Windows.Forms.MessageBoxIcon]::Error
    ) | Out-Null
    exit $exitCode
}

param(
    [Parameter(Mandatory = $true)][string]$VentoyZip,
    [Parameter(Mandatory = $true)][string]$Output
)

$ErrorActionPreference = 'Stop'
$ventoyPath = (Resolve-Path -LiteralPath $VentoyZip).Path
$outputPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Output)
if (Test-Path -LiteralPath $outputPath) { throw "Output already exists: $outputPath" }

if ((Get-Item -LiteralPath $ventoyPath).Length -ne 16680699 -or
    (Get-FileHash -LiteralPath $ventoyPath).Hash -ne '082C478E8C432E1AC653899FCF50E3A4077A2851BC6112B5DDD30545962164A9') {
    throw "Unexpected Ventoy archive: $ventoyPath"
}

& dotnet build (Join-Path $PSScriptRoot 'NwtfInstaller.csproj') -c Release --ignore-failed-sources
if ($LASTEXITCODE -ne 0) { throw 'Installer build failed.' }
$stub = Join-Path $PSScriptRoot 'bin\Release\net472\NWTF-PE-v4-preview-Setup.exe'
$work = $outputPath + '.' + [guid]::NewGuid().ToString('N') + '.partial'
$target = [IO.File]::Open($work, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
try {
    foreach ($path in @($stub, $ventoyPath)) {
        $inputStream = [IO.File]::OpenRead($path)
        try { $inputStream.CopyTo($target, 1048576) }
        finally { $inputStream.Dispose() }
    }
    $footer = [Text.Encoding]::ASCII.GetBytes('NWTFPE4V-BUNDLE-02')
    $target.Write($footer, 0, $footer.Length)
    $target.Flush($true)
}
finally { $target.Dispose() }
[IO.File]::Move($work, $outputPath)
Get-Item -LiteralPath $outputPath | Select-Object FullName,Length

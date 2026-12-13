param(
    [Parameter(Mandatory = $true)][string]$Iso,
    [Parameter(Mandatory = $true)][string]$VentoyZip,
    [Parameter(Mandatory = $true)][string]$Output
)

$ErrorActionPreference = 'Stop'
$isoPath = (Resolve-Path -LiteralPath $Iso).Path
$ventoyPath = (Resolve-Path -LiteralPath $VentoyZip).Path
$outputPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Output)
if (Test-Path -LiteralPath $outputPath) { throw "Output already exists: $outputPath" }

$pins = @(
    @{ Path = $isoPath; Size = 1615976448; Hash = '8DBE56232C07A8B44973CDDBBB4C32EDC0705EE4AAB689CCD11C1098BFC502EC' },
    @{ Path = $ventoyPath; Size = 16680699; Hash = '082C478E8C432E1AC653899FCF50E3A4077A2851BC6112B5DDD30545962164A9' }
)
foreach ($pin in $pins) {
    if ((Get-Item -LiteralPath $pin.Path).Length -ne $pin.Size -or (Get-FileHash -LiteralPath $pin.Path).Hash -ne $pin.Hash) {
        throw "Unexpected input: $($pin.Path)"
    }
}

& dotnet build (Join-Path $PSScriptRoot 'NwtfInstaller.csproj') -c Release --ignore-failed-sources
if ($LASTEXITCODE -ne 0) { throw 'Installer build failed.' }
$stub = Join-Path $PSScriptRoot 'bin\Release\net472\NWTF-PE-v4-preview-Setup.exe'
$work = $outputPath + '.' + [guid]::NewGuid().ToString('N') + '.partial'
$target = [IO.File]::Open($work, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
try {
    foreach ($path in @($stub, $isoPath, $ventoyPath)) {
        $inputStream = [IO.File]::OpenRead($path)
        try { $inputStream.CopyTo($target, 1048576) }
        finally { $inputStream.Dispose() }
    }
    $footer = [Text.Encoding]::ASCII.GetBytes('NWTFPE4P-BUNDLE-01')
    $target.Write($footer, 0, $footer.Length)
    $target.Flush($true)
}
finally { $target.Dispose() }
[IO.File]::Move($work, $outputPath)
Get-Item -LiteralPath $outputPath | Select-Object FullName,Length

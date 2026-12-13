param(
    [string]$IsoPath = '',
    [string]$OutputDir = 'C:\Users\hong\Documents\iso',
    [ValidateSet('Both', 'Lite', 'Offline')]
    [string]$Edition = 'Both',
    [switch]$SkipTests
)

$ErrorActionPreference = 'Stop'
$cnPrefix = "NWTF$([char]0x793E)$([char]0x533A)PE-v4-preview"
if (-not $IsoPath) {
    $IsoPath = Join-Path $OutputDir "$cnPrefix.iso"
}
$projectDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$gradleBat = 'C:\Users\hong\.gradle\wrapper\dists\gradle-8.5-bin\688r70h1ua8mdw7tl9rk27cen\gradle-8.5\bin\gradle.bat'
if (-not (Test-Path $gradleBat)) {
    throw "Gradle 8.5 not found at $gradleBat"
}
if (-not $env:JAVA_HOME) {
    $jdk17 = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.13.11-hotspot'
    if (Test-Path $jdk17) { $env:JAVA_HOME = $jdk17 }
}

Push-Location $projectDir
try {
    if (-not $SkipTests) {
        & $gradleBat testLiteDebugUnitTest --no-daemon --offline
        if ($LASTEXITCODE -ne 0) { throw "Unit tests failed." }
    }

    if ($Edition -in @('Both', 'Lite')) {
        & $gradleBat assembleLiteRelease --no-daemon --offline
        if ($LASTEXITCODE -ne 0) { throw "Lite APK build failed." }
        $srcLite = Join-Path $projectDir 'app\build\outputs\apk\lite\release\app-lite-release.apk'
        $dstLite = Join-Path $OutputDir "$cnPrefix-Android-Beta-Lite.apk"
        Copy-Item -Path $srcLite -Destination $dstLite -Force
        Write-Output "Built Lite APK: $dstLite"
    }

    if ($Edition -in @('Both', 'Offline')) {
        if (-not (Test-Path $IsoPath)) {
            throw "PE4-pre ISO not found at $IsoPath"
        }
        $staging = Join-Path $env:TEMP ('nwtf-pe4-offline-assets-' + [guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Path $staging -Force | Out-Null
        try {
            New-Item -ItemType HardLink -Path (Join-Path $staging 'pe4-pre.iso') -Target $IsoPath | Out-Null
            & $gradleBat assembleOfflineRelease "-PofflineAssetsDir=$staging" "-Dorg.gradle.jvmargs=-Xmx3072m -Dfile.encoding=UTF-8" --no-daemon --offline
            if ($LASTEXITCODE -ne 0) { throw "Offline APK build failed." }
            $srcOff = Join-Path $projectDir 'app\build\outputs\apk\offline\release\app-offline-release.apk'
            $dstOff = Join-Path $OutputDir "$cnPrefix-Android-Beta-Offline.apk"
            Copy-Item -Path $srcOff -Destination $dstOff -Force
            Write-Output "Built Offline APK: $dstOff"
        } finally {
            if (Test-Path $staging) {
                Remove-Item -Path $staging -Recurse -Force -ErrorAction SilentlyContinue
            }
        }
    }
} finally {
    Pop-Location
}

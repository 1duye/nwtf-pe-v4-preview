param(
    [string]$OutputDir = 'C:\Users\hong\Documents\iso',
    [switch]$SkipTests
)

$ErrorActionPreference = 'Stop'
$projectDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$gradleBat = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.5-bin" -Recurse -Filter gradle.bat |
    Select-Object -First 1 -ExpandProperty FullName
if (-not $gradleBat) { throw 'Gradle 8.5 was not found.' }

Push-Location $projectDir
try {
    if (-not $SkipTests) {
        & $gradleBat testLiteDebugUnitTest --no-daemon --offline
        if ($LASTEXITCODE -ne 0) { throw 'Unit tests failed.' }
    }
    & $gradleBat assembleLiteRelease --no-daemon --offline
    if ($LASTEXITCODE -ne 0) { throw 'Online APK build failed.' }
    $source = Join-Path $projectDir 'app\build\outputs\apk\lite\release\app-lite-release.apk'
    $target = Join-Path $OutputDir "NWTF$([char]0x793E)$([char]0x533A)PE-v4-preview-Android-Beta-Online.apk"
    Copy-Item -LiteralPath $source -Destination $target -Force
    Get-Item -LiteralPath $target | Select-Object FullName, Length
} finally {
    Pop-Location
}

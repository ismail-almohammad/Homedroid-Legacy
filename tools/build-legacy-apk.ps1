# Reproducible end-to-end build script for Homedroid Legacy (Android 7.0 / API 24, armeabi-v7a).
# Usage:
#   .\tools\build-legacy-apk.ps1 -KeystorePath path\to\release.jks -KeyAlias homedroid-legacy
# Expects JAVA_HOME, ANDROID_HOME, ANDROID_NDK_HOME, and Go on PATH (or env overrides).
param(
    [string]$KeystorePath = $env:HOMEDROID_KEYSTORE,
    [string]$StorePassword = $env:HOMEDROID_KEYSTORE_PASSWORD,
    [string]$KeyAlias = $env:HOMEDROID_KEY_ALIAS,
    [string]$KeyPassword = $env:HOMEDROID_KEY_PASSWORD,
    [switch]$SkipNative
)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot

if (-not $SkipNative) {
    Write-Host '=== 1. Building Go native daemons (armeabi-v7a, API 24, no RELR) ==='
    & "$PSScriptRoot/build-go-native.ps1" -Abis @('armeabi-v7a') -Api 24
    Write-Host '=== 2. Building PRoot + loader (armeabi-v7a, API 24, no RELR) ==='
    & "$PSScriptRoot/build-proot-native.ps1" -Abi 'armeabi-v7a' -Api 24
}

Write-Host '=== 3. Verifying armeabi-v7a ELF32 binaries (API 24 / zero RELR) ==='
$jniDir = Join-Path $projectRoot 'app/src/main/jniLibs/armeabi-v7a'
$expected = @('libsshd.so', 'libcaddy.so', 'libcloudflared.so', 'libtailscaled.so', 'libproot.so', 'libproot-loader.so')
foreach ($name in $expected) {
    $path = Join-Path $jniDir $name
    if (-not (Test-Path $path)) { throw "Missing native binary: $path" }
}
$readelf = Join-Path $env:ANDROID_NDK_HOME 'toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-readelf.exe'
if (Test-Path $readelf) {
    foreach ($name in $expected) {
        $path = Join-Path $jniDir $name
        $hdr = (& $readelf -h $path) -join "`n"
        if ($hdr -notmatch 'ELF32' -or $hdr -notmatch 'ARM') { throw "$name is not ELF32 ARM!" }
        $dyn = (& $readelf -d $path 2>$null) -join "`n"
        if ($dyn -match 'ANDROID_RELR|0x6fffe00[013]|\(RELR\)') {
            throw "$name contains RELR relocations unsupported by Android 7.0's linker!"
        }
        $ver = (& $readelf -V $path 2>$null) -join "`n"
        if ($ver -match 'LIBC_[OPQRSTUV]') {
            throw "$name references Bionic symbols newer than API 24!"
        }
        Write-Host "  OK: $name (ELF32 ARM, no RELR, API <= 24)"
    }
}

Write-Host '=== 4. Building signed armeabi-v7a Release APK ==='
if ($KeystorePath) {
    $env:HOMEDROID_KEYSTORE = $KeystorePath
    $env:HOMEDROID_KEYSTORE_PASSWORD = $StorePassword
    $env:HOMEDROID_KEY_ALIAS = $KeyAlias
    $env:HOMEDROID_KEY_PASSWORD = $KeyPassword
}
Push-Location $projectRoot
try {
    & .\gradlew.bat --no-daemon assembleRelease
    if ($LASTEXITCODE -ne 0) { throw "Gradle assembleRelease failed" }
} finally { Pop-Location }

$apk = Join-Path $projectRoot 'app/build/outputs/apk/release/app-armeabi-v7a-release.apk'
if (-not (Test-Path $apk)) { throw "Expected APK not found: $apk" }

# Verify APK contains only armeabi-v7a native libs and no arm64-v8a
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($apk)
try {
    $libEntries = $zip.Entries | Where-Object { $_.FullName -like 'lib/*' } | Select-Object -ExpandProperty FullName
    $nonArmv7 = $libEntries | Where-Object { $_ -notlike 'lib/armeabi-v7a/*' }
    if ($nonArmv7) { throw "APK contains non-armeabi-v7a binaries: $($nonArmv7 -join ', ')" }
    Write-Host "APK native entries: $($libEntries -join ', ')"
} finally { $zip.Dispose() }

# Verify APK signature with apksigner if available
$apksigner = Get-ChildItem (Join-Path $env:ANDROID_HOME 'build-tools') -Recurse -Filter 'apksigner.bat' -ErrorAction SilentlyContinue | Sort-Object FullName | Select-Object -Last 1
if ($apksigner) {
    & $apksigner.FullName verify --print-certs $apk
    if ($LASTEXITCODE -ne 0) { throw "apksigner verification failed" }
}

$hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Host "=== BUILD COMPLETE ==="
Write-Host "APK:    $apk"
Write-Host "Size:   $((Get-Item $apk).Length) bytes"
Write-Host "SHA256: $hash"

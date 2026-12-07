# Windows cross-build for the Go daemons (Homedroid Legacy, API 24, armeabi-v7a default).
param(
    [string[]]$Abis = @('armeabi-v7a'),
    [int]$Api = 24
)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
if (-not $env:ANDROID_NDK_HOME -and (Test-Path (Join-Path $projectRoot '.tools/java'))) {
    . "$PSScriptRoot/dev.ps1"
}
if (-not $env:ANDROID_NDK_HOME) {
    if ($env:ANDROID_HOME -and (Test-Path (Join-Path $env:ANDROID_HOME 'ndk'))) {
        $ndkDir = Get-ChildItem -LiteralPath (Join-Path $env:ANDROID_HOME 'ndk') -Directory | Sort-Object Name | Select-Object -Last 1
        if ($ndkDir) { $env:ANDROID_NDK_HOME = $ndkDir.FullName }
    }
}
if (-not $env:ANDROID_NDK_HOME -or -not (Test-Path $env:ANDROID_NDK_HOME)) {
    throw "Android NDK not found; set ANDROID_NDK_HOME"
}
if (-not $env:GOPATH) { $env:GOPATH = "$projectRoot/.tools/go-cache" }
if (-not $env:GOCACHE) { $env:GOCACHE = "$projectRoot/.tools/go-build-cache" }
$work = "$projectRoot/native/.work"
# Applies a patch unless it already is. The reverse check reports on stderr when it isn't,
# which Windows PowerShell would otherwise turn into a terminating error.
function Apply-Patch([string]$file, [string]$what) {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try {
        git apply --reverse --check $file 2>$null | Out-Null
        if ($LASTEXITCODE -ne 0) {
            git apply $file
            if ($LASTEXITCODE -ne 0) { throw "$what patch failed" }
        }
    } finally { $ErrorActionPreference = $old }
}
New-Item -ItemType Directory -Force -Path $work | Out-Null
$sources = @(
    @{ Name='sshd'; Dir="$projectRoot/native/sshd"; Package='.'; Tags=''; Flags='' },
    @{ Name='caddy'; Repo='https://github.com/caddyserver/caddy.git'; Tag='v2.11.4'; Package='./cmd/caddy'; Tags=''; Flags='' },
    @{ Name='cloudflared'; Repo='https://github.com/cloudflare/cloudflared.git'; Tag='2026.9.3'; Package='./cmd/cloudflared'; Tags=''; Flags='-X main.Version=2026.9.3' },
    @{ Name='tailscaled'; Repo='https://github.com/tailscale/tailscale.git'; Tag='v1.102.5'; Package='./cmd/tailscaled';
       Tags='ts_include_cli,ts_omit_aws,ts_omit_bird,ts_omit_tap,ts_omit_kube,ts_omit_completion,ts_omit_ssh,ts_omit_wakeonlan,ts_omit_capture,ts_omit_relayserver,ts_omit_systray,ts_omit_taildrop,ts_omit_tpm,ts_omit_desktop_sessions';
       Flags='-X tailscale.com/version.longStamp=1.102.5 -X tailscale.com/version.shortStamp=1.102.5' }
)
foreach ($src in $sources) {
    if ($src.Repo) {
        $src.Dir = "$work/$($src.Name)-$($src.Tag)"
        if (!(Test-Path -LiteralPath "$($src.Dir)/go.mod")) {
            git clone --quiet --depth 1 --branch $src.Tag $src.Repo $src.Dir
            if ($LASTEXITCODE -ne 0) { throw "Could not fetch $($src.Name)" }
        } else {
            git -C $src.Dir checkout -- .
            if ($LASTEXITCODE -ne 0) { throw "Could not reset $($src.Name)" }
            git -C $src.Dir clean -fd | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Could not clean $($src.Name)" }
        }
    }
    Push-Location $src.Dir
    try {
        if ($src.Name -eq 'caddy') { Apply-Patch "$projectRoot/native/patches/caddy-cel-v2.patch" 'Caddy CEL compatibility' }
        if ($src.Name -eq 'tailscaled') {
            Apply-Patch "$projectRoot/native/patches/tailscale-local-port-map.patch" 'Tailscale local port map'
            Apply-Patch "$projectRoot/native/patches/tailscale-android-interfaces.patch" 'Tailscale Android interface fallback'
        }
        $env:GOOS = 'linux'; $env:GOARCH = 'amd64'; $env:CGO_ENABLED = '0'; $env:GOARM = ''
        $pins = @(Get-Content "$projectRoot/native/go-security-deps.txt" | Where-Object { $_ -match "^$($src.Name) " } | ForEach-Object { ($_ -split ' ')[1] })
        if ($pins.Count) {
            go get @pins
            if ($LASTEXITCODE -ne 0) { throw "Security dependency update failed: $($src.Name)" }
        }
        foreach ($abi in $Abis) {
            $triple = switch ($abi) {
                'arm64-v8a' { $env:GOARCH='arm64'; $env:GOARM=''; "aarch64-linux-android$Api" }
                'armeabi-v7a' { $env:GOARCH='arm'; $env:GOARM='7'; "armv7a-linux-androideabi$Api" }
                'x86_64' { $env:GOARCH='amd64'; $env:GOARM=''; "x86_64-linux-android$Api" }
                default { throw "Unsupported ABI: $abi" }
            }
            $env:GOOS='android'; $env:CGO_ENABLED='1'
            $env:CC = "$env:ANDROID_NDK_HOME/toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe --target=$triple"
            # Android 7.0 (API 24) linker ignores DT_ANDROID_RELR (0x6fffe000) and crashes immediately.
            $env:CGO_LDFLAGS = '-Wl,--pack-dyn-relocs=none'
            $outDir = "$projectRoot/app/src/main/jniLibs/$abi"
            New-Item -ItemType Directory -Force -Path $outDir | Out-Null
            Write-Host "Building $($src.Name) ($abi, API $Api)"
            go build -mod=mod -trimpath -buildvcs=false "-tags=$($src.Tags)" "-ldflags=-s -w -extldflags=-Wl,--pack-dyn-relocs=none $($src.Flags)" -o "$outDir/lib$($src.Name).so" $src.Package
            if ($LASTEXITCODE -ne 0) { throw "Native build failed: $($src.Name) ($abi)" }
        }
    } finally { Pop-Location }
}

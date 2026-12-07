# Windows/NDK cross-build for PRoot + static talloc (Homedroid Legacy, API 24, armeabi-v7a).
# Mirrors native/build-proot.sh (including all Homedroid patches) while explicitly disabling
# DT_ANDROID_RELR (-Wl,--pack-dyn-relocs=none) so Android 7.0's linker loads libproot.so cleanly.
param(
    [string]$Abi = 'armeabi-v7a',
    [int]$Api = 24
)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
if ($Abi -ne 'armeabi-v7a') {
    throw "tools/build-proot-native.ps1 targets armeabi-v7a (use native/build-proot.sh for multi-ABI Linux builds)."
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

$PROOT_VERSION = '5.1.107.95'
$PROOT_SHA256 = 'f76716a9531c25be6f0bf7eb21003f0ebec3f832085a7fc233c3f475e75e4bf5'
$TALLOC_VERSION = '2.4.3'
$TALLOC_SHA256 = 'dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd'

$tc = Join-Path $env:ANDROID_NDK_HOME 'toolchains/llvm/prebuilt/windows-x86_64/bin'
$clang = Join-Path $tc 'clang.exe'
$ar = Join-Path $tc 'llvm-ar.exe'
$strip = Join-Path $tc 'llvm-strip.exe'
$target = "armv7a-linux-androideabi$Api"

$work = Join-Path $projectRoot 'native/.work'
$outDir = Join-Path $projectRoot "app/src/main/jniLibs/$Abi"
New-Item -ItemType Directory -Force -Path $work, $outDir | Out-Null

function Fetch-Verified([string]$file, [string]$expectedHash, [string[]]$urls) {
    $path = Join-Path $work $file
    $ok = $false
    if (Test-Path $path) {
        $actual = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($actual -eq $expectedHash) { $ok = $true }
    }
    if (-not $ok) {
        foreach ($u in $urls) {
            & curl.exe -fsSL --retry 2 --max-time 120 -o $path $u
            if ($LASTEXITCODE -eq 0) {
                $actual = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
                if ($actual -eq $expectedHash) { $ok = $true; break }
            }
        }
    }
    if (-not $ok) { throw "SHA-256 verification failed for $file" }
}

Fetch-Verified "proot-$PROOT_VERSION.tar.gz" $PROOT_SHA256 @(
    "https://github.com/termux/proot/archive/v$PROOT_VERSION.tar.gz"
)
Fetch-Verified "talloc-$TALLOC_VERSION.tar.gz" $TALLOC_SHA256 @(
    "https://www.samba.org/ftp/talloc/talloc-$TALLOC_VERSION.tar.gz",
    "https://distfiles.alpinelinux.org/distfiles/v3.24/talloc-$TALLOC_VERSION.tar.gz"
)

if (-not (Test-Path (Join-Path $work "proot-$PROOT_VERSION"))) {
    & tar.exe -xzf (Join-Path $work "proot-$PROOT_VERSION.tar.gz") -C $work
}
if (-not (Test-Path (Join-Path $work "talloc-$TALLOC_VERSION"))) {
    & tar.exe -xzf (Join-Path $work "talloc-$TALLOC_VERSION.tar.gz") -C $work
}

# 1. Build static libtalloc.a
$sysroot = Join-Path $work "sysroot-$Abi-api$Api"
$sysLib = Join-Path $sysroot 'lib'
$sysInc = Join-Path $sysroot 'include'
New-Item -ItemType Directory -Force -Path $sysLib, $sysInc | Out-Null

$tallocSrc = Join-Path $work "talloc-$TALLOC_VERSION"
$tallocObj = Join-Path $sysroot 'talloc.o'
$libtalloc = Join-Path $sysLib 'libtalloc.a'

Write-Host "==> Building static talloc ($Abi, API $Api)"
$tallocFlags = @(
    "--target=$target", '-O2', '-fPIC', '-c',
    '-D__STDC_WANT_LIB_EXT1__=1', '-DNO_CONFIG_H', '-D_GNU_SOURCE', '-D_FILE_OFFSET_BITS=64',
    '-DTALLOC_BUILD_VERSION_MAJOR=2', '-DTALLOC_BUILD_VERSION_MINOR=4', '-DTALLOC_BUILD_VERSION_RELEASE=3',
    '-D_PUBLIC_=', '-DHAVE_INTTYPES_H=1', '-DHAVE_STDINT_H=1', '-DHAVE_STDBOOL_H=1',
    '-DHAVE_STRING_H=1', '-DHAVE_STRINGS_H=1', '-DHAVE_UNISTD_H=1', '-DHAVE_MALLOC_H=1',
    '-DHAVE_SYS_AUXV_H=1', '-DHAVE_GETAUXVAL=1', '-DHAVE_CONSTRUCTOR_ATTRIBUTE=1',
    '-DHAVE_INTPTR_T=1', '-DHAVE_STRNLEN=1', '-DHAVE_VASPRINTF=1', '-DHAVE_VSNPRINTF=1',
    '-DHAVE_SNPRINTF=1', '-DHAVE_C99_VSNPRINTF=1', '-DHAVE_MEMMOVE=1', '-DHAVE_STRDUP=1', '-DHAVE_STRNDUP=1',
    '-DHAVE_DECL_EWOULDBLOCK=1', '-DHAVE_ERRNO_DECL=1', '-DHAVE_VA_COPY=1',
    '-DHAVE_BOOL=1', '-DHAVE_PTRDIFF_T=1', '-DHAVE_UINTPTR_T=1', '-DHAVE_SSIZE_T=1',
    '-DHAVE_LIMITS_H=1', '-DHAVE_STDDEF_H=1', '-DHAVE_SYS_TYPES_H=1',
    '-DHAVE_USLEEP=1', '-DHAVE_DLFCN_H=1', '-DHAVE_DLOPEN=1', '-DHAVE_DLSYM=1',
    '-DHAVE_STRTOLL=1', '-DHAVE_STRTOULL=1', '-DHAVE_MEMSET_EXPLICIT=0',
    '-I', $tallocSrc, '-I', (Join-Path $tallocSrc 'lib/replace'),
    (Join-Path $tallocSrc 'talloc.c'), '-o', $tallocObj
)
& $clang @tallocFlags
if ($LASTEXITCODE -ne 0) { throw "talloc compilation failed" }
if (Test-Path $libtalloc) { Remove-Item -Force $libtalloc }
& $ar rcs $libtalloc $tallocObj
if ($LASTEXITCODE -ne 0) { throw "llvm-ar failed for libtalloc.a" }
Copy-Item -Force (Join-Path $tallocSrc 'talloc.h') $sysInc

# 2. Prepare patched PRoot build tree
Write-Host "==> Preparing patched PRoot ($Abi, API $Api)"
$prootBuild = Join-Path $work "proot-build-$Abi-api$Api"
if (Test-Path $prootBuild) { Remove-Item -Recurse -Force $prootBuild }
Copy-Item -Recurse -Force (Join-Path $work "proot-$PROOT_VERSION") $prootBuild

$prootSrc = Join-Path $prootBuild 'src'
$ashmemFile = Join-Path $prootSrc 'extension/ashmem_memfd/ashmem_memfd.c'
$ashmemText = Get-Content -Raw -LiteralPath $ashmemFile
if (-not $ashmemText.StartsWith('#include <string.h>')) {
    Set-Content -NoNewline -LiteralPath $ashmemFile -Value ("#include <string.h>`n" + $ashmemText)
}

$patchExe = 'C:\Program Files\Git\usr\bin\patch.exe'
$patches = Get-ChildItem -LiteralPath (Join-Path $projectRoot 'native/patches') -Filter 'proot-*.patch' | Sort-Object Name
foreach ($p in $patches) {
    Write-Host "    Applying $($p.Name)"
    if (Test-Path $patchExe) {
        $patchContent = [System.IO.File]::ReadAllText($p.FullName).Replace("`r`n", "`n")
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $patchExe
        $psi.Arguments = "-s -p1 -d `"$prootBuild`""
        $psi.RedirectStandardInput = $true
        $psi.RedirectStandardError = $true
        $psi.UseShellExecute = $false
        $proc = [System.Diagnostics.Process]::Start($psi)
        $proc.StandardInput.Write($patchContent)
        $proc.StandardInput.Close()
        $err = $proc.StandardError.ReadToEnd()
        $proc.WaitForExit()
        if ($proc.ExitCode -ne 0) { throw "patch failed for $($p.Name): $err" }
    } else {
        Push-Location $prootBuild
        try {
            & git apply --ignore-whitespace $p.FullName
            if ($LASTEXITCODE -ne 0) { throw "git apply failed for $($p.Name)" }
        } finally { Pop-Location }
    }
}

# 3. Feature checks & build.h
$commonCpp = @(
    "-I$prootSrc", "-I$sysInc",
    '-D_FILE_OFFSET_BITS=64', '-D_GNU_SOURCE',
    '-DARG_MAX=131072'
)

$buildH = @(
    '/* Auto-generated by tools/build-proot-native.ps1 */',
    '#ifndef BUILD_H',
    '#define BUILD_H',
    "#define VERSION `"$PROOT_VERSION`"",
    '#define PROOT_UNBUNDLE_LOADER "/nonexistent"'
)
foreach ($feat in @('process_vm', 'seccomp_filter')) {
    $checkC = Join-Path $prootSrc ".check_$feat.c"
    $checkBin = Join-Path $prootSrc ".check_$feat.bin"
    $oldPref = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    & $clang "--target=$target" @commonCpp $checkC -o $checkBin 2>$null
    $rc = $LASTEXITCODE
    $ErrorActionPreference = $oldPref
    if ($rc -eq 0 -and (Test-Path $checkBin)) {
        $macro = "HAVE_$($feat.ToUpperInvariant())"
        $buildH += "#define $macro"
        Write-Host "    Feature detected: $macro"
    }
}
$buildH += '#endif /* BUILD_H */'
$buildHPath = Join-Path $prootSrc 'build.h'
[System.IO.File]::WriteAllText($buildHPath, ($buildH -join "`n") + "`n")
$prootCpp = $commonCpp + @('-include', $buildHPath)

# 4. Build static loader (libproot-loader.so)
Write-Host "==> Building PRoot loader ($Abi, API $Api)"
$loaderObj = Join-Path $prootSrc 'loader/loader.o'
$asmObj = Join-Path $prootSrc 'loader/assembly.o'
$loaderOut = Join-Path $prootSrc 'loader/loader'

& $clang "--target=$target" @commonCpp -Wall -Wextra -O2 -fPIC -ffreestanding -c (Join-Path $prootSrc 'loader/loader.c') -o $loaderObj
if ($LASTEXITCODE -ne 0) { throw "loader.c failed" }
& $clang "--target=$target" @commonCpp -Wall -Wextra -O2 -fPIC -ffreestanding -c (Join-Path $prootSrc 'loader/assembly.S') -o $asmObj
if ($LASTEXITCODE -ne 0) { throw "assembly.S failed" }
& $clang "--target=$target" -o $loaderOut $loaderObj $asmObj -static -nostdlib '-Wl,--build-id=none,-Ttext=0x20000000,--rosegment,-z,noexecstack'
if ($LASTEXITCODE -ne 0) { throw "loader link failed" }

# 5. Compile all PRoot C sources
Write-Host "==> Building PRoot tracer ($Abi, API $Api)"
$relSources = @(
    'cli/cli.c', 'cli/proot.c', 'cli/note.c',
    'execve/enter.c', 'execve/exit.c', 'execve/shebang.c', 'execve/elf.c',
    'execve/ldso.c', 'execve/auxv.c', 'execve/aoxp.c',
    'path/binding.c', 'path/glue.c', 'path/canon.c', 'path/f2fs-bug.c',
    'path/path.c', 'path/proc.c', 'path/temp.c',
    'syscall/seccomp.c', 'syscall/syscall.c', 'syscall/chain.c', 'syscall/enter.c',
    'syscall/exit.c', 'syscall/sysnum.c', 'syscall/socket.c', 'syscall/heap.c',
    'syscall/rlimit.c', 'syscall/pipe_shadow.c',
    'tracee/tracee.c', 'tracee/mem.c', 'tracee/reg.c', 'tracee/event.c',
    'tracee/seccomp.c', 'tracee/statx.c',
    'ptrace/ptrace.c', 'ptrace/user.c', 'ptrace/wait.c',
    'extension/extension.c',
    'extension/ashmem_memfd/ashmem_memfd.c',
    'extension/kompat/kompat.c',
    'extension/fake_id0/chown.c', 'extension/fake_id0/chroot.c',
    'extension/fake_id0/getsockopt.c', 'extension/fake_id0/sendmsg.c',
    'extension/fake_id0/socket.c', 'extension/fake_id0/open.c',
    'extension/fake_id0/unlink.c', 'extension/fake_id0/rename.c',
    'extension/fake_id0/chmod.c', 'extension/fake_id0/utimensat.c',
    'extension/fake_id0/access.c', 'extension/fake_id0/exec.c',
    'extension/fake_id0/link.c', 'extension/fake_id0/symlink.c',
    'extension/fake_id0/mk.c', 'extension/fake_id0/stat.c',
    'extension/fake_id0/helper_functions.c', 'extension/fake_id0/fake_id0.c',
    'extension/hidden_files/hidden_files.c',
    'extension/mountinfo/mountinfo.c',
    'extension/port_switch/port_switch.c',
    'extension/sysvipc/sysvipc.c', 'extension/sysvipc/sysvipc_msg.c',
    'extension/sysvipc/sysvipc_sem.c', 'extension/sysvipc/sysvipc_shm.c',
    'extension/link2symlink/link2symlink.c',
    'extension/fix_symlink_size/fix_symlink_size.c'
)

$objs = @()
foreach ($rel in $relSources) {
    $srcPath = Join-Path $prootSrc $rel
    $objPath = Join-Path $prootSrc ($rel -replace '\.c$', '.o')
    & $clang "--target=$target" @prootCpp -Wall -Wextra -Wno-unused-parameter -O2 -c $srcPath -o $objPath
    if ($LASTEXITCODE -ne 0) { throw "Failed compiling $rel" }
    $objs += $objPath
}

$prootUnstripped = Join-Path $prootSrc 'proot'
& $clang "--target=$target" -o $prootUnstripped @objs "-L$sysLib" -ltalloc '-Wl,-z,noexecstack' '-Wl,--pack-dyn-relocs=none'
if ($LASTEXITCODE -ne 0) { throw "PRoot link failed" }

$prootOut = Join-Path $outDir 'libproot.so'
$loaderDest = Join-Path $outDir 'libproot-loader.so'
& $strip $prootUnstripped -o $prootOut
if ($LASTEXITCODE -ne 0) { throw "llvm-strip failed for libproot.so" }
Copy-Item -Force $loaderOut $loaderDest

Write-Host "==> Built PRoot artifacts:"
Get-Item $prootOut, $loaderDest | Select-Object Name, Length

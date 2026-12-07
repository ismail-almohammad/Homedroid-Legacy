# Homedroid Legacy – Technical Android 7.0 (API 24) Compatibility Report

> **Upstream Baseline:** [`sudiptacmd/homedroid`](https://github.com/sudiptacmd/homedroid) commit `3a24f37` (v1.0.0, GPL-3.0)  
> **Fork Repository:** [`ismail-almohammad/Homedroid-Legacy`](https://github.com/ismail-almohammad/Homedroid-Legacy)  
> **Target OS / ABI:** Android 7.0 Nougat (API 24), `armeabi-v7a` (32-bit ARMv7)  
> **Status:** Pre-port static source, resource, ELF binary, Alpine repository, and read-only hardware analysis. **No Android 7 compatibility is claimed until the built APK is installed, launched, and verified on real hardware.**

---

## 1. Real Target Hardware Profile (Read-Only ADB Inspection)

Measured read-only via `adb` on device `ZW3228HJW9`:

| Property | Observed Value | Porting Implication |
|---|---|---|
| Device / Model | Motorola Moto C (`namath` / `namath_54`, XT1754) | Target legacy hardware |
| Build / Android | `NRD90M.062` — Android **7.0** (API **24**), Patch `2018-11-05` | Strict API 24 ceiling without guards/desugaring |
| Fingerprint | `motorola/namath_54/namath:7.0/NRD90M.062/1553044434:user/release-keys` | Stock unrooted release firmware |
| CPU / SoC | MediaTek MT6737M, Cortex-A53 (`0xd03`) in 32-bit mode (`ARMv7 Processor rev 4 (v7l)`) | Strictly 32-bit userspace |
| Supported ABIs | `armeabi-v7a,armeabi` (`abilist64` empty) | Zero ARM64 binaries allowed |
| CPU Features | `half thumb fastmult vfp edsp neon vfpv3 tls vfpv4 idiva idivt vfpd32 lpae evtstrm sha2` | Full hard-float VFPv3/v4 + NEON; runs both Alpine `armhf` and `armv7` |
| Kernel | `Linux localhost 3.18.35+ #1 SMP PREEMPT armv7l` | Linux < 4.8 (requires PRoot old-seccomp sysexit fix); kernel >= 3.17 (`memfd_create` available, `/dev/ashmem` also present) |
| Namespaces (`/proc/self/ns`) | `mnt` only (no user/pid/net namespaces) | PRoot mandatory for Alpine Linux rootfs |
| SELinux / Seccomp | `Enforcing`, `Seccomp: 0` (no Android 8+ app seccomp filter) | PRoot runs cleanly; `nativeLibraryDir` execution avoids any exec restrictions |
| RAM / Swap | `MemTotal: 929,392 kB` (~907 MiB), `MemAvailable: ~416 MiB`, `SwapTotal: 464,692 kB` (~453 MiB) | Severe memory pressure — aggressive thread, heap, Go GC, and module limits required |
| Dalvik VM Limits | `heapgrowthlimit=128m`, `heapsize=256m`, `ro.config.low_ram=""` | Keep JVM allocations lean; do not rely solely on `ActivityManager.isLowRamDevice` |
| Internal Storage (`/data`) | 11 GB total, **7.9 GB available** (26% used) | Sufficient for Alpine minirootfs + lightweight packages |
| Wi-Fi (`wlan0`) | `192.168.0.250/24` (reachable over LAN) | Allows real multi-device LAN testing |
| System Tools | `/system/bin/setsid` (toybox, no `-w`), `/system/bin/rm`, `/system/bin/true`, `/system/bin/sh` (`MIRBSD KSH R52` supporting `EPOCHREALTIME` and `${\|...;}`) | `Setsid.kt` auto-detects lack of `-w` cleanly; `Paths.kt` mksh history hook works |
| System WebView | `com.android.chrome` **89.0.4389.105** (>= 86) | In-app `DashboardActivity` WebView works once `WebView.getCurrentWebViewPackage()` (API 26) is guarded |

---

## 2. Complete Audit of APIs & Resources Incompatible with Android 7.0 (API 24)

Combined results of **Android Lint (`NewApi` + `InlinedApi` at `minSdk = 24`)**, **AAPT2 resource linking**, and **manual runtime/JCA/Android-7-quirk audit** across all 113 main Kotlin files, `AndroidManifest.xml`, and `app/src/main/res/`:

- **272** Android Lint `NewApi` / `InlinedApi` findings
- **1** AAPT2 hard build blocker (`<adaptive-icon>` in `mipmap-anydpi/`)
- **1** Lint control-flow blindspot (`DockLauncher.kt` lines 58–71)
- **3** Runtime-only Android 7 hazards not detectable by static Lint (`PBKDF2WithHmacSHA256`, `WifiManager` non-Application context, `PendingIntent.FLAG_MUTABLE`)

### 2.1 Build & Resource Blockers

| File | Item | Min API | Impact on API 24 | Planned Remediation |
|---|---|---|---|---|
| `app/build.gradle.kts:42` | `minSdk = 28` | 28 | Refuses install on Android 7.0 (`INSTALL_FAILED_OLDER_SDK`) | Lower `minSdk = 24`; keep `compileSdk = 36`, `targetSdk = 36`; enable `isCoreLibraryDesugaringEnabled = true` with `desugar_jdk_libs_nio` |
| `res/mipmap-anydpi/ic_launcher.xml` | `<adaptive-icon>` | 26 | **AAPT2 link failure** at `minSdk = 24` | Move adaptive icon to `res/mipmap-anydpi-v26/ic_launcher.xml` and provide API 24-compatible vector/layer launcher icon in `res/mipmap-anydpi/` or density mipmap PNGs |
| `res/values/styles.xml:12` | `android:windowLightNavigationBar` | 27 | Lint `NewApi` error | Move to `res/values-v27/styles.xml` (or inherit base theme) |
| `res/values/dock.xml:9` | `android:windowLayoutInDisplayCutoutMode` | 27/28 | Lint `NewApi` error | Move to `res/values-v28/dock.xml` (base `DockTheme` in `values/dock.xml`) |

### 2.2 Foreground Services & Notifications (API 26)

| File(s) & Lines | Incompatible API | Min API | Planned Remediation |
|---|---|---|---|
| `ServerService.kt:60,64,75,92,100,124,130` | `Context.startForegroundService(Intent)` | 26 | Add `Compat.startForegroundService(ctx, intent)`: uses `startForegroundService` on API >= 26, `startService` on API < 26 |
| `CameraService.kt:40`, `DesktopWebcamService.kt:50` | `Context.startForegroundService(Intent)` | 26 | Route through `Compat.startForegroundService` |
| `StatusWidget.kt:232` | `PendingIntent.getForegroundService(...)` | 26 | Use `PendingIntent.getService(...)` on API < 26 |
| `ServerService.kt:643,647` | `NotificationChannel`, `Notification.Builder(ctx, channelId)` | 26 | Centralize in `Compat.notificationBuilder(ctx, channelId, name, importance, silent)`: create channel + channel builder on API >= 26; classic `Notification.Builder(ctx)` + priority/sound/vibrate on API < 26 |
| `CameraService.kt:120-122,148` | `NotificationChannel`, `Notification.Builder(ctx, id)` | 26 | Route through `Compat.notificationBuilder` |
| `DesktopWebcamService.kt:90,93` | `NotificationChannel`, `Notification.Builder(ctx, id)` | 26 | Route through `Compat.notificationBuilder` |
| `Cluster.kt:353,359,366` | `NotificationChannel`, `Notification.Builder(ctx, id)`, `setTimeoutAfter` | 26 | Route through `Compat.notificationBuilder`; guard `setTimeoutAfter` on API >= 26 |
| `DockLauncher.kt:58-64,71` | `NotificationChannel`, `Notification.Builder(ctx, id)`, `setTimeoutAfter` | 26 | *(Lint blindspot behind `if (SDK_INT >= 33 && ...) return`)* — route through `Compat.notificationBuilder`; guard `setTimeoutAfter` on API >= 26 |
| `Updater.kt:257,261` | `NotificationChannel`, `Notification.Builder(ctx, id)` | 26 | Route through `Compat.notificationBuilder` |

### 2.3 Java 8+ Core Libraries (`java.nio.file`, `java.time`, `java.util.Base64`, `java.lang.Process`)

| Category | Affected Files & Hits | Min API | Planned Remediation |
|---|---|---|---|
| **`java.nio.file.*`** (101 Lint hits) | `AppArchive.kt` (38), `FileBrowser.kt` (43), `DeployCore.kt` (12), `ClusterCore.kt` (4), `Databases.kt` (2), `Deploys.kt` (2), `ModuleConnectionCore.kt` (2) | 26 | Enable AGP Core Library Desugaring with `com.android.tools:desugar_jdk_libs_nio:2.1.5` **and** verify POSIX symlink/move/walk behavior on real Android 7 hardware (with safe `android.system.Os` / `java.io.File` fallbacks where needed) |
| **`java.time.*`** (37 Lint hits) | `Routines.kt` (17), `RoutinesCore.kt` (20) | 26 | Covered automatically by `desugar_jdk_libs_nio:2.1.5` |
| **`java.util.Base64`** (23 Lint hits) | `AppLock.kt` (4), `MacroAssets.kt` (4), `RoutinesCore.kt` (4), `SecretStore.kt` (4), `SshAdmin.kt` (7), `Terminal.kt` (4) | 26 | Not desugared by all desugar tables — replace with a pure-Kotlin, zero-dependency RFC 4648 `Base64Compat` helper (standard, no-padding, and MIME decoder) that works identically in JVM unit tests and Android API 24+ |
| **`java.lang.Process`** (9 Lint hits) | `Domains.kt:470`, `LlamaRuntime.kt:126`, `NetworkTools.kt:243`, `Supervisor.kt:62`, `Tailscale.kt:48` (`waitFor(timeout, unit)`, `isAlive`, `destroyForcibly`) | 26 | Implement `ProcessCompat.waitFor(proc, timeout, unit)`, `ProcessCompat.isAlive(proc)` (via `exitValue()`), and `ProcessCompat.destroyForcibly(proc)` (`destroy()` on API < 26) |

### 2.4 Android Framework UI, Window, Biometrics, PackageManager, WebView, Camera & System APIs

| File & Lines | Incompatible API | Min API | Planned Remediation |
|---|---|---|---|
| `UiTokens.kt:200`, `DockFaces.kt:152-153`, `MacroLook.kt:39`, `MainActivity.kt:370`, `MobileUi.kt:354` | `Typeface.create(base, weight, italic)` | 28 | Helper `Compat.typeface(base, weight, italic)`: uses 3-arg `Typeface.create` on API >= 28; maps weight (`>=600` -> `BOLD`, `500` -> `sans-serif-medium`, `<=300` -> `sans-serif-light`, else `NORMAL`) on API < 28 |
| `UiWidgets.kt:24` | `ValueAnimator.areAnimatorsEnabled()` | 26 | Guard on API >= 26; on API < 26 return `true` (or read `Settings.Global.ANIMATOR_DURATION_SCALE`) |
| `MobileUi.kt:157` | `TextView.setLineHeight(Int)` | 28 | Guard on API >= 28; on API < 28 compute extra line spacing via `setLineSpacing(extra, 1f)` |
| `MobileUi.kt:280,940` | `View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR` | 26 | Only apply flag when `Build.VERSION.SDK_INT >= 26` |
| `MobileUi.kt:314,400,920`, `AppsActivity.kt:149`, `LockActivity.kt:42` | `View.setAccessibilityHeading(Boolean)` | 28 | Helper `View.setHeadingCompat()`: no-op on API < 28 |
| `MobileUi.kt:572`, `AppsActivity.kt:167,365`, `MainActivity.kt:152` | `View.setTooltipText` / `getTooltipText` | 26 | Helper `View.setTooltipCompat()`: no-op on API < 26 |
| `MobileUi.kt:856` | `View.setImportantForAutofill` / `IMPORTANT_FOR_AUTOFILL_NO` | 26 | Guard on `Build.VERSION.SDK_INT >= 26` |
| `MainActivity.kt:149` | `Settings.Global.DEVICE_NAME` | 25 | Guard on `Build.VERSION.SDK_INT >= 25`; fallback to `"${Build.MANUFACTURER} ${Build.MODEL}"` |
| `DockScreen.kt:94,96`, `MacroPadActivity.kt:155-157` | `WindowInsets.getDisplayCutout()`, `DisplayCutout.getSafeInset*()` | 28 | Guard on `Build.VERSION.SDK_INT >= 28` (no display cutouts on API < 28) |
| `MacroPadActivity.kt:195` | `View.setOutlineSpotShadowColor`, `setOutlineAmbientShadowColor` | 28 | Guard on `Build.VERSION.SDK_INT >= 28` |
| `MacroPadActivity.kt:214` | `TextView.setAutoSizeTextTypeUniformWithConfiguration` | 26 | Guard on `Build.VERSION.SDK_INT >= 26`; set clean static `textSize` fallback on API < 26 |
| `DockActivity.kt:80-81` | `Activity.setShowWhenLocked`, `setTurnScreenOn` | 27 | Fallback on API < 27 using `WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED` / `FLAG_TURN_SCREEN_ON` |
| `DockActivity.kt:157` | `KeyguardManager.requestDismissKeyguard`, `KeyguardDismissCallback` | 26 | Fallback on API < 26 using `FLAG_DISMISS_KEYGUARD` + direct callback |
| `LockActivity.kt:114-119`, `AppLock.kt:92-102` | `Context.getMainExecutor()`, `BiometricPrompt.Builder` | 28 | Return `false` from `AppLock.biometricAvailable()` on API < 28 and guard `LockActivity.biometric()` on API >= 28 (PIN lock stays fully functional; Moto C has no biometric hardware) |
| `DashboardActivity.kt:128` | `WebView.getCurrentWebViewPackage()` | 26 | On API < 26, query `Settings.Global.getString(contentResolver, "webview_provider")` or fall back to `packageManager.getPackageInfo("com.google.android.webview" / "com.android.chrome", 0)` |
| `Updater.kt:53,63,156,160,164-165,192` | `PackageInfo.longVersionCode` (28), `PackageInfo.signingInfo` (28), `GET_SIGNING_CERTIFICATES` (28), `canRequestPackageInstalls()` (26) | 26–28 | Guard all with `SDK_INT` fallbacks (`versionCode.toLong()`, `GET_SIGNATURES` / `signatures`, `Settings.Secure.INSTALL_NON_MARKET_APPS` on API < 26) and point `REPO` to `ismail-almohammad/Homedroid-Legacy` |
| `WifiRepeater.kt:220` | `WifiP2pManager.Channel.close()` | 27 | Guard `if (Build.VERSION.SDK_INT >= 27) ch.close()` |
| `Solver.kt:218,219,226` | `Handler.postDelayed(Runnable, Object token, long delay)` | 28 | Use `Message.obtain(main, r).apply { obj = token }` + `main.sendMessageDelayed(msg, POLL_MS)` (API 1+) |
| `MotionRecorder.kt:48` | `MediaFormat.KEY_MAX_FPS_TO_ENCODER` | 29 | Guard `if (Build.VERSION.SDK_INT >= 29)` |

### 2.5 Runtime-Only Android 7 Pitfalls (Missed by Static Lint)

| File & Line | Issue | Impact on Android 7.0 (API 24) | Planned Remediation |
|---|---|---|---|
| `AppLock.kt:28` | `SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")` | `PBKDF2WithHmacSHA256` was added in Android 8.0 (API 26); throws `NoSuchAlgorithmException` on API 24 | Implement pure-Kotlin RFC 2898 PBKDF2-HMAC-SHA256 using `Mac.getInstance("HmacSHA256")` (API 1+), producing bit-for-bit identical output |
| `ServerService.kt:162` | `getSystemService(WifiManager::class.java)` on `Service` (`this`) | Android 7.0 enforces Application-context check on `WifiManager` to prevent memory leaks | Call `applicationContext.getSystemService(WifiManager::class.java)` |
| `Updater.kt:184` | `PendingIntent.FLAG_MUTABLE` (constant introduced API 31) | Unknown flag bit on older frameworks | Guard `if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0` |
| `Alpine.kt:259` | `writeFfmpegShim()` symlinks `libffmpeg.so` unconditionally | Dangling symlink if `libffmpeg.so` is omitted in lightweight Legacy build | Skip writing the Android MediaCodec shim if `!File(paths.exe("ffmpeg")).exists()` |

### 2.6 AndroidManifest.xml Permissions Review

All permissions in `app/src/main/AndroidManifest.xml` are safe to retain for modern `targetSdk = 36` while remaining backwards-compatible with API 24:
- Runtime permissions introduced after API 24 (`POST_NOTIFICATIONS` API 33, `NEARBY_WIFI_DEVICES` API 33, `MANAGE_EXTERNAL_STORAGE` API 30) are already guarded by `Build.VERSION.SDK_INT` checks at runtime.
- `WRITE_EXTERNAL_STORAGE` (`maxSdkVersion="29"`) and `READ_EXTERNAL_STORAGE` handle shared storage access on Android 7.0 via `Storage.hasAccess()` / `Storage.requestAccess()`.
- `FOREGROUND_SERVICE` (API 28) and `FOREGROUND_SERVICE_*` (API 34) are silently ignored by Android 7.0 and keep Android 9–16 compatibility intact without downgrading `targetSdk`.

---

## 3. Native ARMv7 Binary & NDK Audit

Upstream's `native/build.sh`, `native/build-proot.sh`, `native/build-ffmpeg.sh`, `native/build-llama.sh`, and `tools/build-go-native.ps1` all hardcode `API=28` (`armv7a-linux-androideabi28-clang`).

Direct ELF32 inspection of upstream `homedroid-1.0.0-armeabi-v7a.apk` binaries compared against the real Moto C's `/system/lib/libc.so` (1,469 exported symbols) and `/system/lib/libmediandk.so` (151 exported symbols):

| Binary (`lib/armeabi-v7a/`) | Upstream Size | ELF / API Note | Bionic Symbol Version Tags | Missing Symbols vs Moto C `libc.so` | Verdict |
|---|---:|---|---|---|---|
| `libsshd.so` | 5.62 MB | ELF32 ARM, API 28 | none | 0 | Rebuild with `API=24` |
| `libcaddy.so` | 51.52 MB | ELF32 ARM, API 28 | none | 0 | Rebuild with `API=24` |
| `libcloudflared.so` | 25.28 MB | ELF32 ARM, API 28 | none | 0 | Rebuild with `API=24` (off by default) |
| `libtailscaled.so` | 24.48 MB | ELF32 ARM, API 28 | none | 0 | Rebuild with `API=24` (off by default) |
| `libproot.so` | 0.22 MB | ELF32 ARM, API 28 | `LIBC_N` (API 24) | 0 | Rebuild with `API=24`; test `proot` + all 9 Android patches on Kernel 3.18.35+ |
| `libproot-loader.so` | 0.01 MB | ELF32 ARM | none (static) | 0 | Rebuild with `API=24` (32-bit loader; no `loader32` needed on 32-bit ABI) |
| `libffmpeg.so` | 18.41 MB | ELF32 ARM, API 28 | **`LIBC_P` (API 28!)** | **`glob`, `globfree`, `iconv`, `iconv_open`, `iconv_close`** | **BROKEN on Android 7.0!** Update `build-ffmpeg.sh` to `API=24` AND exclude `libffmpeg.so` from the Legacy 1 GB RAM APK (Jellyfin transcoding is unsupported on 1 GB RAM ARMv7; saves ~18 MB) |
| `llama-runtime` | N/A | `arm64-v8a`/`x86_64` only | N/A | N/A | Unsupported on 32-bit ARMv7 / 1 GB RAM (already cleanly disabled when asset is absent) |

**PRoot Patch Review for Moto C (Kernel 3.18.35+, ARMv7, Android 7.0):**
- `proot-old-seccomp-order-sysexit.patch`: Explicitly targets Linux < 4.8 kernels — directly relevant to Kernel 3.18.35+.
- `proot-sysvipc-memfd.patch`: Tries `memfd_create` (Kernel >= 3.17) and falls back to `/dev/ashmem` (confirmed present on Moto C).
- `proot-android-siocgifname.patch`: Calls `if_nameindex` and `getifaddrs` (both introduced in Android API 24 — confirmed present in Moto C `libc.so`).
- `proot-fork-to-clone.patch`, `proot-sigsys-fork.patch`: Safe on ARMv7; `Alpine.seccompWorks()` probes seccomp dynamically at runtime and falls back to `PROOT_NO_SECCOMP=1` if needed.

---

## 4. Alpine Linux Userspace Analysis (`armhf` vs `armv7`)

Queried live `APKINDEX.tar.gz` (`main` + `community`) for Alpine `v3.24` (`3.24.2`):

| Architecture | Minirootfs Size | Total Packages | Lightweight Packages Available | Missing from `apps.json` `apk` Set |
|---|---:|---:|---|---|
| **`armhf`** | 3.44 MB | 25,140 | `alpine-base`, `ca-certificates`, `curl`, `git`, `python3`, `nodejs`, `npm`, `caddy`, `nginx`, `mosquitto`, `mosquitto-clients`, `aria2`, `syncthing`, `adguardhome`, `qbittorrent-nox`, `vaultwarden`, `vaultwarden-web-vault` | `jellyfin`, `jellyfin-web` |
| `armv7` | 3.18 MB | 27,106 | Same + `jellyfin` | `jellyfin-web` (also missing on `armv7`!) |

**Decision:** Use **Alpine `armhf`** on 32-bit ARM (`armeabi-v7a`) in Homedroid-Legacy. Every lightweight server package and web-app runtime (`python3`, `nodejs`, `npm`, `git`, `mosquitto`, `aria2`, `adguardhome`, `syncthing`, `vaultwarden`, `qbittorrent-nox`) is present in Alpine `v3.24` `armhf`, while `jellyfin` is both incomplete on 32-bit Alpine and exceeds the 1 GB RAM budget.

---

## 5. 1 GB RAM Optimization Plan

Target device has **907 MiB total RAM** (~416 MiB free at idle before starting Homedroid). Upstream Homedroid spawns substantial idle overhead that must be tuned when running in Low-RAM / Legacy mode (e.g., total RAM <= 1536 MB or API < 28):

1. **Android App Thread Pools & Background Services:**
   - `Http.kt`: Replace fixed-forever `ThreadPoolExecutor(threads, threads, 0, ...)` with scalable core pool (`core = min(2, threads)`, `keepAlive = 60s`, `allowCoreThreadTimeOut(true)`).
   - `Dashboard.kt`: Lower HTTP max threads from `32` -> `10` on low-RAM devices; avoid retaining both uncompressed `pageRaw` (~746 KB) and `pageGzip` (~180 KB) simultaneously in heap; limit `vendorCache` retention on low-RAM.
   - `Cluster.kt`: On low-RAM devices with **0 paired peers**, skip starting the 24-thread mutual-TLS server + 8-thread pool + NSD mDNS multicast lock until the user explicitly opens/initiates pairing.
   - `Routines.kt`: Do not schedule the 30-second polling clock thread unless `ai.cfg.enabled` is true.
   - `ServerService.kt`: Skip 5-minute auto-deploy git polling & balancer refresh when no deployments exist; slow widget refresh when no widgets are placed.
   - `Supervisor.kt`: Reduce in-memory `LogRing` buffer from 200 -> 80 lines on low-RAM devices.
2. **Native Go Daemons (`Services.kt`):**
   - Apply Go memory limits on low-RAM devices: `GOGC=25` and `GOMEMLIMIT=16MiB` (`sshd`), `GOMEMLIMIT=28MiB` (`caddy`), `GOMEMLIMIT=28MiB` (`cloudflared`/`tailscaled`).
   - Keep `cloudflared`, `tailscaled`, `camera`, `repeater`, `solver`, `ai`, `mcp`, `wol` **disabled by default** — only **SSH/SFTP** (`sshd`) and **Caddy + File Server** (`caddy` + `FileBrowser`) start by default.
3. **Web Dashboard & Module Gating:**
   - On low-RAM devices, increase dashboard default polling intervals slightly (e.g., 10 s instead of 5 s) to reduce CPU wakeups and JSON allocations on the 1 GB phone.
   - Mark heavy / 64-bit-only modules (`jellyfin`, `immich`, `homeassistant`, `prowlarr`, `radarr`, `sonarr`, `seerr`, `stalwart`, `minecraft`, `filex`, local `ai` / `llama.cpp`, `solver`) as unsupported/restricted on 32-bit 1 GB devices so users cannot accidentally OOM-crash the device, while clearly documenting them in the unsupported-features list.
   - Lightweight services enabled cleanly: **SSH/SFTP**, **Caddy**, **built-in File Browser / File Server**, **lightweight static/Python/Node web deployments**, and optional lightweight Alpine modules (`mosquitto`, `aria2`, `adguard`, `vaultwarden`, `syncthing` — never auto-started).

---

## 6. Security & Licensing Compliance

- **GPL-3.0:** Original `LICENSE`, `THIRD_PARTY.md`, copyright headers, and upstream attribution to `sudiptacmd/homedroid` are strictly preserved.
- **Device Integrity:** Zero root, zero bootloader changes, zero partition flashing, zero modification to stock firmware or user data; only standard `adb install` / `adb shell` diagnostics.
- **APK Signing:** Signed with a dedicated Homedroid-Legacy release keystore (kept out of git via `.gitignore`).

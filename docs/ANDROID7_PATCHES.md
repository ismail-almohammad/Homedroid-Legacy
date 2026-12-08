# Homedroid Legacy — Documented Android 7.0 (API 24), ARMv7 & 1 GB RAM Patches

This document records all modifications made on top of upstream [sudiptacmd/homedroid](https://github.com/sudiptacmd/homedroid) (`v1.0.0`, commit `3a24f37`, GPL-3.0) to support Android 7.0 (API 24), 32-bit ARMv7 (`armeabi-v7a`), Alpine Linux `armhf`, and 1 GB RAM devices (target device: Motorola Moto C XT1754, MediaTek MT6737M, Linux kernel `3.18.35+`).

---

## 1. Gradle, SDK, Desugaring & Packaging (`app/build.gradle.kts`)

- **`minSdk = 24`**, **`targetSdk = 36`** (kept at modern target SDK to preserve modern security mechanisms and foreground service / storage protections on newer Android versions).
- **Version:** `versionCode = 10001`, `versionName = "1.0.0-legacy.1"`.
- **Core Library Desugaring with NIO:**
  - Enabled `compileOptions.isCoreLibraryDesugaringEnabled = true`.
  - Added `coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")` to provide `java.nio.file.*`, `java.time.*`, and `java.util.Optional`/stream APIs on API 24–25 without adding third-party runtime libraries.
- **Strictly 32-bit ARMv7 (`armeabi-v7a`) ABI Split:**
  - Configured `splits.abi` to include **only** `armeabi-v7a` (`isUniversalApk = false`). No `arm64-v8a` or `x86_64` binaries are packaged.
  - Preserved `packaging.jniLibs.useLegacyPackaging = true` and `keepDebugSymbols += "**/*.so"` so bundled native daemons are extracted intact to `nativeLibraryDir`.

---

## 2. Resources & Launcher Icons

- **Adaptive icon split for API < 26:**
  - Moved `app/src/main/res/mipmap-anydpi/ic_launcher.xml` to `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` (AAPT2 rejects `<adaptive-icon>` when `minSdk < 26`).
  - Added legacy raster launcher PNG icons in `mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png`.
- **Theme attributes split by API level:**
  - Moved `android:windowLightNavigationBar` (API 27) into `app/src/main/res/values-v27/styles.xml`.
  - Moved `android:windowLayoutInDisplayCutoutMode` (API 28) into `app/src/main/res/values-v28/dock.xml`.

---

## 3. Centralized Compatibility Layers (`CompatCore.kt` & `Compat.kt`)

### `CompatCore.kt` (Pure Kotlin, JVM-testable)
- **`Base64Compat`:** Pure-Kotlin RFC 4648 Standard & URL-safe Base64 encoder/decoder replacing `java.util.Base64` (API 26) across `AppLock.kt`, `SecretStore.kt`, `SshAdmin.kt`, `Tailscale.kt`, `Terminal.kt`, `Cluster.kt`, `Dashboard.kt`, `RoutinesCore.kt`, `MacroAssets.kt`, `Solver.kt`, and `MotionRecorder.kt`.
- **`Pbkdf2Compat`:** Pure-Kotlin RFC 2898 PBKDF2-HMAC-SHA256 implementation built on JCA `Mac.getInstance("HmacSHA256")` (available since API 1), replacing `SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")` which throws `NoSuchAlgorithmException` on Android 7.0 (added in API 26). Verified bit-for-bit identical against JDK `PBKDF2WithHmacSHA256` in `CompatCoreTest`.
- **`ProcessCompat`:** API 24-safe replacements for Java 8 `Process` APIs added in Android API 26 (`isAlive`, `waitFor(timeout, unit)`, `destroyForcibly`), using `exitValue()` polling and `destroy()` on API < 26.
- **`LegacyProfileCore`:** Low-RAM (`<= 1536 MB`) and 32-bit ARM (`armeabi-v7a`) runtime policy:
  - Heavy / 64-bit-only catalog module gating (`HEAVY_APPS`: `jellyfin`, `immich`, `homeassistant`, `prowlarr`, `radarr`, `sonarr`, `seerr`, `stalwart`, `minecraft`, `filex`).
  - Go daemon memory environment tuning (`GOGC=25` and per-daemon `GOMEMLIMIT`: `sshd=16MiB`, `caddy=28MiB`, `cloudflared=28MiB`, `tailscaled=28MiB`).
  - HTTP thread pool cap (`10` max worker threads on low-RAM devices) and supervisor `LogRing` capacity cap (`80` lines vs `200` default).

### `Compat.kt` (Android API 24–36 Bridge)
- **Foreground Services & Notifications:**
  - `Compat.startForegroundService()` uses `Context.startForegroundService()` on API >= 26 and `Context.startService()` on API 24–25.
  - `Compat.foregroundServicePendingIntent()` uses `PendingIntent.getForegroundService()` on API >= 26 and `PendingIntent.getService()` on API 24–25.
  - `Compat.notificationBuilder()` creates a `NotificationChannel` on API >= 26, and configures classic `Notification.Builder(ctx)` priority/sound/vibration on API 24–25 (including `ServerService`, `CameraService`, `DesktopWebcamService`, `DockLauncher`, and `Updater`).
  - `Compat.setTimeoutAfter()` guards `Notification.Builder.setTimeoutAfter()` (API 26).
  - `Compat.mutableFlag()` guards `PendingIntent.FLAG_MUTABLE` (API 31).
- **UI & Window APIs (API 26–29):**
  - `Compat.typeface()` maps weight/italic onto `sans-serif-light` / `sans-serif-medium` / `Typeface.BOLD` on API < 28 instead of `Typeface.create(base, weight, italic)`.
  - `Compat.setHeading()`, `Compat.setTooltip()`, `Compat.disableAutofill()`, `Compat.setLineHeight()`, `Compat.setShadowColor()`, `Compat.setAutoSizeText()`, `Compat.displayCutoutInsets()`, `Compat.animatorsEnabled()`, `Compat.lightNavBarFlag()`.
  - `Compat.setShowWhenLocked()`, `Compat.setTurnScreenOn()`, `Compat.requestDismissKeyguard()` fall back to `WindowManager.LayoutParams.FLAG_*` on API < 27/26.
  - `Compat.postDelayedWithToken()` replaces `Handler.postDelayed(r, token, delay)` (API 28) using `Message.obtain(handler, r)` + `sendMessageDelayed`.
- **System & Package APIs:**
  - `Compat.deviceName()` guards `Settings.Global.DEVICE_NAME` (API 25), falling back to `Build.MANUFACTURER + Build.MODEL`.
  - `Compat.webViewMajorVersion()` guards `WebView.getCurrentWebViewPackage()` (API 26), falling back to `Settings.Global["webview_provider"]` / Chrome / WebView package lookup via `PackageManager`.
  - `Compat.longVersionCode()`, `Compat.packageSigningFlags()`, `Compat.signingCertStrings()`, `Compat.canRequestPackageInstalls()` guard API 26–28 `PackageManager` APIs (`Updater.kt`).

---

## 4. Runtime & Service Compatibility Fixes

- **`ServerService.kt`:** Uses `applicationContext.getSystemService(WifiManager::class.java)` (avoids Android 7 `IllegalStateException` when calling `getSystemService(WIFI_SERVICE)` on a non-application Service context), `Compat.startForegroundService`, and classic notification fallback.
- **`AppArchive.kt`:** Guards `Files.getPosixFilePermissions()` and `Files.setPosixFilePermissions()` (not supported by `desugar_jdk_libs_nio` on API < 26, flagged by Lint `NioDesugaring`) with `android.system.Os.lstat()` / `android.system.Os.chmod()` (API 21+) on Android 7.0.
- **`CameraService.kt`, `DesktopWebcamService.kt`, `DockLauncher.kt`, `StatusWidget.kt`, `Updater.kt`:** Guarded all API 26+ foreground service, notification channel, `PendingIntent`, and `PackageManager` calls.
- **`Updater.kt`:** Pointed release repository to `ismail-almohammad/Homedroid-Legacy`.
- **`Supervisor.kt`, `Alpine.kt`, `Domains.kt`, `Tailscale.kt`, `LlamaRuntime.kt`, `NetworkTools.kt`:** Replaced `Process.isAlive()`/`waitFor(timeout)`/`destroyForcibly()` with `ProcessCompat`.
- **`RoutinesCore.kt` / `Routines.kt`:** Replaced `Pattern.asPredicate()` (API 26) and made scheduler startup lazy so background threads do not start unless AI/routines are enabled.
- **Android 7.0 Modern TLS Root CA Trust (`network_security_config.xml` + `res/raw/legacy_root_cas.pem` + `Alpine.kt`):**
  - Stock Android 7.0 (API 24) ships a 2016–2019 `/system/etc/security/cacerts/` store missing modern root CAs such as **ISRG Root X1** (Let's Encrypt, used by `dl-cdn.alpinelinux.org`) and **Sectigo E46/R46** (used by `api.github.com` and `ghcr.io`), causing `CertPathValidatorException: Trust anchor for certification path not found`.
  - Added Android 7.0+ `android:networkSecurityConfig="@xml/network_security_config"` combining `<certificates src="system" />` with Mozilla's current public Root CA bundle (`res/raw/legacy_root_cas.pem`, 113 RSA/ECDSA root CAs), preserving full cryptographic TLS verification without weakening security.
  - Extended `Alpine.repairTrust()` stage 1 to merge `R.raw.legacy_root_cas` into Alpine's `/etc/ssl/certs/ca-certificates.crt` if `apk` ever encounters TLS trust issues.
- **Dedicated-Server Boot Autostart (`BootReceiver.kt`, `Config.kt`, `Dashboard.kt`, `AndroidManifest.xml`):**
  - Added `QUICKBOOT_POWERON` intent filters alongside `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` for MediaTek/OEM fast-boot reliability.
  - Added optional `openOnBoot` preference (exposed via `/api/settings`) so dedicated legacy server phones can launch `MainActivity` immediately after boot alongside `ServerService`.
- **Zero-Config Permanent `.local` mDNS Hostname (`MdnsCore.kt`, `MdnsResponder.kt`, `ServerService.kt`, `MainActivity.kt`):**
  - Added a lightweight (< 64 KB RAM) RFC 6762 mDNS responder inside `ServerService` advertising **`smarthome.local`** (configurable via `mdnsHostname` in `/api/settings`) for the device's live Wi-Fi IPv4 address.
  - Automatically handles multicast (`224.0.0.251:5353`) and unicast/legacy queries (`QU=1` / non-5353 source ports for Windows 10/11 `dnscache`, macOS, iOS, Linux), holds a `WifiManager.MulticastLock`, and re-announces automatically after every reboot or DHCP IP change so `http://smarthome.local:8800`, `http://smarthome.local:8080`, and `ssh homedroid@smarthome.local -p 8022` stay permanently reachable without router or client setup.

---

## 5. ARMv7 (`armeabi-v7a`) Native Binaries & Alpine `armhf`

- **Critical Android 7.0 Linker Fix (`DT_ANDROID_RELR`):**
  - Upstream `v1.0.0` `armeabi-v7a` binaries were compiled against API 28, causing LLD to emit `DT_ANDROID_RELR` (`0x6fffe000`) dynamic relocation entries. Android 7.0's dynamic linker ignores `DT_ANDROID_RELR` and immediately crashes with `SIGSEGV`.
  - Updated `native/build.sh`, `native/build-proot.sh`, `native/build-all.sh`, `tools/build-go-native.ps1`, `tools/build-proot-native.ps1`, and GitHub Actions workflows to compile exclusively for `ANDROID_API=24` (`armv7a-linux-androideabi24-clang`) with **`-Wl,--pack-dyn-relocs=none`**, plus automated ELF verification rejecting any `ANDROID_RELR` / `0x6fffe00*` tag or `LIBC_O+` symbol.
- **FFmpeg omitted by default (`SKIP_FFMPEG=1`):**
  - Upstream `libffmpeg.so` (18.4 MB) links `@LIBC_P` (`glob`, `iconv`) unavailable in Android 7.0's `libc.so` and is only needed for Jellyfin hardware transcoding (unsupported on 1 GB RAM). `Alpine.kt` now guards `writeFfmpegShim()` when `libffmpeg.so` is absent.
- **Alpine Linux `armhf` Userspace (`Alpine.kt`):**
  - Mapped 32-bit ARM (`"arm"`) in `Alpine.kt` to Alpine's **`armhf`** minirootfs (`alpine-minirootfs-3.24.2-armhf.tar.gz`) instead of `armv7`, matching the requested Alpine ARMHF userspace while keeping `apk` repositories aligned on Alpine `v3.24`.

---

## 6. 1 GB RAM Optimizations

- **Go Daemons (`Services.kt` + `CompatCore.kt`):** Set `GOGC=25` and tight `GOMEMLIMIT` budgets (`sshd=16MiB`, `caddy=28MiB`, `cloudflared=28MiB`, `tailscaled=28MiB`) on low-RAM devices.
- **HTTP Server (`Http.kt` + `Dashboard.kt`):** Switched from fixed unbounded-lifetime thread pool to a dynamically scaling `ThreadPoolExecutor` with `allowCoreThreadTimeOut(true)` and capped max worker threads (`10` on <= 1536 MB RAM).
- **Dashboard Memory (`Dashboard.kt` + `dashboard.html`):**
  - Avoid retaining both uncompressed `pageRaw` and compressed `pageGzip` in heap on low-RAM devices.
  - Lazy `Cluster.start()` — skip cluster polling/mDNS overhead when no peers are paired.
  - Relaxed `dashboard.html` polling intervals by 2x when reported device RAM <= 1536 MB and skipped unpaired background cluster polling.
- **Supervisor (`Supervisor.kt`):** Reduced `LogRing` buffer capacity (`80` vs `200` lines) on low-RAM devices to reduce retained heap strings.
- **Conservative Module Gating (`Dashboard.kt` + `AppsActivity.kt` + `CompatCore.kt`):** 64-bit-only catalog modules (`immich`, `sonarr`, `seerr`, `minecraft`, `filex`) are blocked with HTTP `409 Conflict` on 32-bit ARMv7; core services (SSH/SFTP, Caddy, built-in File Server, lightweight web apps) and lightweight ARMv7 Alpine modules (`mosquitto`, `aria2`, `adguard`, `syncthing`, `vaultwarden`, `qbittorrent`) remain available on demand.
- **Smart 3-Tier Memory & Storage Engine (`MemoryTierCore.kt` + `MemoryTierManager.kt`):**
  - **Tier 0 (Hot Execution):** Physical LPDDR RAM (`907 MB`) + Kernel ZRAM (`454 MB` compressed swap on Moto C = `1,361 MB` effective fast RAM) — active services run at 100% native RAM speed without disk-swap thrashing.
  - **Tier 1 (Smart Internal `/data` Offload & Spill Pool, default `4,096 MB` / `4 GB`, NEVER external SD):**
    - Redirects `TMPDIR`, `SQLITE_TMPDIR`, and `XDG_CACHE_HOME` inside Alpine/PRoot to `/mnt/homedroid-tier` backed strictly by internal `/data` eMMC (with hard path validation rejecting `/storage/*` / `/sdcard` / `/mnt/media_rw/*` and automatic LRU cache trimming leaving >= 1 GB `/data` headroom).
    - Injects heap-discipline tuning (`MALLOC_ARENA_MAX=2`, `PYTHONMALLOC=malloc`, `GOGC=20`, `GOMEMLIMIT`, `NODE_OPTIONS`, `DOTNET_GCHeapHardLimit`).
    - **Demand-Activation / LRU Hibernation + `WakeProxy`:** Idle catalog apps (or colder LRU apps under RAM pressure) hibernate cleanly to `0 MB` physical RAM behind a `< 32 KB` TCP wake listener; on first incoming request, `WakeProxy` returns an instant 2-second auto-refreshing wake splash, releases the port, evicts colder LRU apps if needed, and wakes the requested app straight into full-speed physical RAM with zero ongoing proxy latency.
    - Unlocks 32-bit ARMv7 heavier modules (`homeassistant`, `prowlarr`, `radarr`, `stalwart`, `jellyfin` direct-play) in Exclusive Hot Mode (automatically hibernating idle apps before starting them).
  - **Tier 2 (External microSD Card — Bulk Data Only):** Strictly excluded from RAM offload/caches; dynamically detected and surfaced in both phone UI and Web Dashboard so larger future SD cards automatically expand user data/media library storage.

---

## 7. Portal & Network Latency Optimizations (`v1.0.0-legacy.3`)

- **HTTP/1.1 Keep-Alive, Thread-Pool Fix & Auto-GZIP (`Http.kt`, `CompatCore.kt`):**
  - Fixed `ThreadPoolExecutor` starvation (`corePoolSize = maxThreads` = 12 on low-RAM with `allowCoreThreadTimeOut(true)`, 30s idle timeout) so concurrent icon/API bursts never serialize behind 2 core threads.
  - Implemented bounded HTTP/1.1 Keep-Alive (`20s` idle timeout, max 64 requests/socket, connection-cap headroom, strict `canReuseConnection` unread-body guard), `TCP_NODELAY`, single-write header+body combining for `<= 16 KB` responses, and automatic GZIP compression for compressible `200` JSON/text/JS/SVG responses `>= 512 B`.
- **Zero-Wait Backend & Caching (`Dashboard.kt`, `Updater.kt`, `MemoryTierManager.kt`, `Metrics.kt`, `Device.kt`, `AuthSecurity.kt`, `Firewall.kt`):**
  - Pre-warms Level-9 gzipped `dashboard.html` in a background thread on start; caches `PackageInfo`/ETag, `ociArch`, `/favicon.svg`, `/module-icons/*.png` (~45 KB), and `/vendor/*` (~215 KB) with `ETag` + `304 Not Modified` + `immutable` cache headers (skipping wasteful re-gzip of `.woff2`).
  - Made automatic `Updater.check(refresh = false)` 100% non-blocking (instant cached return + async GitHub check).
  - Embedded `"settings"` inside `GET /api/overview` to eliminate a separate serial `/api/settings` roundtrip on portal open.
  - Cached `apps.json` catalog + 15s `Storage.volumes()` scan in `MemoryTierManager`, cached `/sys/class/thermal` zone handles + 1.5s `/proc` coalescing in `Metrics`, cached 5s `localIps()` in `Device`, and precompiled regexes + fast hex hashing in `AuthSecurity`/`Firewall`.
- **Zero-Waterfall Frontend & PWA (`dashboard.html`, `Dashboard.kt`, `MainActivity.kt`):**
  - Added 20s per-node `settingsCache`, 15s `filesRootsCache`, parallel settings sync, deduplicated Settings tab fetch, instant 0 ms cached paint when clicking Modules from Overview, `loading="lazy" decoding="async"` on module icons, and deferred background update pill check.
  - Added `/manifest.webmanifest` PWA manifest + opportunistic TCP port `80` listener (auto-active when rooted or unprivileged port 80 is permitted; silent no-op on stock Kernel 3.18) and `tools/enable-smarthome-no-port.ps1` for zero-port Windows access.
- **Screen-Off Wi-Fi & Dual-Stack mDNS (`ServerService.kt`, `MdnsCore.kt`, `MdnsResponder.kt`, `tools/optimize-motoc.ps1`):**
  - Added `wifi_suspend_optimizations_enabled=0` to `tools/optimize-motoc.ps1` and a 3s bidirectional gateway ICMP keepalive (`InetAddress.isReachable(400)` with 1-byte UDP fallback) in `ServerService` for low-RAM devices to prevent MediaTek MT6625L deep 802.11 PSM blackouts.
  - Fixed `MdnsResponder` interface-index tracking across Wi-Fi reconnects, joined IPv6 multicast `ff02::fb` alongside IPv4 `224.0.0.251`, shortened periodic refresh to 25s, and added immediate `TYPE_AAAA` NODATA + `A` reply.

---

## 8. Pre-Login Quick Access & Zero-Code Local LAN P2P Drop (`v1.0.0-legacy.4`)

- **Pre-Login Quick-Access Card (`dashboard.html`):**
  - Added `#loginQuickAccess` directly beneath `#loginForm` on `:8800` so LAN users can open **SmartHome Cloud** (`http://<host>:8085/`, IPv6-safe dynamic host resolution) and **P2P Direkt-Tausch** (`/drop/`) in 1 click without signing into the admin dashboard.
- **SmartHome Drop (`LanDropCore.kt`, `LanDrop.kt`, `Dashboard.kt`, `assets/drop.html`, `assets/drop.js`):**
  - Hosted directly inside the existing `:8800` Kotlin HTTP server (**0 extra processes, 0 bytes disk, `< 16 KB` idle heap**), leaving existing `/share/` (`DirectShare`) untouched.
  - **Strict Local-LAN Enforcement:** `LanDropCore.isLocalRequest()` allows only RFC1918 / IPv6 ULA / link-local / loopback peers and blocks `CF-Connecting-IP` and public `X-Forwarded-For` hops (`403 Forbidden`).
  - **Hybrid Dual-Transport Engine:**
    - Primary: Direct browser-to-browser **WebRTC DataChannel** (`iceServers: []`, host-only SDP filter, 250 ms fast local ICE gather, 64 KB chunks / 1 MB pipeline) — 0 payload bytes touch the phone.
    - Automatic Fallback & Large Files (`> 64 MiB`): Seamless 2.5s watchdog switch to a **zero-GC 128 KB fixed reusable ring-buffer streaming pipe** (`PUT /api/drop/stream` -> `2 x 64 KB` reusable chunks -> `GET /api/drop/stream` with native browser `Content-Disposition` download for multi-GB files, capped at 2 concurrent streams).
  - **Adaptive Short-Polling & Pre-Gzip Caching:** `1800 ms` idle polling (paused when tab hidden, 0 held worker threads) accelerates to `250 ms` during handshakes; `/drop/` and `/drop/app.js` are pre-gzipped (Level 9) with `ETag` `304 Not Modified`.
  - **Legacy-Android / Plain-HTTP Compatibility:** Zero external dependencies, avoids HTTPS-only `crypto.randomUUID` and ES2022 `Object.hasOwn`, and includes `execCommand('copy')` + `res.blob()` fallbacks for older Android browsers.
- **Zero-Link Multi-Device & Mobile Hardening (`v1.0.0-legacy.5`):**
  - Stripped link-sharing UI from `/drop/` (down to `3.9 KB` gzipped HTML) and added multi-device selection + 1-tap `Alle auswählen` simultaneous broadcast for 2+ open devices, plus logged-in sidebar links to SmartHome Cloud and `/drop/`.
  - Extended `LanDropCore.isLocalRequest()` to accept directly attached Wi-Fi/Ethernet CIDRs (`shareNetworks()`, e.g. ISP global IPv6 `/64` LAN prefixes), raised `PEER_TTL_MS` to `60 s` with `15 s` background heartbeats & silent `404` auto-rejoin for Android Gallery picks, added `FileReader` `Blob.arrayBuffer()` + `oniceconnectionstatechange` fallbacks for Chrome < 76, and pre-warmed `/drop/` gzip assets on startup.

---

## 9. Humanized Design System, Shared Local Calendar, Mobile-First UX & Resumable Large-File Cloud (`v1.0.0-legacy.6`)

- **Shared Local Calendar (`CalendarCore.kt`, `CalendarStore.kt`, `Dashboard.kt`, `assets/calendar.html`, `assets/calendar.js`):**
  - Pure-JVM calendar engine embedded inside the existing `:8800` HTTP server (**0 extra processes**, atomic temp+rename JSON persistence to `calendar-events.json`, LAN-only without login via `LanDropCore.isLocalRequest()`, CSRF header check, `ETag` `304 Not Modified` sync, leap-year date validation, multi-day + weekly/monthly/yearly recurrence, and RFC 5545 `.ics` export & deduplicating import).
  - Pre-warmed Level-9 gzip assets (`/calendar/` `4.9 KB`, `/calendar/app.js` `5.0 KB`) with `ETag` `304`.
- **Cohesive Human-Crafted UI & Mobile Parity (`dashboard.html`, `drop.html`, `drop.js`, `calendar.html`, `calendar.js`):**
  - Replaced AI-slop indigo/cyan gradients and middot buzzword footers with a unified warm archival paper (`#f5f4f0`) / matte carbon (`#131312`) palette and WCAG-AA steel-blue accent (`#1d4e78` / `#7aaad6`) across default dashboard themes and all standalone local apps.
  - Replaced the pre-login quick-access box under `#loginForm` with a clean 3-tile **`Apps`** launcher (`Dateien`, `Austausch`, `Kalender` with flat bespoke SVG marks and live day-of-month indicator) and matching sidebar entries.
  - Enforced first-class mobile usability (`390px` viewport): `>= 42–44px` tap targets, `16px` mobile inputs to avoid zoom, horizontal scrollable filter/folder strips, mobile dot indicators on calendar day cells, and zero horizontal overflow across all four surfaces.
- **Large-File Transfer Hardening & Custom Binary Deploy Fix (`LanDropCore.kt`, `LanDrop.kt`, `drop.js`, `Deploys.kt`):**
  - Added lock-free 1s-throttled `@Volatile until` TTL extension during streaming, increased rendezvous timeout to `45 s` and active/idle stream timeouts (`300 s` / `90 s`), added automatic `408` retry, smoothed moving-average speed + ETA, and throttled `150 ms` progress updates.
  - Fixed `Deploys.spec()` (`if (st.runtime == "static" && d.start.isBlank())`) so zero-dependency custom binary deployments with an explicit `start` command (such as ARMv7 `dufs` SmartHome Cloud v6 with 4 MiB resumable `PUT` + `HEAD` + `PATCH X-Update-Range: append` uploads) run directly without installing Node/Python/Go.

---

## 10. Yearly Calendar View & Mobile-First Calendar UX Redesign (`v1.0.0-legacy.7`)

- **Full 12-Month Yearly View (`assets/calendar.html`, `assets/calendar.js`):**
  - Added 3-way segmented view switcher (**`Jahr` | `Monat` | `Liste`**) with persisted view preference (`localStorage` + `#year`/`#month`/`#list` hash support) and period-title zoom-out (`Monat` -> `Jahr`).
  - Added a single-pass `O(N)` DST-safe UTC range/year indexer (`buildRangeIndex` / `buildYearIndex`) covering multi-day spans, weekly, monthly (month-end clamped), and yearly (leap-year Feb 29 clamped) recurrences with live search/category filtering in `~6 ms` across 365/366 days.
  - Responsive 12-month mini-calendar grid (3 columns + sticky day sidebar on desktop; 2 columns on `360–640 px` phones + tap-to-open bottom Day Quick-Sheet with `"Monat öffnen"` drilldown and `"+ Termin"` without losing scroll position), density shading, category dots, month counters, and next-event quick jump.
- **Deep Mobile-First Ergonomics (`360 px` & `390 px`, Light & Dark):**
  - Sticky compact 2-row mobile header with collapsible search/category filter drawer (+ active-filter indicator bar when collapsed) and `⋯` overflow menu for `.ics` Export/Import, bringing the full Month Grid and Day Agenda above the fold.
  - Added thumb-zone Floating Action Button (`+`), horizontal touch-swipe month/year navigation with vertical scroll guard, swipe-down dismiss on the mobile Day Quick-Sheet, prev/next day steppers, native bottom-sheet `#eventDlg` modal with `viewport-fit=cover` safe-area padding and `16 px` inputs, and desktop keyboard shortcuts (`j`/`y`, `m`, `l`, `t`, `n`, `ArrowLeft`/`ArrowRight`).
  - Expanded `tests/calendar.test.cjs` with strict CSP checks (zero inline JS/handlers) and full 365-day parity verification of `buildYearIndex` vs `occursOn`.






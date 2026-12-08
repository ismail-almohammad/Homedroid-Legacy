# Homedroid Legacy — Motorola Moto C XT1754 Real-Hardware Test Report

**Date:** 2026-12-07  
**Target Device:** Motorola Moto C (`XT1754`, codename `namath` / `namath_54`, Serial `ZW3228HJW9`)  
**Hardware:** MediaTek MT6737M (quad-core ARMv7 Cortex-A53 in 32-bit `armeabi-v7a` mode), 1 GB RAM (`929,392 kB` / `907 MB` usable), 11 GB `/data` internal storage, Linux kernel `3.18.35+ #1 SMP PREEMPT armv7l`  
**OS / Security State:** Stock Android 7.0 (API 24, `release-keys`, `ro.secure=1`, `ro.boot.flash.locked=1`, `verifiedbootstate=green`, **unrooted**)  
**Tested Builds:**
- `Homedroid Legacy v1.0.0-legacy.1` (`versionCode = 10001`, `minSdk = 24`, `targetSdk = 36`, strictly `armeabi-v7a`)
- `Homedroid Legacy v1.0.0-legacy.2` (`versionCode = 10002`, adds Smart 3-Tier Memory & Storage Engine)

---

## 1. Release APK & Cryptographic Verification (`v1.0.0-legacy.2` Latest)

| Property | Value |
|---|---|
| **APK Filename** | `homedroid-legacy-1.0.0-legacy.2-armeabi-v7a.apk` |
| **Size** | `43,810,201` bytes (`41.78 MiB`) |
| **APK SHA-256** | `84ebdb431c3a3ceabe82d85d0963a994af36c2a5dfb6a30c53e072b18628c02e` |
| **Previous Release (`v1.0.0-legacy.1`) SHA-256** | `5003450f62545878b80b72fa20784806e9fdc1bab0fb7301479b658dd30ba7a8` (`43,801,377` bytes) |
| **Signing Certificate DN** | `CN=Homedroid Legacy, OU=Android7 Port, O=Homedroid-Legacy, L=OpenSource, C=DE` |
| **Signing Cert SHA-256** | `09750459fa12bc015262cf13cbc76d04f12f67b53e91b7da6a9eddd4420d8703` |
| **apksigner Verification** | PASS |
| **Bundled Native Binaries** | `lib/armeabi-v7a/{libsshd.so, libcaddy.so, libcloudflared.so, libtailscaled.so, libproot.so, libproot-loader.so}` |
| **ARM64 / x86_64 Binaries** | None (`0` non-`armeabi-v7a` entries verified) |
| **ELF32 / API 24 / RELR Audit** | All 6 `.so` binaries verified `ELF32 ARM`, zero `DT_ANDROID_RELR` / `0x6fffe00*`, zero `LIBC_O+` symbols |
| **Unit Tests & Lint** | `CompatCoreTest`, `AlpineTrustCoreTest`, `MdnsCoreTest`, `MemoryTierCoreTest` (22/22 PASS); `lintVitalRelease` PASS (0 errors) |

---

## 2. 10-Point Real-Device Verification Matrix

| # | Test Step | Result | Observed Real-Hardware Evidence |
|---|---|---|---|
| 1 | **Build ARMv7 APK** | PASS | `assembleRelease` + R8 minification + core-library NIO desugaring succeeded cleanly. |
| 2 | **Own Keystore Signing** | PASS | Signed with custom release key (`CN=Homedroid Legacy`) and verified via `apksigner verify`. |
| 3 | **ADB Install** | PASS | `adb install -r` streamed install returned `Success`; extracted only `/data/app/dev.homedroid-*/lib/arm/`. |
| 4 | **App Launch** | PASS | `dev.homedroid/.MainActivity` cold-started in `636 ms` on Android 7.0 with zero crashes. |
| 5 | **Logcat Audit** | PASS | `logcat -b crash` empty; zero `FATAL EXCEPTION`, `VerifyError`, `NoSuchMethodError`, `UnsatisfiedLinkError`, or `SIGSEGV`. |
| 6 | **Server Startup** | PASS | Foreground `ServerService` (classic API 24 notification) started `libsshd.so` (`:8022`), `libcaddy.so` (`:8080`), Dashboard (`:8800`), and `MdnsResponder` (`224.0.0.251:5353`) with `restarts: 0`. |
| 7 | **Wi-Fi Dashboard & File Server** | PASS | Accessed over Wi-Fi (`192.168.0.250:8800`) from a separate Windows PC: `POST /api/login` succeeded; `GET /api/status`, `/api/services`, `/api/modules`, `/api/settings`, `/api/files` returned valid JSON; File Server `PUT`/`GET`/`DELETE` on `~/www` round-tripped identically and served via Caddy `:8080`; heavy module `POST /api/modules/jellyfin/install` rejected cleanly with `HTTP 409 Conflict`. |
| 8 | **SSH / SFTP & Caddy Transfer** | PASS | Added ED25519 key via `/api/ssh/keys`; `ssh homedroid@192.168.0.250 -p 8022` executed shell commands (`Linux localhost 3.18.35+ ... armv7l`). SFTP uploaded & downloaded a `32,861`-byte test payload (`SHA-256: AEC910618F64F3FF6800753CD3B890C9EDFD506867A4D132A7F95517511D087D`), and Caddy served the identical file over `http://192.168.0.250:8080/sftp-test.txt` (`SHA-256` exact match across upload, SFTP download, and HTTP download). |
| 9 | **PRoot + Alpine `armhf`** | PASS | Installed Eclipse Mosquitto via `POST /api/modules/mosquitto/install` in `18 s`: downloaded `alpine-minirootfs-3.24.2-armhf.tar.gz` over verified HTTPS, validated SHA-256, extracted rootfs, executed `apk add mosquitto` inside our API-24 `libproot.so` + `libproot-loader.so`, and started `/usr/sbin/mosquitto` (`2.1.2`, TCP port `18830` verified over Wi-Fi). Interactive `alpine` shell confirmed `3.24.2`, `armhf`, `uid=0(root)`. Test module was removed afterward so no extra module auto-starts by default. |
| 10 | **RAM, Stability & Reboot Autostart** | PASS | Measured under load and after full cold reboot (`adb reboot`): `557–585 MB` `MemAvailable` out of `907 MB` (`61–64%` free), `0.1–0.3%` idle CPU, `26–27 °C` battery temperature, `0` crashes, `0` daemon restarts, automatic startup of `ServerService` + `MainActivity` after reboot. |

---

## 3. Real-Hardware Bugs Discovered & Fixed During Testing

1. **Android 7.0 Missing Modern Root CAs (`CertPathValidatorException`):**
   - *Symptom:* First live test of `POST /api/modules/mosquitto/install` failed immediately with `java.security.cert.CertPathValidatorException: Trust anchor for certification path not found` because Android 7.0's 2017 `/system/etc/security/cacerts/` lacks **ISRG Root X1** (`dl-cdn.alpinelinux.org`) and **Sectigo E46/R46** (`api.github.com`, `ghcr.io`).
   - *Fix:* Added `android:networkSecurityConfig="@xml/network_security_config"` combining `<certificates src="system" />` with Mozilla's current public Root CA bundle (`res/raw/legacy_root_cas.pem`, 113 RSA/ECDSA root CAs), and merged `R.raw.legacy_root_cas` into `Alpine.repairTrust()` stage 1. Verified both `api.github.com` and `dl-cdn.alpinelinux.org` over full TLS on the Moto C.
2. **MediaTek Persistent Radio Processes (`com.mediatek.ims` Crash Popup):**
   - *Symptom:* During the first cold reboot after aggressive debloating, `com.mediatek.ims` (`android:persistent="true"` on MT6737M) was still spawned by Android's radio framework and displayed an `Application Error: com.mediatek.ims` dialog because it had been disabled for user 0.
   - *Fix:* Re-enabled `com.mediatek.ims`, `com.mediatek.wfo.impl`, and `com.mediatek.gba` and excluded them permanently from `tools/optimize-motoc.ps1`.
3. **Permanent Zero-Config `.local` Hostname (`smarthome.local`):**
   - Implemented an RFC 6762 mDNS responder (`MdnsCore.kt` + `MdnsResponder.kt`, `< 64 KB` RAM) inside `ServerService`, advertising `smarthome.local` on `224.0.0.251:5353` (handling both multicast and `QU=1`/legacy unicast queries, surviving reboots and DHCP IP changes automatically).
   - *Verified live on Moto C (`wlan0`, `/proc/net/igmp` joined `224.0.0.251`):*
     ```
     UNICAST REPLY from 192.168.0.250:5353 (43 bytes): flags=8400 ip=192.168.0.250
     MCAST RX from 192.168.0.250:5353 (43 bytes): flags=8400 last4=192.168.0.250
     ```
   - *Note:* Because mDNS (`224.0.0.251`) is link-local multicast, client devices must be on the same Wi-Fi/LAN broadcast domain (`192.168.0.0/24`). Because Android runs without root, privileged port `80` cannot be bound directly, so the permanent URLs are:
     - Dashboard & File Server: `http://smarthome.local:8800`
     - Caddy Web Server: `http://smarthome.local:8080`
     - SSH / SFTP: `ssh homedroid@smarthome.local -p 8022`

---

## 4. Memory, Storage & Dedicated-Server Optimization Results

Applied via [`tools/optimize-motoc.ps1`](../tools/optimize-motoc.ps1) (non-root ADB, since Moto C bootloader is locked `ro.boot.flash.locked=1`):

| Metric | Before Optimization | After Optimization (Post-Cold-Reboot, Homedroid Running) |
|---|---|---|
| **3rd-Party Apps Installed** | 9 third-party apps (+ Homedroid) | **1 (`dev.homedroid` only)** |
| **Google Services & OEM Bloatware** | Active (`gms`, `vending`, `chrome`, `youtube`, `gmail`, `photos`, Motorola/Wingtech bloat) | **Removed for user 0** (switched WebView to lightweight `com.google.android.webview` first) |
| **`/data` Storage Used / Free** | `3.0 GB` used / `7.6 GB` free (`29%`) | **`418 MB` used / `10.5 GB` free (`4%` — `+2.6 GB` reclaimed)** |
| **RAM Available (`MemAvailable`)** | ~`310–380 MB` with GMS + 3P apps | **`557–587 MB` / `907 MB` (`61–65%` free with Homedroid running)** |
| **`dev.homedroid` Private PSS / Heap** | — | **`5.6 MB` PSS** (`3.7 MB` Dalvik alloc, `7.4 MB` Native alloc, `0 KB` swap) |
| **`libsshd.so` RSS** | — | **`4.0–4.5 MB`** (`GOMEMLIMIT=16MiB`, `GOGC=25`) |
| **`libcaddy.so` RSS** | — | **`25.4–25.7 MB`** (`GOMEMLIMIT=28MiB`, `GOGC=25`) |
| **`libproot.so` + Alpine `mosquitto` RSS** | — | **`1.6 MB` (`libproot.so`) + `3.0 MB` (`mosquitto`)** |
| **Idle CPU / Battery Temp (8 min post-reboot)** | — | **`0.1–0.3%` CPU / `26–27 °C`** |
| **Boot Behavior** | Manual launch | **`autostart=true`, `openOnBoot=true`, `mdnsHostname="smarthome"`** — boots directly into Homedroid Legacy |

---

## 5. Smart 3-Tier Memory & Storage Engine Verification (`v1.0.0-legacy.2`)

Verified directly on the real Motorola Moto C (`adb install -r`, `594 ms` launch, `0` crashes in `logcat -b crash`):

- **Phone UI (`MainActivity`):** Confirmed live display:
  `Memory: 0.5 GB free of 1 GB + 453 MB ZRAM · 4.0 GB Smart Pool`
- **Live `/api/status` & `/api/memory-tier` telemetry:**
  - **Tier 0 (Hot RAM):** `907 MB` physical LPDDR3 (`549 MB` free) + `453 MB` Kernel ZRAM (`/dev/block/zram0`, `0 MB` used) = **`1,360 MB` effective fast RAM**
  - **Tier 1 (Smart Internal `/data` Flash Pool):** `4,096 MB` (`4.0 GB`) budget strictly at `/data/user/0/dev.homedroid/files/memory-tier` (`offloadStorageKind: "internal_emmc"`), hard-blocking any external SD path
  - **Tier 2 (External microSD Card):** Detected `/storage/85CA-15EE` (`1,913 MB` free / `1,913 MB` total) with `excludedFromRamOffload: true` and `role: "bulk_data_only"` (ready to automatically surface larger future SD cards for media/libraries/backups)
- **Smart Tier Module Gating:**
  - 64-bit-only apps (`immich`, `sonarr`, `seerr`, `minecraft`, `filex`): cleanly blocked with `HTTP 409 Conflict` (`Not available for this phone's CPU (arm)`).
  - 32-bit ARMv7 heavier apps (`homeassistant`, `jellyfin` direct-play, `prowlarr`, `radarr`, `stalwart`): unlocked in Smart Memory Tiering Exclusive Mode (`idle apps hibernate automatically; 4 GB internal flash spill pool`).
- **Note on Wi-Fi stability fix:** During extended testing, disabling `com.android.location.fused` correlated with empty Android 7 Wi-Fi scan results after a router disconnect; `com.android.location.fused` was re-enabled on the Moto C and permanently removed from `tools/optimize-motoc.ps1`.

---

## 6. Portal & Service Responsiveness Benchmarks (`v1.0.0-legacy.3`)

End-to-end latency optimization across the embedded HTTP server (`Http.kt`), backend API hot paths (`Dashboard.kt`, `Updater.kt`, `MemoryTierManager.kt`, `Metrics.kt`, `Device.kt`, `AuthSecurity.kt`, `Firewall.kt`), frontend portal (`dashboard.html`), mDNS responder (`MdnsCore.kt`, `MdnsResponder.kt`), and MediaTek MT6625L Wi-Fi screen-off power management (`ServerService.kt`, `tools/optimize-motoc.ps1`).

### Real Motorola Moto C (`ZW3228HJW9`, Wi-Fi `192.168.0.250:8800`) — Before (`v1.0.0-legacy.2`) vs After (`v1.0.0-legacy.3`)

| Operation | Before (`v1.0.0-legacy.2`) | After (`v1.0.0-legacy.3`, Screen OFF 15s idle) | Speedup |
|---|---|---|---|
| **Screen-OFF Portal Reachability (stock `mUserWantsSuspendOpt=true`)** | **10,000 ms timeout** (`50–100%` ping loss) | **34.0 ms TCP connect / 44.0 ms TTFB** (`wifi_suspend_optimizations_enabled=0` + gateway keepalive) | **Timeout eliminated** |
| **Warm `GET /` (`If-None-Match` 304)** | Full re-read / no keep-alive reuse | **`16.6 ms`** (`0 B`, keep-alive reused) | **Instant** |
| **15 parallel `/module-icons/*.png` (Modules tab, cold `200`)** | **`2,611.8 ms`** (avg `526.5 ms`, max `2,496.0 ms`) | **`104.2 ms`** (avg `36.5 ms`, max `75.7 ms`, in-RAM cache + Keep-Alive + 12 workers) | **`25.1x` faster** |
| **15 parallel `/module-icons/*.png` (Modules tab, cached `304`)** | `2,611.8 ms` (no ETag/304) | **`42.8 ms`** (avg `13.4 ms`, max `25.3 ms`, `15/15` reused) | **`61.0x` faster** |
| **6x `/favicon.svg`** | `185.9 ms` (`0/6` keep-alive reused) | **`50.4 ms`** (`6/6` keep-alive reused) | **`3.7x` faster** |
| **`/vendor/xterm.js` (Terminal tab)** | **`1,208.1 ms`** (re-gzipped 300 KB every request) | **`284.7 ms`** (`121 KB` cached gzip + ETag `304` + `immutable`) | **`4.2x` faster** |
| **`GET /api/overview` (Portal Open)** | Serial `/api/settings` + uncompressed `15.8 KB` JSON + APK `apps.json` re-parse + `/proc` + `/sys/thermal` walk | **`90.0 ms`** (`4,651 B` auto-gzipped, includes `settings` -> 1 RTT instead of 2) | **Single RTT, 3.4x smaller** |
| **`GET /api/modules` (Services/Modules click)** | Serial `/api/settings` + uncompressed `14.4 KB` JSON + wait for network before paint | **0 ms instant paint** from `ovData.modules` + **`88.6 ms`** background refresh (`4,003 B` gzipped) | **Instant UI** |
| **`GET /api/update` (Portal Open & Settings)** | Synchronously blocked worker thread up to **1–15 s** fetching `api.github.com` | **`17.7 ms`** (100% non-blocking cached response + async background refresh) | **Stall eliminated** |
| **`GET /api/status` / `settings` / `files` / `deploys` / `ssh/keys`** | Per-request `Device` + `Storage.volumes` + `apps.json` scans | **`17.8 ms` / `6.9 ms` / `19.2 ms` / `6.2 ms` / `17.0 ms`** (all over Keep-Alive) | **Sub-20 ms** |
| **RAM Footprint (`dev.homedroid` PSS / System Free)** | `5.6 MB` PSS | **`6.2–11.3 MB` PSS** (`0 KB` swap, `548–564 MB` free RAM, **`0` logcat errors**) | **Ultra-lean** |

### Zero-Port `smarthome.local` Verification on Unrooted Android 7.0

- Verified directly on Moto C (`Linux 3.18.35+`, `ro.secure=1`, no `su`, `/proc/sys/net/ipv4/ip_unprivileged_port_start` absent): `toybox nc -l -p 80` returns `nc: bind: Permission denied` (`EACCES`). Unprivileged Android apps cannot bind TCP port `80` on stock unrooted Kernel 3.18 without root (`CAP_NET_BIND_SERVICE`).
- **Implemented in `v1.0.0-legacy.3`:**
  1. **Opportunistic Port-80 Listener (`Dashboard.kt` + `MainActivity.kt`):** Automatically binds TCP port `80` alongside `:8800` whenever root/kernel permissions allow it (silent <1 ms no-op on stock Android 7.0), updating the displayed URL to `http://smarthome.local`.
  2. **PWA Web App Manifest (`/manifest.webmanifest`):** Enables 1-tap "Add to Home Screen / Install App" on Android, iOS, and Desktop browsers with zero URL or port typing.
  3. **Dual-Stack mDNS (`MdnsResponder.kt` + `MdnsCore.kt`):** Tracks interface index changes (`wlan0`), joins both IPv4 (`224.0.0.251`) and IPv6 (`ff02::fb`) mDNS multicast, refreshes announcements every 25s, and answers `AAAA` queries immediately with authoritative NODATA + `A` announcement.
  4. **Windows Zero-Port Helper (`tools/enable-smarthome-no-port.ps1`):** Optional Administrator script mapping `127.0.0.1:80 -> <PhoneIp>:8800` + `hosts` `smarthome.local` so Windows browsers open Homedroid by typing bare `smarthome.local` with no port or protocol prefix.

### Release Artifact (`v1.0.0-legacy.3`)

- **APK:** `homedroid-legacy-1.0.0-legacy.3-armeabi-v7a.apk` (`43,815,629` bytes / `41.79 MB`, strictly `armeabi-v7a`, `minSdk=24`, `targetSdk=36`, APK Signature Scheme v2 verified)
- **SHA-256:** `c80c81ae32fbd71943fa8d30ba643ce03f377b58b1c10adecd6d5a82239b8a03`
- **Verification Suites:** `167/167` Node.js dashboard tests PASS, `9/9` Gradle JVM core/HTTP/mDNS/memory/security test suites PASS (`HttpKeepAliveTest` & `MdnsCoreTest` added), `lintDebug` & `lintVitalRelease` PASS (`0` errors).

---

## 7. Pre-Login Quick Access & SmartHome Drop Zero-Code LAN P2P (`v1.0.0-legacy.4`)

Added pre-login quick-access buttons on `:8800` (**SmartHome Cloud** `:8085` + **P2P Direkt-Tausch** `/drop/`) and the ultra-lightweight, zero-code, 100% local LAN P2P file & text exchange portal (**SmartHome Drop**, `LanDropCore.kt`, `LanDrop.kt`, `drop.html`, `drop.js`) hosted directly inside Homedroid's existing `:8800` HTTP server (**0 extra processes, 0 disk writes**).

### Real Motorola Moto C (`ZW3228HJW9`, Wi-Fi `192.168.0.250`) Live Verification Results

| Check | Result | Measured Live Evidence |
|---|---|---|
| **Pre-Login Portal (`GET :8800/`, no auth)** | PASS | `200 gzip` (`208.0 KB` in `237.2 ms`), `ETag 304` in `9.1 ms`; renders `#loginQuickAccess` with dynamic `#loginCloudLink` (`http://192.168.0.250:8085/`) and `#loginDropLink` (`/drop/`) directly under the login form without signing in. |
| **SmartHome Cloud v5 (`GET :8085/`, no auth)** | PASS | `200` in `42 ms` (`dufs v0.47.0`, `3.13 MB` combined RSS), live `PUT`/`GET`/`DELETE` roundtrip byte-exact, 1-click top-bar links to `P2P Tausch` and `Portal`. |
| **SmartHome Drop Assets (`/drop/` & `/drop/app.js`)** | PASS | Pre-gzipped + ETag-cached: `/drop/` `4.6 KB` (`13.6 ms`, `304`: `6.2 ms`), `/drop/app.js` `10.4 KB` (`35.3 ms`, `304`: `6.2 ms`). |
| **Strict Local-LAN Security Enforcement** | PASS | Spoofed `CF-Connecting-IP` and cross-origin requests return `403 Forbidden`; WebRTC signaling uses `iceServers: []` and rejects non-`typ host` SDP candidates. |
| **Zero-Code Discovery, Rename & Text/Link Exchange** | PASS | Two LAN peers discovered each other in `7.6 ms` with no login/code; rename synced immediately; UTF-8/emoji text & URL delivered once and purged from RAM. |
| **Real Browser-to-Browser WebRTC P2P (`2.00 MB`)** | PASS | Two live Chromium tabs on plain `http://192.168.0.250:8800/drop/` auto-discovered each other and transferred `2.00 MB` directly over LAN WebRTC (`Empfangen (Direkt P2P)`, `< 1s`, `0` payload bytes through Moto C). |
| **Zero-GC Streaming Pipe Fallback (`5.00 MB` + `0 B`)** | PASS | Forced fallback streamed `5.00 MB` random binary + `0 B` empty file simultaneously (`PUT` -> 128 KB fixed reusable ring buffer -> `GET`) over Moto C Wi-Fi with exact SHA-256 match and `state = done`. |
| **Post-Test Moto C RAM, CPU & Stability** | PASS | `521 / 907 MB` free RAM (`16 MB` ZRAM used), `0.3%` idle CPU, `23 °C`, `0` extra processes, `0` logcat errors/crashes (`logcat -d *:E`). |

### Release Artifact (`v1.0.0-legacy.4`)

- **APK:** `homedroid-legacy-1.0.0-legacy.4-armeabi-v7a.apk` (`43,841,215` bytes / `41.81 MB`, strictly `armeabi-v7a`, `minSdk=24`, `targetSdk=36`, APK Signature Scheme v2 verified)
- **SHA-256:** `c9490da7e667c2b429d8a8beb04d9ec2972612d9292b08d5aa51e9d97dd90cce`
- **Verification Suites:** `169/169` Node.js dashboard/drop tests PASS (`tests/lan-drop.test.cjs` added), `10/10` Gradle JVM test suites PASS (`LanDropTest` added covering LAN security, discovery, text, WebRTC SDP/fallback, real-HTTP 1.5 MB zero-GC stream & cancel/abort), `lintDebug` & `lintVitalRelease` PASS (`0` errors).

---

## 8. Ultra-Lightweight Zero-Link Multi-Device P2P & Legacy Mobile Hardening (`v1.0.0-legacy.5`)

- Removed all link-copying / URL-sharing UI from `/drop/` so exchanging files across **2 or more devices** simply requires opening `/drop/` simultaneously on those devices (with multi-select checkboxes + 1-tap **Alle auswählen** broadcast).
- Added direct **SmartHome Cloud** (`:8085`) and **P2P Direkt-Tausch** (`/drop/`) entries in the logged-in dashboard sidebar alongside the pre-login screen.
- Extended `LanDropCore.isLocalRequest()` with directly-attached interface CIDRs (`shareNetworks()`), allowing ISP global IPv6 LAN `/64` subnets (e.g. Vodafone Cable) while still blocking external internet / `CF-Connecting-IP`.
- Hardened mobile & older-Android compatibility: `60 s` peer TTL + `15 s` low-power background heartbeat + silent `404` auto-rejoin (survives long Android Gallery file picking), `FileReader` fallback for `Blob.arrayBuffer()` (Chrome < 76), `oniceconnectionstatechange` support, automatic multi-file native stream progression, and boot-time gzip pre-warming for `/drop/`.

### Real Motorola Moto C (`ZW3228HJW9`, `192.168.0.250`) Verification (`v1.0.0-legacy.5`)

- **Assets:** `/drop/` **`3.9 KB`** gzipped (`9.2 ms` ETag 304), `/drop/app.js` **`10.6 KB`** gzipped (`8.6 ms` ETag 304).
- **3-Browser Live Direct P2P Test (simultaneous multi-device send, zero links/codes):** Tab A (`Ismails-PC`) sent `1.50 MB` simultaneously to Tab B (`Xiaomi-Pad`, received in **`907 ms`**, `Empfangen (Direkt P2P)`) and Tab C (`Huawei-P10`, received in **`507 ms`**, `Empfangen (Direkt P2P)`).
- **Zero-GC Stream Fallback Test:** `2.00 MB` random binary transferred byte-exact in `3.04 s` (`SHA-256` match, `0 MB` disk).
- **Live Device State:** **`524 / 907 MB` RAM free** (`20 MB` ZRAM), **`22 °C`**, `dufs` (`1.27 MB`) + `proot` (`1.63 MB`) = `2.90 MB` RSS, `0` extra processes, **`0` logcat errors**.
- **Release Artifact (`v1.0.0-legacy.5`):** `homedroid-legacy-1.0.0-legacy.5-armeabi-v7a.apk` (`43,840,811` bytes / `41.81 MB`), SHA-256 `213fa1b35e4c3b81096729a5d274d6bc65d29d81128e1c3f2e3244e05b76248b`; `169/169` Node.js tests PASS, `10/10` Gradle JVM suites PASS, `lintDebug` & `lintVitalRelease` 0 errors.

---

## 9. Humanized Design System, Shared Local Calendar, Mobile-First UX & Resumable Large-File Cloud (`v1.0.0-legacy.6`)

- **Cohesive Human-Crafted Design System (Zero AI Slop):** Unified warm archival paper (`#f5f4f0`) / matte carbon (`#131312`) palette and steel-blue functional accent (`#1d4e78` / `#7aaad6`, WCAG AA verified across all 13 themes) across Portal, **Dateien** (`:8085`), **Austausch** (`/drop/`), and **Kalender** (`/calendar/`). Stripped purple/cyan gradients, pill clutter, and engineering-jargon footers.
- **Pre-Login `Apps` Launcher (`dashboard.html`):** Clean 3-tile `Apps` grid directly beneath `#loginForm` with bespoke flat SVG logos + app names (**Dateien**, **Austausch**, **Kalender** with live day-of-month indicator) plus matching sidebar links.
- **New Shared Local Calendar (`/calendar/`, `CalendarCore.kt`, `CalendarStore.kt`):** Zero extra processes, ~0 MB RAM, atomic JSON persistence (`calendar-events.json`), LAN-only without login (`403` from internet/Cloudflare), Month grid + 90-day Agenda view, multi-day & recurring events (`Wöchentlich`, `Monatlich`, `Jährlich`), categories, search, live `ETag` `304` sync, and RFC 5545 `.ics` export/import with deduplication.
- **Mobile-First Support Across All 4 Apps (`390px` & `1280px`):** `>= 42–44px` tap targets, `16px` mobile inputs (no auto-zoom), horizontal scrollable category/folder bars, mobile colored calendar event dots, and verified `scrollWidth <= innerWidth` across every screen.
- **Large-File Transfer Hardening & `Deploys.kt` Fix:** Lock-free 1s-throttled progress TTL refresh & 45s stream rendezvous in `LanDropCore`/`LanDrop`, smoothed moving-average speed + ETA + 150–200 ms throttled progress repaints, resumable 4 MiB chunked `PUT` + `HEAD` + `PATCH` (`X-Update-Range: append`) upload engine with 3× auto-retry and manual `Anhalten`/`Fortsetzen`/`Verwerfen` in **Dateien v6**, plus `Deploys.kt` fix honoring custom `start` commands on zero-dependency static binary deployments (`dufs`).

### Real Motorola Moto C (`ZW3228HJW9`, Wi-Fi `192.168.0.250`) Verification (`v1.0.0-legacy.6`)

| Check | Result | Measured Live Evidence |
|---|---|---|
| **Pre-Gzip & ETag 304 Assets** | PASS | `/drop/` `4.0 KB` (`304 OK`), `/drop/app.js` `10.8 KB` (`304 OK`), `/calendar/` `4.9 KB` (`304 OK`), `/calendar/app.js` `5.0 KB` (`304 OK`) — 24.6 KB total over wire. |
| **Pre-Login `Apps` Launcher (Desktop `1280px` + Mobile `390px`)** | PASS | Visible without login; `Dateien` (`:8085/`), `Austausch` (`/drop/`), `Kalender` (`/calendar/`, live day `8`); `overflowX: false`, mobile `pwFontSize: 16px`, `submitH: 44px`. |
| **Shared Calendar Live UI + API + ICS + Disk Persistence** | PASS | Created recurring timed event via mobile `390px` dialog -> survived full reload from disk (`calendar-events.json`), 4 mobile day dots, 13 occurrences in 90-day Agenda, `ETag 304`, `.ics` export + dedupe import (`added: 0, skipped: 2`), CSRF & `CF-Connecting-IP` blocked (`403`). |
| **3-Browser Simultaneous P2P (`Austausch`) + `10 MB` Stream** | PASS | 3 live Chromium tabs auto-discovered with zero link/code; multi-device text delivered to all targets; `2.00 MB` WebRTC DataChannel file transferred in `1.006 s`; `10.00 MB` zero-GC stream fallback matched SHA-256 in `16.12 s` (`0 MB` disk buffer). |
| **Dateien Cloud v6 Resumable `8 MiB` Upload (`PUT`+`HEAD`+`PATCH`)** | PASS | `PUT` 4 MiB -> `HEAD` (`Content-Length: 4194304`) -> `PATCH` (`X-Update-Range: append`) 4 MiB -> `GET` byte-exact SHA-256 in `7.15 s` (`1.12 MB/s`); mobile `390px` `overflowX: false`, `searchFontSize: 16px`, nav `44px`. |
| **Post-Test Moto C RAM, CPU & Stability** | PASS | **`549 MiB` (`562,376 kB`) `MemAvailable`** (`531 / 907 MB` reported free), `1.2%` idle CPU, `22 °C`, `dufs` `1.47 MB` RSS, `0` Caddy processes, **`0` logcat errors**. |

- **Release Artifact (`v1.0.0-legacy.6`):** `homedroid-legacy-1.0.0-legacy.6-armeabi-v7a.apk` (`43,860,017` bytes / `41.83 MB`), SHA-256 `4db848a1851ad32d882c85ef502e64fa2574c3b415d277a81f24fa61658f1a70`; `171/171` Node.js tests PASS (`tests/calendar.test.cjs` added), `59/59` targeted Gradle JVM tests across `11/11` suites PASS (`CalendarCoreTest` added), `lintDebug` & `lintVitalRelease` 0 errors.

---

## 10. Yearly Calendar View & Mobile-First Calendar Redesign (`v1.0.0-legacy.7`)

- Added full 12-month **`Jahr`** (Yearly View) alongside **`Monat`** and **`Liste`**, backed by a DST-safe `O(N)` annual occurrence indexer (`buildYearIndex`), responsive 3-column desktop + sticky Day Sidebar / 2-column mobile (`360–640 px`) + slide-up Day Quick-Sheet, month drilldown, category dots + density shading, and next-event jump.
- Rebuilt mobile ergonomics for `360 px` and `390 px` screens: sticky 2-row controls bar with collapsible filter drawer + active-filter bar + `⋯` Export/Import menu (reclaiming ~180 px above the fold so both Month Grid and Day Agenda are immediately visible), thumb-zone `+` FAB, horizontal swipe month/year navigation, bottom-sheet event dialog (`16 px` inputs + `safe-area-inset-bottom`), and 365-day Agenda expansion.

### Real Motorola Moto C (`ZW3228HJW9`, Wi-Fi `192.168.0.250`) Verification (`v1.0.0-legacy.7`)

| Check | Result | Measured Live Evidence |
|---|---|---|
| **Install & Cold Start (`versionCode=10007`)** | PASS | Streamed ADB install succeeded; `MainActivity` launched in `736 ms`, `0` crashes, `0` logcat errors; `ServerService` + `dufs` Cloud v6 (`:8085`) + `libsshd.so` running cleanly. |
| **Pre-Gzip & ETag 304 Live Serving** | PASS | `/calendar/` `8,137 B` gzip (`23.5 ms`, `304`: `26.4 ms`), `/calendar/app.js` `10,781 B` gzip (`25.0 ms`, `304`: `19.5 ms`), `/drop/` `4,110 B` (`33.1 ms`), Cloud v6 `:8085` `200` (`37.8 ms`). |
| **Security Enforcement** | PASS | Spoofed `CF-Connecting-IP` blocked (`HTTP 403`); missing `X-Homedroid-Request` CSRF header blocked (`HTTP 403`); strict CSP (`0` console/CSP errors across full E2E tour). |
| **Live Mobile (`390px` & `360px`) + Desktop (`1280px`) Year/Month/List E2E** | PASS | Created recurring monthly event via Mobile `390px` FAB bottom-sheet -> survived cache-bypassed reload from Moto C flash -> rendered 12-month Year View in **`6.0 ms`** (`365` days) -> Mobile Day Quick-Sheet displayed saved event -> Year `2027` rendered all `12` monthly occurrences -> `overflowX: false` across `360px`, `390px`, `1280px` (Light & Dark) -> deleted test event cleanly (`0` leftover events). |
| **Post-Test Moto C RAM, Temp & Stability** | PASS | **`549 MiB` (`562,216 kB`) `MemAvailable`** (`60.5%` free), `dufs` `1.27 MB` RSS, `libproot.so` `1.66 MB`, `libsshd.so` `3.74 MB`, `0` Caddy processes, **`22.0 °C`**, **`0` crash / `0` error logcat lines**. |

- **Release Artifact (`v1.0.0-legacy.7`):** `homedroid-legacy-1.0.0-legacy.7-armeabi-v7a.apk` (`43,869,017` bytes / `41.84 MB`, strictly `armeabi-v7a`, `minSdk=24`, `targetSdk=36`, `apksigner verify` PASS), SHA-256 `542bb698f90e31522d892e785fd6a1bdf8329983ede77dbf9e019d6ee336a493`; `172/172` Node.js tests PASS (including 365-day `buildYearIndex` parity test), `66/66` targeted Gradle JVM tests across `12/12` suites PASS, `lintDebug` & `lintVitalRelease` 0 errors.







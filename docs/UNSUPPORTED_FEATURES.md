# Homedroid Legacy — Unsupported & Restricted Features on Android 7.0 / ARMv7 / 1 GB RAM

This list documents features that are unavailable or intentionally disabled in **Homedroid Legacy** on Android 7.0 (API 24), 32-bit ARMv7 (`armeabi-v7a`), and 1 GB RAM devices (e.g., Motorola Moto C XT1754), along with the exact technical reason.

---

## 1. Platform / Android 7.0 (API 24) Limitations

| Feature | Status on API 24 | Reason |
|---|---|---|
| **Notification Channels & Auto-Timeout** (`NotificationChannel`, `setTimeoutAfter`) | Degraded to classic notifications | Added in Android 8.0 (API 26). Replaced with classic `Notification.Builder(ctx)` priorities and silent flags. |
| **Granular Foreground Service Types** (`ServiceInfo.FOREGROUND_SERVICE_TYPE_*`) | Classic foreground service | Added in Android 10–14 (API 29–34). Standard `startForeground(id, notification)` is used on API 24. |
| **Display Cutout Safe Insets** (`WindowInsets.displayCutout`) | No-op (`0` insets) | Added in Android 9.0 (API 28); Android 7 devices predate display notches. |
| **Adaptive Launcher Icon** (`<adaptive-icon>`) | Static density PNG icons | Added in Android 8.0 (API 26). `mipmap-anydpi-v26` is used on API 26+, PNG icons on API 24–25. |
| **Scoped / All-Files Access (`MANAGE_EXTERNAL_STORAGE`)** | Legacy `READ/WRITE_EXTERNAL_STORAGE` | Added in Android 11 (API 30). API 24 uses runtime storage permissions for primary external storage and `appDirOnly` on secondary SD volumes. |
| **Wi-Fi Repeater Custom SSID/Passphrase** (`WifiP2pConfig.Builder`) | System-assigned Wi-Fi Direct group | Custom P2P network name/passphrase requires Android 10 (API 29). |
| **System WebView Modern JS/CSS (Chrome < 111)** | External browser fallback | Stock Android 7 devices ship older WebView/Chrome versions (e.g., Chrome 89 on Moto C). The in-app `DashboardActivity` WebView detects outdated WebView versions and directs the user to update WebView or open the dashboard over Wi-Fi from a modern browser. |
| **Biometric / Keyguard Callback Dismissal** | `FLAG_DISMISS_KEYGUARD` fallback | `KeyguardManager.requestDismissKeyguard()` was added in API 26. |
| **Variable Font Weights & Colored Elevation Shadows** | Style/family fallback (`sans-serif-light`/`medium`/`bold`) | `Typeface.create(base, weight, italic)` and `outlineSpotShadowColor` require API 28. |
| **Per-App Install Permission Prompt** (`canRequestPackageInstalls`) | Legacy `INSTALL_NON_MARKET_APPS` setting | Unknown-sources per-app permission was added in API 26. |

---

## 2. 32-bit ARMv7 (`armeabi-v7a`) & Kernel 3.18 Limitations

| Feature | Status | Reason |
|---|---|---|
| **ARM64-only OCI Container Images** | Unsupported | Only 32-bit `arm/v7` / `armhf` binaries and packages execute on `armeabi-v7a` hardware; 64-bit-only upstream apps (e.g., Immich, OpenWebUI, 64-bit llama.cpp models) cannot run on 32-bit ARMv7. |
| **Bundled FFmpeg / MediaCodec Hardware Transcoding (`libffmpeg.so`)** | Omitted (`SKIP_FFMPEG=1`) | Upstream `libffmpeg.so` requires API 28+ (`@LIBC_P`: `glob`, `iconv`) and adds 18.4 MB. Transcoding is also infeasible on a 1 GB RAM MT6737M. |
| **Local LLM Inference (`llama.cpp` / AI Hub local models)** | Disabled on 32-bit / 1 GB RAM | Local GGUF models require 64-bit address space and >= 2–4 GB RAM. Remote AI provider calls remain technically possible only if manually configured; AI/Routines scheduler stays dormant by default to save RAM. |
| **Seccomp-BPF / Older Kernel Syscall Edge Cases** | Mitigated via PRoot patches | Linux `3.18.35+` lacks newer syscalls (`statx`, `memfd_create`, `io_uring`, `clone3`, `faccessat2`). Homedroid's PRoot patches (`ashmem_memfd`, `proot-old-seccomp-order-sysexit`, `proot-sigsys-*`) work around older kernels, though binaries relying unconditionally on kernel 5.x+ syscalls may fail. |

---

## 3. 1 GB RAM Device Policy (Intentionally Gated Modules)

On devices with `<= 1536 MB` RAM or 32-bit ARM (`LegacyProfileCore`), heavy modules are intentionally blocked from installation/autostart to prevent Android's Low Memory Killer (LMK) from terminating the server:

- **Blocked 64-bit-only catalog modules (`arches: ["arm64", "amd64"]`, unavailable on 32-bit ARMv7):**
  - `immich` (Immich + PostgreSQL + ML — 64-bit OCI images)
  - `sonarr` (Sonarr — 64-bit only)
  - `seerr` (Jellyseerr / Seerr — 64-bit OCI image)
  - `minecraft` (Minecraft Paper — 64-bit JVM + > 1 GB RAM)
  - `filex` (filex — 64-bit only)
- **32-bit ARMv7 heavier modules — Exclusive Smart Memory Tiering Mode (`smartMemoryTier = true`, default ON):**
  - `homeassistant`, `prowlarr`, `radarr`, `stalwart`, `jellyfin` (direct-play only — no `libffmpeg.so` hardware transcoding on Android 7 / MT6737M)
  - When Smart Memory Tiering is enabled, these 32-bit ARMv7 apps are unlocked in **Exclusive Hot Mode**: idle catalog apps hibernate automatically onto internal `/data` (`0 MB` RAM behind WakeProxy) before launching a heavy app, while temporary buffers, SQLite temp tables, and caches spill into the `4 GB` internal `/data` flash pool (never on slow external SD cards). If `smartMemoryTier` is disabled in Settings, these modules revert to HTTP `409 Conflict` protection.
- **Enabled core & lightweight services:**
  - Built-in **SSH / SFTP** server (`libsshd.so`, port `8022`)
  - Built-in **Caddy** HTTP/reverse-proxy server (`libcaddy.so`, port `8080`)
  - Built-in **Web Dashboard & File Server** (port `8800`)
  - Lightweight static/CGI web apps hosted via Caddy
  - **PRoot + Alpine `armhf`** userspace with lightweight ARMv7 modules available on demand (none auto-started by default): `mosquitto` (Eclipse Mosquitto MQTT), `aria2`, `adguard` (AdGuard Home), `syncthing`, `vaultwarden`, `qbittorrent`
  - Optional on-demand tunnels (`cloudflared`, `tailscaled` — off by default to conserve RAM)

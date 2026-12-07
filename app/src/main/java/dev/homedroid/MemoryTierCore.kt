package dev.homedroid

import java.util.Locale

/**
 * Pure-Kotlin core logic for Homedroid Legacy's Smart 3-Tier Memory & Storage Engine.
 *
 * Architecture (non-root, zero swap thrashing):
 *   - Tier 0 (Hot Execution): Physical LPDDR RAM + Kernel ZRAM compressed memory.
 *     Active services execute 100% in fast RAM at full native speed.
 *   - Tier 1 (Smart Internal Flash Offload & Spill Pool, default 4096 MB on internal /data ONLY):
 *     1. Redirects app/runtime caches, SQLite temp B-trees, and TMPDIR spills onto internal eMMC.
 *     2. Hibernates cold/idle catalog apps cleanly (0 MB physical RAM) behind a microscopic
 *        Wake-on-Request listener, automatically evicting LRU cold apps under memory pressure
 *        and waking requested apps back into fast physical RAM in ~1–3 seconds.
 *   - Tier 2 (External microSD Card):
 *     Strictly EXCLUDED from RAM offload/caches (too slow & flash wear); reserved 100% for
 *     bulk user data, media libraries, downloads, and future larger SD card upgrades.
 */
object MemoryTierCore {
    const val DEFAULT_OFFLOAD_POOL_MB = 4096L
    const val MIN_OFFLOAD_POOL_MB = 512L
    const val MAX_OFFLOAD_POOL_MB = 8192L
    const val MIN_INTERNAL_RESERVE_MB = 1024L

    const val DEFAULT_IDLE_HIBERNATE_MINUTES = 10
    const val MIN_IDLE_HIBERNATE_MINUTES = 2
    const val MAX_IDLE_HIBERNATE_MINUTES = 120

    const val PRESSURE_ELEVATED_FREE_MB = 180L
    const val PRESSURE_CRITICAL_FREE_MB = 110L
    const val HEAVY_WAKE_MIN_FREE_MB = 260L

    const val GUEST_POOL_MOUNT = "/mnt/homedroid-tier"

    private val EXTERNAL_PREFIXES = listOf(
        "/storage/",
        "/sdcard",
        "/mnt/media_rw/",
        "/mnt/expand/",
        "/mnt/runtime/",
        "/mnt/sdcard",
        "/mnt/ext",
    )

    /**
     * Hard safety check: returns true if [path] resides on removable/external storage (microSD / USB)
     * so the Smart Offload Pool can NEVER be placed on slow external media.
     */
    fun isExternalStoragePath(path: String): Boolean {
        val norm = path.replace('\\', '/').trim().lowercase(Locale.US)
        if (norm.isEmpty()) return true
        return EXTERNAL_PREFIXES.any { norm == it.trimEnd('/') || norm.startsWith(it) }
    }

    /**
     * Computes the actual safe internal-flash offload budget (in MB):
     * clamped to `[MIN_OFFLOAD_POOL_MB, MAX_OFFLOAD_POOL_MB]` and guaranteed to always leave
     * at least [MIN_INTERNAL_RESERVE_MB] free on internal `/data`.
     */
    fun effectiveBudgetMb(
        requestedMb: Long,
        internalFreeMb: Long,
        currentPoolUsedMb: Long,
    ): Long {
        val clampedReq = requestedMb.coerceIn(MIN_OFFLOAD_POOL_MB, MAX_OFFLOAD_POOL_MB)
        val maxSafe = (internalFreeMb + currentPoolUsedMb - MIN_INTERNAL_RESERVE_MB).coerceAtLeast(0L)
        return minOf(clampedReq, maxSafe)
    }

    /**
     * Parses `SwapTotal` and `SwapFree` (in MiB) from Linux `/proc/meminfo` (reflects kernel ZRAM).
     */
    fun parseProcMeminfoSwap(meminfo: String): Pair<Long, Long> {
        var totalKb = 0L
        var freeKb = 0L
        for (line in meminfo.lineSequence()) {
            when {
                line.startsWith("SwapTotal:") -> totalKb = extractKb(line)
                line.startsWith("SwapFree:") -> freeKb = extractKb(line)
            }
        }
        return (totalKb / 1024L) to (freeKb / 1024L)
    }

    private fun extractKb(line: String): Long {
        val after = line.substringAfter(':').trim()
        val num = after.takeWhile { it in '0'..'9' }
        return num.toLongOrNull() ?: 0L
    }

    /** Classifies live physical RAM pressure: "normal", "elevated", or "critical". */
    fun classifyPressure(physicalFreeMb: Long, physicalTotalMb: Long): String {
        val freeRatio = if (physicalTotalMb > 0) physicalFreeMb.toDouble() / physicalTotalMb else 1.0
        return when {
            physicalFreeMb <= PRESSURE_CRITICAL_FREE_MB || freeRatio <= 0.12 -> "critical"
            physicalFreeMb <= PRESSURE_ELEVATED_FREE_MB || freeRatio <= 0.20 -> "elevated"
            else -> "normal"
        }
    }

    /**
     * Selects running catalog apps eligible for intelligent cold hibernation, ordered LRU-first.
     *
     * - Never selects [protectedAppId] (currently being woken or actively pinned).
     * - Under "normal" pressure: only selects apps idle longer than [idleTimeoutMs].
     * - Under "elevated" / "critical" pressure: selects coldest apps immediately (LRU) so active
     *   workloads keep full-speed physical RAM without Android's LMK killing processes.
     */
    fun selectLruEvictionCandidates(
        runningAppIds: List<String>,
        lastAccessMs: Map<String, Long>,
        nowMs: Long,
        idleTimeoutMs: Long,
        pressure: String,
        protectedAppId: String? = null,
    ): List<String> {
        val eligible = runningAppIds.filter { it != protectedAppId }
        if (eligible.isEmpty()) return emptyList()
        val ordered = eligible.sortedBy { lastAccessMs[it] ?: 0L }
        return when (pressure) {
            "critical" -> ordered
            "elevated" -> ordered.take(maxOf(1, ordered.size / 2))
            else -> ordered.filter { id ->
                val last = lastAccessMs[id] ?: 0L
                nowMs - last >= idleTimeoutMs
            }
        }
    }

    /**
     * Environment variables injected into Alpine/PRoot services so temporary buffers, SQLite
     * sort tables, and runtime caches spill cleanly onto fast internal `/data` flash while
     * bounding heap arena fragmentation in physical RAM.
     */
    fun spillEnv(
        appId: String,
        heavy: Boolean,
        lowRam: Boolean,
        guestPoolMount: String = GUEST_POOL_MOUNT,
    ): Map<String, String> = buildMap {
        put("TMPDIR", "$guestPoolMount/tmp/$appId")
        put("SQLITE_TMPDIR", "$guestPoolMount/sqlite/$appId")
        put("XDG_CACHE_HOME", "$guestPoolMount/cache/$appId")
        put("MALLOC_ARENA_MAX", "2")
        put("PYTHONMALLOC", "malloc")
        put("PYTHONDONTWRITEBYTECODE", "1")
        if (lowRam) {
            put("GOGC", "20")
            put("GOMEMLIMIT", if (heavy) "160MiB" else "96MiB")
            put("NODE_OPTIONS", "--max-old-space-size=${if (heavy) 256 else 160}")
            put("DOTNET_GCHeapHardLimit", if (heavy) "0x10000000" else "0x0A000000")
        }
    }

    /**
     * Ultra-light (< 1.2 KB) HTTP response returned by WakeProxy when a user opens a hibernated
     * app's URL. Auto-refreshes after 2 seconds straight into the newly woken native service.
     */
    fun wakeSplashHttpResponse(appName: String, port: Int, ramFreeMb: Long, poolBudgetMb: Long): ByteArray {
        val safeName = appName.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val body = """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta http-equiv="refresh" content="2"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Waking $safeName…</title><style>body{margin:0;min-height:100vh;display:grid;place-items:center;font-family:system-ui,sans-serif;background:#111318;color:#eef1f6}main{max-width:420px;padding:24px;border-radius:14px;background:#1a1f29;border:1px solid #2b3344;text-align:center}h1{font-size:1.15rem;margin:0 0 8px}p{margin:6px 0;color:#9aa7bd;font-size:.9rem}.bar{height:4px;border-radius:2px;background:#2b3344;overflow:hidden;margin-top:16px}.bar i{display:block;height:100%;width:55%;background:#3ddc84;animation:m 1.2s ease-in-out infinite}@keyframes m{0%{transform:translateX(-100%)}100%{transform:translateX(220%)}}</style></head><body><main><h1>Waking $safeName…</h1><p>Smart Memory Tiering is loading $safeName into fast RAM (port $port).</p><p>${ramFreeMb} MB physical RAM free · ${(poolBudgetMb / 1024.0).let { String.format(Locale.US, "%.1f", it) }} GB internal flash pool</p><div class="bar"><i></i></div></main></body></html>"""
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Retry-After: 2\r\n" +
            "Connection: close\r\n\r\n"
        return header.toByteArray(Charsets.US_ASCII) + bodyBytes
    }
}

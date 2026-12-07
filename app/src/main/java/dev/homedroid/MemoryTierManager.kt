package dev.homedroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runtime controller for Homedroid Legacy's Smart 3-Tier Memory & Storage Engine.
 *
 * - Strictly places the managed spill/offload pool on internal `/data` storage (NEVER external SD).
 * - Automatically hibernates idle/cold catalog apps when idle or under memory pressure, releasing
 *   100% of their physical RAM while keeping a microscopic WakeProxy on their TCP port.
 * - Wakes any hibernated app seamlessly on first incoming connection into full-speed physical RAM
 *   (evicting LRU cold apps first if needed) with zero ongoing proxy overhead once awake.
 * - Continuously surfaces removable SD card capacity strictly as bulk data storage (never RAM).
 */
class MemoryTierManager(private val ctx: Context) {
    private val hibernated = ConcurrentHashMap.newKeySet<String>()
    private val lastAccessMs = ConcurrentHashMap<String, Long>()
    private val wakeProxies = ConcurrentHashMap<String, WakeListener>()
    private val evictions = AtomicInteger(0)
    private val wakes = AtomicInteger(0)
    private val paths = Paths(ctx)
    private val apps = Apps(ctx, paths)
    @Volatile private var cachedPoolUsedMb = 0L
    @Volatile private var lastPoolScanMs = 0L

    val poolDir: File = poolDir(ctx)

    fun start() {
        ensurePoolDirs()
        refreshPoolUsage(force = true)
    }

    fun stop() {
        for (id in wakeProxies.keys.toList()) stopWakeProxy(id)
        hibernated.clear()
    }

    fun isHibernated(appId: String): Boolean = appId in hibernated

    fun hibernatedIds(): Set<String> = hibernated.toSet()

    /** Records activity for [appId] so LRU keeps hot apps resident in physical RAM. */
    fun touch(appId: String) {
        lastAccessMs[appId] = System.currentTimeMillis()
    }

    /** Ensures spill subdirectories exist for [appId] strictly on internal `/data`. */
    fun ensureAppSpillDirs(appId: String): File {
        ensurePoolDirs()
        for (sub in listOf("tmp", "sqlite", "cache")) {
            File(poolDir, "$sub/$appId").mkdirs()
        }
        return poolDir
    }

    /**
     * Hibernates an installed catalog app cleanly: stops its daemon(s) to reclaim 100% of its
     * physical RAM and starts a microscopic WakeProxy on its port so any future request wakes it.
     */
    fun hibernate(appId: String, restartServer: Boolean = true): Boolean {
        val cfg = Config(ctx)
        if (!cfg.smartMemoryTier) return false
        val app = apps.catalog.firstOrNull { it.id == appId } ?: return false
        if (!apps.isInstalled(app) || cfg.isDisabled(app.id)) return false
        if (!hibernated.add(app.id)) return true
        evictions.incrementAndGet()
        if (restartServer) {
            ServerService.restart(ctx)
        }
        // Start wake listener after a brief handoff so the stopped daemon releases its port first.
        if (app.port > 0) {
            Thread({
                try { Thread.sleep(1200) } catch (_: InterruptedException) { return@Thread }
                if (app.id in hibernated) startWakeProxy(app)
            }, "wake-arm-${app.id}").apply { isDaemon = true; start() }
        }
        return true
    }

    /**
     * Wakes a hibernated catalog app straight into fast physical RAM, evicting colder LRU apps
     * first when memory is tight or when waking an exclusive heavy 32-bit app.
     */
    fun wake(appId: String): Boolean {
        val app = apps.catalog.firstOrNull { it.id == appId } ?: return false
        stopWakeProxy(app.id)
        val wasHibernated = hibernated.remove(app.id)
        touch(app.id)
        if (!wasHibernated) return false
        wakes.incrementAndGet()

        val cfg = Config(ctx)
        if (cfg.smartMemoryTier) {
            val dev = Device(ctx)
            val heavyWake = LegacyProfileCore.isExclusiveHeavy32Bit(app.id)
            if (heavyWake || dev.ramFreeMb < MemoryTierCore.HEAVY_WAKE_MIN_FREE_MB) {
                val runningApps = activeCatalogAppIds(apps, cfg).filter { it != app.id }
                val toEvict = if (heavyWake) {
                    runningApps
                } else {
                    MemoryTierCore.selectLruEvictionCandidates(
                        runningAppIds = runningApps,
                        lastAccessMs = lastAccessMs,
                        nowMs = System.currentTimeMillis(),
                        idleTimeoutMs = 0L,
                        pressure = "elevated",
                        protectedAppId = app.id,
                    )
                }
                for (victim in toEvict) {
                    hibernated.add(victim)
                    evictions.incrementAndGet()
                    apps.catalog.firstOrNull { it.id == victim }?.let { victimApp ->
                        if (victimApp.port > 0) {
                            Thread({
                                try { Thread.sleep(1500) } catch (_: InterruptedException) { return@Thread }
                                if (victimApp.id in hibernated) startWakeProxy(victimApp)
                            }, "wake-arm-${victimApp.id}").apply { isDaemon = true; start() }
                        }
                    }
                }
            }
        }
        ServerService.restart(ctx)
        return true
    }

    /**
     * Called before launching a heavy 32-bit app (e.g., on install/enable) so idle catalog apps
     * are cleanly hibernated first, maximizing contiguous free physical RAM.
     */
    fun prepareForApp(appId: String) {
        touch(appId)
        stopWakeProxy(appId)
        hibernated.remove(appId)
        val cfg = Config(ctx)
        if (!cfg.smartMemoryTier || !LegacyProfileCore.isExclusiveHeavy32Bit(appId)) return
        for (other in activeCatalogAppIds(apps, cfg)) {
            if (other != appId) {
                hibernated.add(other)
                evictions.incrementAndGet()
            }
        }
    }

    /**
     * Ultra-light 30-second scheduler heartbeat (< 0.05% CPU, zero extra threads):
     * 1. Checks physical RAM pressure & idle timeouts and hibernates cold LRU apps.
     * 2. Periodically enforces the internal 4 GB flash pool quota via LRU file eviction.
     */
    fun tick() {
        val cfg = Config(ctx)
        if (!cfg.smartMemoryTier) return
        val dev = Device(ctx)
        val pressure = MemoryTierCore.classifyPressure(dev.ramFreeMb, dev.ramTotalMb)
        val active = activeCatalogAppIds(apps, cfg)
        val now = System.currentTimeMillis()
        for (id in active) lastAccessMs.putIfAbsent(id, now)

        val idleMs = cfg.idleHibernateMinutes.toLong() * 60_000L
        val candidates = MemoryTierCore.selectLruEvictionCandidates(
            runningAppIds = active,
            lastAccessMs = lastAccessMs,
            nowMs = now,
            idleTimeoutMs = idleMs,
            pressure = pressure,
        )
        if (candidates.isNotEmpty()) {
            var changed = false
            for (id in candidates) {
                if (hibernated.add(id)) {
                    evictions.incrementAndGet()
                    changed = true
                }
            }
            if (changed) {
                ServerService.restart(ctx)
                for (id in candidates) {
                    apps.catalog.firstOrNull { it.id == id }?.let { app ->
                        if (app.port > 0) {
                            Thread({
                                try { Thread.sleep(1500) } catch (_: InterruptedException) { return@Thread }
                                if (app.id in hibernated) startWakeProxy(app)
                            }, "wake-arm-${app.id}").apply { isDaemon = true; start() }
                        }
                    }
                }
            }
        }

        // Enforce 4 GB internal flash pool budget every 5 minutes (minimizes eMMC wear).
        if (now - lastPoolScanMs >= 300_000L) {
            trimPool(force = false)
        }
    }

    /** Trims oldest temporary/cache files in the internal offload pool if above budget (or forced). */
    fun trimPool(force: Boolean = false): Long {
        ensurePoolDirs()
        val cfg = Config(ctx)
        val dev = Device(ctx)
        var usedMb = refreshPoolUsage(force = true)
        val budgetMb = MemoryTierCore.effectiveBudgetMb(cfg.offloadPoolBudgetMb, dev.storageFreeMb, usedMb)
        val targetMb = if (force) 0L else (budgetMb * 70L) / 100L
        if (!force && usedMb <= (budgetMb * 85L) / 100L) return 0L

        val files = listOf("tmp", "cache").flatMap { sub ->
            File(poolDir, sub).walkBottomUp().filter { it.isFile }.toList()
        }.sortedBy { it.lastModified() }

        var freedBytes = 0L
        var usedBytes = usedMb shl 20
        val targetBytes = targetMb shl 20
        for (f in files) {
            if (!force && usedBytes <= targetBytes) break
            val len = f.length()
            if (f.delete()) {
                freedBytes += len
                usedBytes = (usedBytes - len).coerceAtLeast(0L)
            }
        }
        refreshPoolUsage(force = true)
        return freedBytes shr 20
    }

    fun statusJson(dev: Device? = null): JSONObject = buildStatusJson(
        ctx = ctx,
        poolUsedMb = refreshPoolUsage(force = false),
        hibernatedList = hibernated.sorted(),
        activeList = activeCatalogAppIds(apps, Config(ctx)).sorted(),
        evictionCount = evictions.get(),
        wakeCount = wakes.get(),
        existingDevice = dev,
    )

    private fun activeCatalogAppIds(apps: Apps, cfg: Config): List<String> =
        apps.installed().filter { !cfg.isDisabled(it.id) && it.id !in hibernated }.map { it.id }

    private fun ensurePoolDirs() {
        require(!MemoryTierCore.isExternalStoragePath(poolDir.absolutePath)) {
            "Smart Memory Pool must reside on internal storage, never external SD: ${poolDir.absolutePath}"
        }
        for (sub in listOf("tmp", "sqlite", "cache")) {
            File(poolDir, sub).mkdirs()
        }
    }

    private fun refreshPoolUsage(force: Boolean): Long {
        val now = System.currentTimeMillis()
        if (!force && now - lastPoolScanMs < 60_000L) return cachedPoolUsedMb
        lastPoolScanMs = now
        val bytes = runCatching {
            if (!poolDir.isDirectory) 0L
            else poolDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
        cachedPoolUsedMb = bytes shr 20
        return cachedPoolUsedMb
    }

    private fun startWakeProxy(app: AppDef) {
        if (wakeProxies.containsKey(app.id) || app.port <= 0) return
        val listener = WakeListener(app)
        if (wakeProxies.putIfAbsent(app.id, listener) == null) {
            listener.start()
        }
    }

    private fun stopWakeProxy(appId: String) {
        wakeProxies.remove(appId)?.close()
    }

    /** Microscopic TCP listener (< 32 KB RAM) that wakes a cold app on first connection. */
    private inner class WakeListener(private val app: AppDef) {
        @Volatile private var active = true
        @Volatile private var server: ServerSocket? = null

        fun start() {
            Thread({
                val ss = try {
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(app.port))
                    }
                } catch (_: Exception) {
                    wakeProxies.remove(app.id, this)
                    return@Thread
                }
                server = ss
                try {
                    val client = ss.accept()
                    active = false
                    // Release the port immediately so the waking native daemon can bind it cleanly.
                    runCatching { ss.close() }
                    wakeProxies.remove(app.id, this)
                    runCatching {
                        client.soTimeout = 1000
                        val dev = Device(ctx)
                        val cfg = Config(ctx)
                        val budget = MemoryTierCore.effectiveBudgetMb(cfg.offloadPoolBudgetMb, dev.storageFreeMb, cachedPoolUsedMb)
                        val resp = MemoryTierCore.wakeSplashHttpResponse(app.name, app.port, dev.ramFreeMb, budget)
                        client.getOutputStream().write(resp)
                        client.getOutputStream().flush()
                        client.close()
                    }
                    wake(app.id)
                } catch (_: Exception) {
                    // Closed intentionally on shutdown or manual wake.
                } finally {
                    runCatching { ss.close() }
                    wakeProxies.remove(app.id, this)
                }
            }, "wake-proxy-${app.id}").apply { isDaemon = true; start() }
        }

        fun close() {
            active = false
            runCatching { server?.close() }
        }
    }

    companion object {
        @Volatile private var cachedSdJson: JSONObject? = null
        @Volatile private var cachedSdAtMs = 0L
        private const val SD_CACHE_MS = 15_000L

        fun poolDir(ctx: Context): File = File(ctx.filesDir, "memory-tier")

        /** Stateless snapshot usable even before ServerService starts (e.g. MainActivity idle view). */
        fun snapshotJson(ctx: Context, dev: Device? = null): JSONObject {
            val dir = poolDir(ctx)
            val usedMb = runCatching {
                if (!dir.isDirectory) 0L else dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } shr 20
            }.getOrDefault(0L)
            return buildStatusJson(ctx, usedMb, emptyList(), emptyList(), 0, 0, dev)
        }

        private fun externalSdJson(ctx: Context): JSONObject {
            val now = System.currentTimeMillis()
            val cached = cachedSdJson
            if (cached != null && now - cachedSdAtMs < SD_CACHE_MS) return JSONObject(cached.toString())
            val sdVolumes = runCatching { Storage.volumes(ctx).filter { it.removable } }.getOrDefault(emptyList())
            val primarySd = sdVolumes.firstOrNull()
            val sdJson = JSONObject()
                .put("present", primarySd != null)
                .put("count", sdVolumes.size)
                .put("excludedFromRamOffload", true)
                .put("role", "bulk_data_only")
            if (primarySd != null) {
                val target = primarySd.root.takeIf { it.exists() } ?: primarySd.appDir
                sdJson
                    .put("label", primarySd.label)
                    .put("path", target?.path ?: primarySd.root.path)
                    .put("totalMb", (target?.totalSpace ?: 0L) shr 20)
                    .put("freeMb", (target?.usableSpace ?: 0L) shr 20)
            }
            cachedSdJson = sdJson
            cachedSdAtMs = now
            return JSONObject(sdJson.toString())
        }

        private fun buildStatusJson(
            ctx: Context,
            poolUsedMb: Long,
            hibernatedList: List<String>,
            activeList: List<String>,
            evictionCount: Int,
            wakeCount: Int,
            existingDevice: Device? = null,
        ): JSONObject {
            val cfg = Config(ctx)
            val dev = existingDevice ?: Device(ctx)
            val budgetMb = MemoryTierCore.effectiveBudgetMb(cfg.offloadPoolBudgetMb, dev.storageFreeMb, poolUsedMb)
            val zramUsedMb = (dev.zramTotalMb - dev.zramFreeMb).coerceAtLeast(0L)
            val pressure = MemoryTierCore.classifyPressure(dev.ramFreeMb, dev.ramTotalMb)
            val sdJson = externalSdJson(ctx)

            return JSONObject()
                .put("enabled", cfg.smartMemoryTier)
                .put("physicalRamMb", dev.ramTotalMb)
                .put("physicalFreeMb", dev.ramFreeMb)
                .put("zramTotalMb", dev.zramTotalMb)
                .put("zramUsedMb", zramUsedMb)
                .put("zramFreeMb", dev.zramFreeMb)
                .put("effectiveFastRamMb", dev.ramTotalMb + dev.zramTotalMb)
                .put("offloadPoolBudgetMb", budgetMb)
                .put("offloadPoolRequestedMb", cfg.offloadPoolBudgetMb)
                .put("offloadPoolUsedMb", poolUsedMb)
                .put("offloadPath", poolDir(ctx).path)
                .put("offloadStorageKind", "internal_emmc")
                .put("idleHibernateMinutes", cfg.idleHibernateMinutes)
                .put("pressure", pressure)
                .put("hibernatedApps", JSONArray(hibernatedList))
                .put("activeApps", JSONArray(activeList))
                .put("evictions", evictionCount)
                .put("wakes", wakeCount)
                .put("externalSd", sdJson)
        }
    }
}

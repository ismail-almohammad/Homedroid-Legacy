package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTierCoreTest {
    @Test
    fun externalStoragePathsAreStrictlyRejectedForRamOffload() {
        assertTrue(MemoryTierCore.isExternalStoragePath("/storage/85CA-15EE/memory-tier"))
        assertTrue(MemoryTierCore.isExternalStoragePath("/storage/emulated/0/cache"))
        assertTrue(MemoryTierCore.isExternalStoragePath("/mnt/media_rw/ABCD-1234"))
        assertTrue(MemoryTierCore.isExternalStoragePath("/sdcard/swap"))
        assertFalse(MemoryTierCore.isExternalStoragePath("/data/user/0/dev.homedroid/files/memory-tier"))
        assertFalse(MemoryTierCore.isExternalStoragePath("/data/data/dev.homedroid/files/memory-tier"))
    }

    @Test
    fun effectiveBudgetClampsTo4GbAndPreserves1GbInternalHeadroom() {
        // Moto C with 10.5 GB free on /data -> gets full 4096 MB budget
        assertEquals(4096L, MemoryTierCore.effectiveBudgetMb(4096L, internalFreeMb = 10523L, currentPoolUsedMb = 0L))
        // Tight /data with 2500 MB free -> leaves 1024 MB reserve, grants 1476 MB
        assertEquals(1476L, MemoryTierCore.effectiveBudgetMb(4096L, internalFreeMb = 2500L, currentPoolUsedMb = 0L))
        // Very tight /data -> 0 MB
        assertEquals(0L, MemoryTierCore.effectiveBudgetMb(4096L, internalFreeMb = 800L, currentPoolUsedMb = 0L))
    }

    @Test
    fun parsesMotoCProcMeminfoZramSwap() {
        val sample = """
            MemTotal:         929392 kB
            MemFree:           21468 kB
            MemAvailable:     579128 kB
            SwapTotal:        464692 kB
            SwapFree:         464692 kB
        """.trimIndent()
        val (totalMb, freeMb) = MemoryTierCore.parseProcMeminfoSwap(sample)
        assertEquals(453L, totalMb)
        assertEquals(453L, freeMb)
    }

    @Test
    fun selectsLruCandidatesByIdleAndPressure() {
        val now = 1_000_000L
        val apps = listOf("mosquitto", "syncthing", "homeassistant")
        val last = mapOf(
            "mosquitto" to (now - 900_000L),      // idle 15 min
            "syncthing" to (now - 300_000L),      // idle 5 min
            "homeassistant" to (now - 10_000L),   // hot 10s ago
        )
        // Normal pressure (10 min idle threshold): only mosquitto hibernates
        assertEquals(
            listOf("mosquitto"),
            MemoryTierCore.selectLruEvictionCandidates(apps, last, now, 600_000L, "normal"),
        )
        // Critical pressure protecting homeassistant: evicts mosquitto then syncthing, keeps homeassistant
        assertEquals(
            listOf("mosquitto", "syncthing"),
            MemoryTierCore.selectLruEvictionCandidates(apps, last, now, 600_000L, "critical", protectedAppId = "homeassistant"),
        )
    }

    @Test
    fun spillEnvTargetsInternalMountAndSetsAllocatorCaps() {
        val env = MemoryTierCore.spillEnv("homeassistant", heavy = true, lowRam = true)
        assertEquals("/mnt/homedroid-tier/tmp/homeassistant", env["TMPDIR"])
        assertEquals("/mnt/homedroid-tier/sqlite/homeassistant", env["SQLITE_TMPDIR"])
        assertEquals("/mnt/homedroid-tier/cache/homeassistant", env["XDG_CACHE_HOME"])
        assertEquals("2", env["MALLOC_ARENA_MAX"])
        assertEquals("20", env["GOGC"])
        assertEquals("--max-old-space-size=256", env["NODE_OPTIONS"])
    }

    @Test
    fun wakeSplashHttpResponseIncludesAutoRefreshAndAppName() {
        val resp = String(MemoryTierCore.wakeSplashHttpResponse("Home Assistant", 8123, 560, 4096), Charsets.UTF_8)
        assertTrue(resp.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue("meta http-equiv=\"refresh\" content=\"2\"" in resp)
        assertTrue("Home Assistant" in resp)
        assertTrue("4.0 GB internal flash pool" in resp)
    }
}

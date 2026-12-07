package dev.homedroid

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin compatibility utilities for Android 7.0 (API 24+) with zero Android imports,
 * so every helper is directly testable on the JVM.
 */
object Base64Compat {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE = IntArray(128) { -1 }.apply {
        for (i in ALPHABET.indices) this[ALPHABET[i].code] = i
    }

    fun encodeToString(input: ByteArray, padding: Boolean = true): String {
        if (input.isEmpty()) return ""
        val out = StringBuilder(((input.size + 2) / 3) * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i++].toInt() and 0xFF
            val has1 = i < input.size
            val b1 = if (has1) input[i++].toInt() and 0xFF else 0
            val has2 = i < input.size
            val b2 = if (has2) input[i++].toInt() and 0xFF else 0
            out.append(ALPHABET[b0 shr 2])
            out.append(ALPHABET[((b0 and 0x03) shl 4) or (b1 shr 4)])
            if (has1) out.append(ALPHABET[((b1 and 0x0F) shl 2) or (b2 shr 6)])
            else if (padding) out.append('=')
            if (has2) out.append(ALPHABET[b2 and 0x3F])
            else if (padding) out.append('=')
        }
        return out.toString()
    }

    /** Strict RFC 4648 Base64 decoder (matching java.util.Base64.getDecoder()). */
    fun decode(input: String): ByteArray = decodeInternal(input, mime = false)

    /** Lenient MIME Base64 decoder (matching java.util.Base64.getMimeDecoder()). */
    fun decodeMime(input: String): ByteArray = decodeInternal(input, mime = true)

    private fun decodeInternal(input: String, mime: Boolean): ByteArray {
        val out = ByteArrayOutputStream((input.length * 3) / 4)
        var buf = 0
        var bits = 0
        var seenPad = false
        for (ch in input) {
            if (ch == '=') {
                seenPad = true
                continue
            }
            val code = ch.code
            val v = if (code in 0..127) DECODE[code] else -1
            if (v < 0) {
                if (mime) continue
                throw IllegalArgumentException("Illegal base64 character: $ch")
            }
            if (seenPad) {
                if (mime) break
                throw IllegalArgumentException("Unexpected character after padding")
            }
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf shr bits) and 0xFF)
            }
        }
        if (!mime && bits == 6) throw IllegalArgumentException("Truncated base64 input")
        return out.toByteArray()
    }
}

/**
 * RFC 2898 PBKDF2-HMAC-SHA256 built directly on JCA HmacSHA256 (available since API 1).
 * Android 7.0 (API 24) lacks SecretKeyFactory "PBKDF2WithHmacSHA256" (added in API 26).
 */
object Pbkdf2Compat {
    fun hmacSha256(password: CharArray, salt: ByteArray, iterations: Int, keyBits: Int): ByteArray {
        require(iterations > 0) { "iterations must be positive" }
        require(keyBits > 0 && keyBits % 8 == 0) { "keyBits must be a positive multiple of 8" }
        val dkLen = keyBits / 8
        val pwBytes = String(password).toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(pwBytes, "HmacSHA256")) }
        val hLen = mac.macLength
        val blocks = (dkLen + hLen - 1) / hLen
        val out = ByteArray(blocks * hLen)
        val blockIdx = ByteArray(4)
        for (i in 1..blocks) {
            blockIdx[0] = (i ushr 24).toByte()
            blockIdx[1] = (i ushr 16).toByte()
            blockIdx[2] = (i ushr 8).toByte()
            blockIdx[3] = i.toByte()
            mac.reset()
            mac.update(salt)
            var u = mac.doFinal(blockIdx)
            val t = u.copyOf()
            for (c in 1 until iterations) {
                mac.reset()
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            System.arraycopy(t, 0, out, (i - 1) * hLen, hLen)
        }
        return if (out.size == dkLen) out else out.copyOf(dkLen)
    }
}

/**
 * API-24-compatible wrappers for Java 8 Process methods (waitFor(timeout), isAlive, destroyForcibly)
 * which were added to Android's ART only in API 26.
 */
object ProcessCompat {
    fun isAlive(process: Process): Boolean = try {
        process.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    fun waitFor(process: Process, timeout: Long, unit: TimeUnit): Boolean {
        val deadline = System.nanoTime() + unit.toNanos(timeout.coerceAtLeast(0))
        while (true) {
            if (!isAlive(process)) return true
            val remMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remMs <= 0) return !isAlive(process)
            Thread.sleep(minOf(remMs, 50L))
        }
    }

    fun destroyForcibly(process: Process) {
        process.destroy()
    }
}

/**
 * Pure resource-budget decisions for legacy low-RAM (<= 1.5 GB) and 32-bit ARMv7 devices.
 */
object LegacyProfileCore {
    const val LOW_RAM_THRESHOLD_MB = 1536L

    /** Heavy or 64-bit-only catalog modules that exceed a 1 GB RAM / 32-bit ARMv7 phone's budget. */
    val HEAVY_APPS: Set<String> = setOf(
        "jellyfin", "immich", "homeassistant", "prowlarr", "radarr",
        "sonarr", "seerr", "stalwart", "minecraft", "filex",
    )

    /** 32-bit ARMv7 heavier modules unlocked when Smart Memory Tiering (LRU hibernation + 4 GB internal spill pool) is active. */
    val EXCLUSIVE_HEAVY_32BIT_APPS: Set<String> = setOf(
        "jellyfin", "homeassistant", "prowlarr", "radarr", "stalwart",
    )

    fun isLowRam(totalRamMb: Long): Boolean = totalRamMb in 1..LOW_RAM_THRESHOLD_MB

    fun is32BitArm(abiDirName: String): Boolean = abiDirName == "arm" || abiDirName == "armeabi-v7a"

    fun isExclusiveHeavy32Bit(appId: String): Boolean = appId in EXCLUSIVE_HEAVY_32BIT_APPS

    /**
     * Explains why [appId] cannot be installed on this phone, or null when allowed.
     * When [smartTier] is true, 32-bit ARMv7 heavier apps are unlocked in Exclusive Hot Mode
     * (idle apps hibernate cleanly onto internal flash), while 64-bit-only apps stay blocked.
     */
    fun blockedReason(
        appId: String,
        appArches: List<String>,
        ociArch: String,
        lowRam: Boolean,
        smartTier: Boolean = false,
    ): String? {
        if (appArches.isNotEmpty() && ociArch !in appArches) {
            return "Not available for this phone's CPU ($ociArch)"
        }
        if (lowRam && appId in HEAVY_APPS) {
            if (smartTier && appId in EXCLUSIVE_HEAVY_32BIT_APPS) return null
            return "Disabled on 1 GB RAM legacy devices to prevent out-of-memory crashes"
        }
        return null
    }

    /**
     * Go runtime GC and soft memory limits for bundled native daemons on low-RAM phones.
     * Keeps resident memory bounded without terminating active transfers.
     */
    fun goMemoryEnv(service: String, lowRam: Boolean): Map<String, String> {
        if (!lowRam) return emptyMap()
        val limit = when (service) {
            "sshd" -> "16MiB"
            "caddy" -> "28MiB"
            "cloudflared" -> "28MiB"
            "tailscaled" -> "28MiB"
            else -> return emptyMap()
        }
        return mapOf("GOGC" to "25", "GOMEMLIMIT" to limit)
    }

    fun httpMaxThreads(defaultThreads: Int, lowRam: Boolean): Int =
        if (lowRam) minOf(defaultThreads, 10) else defaultThreads

    fun logRingCapacity(lowRam: Boolean): Int = if (lowRam) 80 else 200
}

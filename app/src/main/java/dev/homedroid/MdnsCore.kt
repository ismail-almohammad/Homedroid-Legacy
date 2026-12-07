package dev.homedroid

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Pure-Kotlin RFC 6762 mDNS wire-format encoder/decoder for advertising a stable `.local`
 * hostname (default `smarthome.local`) pointing to the phone's current Wi-Fi IPv4 address.
 * Zero Android dependencies so every case is JVM unit-tested.
 */
object MdnsCore {
    const val DEFAULT_HOSTNAME = "smarthome"
    const val MDNS_GROUP = "224.0.0.251"
    const val MDNS_PORT = 5353
    const val DEFAULT_TTL_SECONDS = 120

    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    const val TYPE_ANY = 255
    const val CLASS_IN = 1
    private const val CLASS_CACHE_FLUSH = 0x8000
    private const val QCLASS_UNICAST = 0x8000

    data class QueryMatch(val txId: Int, val unicast: Boolean, val qtype: Int)

    /**
     * Normalizes a single DNS host label (strips `.local`, lowercases, keeps RFC 1123 `[a-z0-9-]`).
     * Returns empty string when disabled/invalid.
     */
    fun normalizeHostname(raw: String): String {
        val trimmed = raw.trim().lowercase(Locale.US).trimEnd('.')
        val base = if (trimmed.endsWith(".local")) trimmed.removeSuffix(".local") else trimmed
        val cleaned = buildString(base.length) {
            var prevDash = false
            for (ch in base) {
                when {
                    ch in 'a'..'z' || ch in '0'..'9' -> { append(ch); prevDash = false }
                    ch == '-' || ch == '_' || ch == ' ' -> if (!prevDash) { append('-'); prevDash = true }
                }
            }
        }.trim('-')
        return if (cleaned.length > 63) cleaned.substring(0, 63).trimEnd('-') else cleaned
    }

    /** Full `.local` domain name, or null when mDNS advertising is disabled. */
    fun fqdn(hostname: String): String? {
        val norm = normalizeHostname(hostname)
        return if (norm.isEmpty()) null else "$norm.local"
    }

    /**
     * Checks whether [packet] (`0 until length`) is a standard mDNS query asking for [fqdn]
     * (A or ANY record, IN or ANY class). Supports RFC 1035 compressed labels safely.
     */
    fun matchQuery(packet: ByteArray, length: Int, fqdn: String): QueryMatch? {
        if (length < 12 || length > packet.size) return null
        val flags = u16(packet, 2)
        // QR (bit 15) must be 0 (query); OPCODE (bits 14..11) must be 0 (standard query).
        if ((flags and 0xF800) != 0) return null
        val qdCount = u16(packet, 4)
        if (qdCount == 0) return null
        val txId = u16(packet, 0)
        var offset = 12
        for (i in 0 until qdCount) {
            val decoded = decodeName(packet, length, offset) ?: return null
            val name = decoded.first
            offset = decoded.second
            if (offset + 4 > length) return null
            val qtype = u16(packet, offset)
            val qclassRaw = u16(packet, offset + 2)
            offset += 4
            val qclass = qclassRaw and 0x7FFF
            val unicast = (qclassRaw and QCLASS_UNICAST) != 0
            if (name.equals(fqdn, ignoreCase = true) &&
                (qtype == TYPE_A || qtype == TYPE_AAAA || qtype == TYPE_ANY) &&
                (qclass == CLASS_IN || qclass == TYPE_ANY)
            ) {
                return QueryMatch(txId = txId, unicast = unicast, qtype = qtype)
            }
        }
        return null
    }

    /**
     * Builds an authoritative RFC 6762 mDNS IPv4 (`A`) response packet for [fqdn].
     */
    fun buildAResponse(
        fqdn: String,
        ipv4: ByteArray,
        ttlSeconds: Int = DEFAULT_TTL_SECONDS,
        txId: Int = 0,
        cacheFlush: Boolean = true,
    ): ByteArray {
        require(ipv4.size == 4) { "ipv4 must be 4 bytes" }
        val out = ByteArrayOutputStream(96)
        // DNS Header (12 bytes): ID, Flags=0x8400 (QR=1, AA=1), QD=0, AN=1, NS=0, AR=0
        writeU16(out, txId and 0xFFFF)
        writeU16(out, 0x8400)
        writeU16(out, 0)
        writeU16(out, 1)
        writeU16(out, 0)
        writeU16(out, 0)
        // Answer RR: NAME, TYPE=A, CLASS=IN (+ optional cache-flush), TTL, RDLENGTH=4, RDATA=ipv4
        writeName(out, fqdn)
        writeU16(out, TYPE_A)
        writeU16(out, if (cacheFlush) CLASS_IN or CLASS_CACHE_FLUSH else CLASS_IN)
        writeU32(out, ttlSeconds.coerceAtLeast(0))
        writeU16(out, 4)
        out.write(ipv4)
        return out.toByteArray()
    }

    /** RFC 6762 §10.1 goodbye packet (TTL=0) to clear caches cleanly on shutdown. */
    fun buildGoodbye(fqdn: String, ipv4: ByteArray): ByteArray =
        buildAResponse(fqdn, ipv4, ttlSeconds = 0, txId = 0, cacheFlush = true)

    /**
     * Authoritative NODATA response for IPv6 (AAAA) queries so dual-stack Windows/macOS/Android
     * clients do not wait 5 seconds for an IPv6 timeout before connecting over IPv4.
     */
    fun buildNoDataResponse(txId: Int = 0): ByteArray {
        val out = ByteArrayOutputStream(12)
        writeU16(out, txId and 0xFFFF)
        writeU16(out, 0x8400) // QR=1, AA=1, RCODE=NOERROR
        writeU16(out, 0)
        writeU16(out, 0)
        writeU16(out, 0)
        writeU16(out, 0)
        return out.toByteArray()
    }

    private fun decodeName(buf: ByteArray, length: Int, start: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var pos = start
        var endPos = -1
        var jumps = 0
        while (pos < length) {
            val len = buf[pos].toInt() and 0xFF
            if (len == 0) {
                if (endPos < 0) endPos = pos + 1
                return sb.toString() to endPos
            }
            if ((len and 0xC0) == 0xC0) {
                if (pos + 1 >= length) return null
                val ptr = ((len and 0x3F) shl 8) or (buf[pos + 1].toInt() and 0xFF)
                if (ptr >= length) return null
                if (endPos < 0) endPos = pos + 2
                pos = ptr
                if (++jumps > 16) return null
                continue
            }
            if ((len and 0xC0) != 0) return null
            pos++
            if (pos + len > length) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (k in 0 until len) sb.append((buf[pos + k].toInt() and 0xFF).toChar())
            pos += len
        }
        return null
    }

    private fun writeName(out: ByteArrayOutputStream, fqdn: String) {
        for (label in fqdn.trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            require(bytes.size in 1..63) { "invalid DNS label: $label" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
    }

    private fun u16(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }
}

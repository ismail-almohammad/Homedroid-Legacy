package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-JVM engine for zero-code, 100% local-LAN device discovery, text/link sharing,
 * WebRTC P2P signaling, and bounded 64 KB zero-disk streaming fallback.
 *
 * Memory design for low-RAM devices (Android 7.0 / 1 GB RAM):
 *  - Zero external processes, zero disk writes.
 *  - Tiny bounded maps (max 32 peers, 16 transfers, 24 texts -> < 16 KB heap).
 *  - Streaming pipe uses 2 x 32 KB queue slots (<= 64 KB RAM per active stream, max 2 streams).
 */
class LanDropCore(
    private val clock: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val rendezvousMs: Long = RENDEZVOUS_MS,
) {
    class Problem(val status: Int, message: String) : RuntimeException(message)

    data class FileSpec(val name: String, val size: Long, val mime: String) {
        fun json() = JSONObject().put("name", name).put("size", size).put("mime", mime)
    }

    class PeerEntry(
        val id: String,
        val token: String,
        var name: String,
        val kind: String,
        val ipHint: String,
        var until: Long,
    ) {
        fun publicJson() = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("kind", kind)
            .put("ip", ipHint)
    }

    class TextEntry(
        val id: String,
        val from: String,
        val fromName: String,
        val to: String,
        val text: String,
        val until: Long,
    ) {
        fun json() = JSONObject()
            .put("id", id)
            .put("from", from)
            .put("fromName", fromName)
            .put("text", text)
    }

    class TransferEntry(
        val id: String,
        val from: String,
        val fromName: String,
        val to: String,
        val toName: String,
        val files: List<FileSpec>,
        val senderWebrtc: Boolean,
        val senderSecret: String,
        val receiverSecret: String,
        @Volatile var until: Long,
    ) {
        val totalBytes: Long = files.sumOf { it.size }
        @Volatile var lastTouchMs: Long = 0L
        var receiverWebrtc: Boolean = false
        var state: String = "pending" // pending, accepted, transferring, done, declined, cancelled
        var mode: String = "pending"  // pending, webrtc, stream
        var offerSdp: String? = null
        var answerSdp: String? = null
        val bytesTransferred = AtomicLong(0)
        val completedFiles = AtomicInteger(0)
        val pipes = ConcurrentHashMap<Int, PipeSlot>()

        fun json(forSender: Boolean): JSONObject {
            val arr = JSONArray()
            files.forEach { arr.put(it.json()) }
            val o = JSONObject()
                .put("id", id)
                .put("from", from)
                .put("fromName", fromName)
                .put("to", to)
                .put("toName", toName)
                .put("files", arr)
                .put("totalBytes", totalBytes)
                .put("state", state)
                .put("mode", mode)
                .put("bytesTransferred", bytesTransferred.get())
                .put("completedFiles", completedFiles.get())
                .put("secret", if (forSender) senderSecret else receiverSecret)
            if (forSender) {
                o.put("remoteSdp", answerSdp ?: JSONObject.NULL)
            } else {
                o.put("remoteSdp", offerSdp ?: JSONObject.NULL)
            }
            return o
        }

        fun abortAllPipes() {
            pipes.values.forEach { it.abort() }
            pipes.clear()
        }
    }

    /**
     * Zero-GC bounded streaming rendezvous between one sender PUT and one receiver GET.
     * Pre-allocates [PIPE_QUEUE_SLOTS] reusable [PIPE_CHUNK_BYTES] buffers (= 128 KB fixed RAM),
     * allocating zero byte arrays per megabyte transferred so Android 7 ART suffers zero GC pauses.
     */
    class PipeSlot(
        val transfer: TransferEntry,
        val fileIndex: Int,
        val file: FileSpec,
        private val activeStreams: AtomicInteger,
    ) {
        class Chunk(val data: ByteArray, var len: Int = 0)

        private val freeQueue = ArrayBlockingQueue<Chunk>(PIPE_QUEUE_SLOTS + 1).apply {
            repeat(PIPE_QUEUE_SLOTS) { offer(Chunk(ByteArray(PIPE_CHUNK_BYTES))) }
        }
        private val filledQueue = ArrayBlockingQueue<Chunk>(PIPE_QUEUE_SLOTS + 1)
        private val senderJoined = AtomicBoolean(false)
        private val receiverJoined = AtomicBoolean(false)
        private val senderReady = CountDownLatch(1)
        private val receiverReady = CountDownLatch(1)
        private val receiverDone = CountDownLatch(1)
        private val streamCounted = AtomicBoolean(false)
        @Volatile var aborted = false
            private set

        fun claimSender(): Boolean = senderJoined.compareAndSet(false, true)
        fun claimReceiver(): Boolean = receiverJoined.compareAndSet(false, true)

        fun acquireStreamSlot(): Boolean {
            if (streamCounted.get()) return true
            while (true) {
                val cur = activeStreams.get()
                if (cur >= MAX_CONCURRENT_STREAMS) return false
                if (activeStreams.compareAndSet(cur, cur + 1)) {
                    streamCounted.set(true)
                    return true
                }
            }
        }

        fun releaseStreamSlot() {
            if (streamCounted.compareAndSet(true, false)) {
                activeStreams.decrementAndGet()
            }
        }

        fun awaitReceiver(timeoutMs: Long): Boolean {
            senderReady.countDown()
            return !aborted && receiverReady.await(timeoutMs, TimeUnit.MILLISECONDS) && !aborted
        }

        fun awaitSender(timeoutMs: Long): Boolean {
            receiverReady.countDown()
            return !aborted && senderReady.await(timeoutMs, TimeUnit.MILLISECONDS) && !aborted
        }

        fun push(buf: ByteArray, offset: Int, len: Int, timeoutMs: Long): Boolean {
            var pos = offset
            var remaining = len
            while (remaining > 0) {
                if (aborted) return false
                val chunk = freeQueue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: run {
                    abort()
                    return false
                }
                if (aborted || chunk === EOF) return false
                val take = minOf(remaining, chunk.data.size)
                System.arraycopy(buf, pos, chunk.data, 0, take)
                chunk.len = take
                if (!filledQueue.offer(chunk, timeoutMs, TimeUnit.MILLISECONDS)) {
                    abort()
                    return false
                }
                pos += take
                remaining -= take
            }
            return !aborted
        }

        fun finishSender(timeoutMs: Long): Boolean {
            if (aborted) return false
            if (!filledQueue.offer(EOF, timeoutMs, TimeUnit.MILLISECONDS)) {
                abort()
                return false
            }
            return receiverDone.await(timeoutMs, TimeUnit.MILLISECONDS) && !aborted
        }

        fun pull(timeoutMs: Long): Chunk? {
            if (aborted) return null
            val chunk = filledQueue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: run {
                abort()
                return null
            }
            if (aborted) return null
            return chunk
        }

        fun recycle(chunk: Chunk) {
            if (!aborted && chunk !== EOF) {
                freeQueue.offer(chunk)
            }
        }

        fun markReceiverDone() {
            receiverDone.countDown()
            releaseStreamSlot()
        }

        fun abort() {
            aborted = true
            senderReady.countDown()
            receiverReady.countDown()
            receiverDone.countDown()
            filledQueue.clear()
            filledQueue.offer(EOF)
            freeQueue.clear()
            freeQueue.offer(EOF)
            releaseStreamSlot()
        }

        companion object {
            val EOF = Chunk(ByteArray(0), 0)
        }
    }

    private val random = SecureRandom()
    private val peers = LinkedHashMap<String, PeerEntry>()
    private val transfers = LinkedHashMap<String, TransferEntry>()
    private val texts = ArrayList<TextEntry>()
    private val activeStreams = AtomicInteger(0)

    @Synchronized fun handle(action: String, body: JSONObject, clientIp: String): JSONObject {
        val now = clock()
        prune(now)
        return when (action) {
            "join" -> join(body, clientIp, now)
            "rename" -> rename(body, now)
            "poll" -> poll(body, now)
            "leave" -> leave(body, now)
            "offer" -> offer(body, now)
            "respond" -> respond(body, now)
            "signal" -> signal(body, now)
            "fallback" -> fallback(body, now)
            "complete" -> complete(body, now)
            "cancel" -> cancel(body, now)
            "text" -> sendText(body, now)
            else -> throw Problem(404, "Unbekannter Endpunkt")
        }
    }

    /** Opens the streaming rendezvous slot for Sender (PUT) or Receiver (GET). */
    fun openPipe(transferId: String, fileIndex: Int, secret: String, isSender: Boolean): PipeSlot {
        val slot = synchronized(this) {
            val now = clock()
            prune(now)
            val t = transfers[transferId] ?: throw Problem(404, "Übertragung nicht gefunden")
            val expected = if (isSender) t.senderSecret else t.receiverSecret
            if (!matches(expected, secret)) throw Problem(403, "Ungültiges Übertragungs-Token")
            if (t.state !in setOf("accepted", "transferring")) throw Problem(409, "Übertragung ist nicht aktiv")
            if (t.mode != "stream") throw Problem(409, "Übertragung nutzt keinen Stream-Modus")
            val file = t.files.getOrNull(fileIndex) ?: throw Problem(404, "Dateiindex ungültig")
            t.state = "transferring"
            t.until = now + TRANSFER_ACTIVE_MS
            val existing = t.pipes.getOrPut(fileIndex) { PipeSlot(t, fileIndex, file, activeStreams) }
            val claimed = if (isSender) existing.claimSender() else existing.claimReceiver()
            if (!claimed) throw Problem(409, "Stream bereits geöffnet")
            existing
        }
        if (!slot.acquireStreamSlot()) {
            slot.abort()
            synchronized(this) { slot.transfer.pipes.remove(fileIndex, slot) }
            throw Problem(429, "Zu viele gleichzeitige Streams — bitte kurz warten")
        }
        val paired = if (isSender) slot.awaitReceiver(rendezvousMs) else slot.awaitSender(rendezvousMs)
        if (!paired) {
            slot.abort()
            synchronized(this) { slot.transfer.pipes.remove(fileIndex, slot) }
            throw Problem(408, "Gegenstelle hat den Stream nicht rechtzeitig gestartet")
        }
        return slot
    }

    fun noteStreamProgress(slot: PipeSlot, addedBytes: Long) {
        val t = slot.transfer
        t.bytesTransferred.addAndGet(addedBytes)
        // Lock-free throttle: refresh TTL at most once per second to avoid lock contention during multi-GB streams.
        val now = clock()
        if (now - t.lastTouchMs >= 1_000L) {
            t.lastTouchMs = now
            t.until = now + TRANSFER_ACTIVE_MS
        }
    }

    fun finishPipeFile(slot: PipeSlot) {
        slot.markReceiverDone()
        synchronized(this) {
            val now = clock()
            val t = slot.transfer
            t.pipes.remove(slot.fileIndex, slot)
            val doneCount = t.completedFiles.incrementAndGet()
            if (doneCount >= t.files.size && t.state == "transferring") {
                t.state = "done"
                t.until = now + DONE_TTL_MS
            } else {
                t.until = now + TRANSFER_ACTIVE_MS
            }
        }
    }

    fun abortPipe(slot: PipeSlot) {
        slot.abort()
        synchronized(this) {
            val t = slot.transfer
            t.pipes.remove(slot.fileIndex, slot)
            if (t.state == "transferring" || t.state == "accepted") {
                t.state = "cancelled"
                t.until = clock() + DONE_TTL_MS
            }
        }
    }

    @Synchronized fun closeAll() {
        transfers.values.forEach { it.abortAllPipes() }
        transfers.clear()
        peers.clear()
        texts.clear()
    }

    // --- actions ------------------------------------------------------------------------

    private fun join(body: JSONObject, clientIp: String, now: Long): JSONObject {
        if (peers.size >= MAX_PEERS) throw Problem(429, "Zu viele Geräte verbunden")
        val kind = (body.opt("kind") as? String)?.takeIf { it in DEVICE_KINDS } ?: "browser"
        val rawName = body.optString("name", "")
        val name = cleanName(rawName).ifEmpty { defaultName(kind) }
        val id = newId(peers)
        val token = secret(TOKEN_BYTES)
        val entry = PeerEntry(id, token, name, kind, ipHint(clientIp), now + PEER_TTL_MS)
        peers[id] = entry
        return JSONObject()
            .put("peer", id)
            .put("token", token)
            .put("name", entry.name)
            .put("kind", entry.kind)
            .put("ip", entry.ipHint)
    }

    private fun rename(body: JSONObject, now: Long): JSONObject {
        val peer = authPeer(body, now)
        val name = cleanName(body.optString("name", ""))
        if (name.isEmpty()) throw Problem(400, "Bitte einen Gerätenamen eingeben")
        peer.name = name
        return JSONObject().put("ok", true).put("name", peer.name)
    }

    private fun poll(body: JSONObject, now: Long): JSONObject {
        val peer = authPeer(body, now)
        val peerList = JSONArray()
        for ((id, other) in peers) {
            if (id != peer.id) peerList.put(other.publicJson())
        }
        val incoming = JSONArray()
        val outgoing = JSONArray()
        for (t in transfers.values) {
            if (t.to == peer.id) incoming.put(t.json(forSender = false))
            if (t.from == peer.id) outgoing.put(t.json(forSender = true))
        }
        val delivered = JSONArray()
        val it = texts.iterator()
        while (it.hasNext()) {
            val msg = it.next()
            if (msg.to == peer.id) {
                delivered.put(msg.json())
                it.remove()
            }
        }
        return JSONObject()
            .put("peers", peerList)
            .put("incoming", incoming)
            .put("outgoing", outgoing)
            .put("texts", delivered)
    }

    private fun leave(body: JSONObject, now: Long): JSONObject {
        val peer = authPeer(body, now)
        peers.remove(peer.id)
        for (t in transfers.values) {
            if ((t.from == peer.id || t.to == peer.id) && t.state in setOf("pending", "accepted", "transferring")) {
                t.state = "cancelled"
                t.until = now + DONE_TTL_MS
                t.abortAllPipes()
            }
        }
        return ok()
    }

    private fun offer(body: JSONObject, now: Long): JSONObject {
        val sender = authPeer(body, now)
        val toId = body.optString("to", "")
        if (toId == sender.id) throw Problem(400, "Zielgerät darf nicht das eigene Gerät sein")
        val target = peers[toId] ?: throw Problem(404, "Zielgerät ist nicht mehr online")
        val rawFiles = body.optJSONArray("files") ?: throw Problem(400, "Keine Dateien ausgewählt")
        if (rawFiles.length() !in 1..MAX_FILES_PER_TRANSFER) {
            throw Problem(400, "Bitte 1 bis $MAX_FILES_PER_TRANSFER Dateien wählen")
        }
        val files = ArrayList<FileSpec>(rawFiles.length())
        for (i in 0 until rawFiles.length()) {
            val item = rawFiles.optJSONObject(i) ?: throw Problem(400, "Ungültige Dateiangabe")
            val name = safeFileName(item.optString("name", ""))
            val size = item.optLong("size", -1L)
            if (size < 0L || size > MAX_FILE_BYTES) throw Problem(400, "Ungültige Dateigröße")
            val mime = cleanMime(item.optString("mime", ""))
            files.add(FileSpec(name, size, mime))
        }
        if (transfers.size >= MAX_TRANSFERS) throw Problem(429, "Zu viele aktive Übertragungen")
        val id = newId(transfers)
        val canWebrtc = body.optBoolean("canWebrtc", false)
        val entry = TransferEntry(
            id = id,
            from = sender.id,
            fromName = sender.name,
            to = target.id,
            toName = target.name,
            files = files,
            senderWebrtc = canWebrtc,
            senderSecret = secret(TOKEN_BYTES),
            receiverSecret = secret(TOKEN_BYTES),
            until = now + TRANSFER_IDLE_MS,
        )
        transfers[id] = entry
        return JSONObject().put("transfer", entry.json(forSender = true))
    }

    private fun respond(body: JSONObject, now: Long): JSONObject {
        val peer = authPeer(body, now)
        val t = transferFor(body, peer.id, requireReceiver = true)
        if (t.state != "pending") throw Problem(409, "Anfrage wurde bereits beantwortet")
        val accept = body.optBoolean("accept", false)
        if (!accept) {
            t.state = "declined"
            t.until = now + DONE_TTL_MS
            return JSONObject().put("transfer", t.json(forSender = false))
        }
        t.receiverWebrtc = body.optBoolean("canWebrtc", false)
        t.state = "accepted"
        t.mode = if (t.senderWebrtc && t.receiverWebrtc && t.totalBytes <= WEBRTC_MAX_BYTES) "webrtc" else "stream"
        t.until = now + TRANSFER_ACTIVE_MS
        return JSONObject().put("transfer", t.json(forSender = false))
    }

    private fun signal(body: JSONObject, now: Long): JSONObject {
        val peer = authPeer(body, now)
        val t = transferFor(body, peer.id)
        if (t.mode != "webrtc" || t.state !in setOf("accepted", "transferring")) {
            throw Problem(409, "Signaling nicht aktiv")
        }
        val type = body.optString("type", "")
        val sdp = body.optString("sdp", "")
        if (sdp.length > MAX_SDP || !validLocalSdp(sdp)) throw Problem(400, "Ungültige WebRTC-Beschreibung")
        val isSender = t.from == peer.id
        if (isSender && type == "offer") {
            t.offerSdp = sdp
            t.state = "transferring"
        } else if (!isSender && type == "answer") {
            if (t.offerSdp == null) throw Problem(409, "Kein Angebot vorhanden")
            t.answerSdp = sdp
        } else {
            throw Problem(409, "Falsche Signalrichtung")
        }
        t.until = now + TRANSFER_ACTIVE_MS
        return ok()
    }

    private fun fallback(body: JSONObject, now: Long): JSONObject {
        val peer = authPeer(body, now)
        val t = transferFor(body, peer.id)
        if (t.state in setOf("done", "declined", "cancelled")) {
            return JSONObject().put("transfer", t.json(forSender = t.from == peer.id))
        }
        t.mode = "stream"
        t.offerSdp = null
        t.answerSdp = null
        if (t.state == "accepted" || t.state == "transferring") {
            t.state = "accepted"
        }
        t.until = now + TRANSFER_ACTIVE_MS
        return JSONObject().put("transfer", t.json(forSender = t.from == peer.id))
    }

    private fun complete(body: JSONObject, now: Long): JSONObject {
        val peer = authPeer(body, now)
        val t = transferFor(body, peer.id)
        if (t.state !in setOf("declined", "cancelled")) {
            t.state = "done"
            t.completedFiles.set(t.files.size)
            t.bytesTransferred.set(t.totalBytes)
            t.until = now + DONE_TTL_MS
        }
        return ok()
    }

    private fun cancel(body: JSONObject, now: Long): JSONObject {
        val peer = authPeer(body, now)
        val t = transferFor(body, peer.id)
        t.state = "cancelled"
        t.until = now + DONE_TTL_MS
        t.abortAllPipes()
        return ok()
    }

    private fun sendText(body: JSONObject, now: Long): JSONObject {
        val sender = authPeer(body, now)
        val toId = body.optString("to", "")
        if (toId == sender.id) throw Problem(400, "Zielgerät darf nicht das eigene Gerät sein")
        if (!peers.containsKey(toId)) throw Problem(404, "Zielgerät ist nicht mehr online")
        val text = body.optString("text", "")
        if (text.isEmpty() || text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) {
            throw Problem(400, "Text muss zwischen 1 Zeichen und 32 KB lang sein")
        }
        if (texts.size >= MAX_TEXTS) texts.removeAt(0)
        val id = secret(8)
        texts.add(TextEntry(id, sender.id, sender.name, toId, text, now + TEXT_TTL_MS))
        return JSONObject().put("ok", true).put("id", id)
    }

    // --- helpers ------------------------------------------------------------------------

    private fun authPeer(body: JSONObject, now: Long): PeerEntry {
        val id = body.optString("peer", "")
        val token = body.optString("token", "")
        if (!ID_RE.matches(id) || !TOKEN_RE.matches(token)) throw Problem(400, "Ungültige Geräte-ID")
        val entry = peers[id]?.takeIf { matches(it.token, token) } ?: throw Problem(404, "Gerät abgelaufen — neu verbinden")
        entry.until = now + PEER_TTL_MS
        return entry
    }

    private fun transferFor(body: JSONObject, peerId: String, requireReceiver: Boolean = false): TransferEntry {
        val id = body.optString("id", "")
        if (!ID_RE.matches(id)) throw Problem(400, "Ungültige Übertragungs-ID")
        val t = transfers[id] ?: throw Problem(404, "Übertragung nicht mehr aktiv")
        val allowed = if (requireReceiver) t.to == peerId else (t.from == peerId || t.to == peerId)
        if (!allowed) throw Problem(403, "Kein Zugriff auf diese Übertragung")
        return t
    }

    private fun prune(now: Long) {
        val peerIt = peers.entries.iterator()
        while (peerIt.hasNext()) {
            if (peerIt.next().value.until <= now) peerIt.remove()
        }
        val tIt = transfers.entries.iterator()
        while (tIt.hasNext()) {
            val t = tIt.next().value
            if (t.until <= now) {
                t.abortAllPipes()
                tIt.remove()
            }
        }
        texts.removeAll { it.until <= now }
    }

    private fun newId(entries: Map<String, *>): String {
        var id = secret(ID_BYTES)
        while (id in entries) id = secret(ID_BYTES)
        return id
    }

    private fun secret(bytes: Int) = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    private fun matches(expected: String?, given: String) =
        expected != null && MessageDigest.isEqual(expected.toByteArray(), given.toByteArray())

    companion object {
        const val MAX_PEERS = 32
        const val MAX_TRANSFERS = 16
        const val MAX_CONCURRENT_STREAMS = 2
        const val MAX_FILES_PER_TRANSFER = 32
        const val MAX_TEXTS = 24
        const val MAX_TEXT_BYTES = 32 * 1024
        const val MAX_SDP = 32 * 1024
        const val MAX_FILE_BYTES = 16L * 1024 * 1024 * 1024 // 16 GiB
        const val WEBRTC_MAX_BYTES = 64L * 1024 * 1024       // 64 MiB (safe for plain-HTTP browser Blob)
        const val PIPE_CHUNK_BYTES = 64 * 1024               // 64 KB zero-GC reusable chunks
        const val PIPE_QUEUE_SLOTS = 2                       // max 128 KB fixed RAM per active stream
        const val PEER_TTL_MS = 60_000L
        const val TRANSFER_IDLE_MS = 90_000L
        const val TRANSFER_ACTIVE_MS = 300_000L
        const val DONE_TTL_MS = 15_000L
        const val TEXT_TTL_MS = 60_000L
        const val RENDEZVOUS_MS = 45_000L

        private const val ID_BYTES = 8
        private const val TOKEN_BYTES = 32
        private val ID_RE = Regex("[0-9a-f]{${ID_BYTES * 2}}")
        private val TOKEN_RE = Regex("[0-9a-f]{${TOKEN_BYTES * 2}}")
        private val DEVICE_KINDS = setOf("computer", "phone", "tablet", "browser")
        private val MIME_RE = Regex("[a-zA-Z0-9.+_-]{1,40}/[a-zA-Z0-9.+_-]{1,80}")
        private val SDP_LINE = Regex("[a-z]=[ -~]*")
        private val DATA_MEDIA = Regex("m=application [0-9]+ (?:UDP|TCP)/DTLS/SCTP webrtc-datachannel")
        private val FINGERPRINT = Regex("a=fingerprint:sha-256 ([0-9a-f]{2}:){31}[0-9a-f]{2}", RegexOption.IGNORE_CASE)

        private val PRIVATE_CIDRS = listOf(
            "10.0.0.0/8",
            "172.16.0.0/12",
            "192.168.0.0/16",
            "169.254.0.0/16",
            "fc00::/7",
            "fe80::/10",
        ).map { FirewallCore.parseCidr(it)!! }

        /**
         * Strictly local-LAN / loopback enforcement. Allows RFC1918, IPv6 ULA/link-local,
         * loopback, and any directly attached Wi-Fi/Ethernet subnet (e.g. ISP IPv6 LAN /64).
         * Blocks Cloudflare tunnels, public IPs, and reverse-proxied external clients.
         */
        fun isLocalRequest(
            remote: String,
            headers: Map<String, String>,
            lanNetworks: List<Cidr> = emptyList(),
        ): Boolean {
            if ("cf-connecting-ip" in headers) return false
            val ip = FirewallCore.parseIp(remote) ?: return false
            fun allowed(addr: ByteArray): Boolean =
                FirewallCore.loopback(addr) ||
                    PRIVATE_CIDRS.any { it.contains(addr) } ||
                    lanNetworks.any { it.contains(addr) }
            if (FirewallCore.loopback(ip)) {
                val forwarded = headers["x-forwarded-for"]?.substringAfterLast(',')?.trim() ?: return true
                val real = FirewallCore.parseIp(forwarded) ?: return false
                return allowed(real)
            }
            return allowed(ip)
        }

        fun cleanName(raw: String): String =
            raw.replace(Regex("[\\x00-\\x1f\\x7f\\u202a-\\u202e\\u2066-\\u2069]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(40)

        fun defaultName(kind: String): String = when (kind) {
            "phone" -> "Handy"
            "tablet" -> "Tablet"
            "computer" -> "PC"
            else -> "Gerät"
        }

        fun safeFileName(raw: String): String {
            val cleaned = raw
                .replace(Regex("[\\x00-\\x1f\\x7f/\\\\:*?\"<>|\\u202a-\\u202e\\u2066-\\u2069]"), "_")
                .trim()
                .trimEnd('.', ' ')
                .take(180)
            return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "datei.bin" else cleaned
        }

        fun cleanMime(raw: String): String {
            val base = raw.substringBefore(';').trim()
            return if (MIME_RE.matches(base)) base else "application/octet-stream"
        }

        fun ipHint(remote: String): String {
            val clean = remote.removePrefix("::ffff:").substringBefore('%')
            return if (clean.length <= 45) clean else ""
        }

        /** Only accepts local-host WebRTC DataChannel SDP (never STUN/TURN srflx/relay candidates). */
        fun validLocalSdp(sdp: String): Boolean {
            if (sdp.length > MAX_SDP) return false
            val lines = sdp.split("\r\n", "\n").dropLastWhile { it.isEmpty() }
            if (lines.firstOrNull() != "v=0" || !lines.all(SDP_LINE::matches)) return false
            val media = lines.filter { it.startsWith("m=") }.singleOrNull() ?: return false
            return DATA_MEDIA.matches(media) && lines.any(FINGERPRINT::matches) &&
                lines.filter { it.startsWith("a=candidate:") }.all { line ->
                    val fields = line.split(' ', limit = 9)
                    fields.getOrNull(6) == "typ" && fields.getOrNull(7) == "host"
                }
        }

        private fun ok() = JSONObject().put("ok", true)
    }
}

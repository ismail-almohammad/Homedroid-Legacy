package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LanDropTest {
    private val localSdp = listOf(
        "v=0",
        "o=- 42 2 IN IP4 192.168.0.10",
        "s=-",
        "t=0 0",
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
        "c=IN IP4 0.0.0.0",
        "a=candidate:1 1 udp 2122260223 192.168.0.10 54321 typ host generation 0",
        "a=fingerprint:sha-256 ${List(32) { "AB" }.joinToString(":")}",
        "a=sctp-port:5000",
        "",
    ).joinToString("\r\n")

    @Test fun localNetworkEnforcementRejectsPublicAndTunnelClients() {
        assertTrue(LanDropCore.isLocalRequest("192.168.0.42", emptyMap()))
        assertTrue(LanDropCore.isLocalRequest("10.0.0.5", emptyMap()))
        assertTrue(LanDropCore.isLocalRequest("172.16.12.3", emptyMap()))
        assertTrue(LanDropCore.isLocalRequest("127.0.0.1", emptyMap()))
        assertTrue(LanDropCore.isLocalRequest("::1", emptyMap()))
        assertTrue(LanDropCore.isLocalRequest("fe80::1", emptyMap()))
        assertTrue(LanDropCore.isLocalRequest("fd12:3456:789a::1", emptyMap()))
        assertTrue(LanDropCore.isLocalRequest("127.0.0.1", mapOf("x-forwarded-for" to "192.168.0.88")))

        assertFalse(LanDropCore.isLocalRequest("8.8.8.8", emptyMap()))
        assertFalse(LanDropCore.isLocalRequest("1.1.1.1", mapOf("x-forwarded-for" to "192.168.0.5")))
        assertFalse(LanDropCore.isLocalRequest("192.168.0.42", mapOf("cf-connecting-ip" to "192.168.0.42")))
        assertFalse(LanDropCore.isLocalRequest("127.0.0.1", mapOf("cf-connecting-ip" to "203.0.113.5")))
        assertFalse(LanDropCore.isLocalRequest("127.0.0.1", mapOf("x-forwarded-for" to "192.168.0.5, 203.0.113.9")))

        // Directly attached ISP IPv6 LAN subnet (e.g. Vodafone /64) is allowed; unrelated global IPv6 is rejected
        val lan = listOf(FirewallCore.parseCidr("2a02:908:1082:5900::/64")!!)
        assertTrue(LanDropCore.isLocalRequest("2a02:908:1082:5900::42", emptyMap(), lan))
        assertFalse(LanDropCore.isLocalRequest("2a02:908:1082:5901::42", emptyMap(), lan))
        assertFalse(LanDropCore.isLocalRequest("2a02:908:1082:5900::42", mapOf("cf-connecting-ip" to "2a02:908:1082:5900::42"), lan))
    }

    @Test fun threeDevicesDiscoverAndBroadcastFilesWithoutLinksOrCodes() {
        val core = LanDropCore()
        val pc = core.handle("join", JSONObject().put("name", "PC").put("kind", "computer"), "192.168.0.10")
        val phone = core.handle("join", JSONObject().put("name", "Handy").put("kind", "phone"), "192.168.0.20")
        val tablet = core.handle("join", JSONObject().put("name", "Tablet").put("kind", "tablet"), "192.168.0.30")

        // Every device sees the other two automatically
        assertEquals(2, core.handle("poll", authOf(pc), "192.168.0.10").getJSONArray("peers").length())
        assertEquals(2, core.handle("poll", authOf(phone), "192.168.0.20").getJSONArray("peers").length())
        assertEquals(2, core.handle("poll", authOf(tablet), "192.168.0.30").getJSONArray("peers").length())

        // PC sends the same file to both Phone and Tablet simultaneously
        val files = JSONArray().put(JSONObject().put("name", "bild.jpg").put("size", 1024L).put("mime", "image/jpeg"))
        val t1 = core.handle("offer", authOf(pc).put("to", phone.getString("peer")).put("files", files).put("canWebrtc", true), "192.168.0.10")
            .getJSONObject("transfer")
        val t2 = core.handle("offer", authOf(pc).put("to", tablet.getString("peer")).put("files", files).put("canWebrtc", true), "192.168.0.10")
            .getJSONObject("transfer")
        assertNotEquals(t1.getString("id"), t2.getString("id"))

        assertEquals(1, core.handle("poll", authOf(phone), "192.168.0.20").getJSONArray("incoming").length())
        assertEquals(1, core.handle("poll", authOf(tablet), "192.168.0.30").getJSONArray("incoming").length())
    }

    @Test fun zeroCodeDiscoveryRenameAndExpiry() {
        var now = 1000L
        val core = LanDropCore(clock = { now })

        val pc = core.handle("join", JSONObject().put("name", "Ismails PC").put("kind", "computer"), "192.168.0.10")
        val phone = core.handle("join", JSONObject().put("name", "Huawei P10").put("kind", "phone"), "192.168.0.58")

        val pcPoll = core.handle("poll", authOf(pc), "192.168.0.10")
        val seenByPc = pcPoll.getJSONArray("peers")
        assertEquals(1, seenByPc.length())
        assertEquals("Huawei P10", seenByPc.getJSONObject(0).getString("name"))
        assertEquals("phone", seenByPc.getJSONObject(0).getString("kind"))
        assertEquals("192.168.0.58", seenByPc.getJSONObject(0).getString("ip"))
        assertFalse(seenByPc.getJSONObject(0).has("token"))

        // Rename persists immediately
        core.handle("rename", authOf(phone).put("name", "Mein Handy"), "192.168.0.58")
        assertEquals("Mein Handy", core.handle("poll", authOf(pc), "192.168.0.10").getJSONArray("peers").getJSONObject(0).getString("name"))

        // Inactive phone expires while active PC stays alive
        now += LanDropCore.PEER_TTL_MS / 2
        core.handle("poll", authOf(pc), "192.168.0.10")
        now += LanDropCore.PEER_TTL_MS / 2 + 1
        assertEquals(0, core.handle("poll", authOf(pc), "192.168.0.10").getJSONArray("peers").length())

        // Leave removes peer cleanly
        val tablet = core.handle("join", JSONObject().put("name", "Xiaomi Pad").put("kind", "tablet"), "192.168.0.42")
        assertEquals(1, core.handle("poll", authOf(pc), "192.168.0.10").getJSONArray("peers").length())
        core.handle("leave", authOf(tablet), "192.168.0.42")
        assertEquals(0, core.handle("poll", authOf(pc), "192.168.0.10").getJSONArray("peers").length())
    }

    @Test fun instantTextAndLinkExchangeDeliversOnce() {
        val core = LanDropCore()
        val a = core.handle("join", JSONObject().put("name", "PC").put("kind", "computer"), "192.168.0.10")
        val b = core.handle("join", JSONObject().put("name", "Handy").put("kind", "phone"), "192.168.0.20")

        val sent = core.handle("text", authOf(a).put("to", b.getString("peer")).put("text", "http://192.168.0.250:8085/"), "192.168.0.10")
        assertTrue(sent.getBoolean("ok"))

        val firstPoll = core.handle("poll", authOf(b), "192.168.0.20").getJSONArray("texts")
        assertEquals(1, firstPoll.length())
        assertEquals("http://192.168.0.250:8085/", firstPoll.getJSONObject(0).getString("text"))
        assertEquals("PC", firstPoll.getJSONObject(0).getString("fromName"))

        // Delivered once and purged from Moto C RAM
        assertEquals(0, core.handle("poll", authOf(b), "192.168.0.20").getJSONArray("texts").length())

        // Empty and self-targeted texts are rejected
        assertProblem(400) { core.handle("text", authOf(a).put("to", a.getString("peer")).put("text", "self"), "192.168.0.10") }
        assertProblem(400) { core.handle("text", authOf(a).put("to", b.getString("peer")).put("text", ""), "192.168.0.10") }
    }

    @Test fun hybridWebrtcOfferSignalAndAutomaticFallbackToStream() {
        val core = LanDropCore()
        val sender = core.handle("join", JSONObject().put("name", "PC").put("kind", "computer"), "192.168.0.10")
        val receiver = core.handle("join", JSONObject().put("name", "Handy").put("kind", "phone"), "192.168.0.20")

        val files = JSONArray().put(JSONObject().put("name", "foto.jpg").put("size", 2_000_000L).put("mime", "image/jpeg"))
        val offered = core.handle("offer", authOf(sender).put("to", receiver.getString("peer")).put("files", files).put("canWebrtc", true), "192.168.0.10")
            .getJSONObject("transfer")
        val tid = offered.getString("id")
        assertEquals("pending", offered.getString("state"))

        // Accept with WebRTC enabled -> picks "webrtc"
        val accepted = core.handle("respond", authOf(receiver).put("id", tid).put("accept", true).put("canWebrtc", true), "192.168.0.20")
            .getJSONObject("transfer")
        assertEquals("webrtc", accepted.getString("mode"))
        assertEquals("accepted", accepted.getString("state"))

        // Relay/STUN SDP candidate is strictly rejected
        assertProblem(400) {
            core.handle("signal", authOf(sender).put("id", tid).put("type", "offer").put("sdp", localSdp.replace("typ host", "typ srflx")), "192.168.0.10")
        }
        // Host-only LAN SDP succeeds
        assertTrue(core.handle("signal", authOf(sender).put("id", tid).put("type", "offer").put("sdp", localSdp), "192.168.0.10").getBoolean("ok"))

        // Fallback switches cleanly to "stream" mode
        val fb = core.handle("fallback", authOf(receiver).put("id", tid), "192.168.0.20").getJSONObject("transfer")
        assertEquals("stream", fb.getString("mode"))
        assertEquals("accepted", fb.getString("state"))
        assertTrue(fb.isNull("remoteSdp"))
    }

    @Test fun largeFileAutomaticallySelectsZeroRamStreamMode() {
        val core = LanDropCore()
        val sender = core.handle("join", JSONObject().put("name", "PC").put("kind", "computer"), "192.168.0.10")
        val receiver = core.handle("join", JSONObject().put("name", "Tablet").put("kind", "tablet"), "192.168.0.42")

        val files = JSONArray().put(JSONObject().put("name", "urlaub-4k.mp4").put("size", 250L * 1024 * 1024).put("mime", "video/mp4"))
        val tid = core.handle("offer", authOf(sender).put("to", receiver.getString("peer")).put("files", files).put("canWebrtc", true), "192.168.0.10")
            .getJSONObject("transfer").getString("id")
        val accepted = core.handle("respond", authOf(receiver).put("id", tid).put("accept", true).put("canWebrtc", true), "192.168.0.42")
            .getJSONObject("transfer")
        assertEquals("stream", accepted.getString("mode"))
    }

    @Test fun zeroGcStreamingPipeTransfersMultiMegabyteAndEmptyFilesOverRealHttp() {
        val drop = LanDrop(LanDropCore(rendezvousMs = 5_000L))
        val http = Http(port = 0, threads = 8) { r -> drop.handle(r) }
        http.start()
        val exec = Executors.newFixedThreadPool(4)
        try {
            val base = "http://127.0.0.1:${http.localPort}"
            val pc = postJson("$base/api/drop/join", JSONObject().put("name", "PC").put("kind", "computer"))
            val phone = postJson("$base/api/drop/join", JSONObject().put("name", "Handy").put("kind", "phone"))

            // 1.5 MB deterministic random payload (24x the 64 KB buffer) + 0-byte empty file
            val payload = ByteArray(1_536_789).also { Random(20261208L).nextBytes(it) }
            val files = JSONArray()
                .put(JSONObject().put("name", "Übersicht / Test:2026.bin").put("size", payload.size.toLong()).put("mime", "application/octet-stream"))
                .put(JSONObject().put("name", "leer.txt").put("size", 0L).put("mime", "text/plain"))
            val offered = postJson("$base/api/drop/offer", authOf(pc).put("to", phone.getString("peer")).put("files", files).put("canWebrtc", false))
                .getJSONObject("transfer")
            val tid = offered.getString("id")
            val senderSecret = offered.getString("secret")

            val accepted = postJson("$base/api/drop/respond", authOf(phone).put("id", tid).put("accept", true).put("canWebrtc", false))
                .getJSONObject("transfer")
            assertEquals("stream", accepted.getString("mode"))
            val receiverSecret = accepted.getString("secret")

            // File 0: 1.5 MB streamed simultaneously PUT -> zero-GC ring buffer -> GET
            val getFuture0 = exec.submit<Pair<ByteArray, String?>> {
                val conn = (URL("$base/api/drop/stream?id=$tid&idx=0&secret=$receiverSecret").openConnection() as HttpURLConnection)
                conn.connectTimeout = 5000
                conn.readTimeout = 10000
                assertEquals(200, conn.responseCode)
                val disp = conn.getHeaderField("Content-Disposition")
                val out = ByteArrayOutputStream()
                conn.inputStream.use { it.copyTo(out) }
                out.toByteArray() to disp
            }
            val putFuture0 = exec.submit<Int> {
                val conn = (URL("$base/api/drop/stream?id=$tid&idx=0&secret=$senderSecret").openConnection() as HttpURLConnection)
                conn.requestMethod = "PUT"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(payload.size)
                conn.setRequestProperty("X-Homedroid-Request", "1")
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                conn.outputStream.use { it.write(payload) }
                conn.responseCode
            }

            assertEquals(200, putFuture0.get(10, TimeUnit.SECONDS))
            val (received0, disp0) = getFuture0.get(10, TimeUnit.SECONDS)
            assertEquals(sha256(payload), sha256(received0))
            assertTrue(disp0.orEmpty().startsWith("attachment; filename="))
            assertFalse(disp0.orEmpty().contains("/"))

            // File 1: 0-byte empty file
            val getFuture1 = exec.submit<ByteArray> {
                val conn = (URL("$base/api/drop/stream?id=$tid&idx=1&secret=$receiverSecret").openConnection() as HttpURLConnection)
                assertEquals(200, conn.responseCode)
                conn.inputStream.use { it.readBytes() }
            }
            val putFuture1 = exec.submit<Int> {
                val conn = (URL("$base/api/drop/stream?id=$tid&idx=1&secret=$senderSecret").openConnection() as HttpURLConnection)
                conn.requestMethod = "PUT"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(0)
                conn.setRequestProperty("X-Homedroid-Request", "1")
                conn.outputStream.use { }
                conn.responseCode
            }
            assertEquals(200, putFuture1.get(10, TimeUnit.SECONDS))
            assertEquals(0, getFuture1.get(10, TimeUnit.SECONDS).size)

            // Transfer finished cleanly
            val finalState = postJson("$base/api/drop/poll", authOf(pc)).getJSONArray("outgoing").getJSONObject(0)
            assertEquals("done", finalState.getString("state"))
            assertEquals(payload.size.toLong(), finalState.getLong("bytesTransferred"))
            assertEquals(2, finalState.getInt("completedFiles"))
        } finally {
            drop.close()
            http.stop()
            exec.shutdownNow()
        }
    }

    @Test fun cancelAbortsActivePipeImmediatelyWithoutHanging() {
        val core = LanDropCore(rendezvousMs = 5_000L)
        val a = core.handle("join", JSONObject().put("name", "A").put("kind", "computer"), "192.168.0.10")
        val b = core.handle("join", JSONObject().put("name", "B").put("kind", "phone"), "192.168.0.20")
        val files = JSONArray().put(JSONObject().put("name", "big.bin").put("size", 10_000_000L).put("mime", "application/octet-stream"))
        val offer = core.handle("offer", authOf(a).put("to", b.getString("peer")).put("files", files).put("canWebrtc", false), "192.168.0.10")
            .getJSONObject("transfer")
        val tid = offer.getString("id")
        val acc = core.handle("respond", authOf(b).put("id", tid).put("accept", true).put("canWebrtc", false), "192.168.0.20")
            .getJSONObject("transfer")

        val exec = Executors.newFixedThreadPool(2)
        try {
            val senderPipe = exec.submit<LanDropCore.PipeSlot> { core.openPipe(tid, 0, offer.getString("secret"), isSender = true) }
            val receiverPipe = exec.submit<LanDropCore.PipeSlot> { core.openPipe(tid, 0, acc.getString("secret"), isSender = false) }
            val slot = senderPipe.get(3, TimeUnit.SECONDS)
            assertSame(slot, receiverPipe.get(3, TimeUnit.SECONDS))

            val blockedPull = exec.submit<LanDropCore.PipeSlot.Chunk?> { slot.pull(5_000L) }
            core.handle("cancel", authOf(a).put("id", tid), "192.168.0.10")
            assertNull(blockedPull.get(2, TimeUnit.SECONDS))
            assertTrue(slot.aborted)
        } finally {
            exec.shutdownNow()
        }
    }

    private fun authOf(peer: JSONObject) = JSONObject()
        .put("peer", peer.getString("peer"))
        .put("token", peer.getString("token"))

    private fun postJson(url: String, body: JSONObject): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection)
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("X-Homedroid-Request", "1")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        assertEquals(200, conn.responseCode)
        return JSONObject(conn.inputStream.bufferedReader().readText())
    }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun assertProblem(status: Int, block: () -> Unit) {
        val ex = assertThrows(LanDropCore.Problem::class.java) { block() }
        assertEquals(status, ex.status)
    }
}

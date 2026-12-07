package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream

class HttpKeepAliveTest {
    private data class RawResponse(val statusLine: String, val headers: Map<String, String>, val body: ByteArray)

    private fun readHttpResponse(input: BufferedInputStream): RawResponse {
        fun readLine(): String {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) break
                if (c == '\n'.code) {
                    if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                    break
                }
                sb.append(c.toChar())
            }
            return sb.toString()
        }
        val statusLine = readLine()
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).lowercase()] = line.substring(idx + 1).trim()
        }
        val len = headers["content-length"]?.toInt() ?: 0
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(body, off, len - off)
            if (n < 0) break
            off += n
        }
        return RawResponse(statusLine, headers, body)
    }

    @Test
    fun keepAliveReusesSingleTcpSocketAndHonorsConnectionClose() {
        val port = ServerSocket(0).use { it.localPort }
        val count = AtomicInteger(0)
        val http = Http(port, threads = 8) { req ->
            val n = count.incrementAndGet()
            Response(200, """{"path":"${req.path}","n":$n}""".toByteArray(), "application/json")
        }
        http.start()
        try {
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 4000
                val out = sock.getOutputStream()
                val input = BufferedInputStream(sock.getInputStream())

                out.write("GET /one HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                out.flush()
                val r1 = readHttpResponse(input)
                assertTrue(r1.statusLine.contains("200"))
                assertEquals("keep-alive", r1.headers["connection"])
                assertEquals("""{"path":"/one","n":1}""", String(r1.body))

                out.write("GET /two HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                out.flush()
                val r2 = readHttpResponse(input)
                assertTrue(r2.statusLine.contains("200"))
                assertEquals("keep-alive", r2.headers["connection"])
                assertEquals("""{"path":"/two","n":2}""", String(r2.body))

                out.write("GET /three HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val r3 = readHttpResponse(input)
                assertTrue(r3.statusLine.contains("200"))
                assertEquals("close", r3.headers["connection"])
                assertEquals("""{"path":"/three","n":3}""", String(r3.body))
                assertEquals(-1, input.read())
            }
        } finally {
            http.stop()
        }
    }

    @Test
    fun autoGzipCompressesLargeJsonWhenAccepted() {
        val port = ServerSocket(0).use { it.localPort }
        val largeJson = """{"items":[${(1..80).joinToString(",") { "\"service-$it\"" }}]}"""
        val smallJson = """{"ok":true}"""
        val http = Http(port, threads = 8) { req ->
            if (req.path == "/large") Response(200, largeJson.toByteArray(), "application/json")
            else Response(200, smallJson.toByteArray(), "application/json")
        }
        http.start()
        try {
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 4000
                val out = sock.getOutputStream()
                val input = BufferedInputStream(sock.getInputStream())

                out.write("GET /large HTTP/1.1\r\nHost: localhost\r\nAccept-Encoding: gzip, deflate\r\n\r\n".toByteArray())
                out.flush()
                val r1 = readHttpResponse(input)
                assertEquals("gzip", r1.headers["content-encoding"])
                assertTrue(r1.body.size < largeJson.length)
                val decoded = GZIPInputStream(ByteArrayInputStream(r1.body)).readBytes().decodeToString()
                assertEquals(largeJson, decoded)

                // Small payload below threshold is sent uncompressed over the same keep-alive socket.
                out.write("GET /small HTTP/1.1\r\nHost: localhost\r\nAccept-Encoding: gzip\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val r2 = readHttpResponse(input)
                assertFalse("content-encoding" in r2.headers)
                assertEquals(smallJson, String(r2.body))
            }
        } finally {
            http.stop()
        }
    }

    @Test
    fun unreadRequestBodyForcesConnectionCloseToPreventDesync() {
        val port = ServerSocket(0).use { it.localPort }
        val http = Http(port, threads = 8) { _ ->
            // Handler intentionally does NOT read req.body
            Response(200, """{"ignored":true}""".toByteArray(), "application/json")
        }
        http.start()
        try {
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 4000
                val out = sock.getOutputStream()
                val input = BufferedInputStream(sock.getInputStream())
                val payload = "unread-body-bytes"
                out.write("POST /skip HTTP/1.1\r\nHost: localhost\r\nContent-Length: ${payload.length}\r\n\r\n$payload".toByteArray())
                out.flush()
                val r = readHttpResponse(input)
                assertTrue(r.statusLine.contains("200"))
                assertEquals("close", r.headers["connection"])
                assertEquals(-1, input.read())
            }
        } finally {
            http.stop()
        }
    }

    @Test
    fun parallelBurstUsesFullWorkerPoolWithoutQueueStarvation() {
        val port = ServerSocket(0).use { it.localPort }
        val parallelCount = 6
        val arrived = CountDownLatch(parallelCount)
        val release = CountDownLatch(1)
        val http = Http(port, threads = 8) { _ ->
            arrived.countDown()
            assertTrue("workers must run concurrently without 2-thread starvation", release.await(3, TimeUnit.SECONDS))
            Response(200, """{"ok":true}""".toByteArray(), "application/json")
        }
        http.start()
        val clients = Executors.newFixedThreadPool(parallelCount)
        try {
            val futures = (1..parallelCount).map {
                clients.submit<Boolean> {
                    Socket("127.0.0.1", port).use { sock ->
                        sock.soTimeout = 4000
                        sock.getOutputStream().write("GET /burst HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray())
                        val r = readHttpResponse(BufferedInputStream(sock.getInputStream()))
                        r.statusLine.contains("200")
                    }
                }
            }
            assertTrue("all $parallelCount requests should enter handler concurrently", arrived.await(3, TimeUnit.SECONDS))
            release.countDown()
            assertTrue(futures.all { it.get(4, TimeUnit.SECONDS) })
        } finally {
            release.countDown()
            clients.shutdownNow()
            http.stop()
        }
    }
}

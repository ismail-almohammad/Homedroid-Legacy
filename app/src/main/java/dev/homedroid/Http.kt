package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

class Request(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    /** Request body, read on demand so uploads can stream it with [bodyTo] instead. */
    private val input: InputStream,
    val length: Long,
    val remote: String,
    /** On the cluster port: the SHA-256 fingerprint of the certificate the other phone presented. */
    val peer: String? = null,
    internal val httpVersion: String = "HTTP/1.1",
) {
    /**
     * Who to rate-limit and log: the socket's address, unless that is loopback and the request
     * came through the Cloudflare tunnel, which names the real visitor in Cf-Connecting-Ip.
     * Otherwise everyone arriving through the tunnel would share one lockout.
     */
    val client: String by lazy {
        val local = remote == "127.0.0.1" || remote == "::1" || remote == "0:0:0:0:0:0:0:1" || remote.startsWith("::ffff:127.")
        val forwarded = headers["cf-connecting-ip"]?.trim().orEmpty()
        if (local && forwarded.length in 2..45 && forwarded.all { it.isLetterOrDigit() || it == '.' || it == ':' }) forwarded else remote
    }

    private var consumed = false
    private var fullyRead = length == 0L

    internal val canReuseConnection: Boolean get() = fullyRead
    internal val acceptsGzip: Boolean get() = headers["accept-encoding"]?.contains("gzip", ignoreCase = true) == true

    val body: ByteArray by lazy {
        if (length !in 0..MAX_BODY.toLong()) throw IOException("body too large")
        consume()
        ByteArray(length.toInt()).also { b ->
            var read = 0
            while (read < b.size) {
                val n = input.read(b, read, b.size - read)
                if (n < 0) throw IOException("truncated body")
                read += n
            }
            fullyRead = true
        }
    }

    /** Copies the body to [out] as it arrives; returns false if the client hung up early. */
    fun bodyTo(out: OutputStream): Boolean {
        if (length < 0) throw IOException("invalid body length")
        consume()
        val buf = ByteArray(1 shl 16)
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) return false
            out.write(buf, 0, n)
            left -= n
        }
        fullyRead = true
        return true
    }

    private fun consume() {
        check(!consumed) { "body already read" }
        consumed = true
    }

    fun json() = JSONObject(if (body.isEmpty()) "{}" else String(body))

    fun cookie(name: String): String? = headers["cookie"]?.split(';')
        ?.map { it.trim().split('=', limit = 2) }
        ?.firstOrNull { it.size == 2 && it[0] == name }?.get(1)
}

class Response(
    val status: Int,
    val body: ByteArray,
    val contentType: String = "application/json",
    val headers: Map<String, String> = emptyMap(),
    /** Streams the body instead of [body]: [length] bytes, or until the connection closes if null. */
    val stream: ((OutputStream) -> Unit)? = null,
    val length: Long? = null,
    /** For status 101: takes over the connection (a WebSocket) once the headers are sent. */
    val upgrade: ((InputStream, OutputStream) -> Unit)? = null,
    /** Rechecked while a terminal is open, including while the connection is idle. */
    val upgradeAuthorized: (() -> Boolean)? = null,
    /** Desktop streams use chunked framing and a revocable socket lease. */
    val chunked: Boolean = false,
    val streamAuthorized: (() -> Boolean)? = null,
    /** Runs even when sending headers fails, releasing pre-reserved stream slots. */
    val onClose: (() -> Unit)? = null,
) {
    companion object {
        fun json(o: Any, status: Int = 200, headers: Map<String, String> = emptyMap()) =
            Response(status, o.toString().toByteArray(), headers = headers)

        fun error(status: Int, message: String) = json(JSONObject().put("error", message), status)

        fun ok() = json(JSONObject().put("ok", true))
    }
}

/**
 * Fast, dependency-free HTTP/1.1 server for the dashboard with bounded keep-alive connection
 * reuse, TCP_NODELAY, responsive core-timed-out workers, and automatic gzip for JSON/text APIs.
 */
class Http(
    private val port: Int,
    /** With TLS (the cluster port), clients must present a certificate; see [ClusterTls]. */
    private val tls: javax.net.ssl.SSLContext? = null,
    threads: Int = 16,
    /** The address to listen on; every interface when null. */
    private val bindAddress: java.net.InetAddress? = null,
    private val handler: (Request) -> Response,
) {
    private val maxThreads = threads.coerceAtLeast(4)
    private val keepAliveCap = maxOf(2, maxThreads - 4)
    // corePoolSize == maxThreads with allowCoreThreadTimeOut lets bursts fan out immediately
    // (no queueing behind 2 threads) while shrinking to 0 threads / 0 stack RAM when idle.
    private val pool = ThreadPoolExecutor(
        maxThreads,
        maxThreads,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(64),
    ).apply { allowCoreThreadTimeOut(true) }
    private val activeConnections = AtomicInteger(0)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val leases = Executors.newSingleThreadScheduledExecutor()
    private var socket: ServerSocket? = null

    /** The port actually bound, e.g. when started on port 0. */
    val localPort get() = socket?.localPort ?: port

    fun start() {
        val server = try {
            (tls?.serverSocketFactory?.createServerSocket() ?: ServerSocket()).apply {
                reuseAddress = true
                (this as? javax.net.ssl.SSLServerSocket)?.let(ClusterTls::configureServer)
                bind(InetSocketAddress(bindAddress, port))
            }
        } catch (e: IOException) {
            pool.shutdownNow()
            leases.shutdownNow()
            throw e
        }
        socket = server
        Thread({
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                clients.add(client)
                try {
                    pool.execute {
                        activeConnections.incrementAndGet()
                        try {
                            serve(client)
                        } finally {
                            activeConnections.decrementAndGet()
                            clients.remove(client)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    clients.remove(client)
                    client.close()
                }
            }
        }, "http-$port").apply { isDaemon = true; start() }
    }

    fun stop() {
        socket?.close()
        pool.shutdownNow()
        leases.shutdownNow()
        clients.forEach { try { it.close() } catch (_: IOException) {} }
        clients.clear()
    }

    private fun serve(client: Socket) = client.use {
        runCatching { client.tcpNoDelay = true }
        client.soTimeout = 8_000
        val peer = (client as? javax.net.ssl.SSLSocket)?.let {
            try { it.startHandshake() } catch (_: IOException) { return@use }
            ClusterTls.clientFingerprint(it)
        }
        val input = BufferedInputStream(client.getInputStream(), 8192)
        val remote = client.inetAddress.hostAddress.orEmpty()
        var served = 0
        while (!client.isClosed && served < MAX_KEEP_ALIVE_REQUESTS) {
            client.soTimeout = if (served == 0) 8_000 else KEEP_ALIVE_IDLE_MS
            var request: Request? = null
            val response = try {
                request = read(input, remote, peer) ?: return@use
                client.soTimeout = 30_000
                try {
                    handler(request)
                } catch (_: org.json.JSONException) {
                    Response.error(400, "invalid JSON")
                } catch (_: IllegalArgumentException) {
                    Response.error(400, "invalid request")
                } catch (_: Exception) {
                    Response.error(500, "request failed")
                }
            } catch (_: SocketTimeoutException) {
                // Idle keep-alive timeout after at least one completed request: close quietly.
                if (served > 0) return@use
                Response.error(400, "bad request")
            } catch (_: Exception) {
                if (served > 0 && request == null) return@use
                Response.error(400, "bad request")
            }
            served++
            val keepAlive = request != null && shouldKeepAlive(request, response, served)
            // An uncaught exception on any thread would take down the whole app.
            try {
                if (response.upgrade != null) {
                    val out = client.getOutputStream()
                    val head = StringBuilder("HTTP/1.1 101 Switching Protocols\r\n")
                    for ((k, v) in response.headers) head.append(k).append(": ").append(v).append("\r\n")
                    out.write(head.append("\r\n").toString().toByteArray())
                    out.flush()
                    client.soTimeout = 0 // a terminal can sit idle for hours
                    val lease = response.upgradeAuthorized?.let { valid ->
                        leases.scheduleWithFixedDelay({ if (!runCatching(valid).getOrDefault(false)) runCatching { client.close() } }, 1, 1, TimeUnit.SECONDS)
                    }
                    try { response.upgrade.invoke(input, out) } finally { lease?.cancel(false) }
                    return@use
                } else {
                    write(client, response, keepAlive, request?.acceptsGzip == true)
                }
            } catch (_: Exception) {
                // The client went away mid-download.
                return@use
            } finally {
                runCatching { response.onClose?.invoke() }
            }
            if (!keepAlive) return@use
        }
    }

    private fun shouldKeepAlive(req: Request, res: Response, served: Int): Boolean {
        if (served >= MAX_KEEP_ALIVE_REQUESTS) return false
        if (activeConnections.get() > keepAliveCap) return false
        if (!req.canReuseConnection) return false
        if (res.upgrade != null || res.chunked || res.streamAuthorized != null) return false
        if (res.stream != null && res.length == null) return false
        if (res.status >= 400) return false
        val conn = req.headers["connection"].orEmpty().lowercase()
        if ("close" in conn) return false
        return if (req.httpVersion == "HTTP/1.1") true else "keep-alive" in conn
    }

    internal fun read(input: InputStream, remote: String, peer: String? = null): Request? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        val requestLine = readLine(input, deadline) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size != 3 || !METHOD_RE.matches(parts[0]) || !parts[1].startsWith('/') ||
            parts[2] !in HTTP_VERSIONS) throw IOException("bad request line")
        val headers = HashMap<String, String>(16)
        var bytes = requestLine.length
        while (true) {
            val line = readLine(input, deadline) ?: throw IOException("truncated headers")
            bytes += line.length + 2
            if (bytes > 32768 || headers.size >= 64) throw IOException("too many headers")
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i <= 0) throw IOException("invalid header")
            val name = line.substring(0, i).lowercase()
            if (!HEADER_NAME_RE.matches(name) || headers.containsKey(name) ||
                line.substring(i + 1).any { it.code < 32 && it != '\t' || it.code == 127 }) throw IOException("invalid header")
            headers[name] = line.substring(i + 1).trim()
        }
        if (headers["host"].isNullOrEmpty() || headers.containsKey("transfer-encoding")) throw IOException("unsupported framing")
        val length = headers["content-length"]?.let {
            if (!DIGITS_RE.matches(it)) throw IOException("invalid length")
            it.toLongOrNull() ?: throw IOException("invalid length")
        } ?: 0
        val target = parts[1]
        val qIdx = target.indexOf('?')
        val path = decode(if (qIdx < 0) target else target.substring(0, qIdx))
        val query = if (qIdx < 0 || qIdx == target.lastIndex) emptyMap() else {
            target.substring(qIdx + 1).split('&').filter { it.isNotEmpty() }.associate {
                val eq = it.indexOf('=')
                if (eq < 0) decode(it) to "" else decode(it.substring(0, eq)) to decode(it.substring(eq + 1))
            }
        }
        return Request(parts[0], path, query, headers, input, length, remote, peer, parts[2])
    }

    private fun readLine(input: InputStream, deadline: Long): String? {
        if (System.nanoTime() > deadline) throw IOException("headers timed out")
        val sb = StringBuilder(64)
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) {
                val len = sb.length
                if (len > 0 && sb[len - 1] == '\r') sb.setLength(len - 1)
                return sb.toString()
            }
            if (sb.length > 8192) throw IOException("line too long")
            sb.append(c.toChar())
        }
    }

    private fun write(client: Socket, r: Response, keepAlive: Boolean, acceptsGzip: Boolean) {
        val out = client.getOutputStream()
        var bodyBytes = r.body
        var extraHeaders: Map<String, String>? = null
        if (acceptsGzip && r.stream == null && !r.chunked && r.status == 200 &&
            bodyBytes.size >= GZIP_MIN_BYTES &&
            "Content-Encoding" !in r.headers &&
            isCompressible(r.contentType)
        ) {
            val gz = ByteArrayOutputStream(bodyBytes.size / 2 + 64).also { baos ->
                GZIPOutputStream(baos).use { it.write(bodyBytes) }
            }.toByteArray()
            if (gz.size < bodyBytes.size) {
                bodyBytes = gz
                extraHeaders = if ("Vary" in r.headers) mapOf("Content-Encoding" to "gzip")
                else mapOf("Content-Encoding" to "gzip", "Vary" to "Accept-Encoding")
            }
        }

        val head = StringBuilder(256)
            .append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n")
            .append("Content-Type: ").append(r.contentType).append("\r\n")
        val length = if (r.stream != null) r.length else bodyBytes.size.toLong()
        if (r.chunked) head.append("Transfer-Encoding: chunked\r\n")
        if (length != null && !r.chunked) head.append("Content-Length: ").append(length).append("\r\n")
        if (keepAlive) {
            head.append("Connection: keep-alive\r\n")
                .append("Keep-Alive: timeout=").append(KEEP_ALIVE_IDLE_MS / 1000).append(", max=").append(MAX_KEEP_ALIVE_REQUESTS).append("\r\n")
        } else {
            head.append("Connection: close\r\n")
        }
        head.append("X-Content-Type-Options: nosniff\r\n")
        if ("Cache-Control" !in r.headers) head.append("Cache-Control: no-store\r\n")
        for ((k, v) in r.headers) head.append(k).append(": ").append(v).append("\r\n")
        if (extraHeaders != null) for ((k, v) in extraHeaders) head.append(k).append(": ").append(v).append("\r\n")
        head.append("\r\n")
        val headBytes = head.toString().toByteArray()
        // Fast path for non-streaming responses: combine small header+body into one TCP write
        // so TCP_NODELAY sends the full response in a single packet with zero extra 64 KB buffer allocation.
        if (r.stream == null && r.streamAuthorized == null && !r.chunked) {
            if (bodyBytes.isEmpty()) {
                out.write(headBytes)
                out.flush()
            } else if (headBytes.size + bodyBytes.size <= 16_384) {
                val combined = ByteArray(headBytes.size + bodyBytes.size)
                System.arraycopy(headBytes, 0, combined, 0, headBytes.size)
                System.arraycopy(bodyBytes, 0, combined, headBytes.size, bodyBytes.size)
                out.write(combined)
                out.flush()
            } else {
                val buffered = BufferedOutputStream(out, 1 shl 15)
                buffered.write(headBytes)
                buffered.write(bodyBytes)
                buffered.flush()
            }
            return
        }
        val buffered = BufferedOutputStream(out, 1 shl 16)
        // Preserve buffering for ordinary downloads and existing dashboard streams.
        if (r.streamAuthorized == null && !r.chunked) {
            buffered.write(headBytes)
            r.stream!!.invoke(buffered)
            buffered.flush()
            return
        }
        // A socket write has no SO_TIMEOUT. Close stalled desktop writers from the lease thread.
        val writingSince = java.util.concurrent.atomic.AtomicLong(0)
        val lease = if (r.streamAuthorized != null) leases.scheduleWithFixedDelay({
            val since = writingSince.get()
            if (!runCatching { r.streamAuthorized.invoke() }.getOrDefault(false) ||
                since != 0L && System.nanoTime() - since > TimeUnit.SECONDS.toNanos(30)) runCatching { client.close() }
        }, 1, 1, TimeUnit.SECONDS) else null
        val sink = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len == 0) return
                writingSince.set(System.nanoTime())
                try {
                    if (r.chunked) buffered.write((len.toString(16) + "\r\n").toByteArray())
                    buffered.write(b, off, len)
                    if (r.chunked) buffered.write(byteArrayOf(13, 10))
                    buffered.flush()
                } finally { writingSince.set(0) }
            }
            override fun flush() = buffered.flush()
        }
        try {
            writingSince.set(System.nanoTime())
            buffered.write(headBytes); buffered.flush()
            writingSince.set(0)
            if (r.stream != null) r.stream.invoke(sink) else sink.write(bodyBytes)
            if (r.chunked) buffered.write("0\r\n\r\n".toByteArray())
            buffered.flush()
        } finally { lease?.cancel(false) }
    }

    private fun isCompressible(contentType: String): Boolean {
        val ct = contentType.substringBefore(';').trim().lowercase()
        return ct == "application/json" || ct == "image/svg+xml" || ct == "application/javascript" || ct.startsWith("text/")
    }

    private fun decode(s: String) = if ('%' !in s && '+' !in s) s else URLDecoder.decode(s, "UTF-8")

    companion object {
        private const val KEEP_ALIVE_IDLE_MS = 20_000
        private const val MAX_KEEP_ALIVE_REQUESTS = 64
        private const val GZIP_MIN_BYTES = 512
        private val HTTP_VERSIONS = setOf("HTTP/1.1", "HTTP/1.0")
        private val METHOD_RE = Regex("[A-Z]+")
        private val HEADER_NAME_RE = Regex("[a-z0-9!#$%&'*+.^_`|~-]+")
        private val DIGITS_RE = Regex("[0-9]+")
    }

    private fun reason(status: Int) = when (status) {
        200 -> "OK"
        201 -> "Created"
        202 -> "Accepted"
        204 -> "No Content"
        206 -> "Partial Content"
        302 -> "Found"
        304 -> "Not Modified"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        413 -> "Payload Too Large"
        416 -> "Range Not Satisfiable"
        429 -> "Too Many Requests"
        502 -> "Bad Gateway"
        504 -> "Gateway Timeout"
        507 -> "Insufficient Storage"
        else -> if (status >= 500) "Server Error" else "Status"
    }

}

/** Largest body read into memory; bigger ones must be streamed with [Request.bodyTo]. */
private const val MAX_BODY = 1 shl 20

fun jsonArray(items: Iterable<Any>) = JSONArray().apply { items.forEach { put(it) } }

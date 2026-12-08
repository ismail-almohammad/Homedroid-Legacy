package dev.homedroid

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.URLEncoder

/**
 * HTTP adapter for [LanDropCore] (`/api/drop/...`).
 * Strictly restricted to local LAN / loopback addresses — never reachable from public internet.
 */
class LanDrop(
    private val core: LanDropCore = LanDropCore(),
    private val lanNetworks: () -> List<Cidr> = { emptyList() },
) {

    fun handle(r: Request): Response {
        if (!LanDropCore.isLocalRequest(r.remote, r.headers, lanNetworks())) {
            return error(403, "SmartHome Drop ist nur im lokalen Netzwerk verfügbar")
        }
        val action = r.path.removePrefix("$API/")
        if (action == "stream") {
            return when (r.method) {
                "PUT" -> handleStreamUpload(r)
                "GET" -> handleStreamDownload(r)
                else -> error(405, "Methode nicht erlaubt")
            }
        }
        if (r.method != "POST" || action !in JSON_ACTIONS) {
            return error(404, "Unbekannter Drop-Endpunkt")
        }
        if (!AuthSecurity.browserAllowed(r.method, r.headers)) {
            return error(403, "Bitte die Seite direkt über ihre lokale Adresse öffnen")
        }
        if (r.query.isNotEmpty() || r.length !in 2..MAX_JSON_REQUEST.toLong() ||
            r.headers["content-type"]?.substringBefore(';')?.trim()?.equals("application/json", ignoreCase = true) != true) {
            return error(400, "Ungültige JSON-Anfrage")
        }
        return try {
            Response.json(core.handle(action, r.json(), r.remote), headers = NO_STORE)
        } catch (e: LanDropCore.Problem) {
            error(e.status, e.message.orEmpty())
        } catch (_: JSONException) {
            error(400, "Ungültiges JSON")
        } catch (_: IOException) {
            error(400, "Anfrage konnte nicht gelesen werden")
        }
    }

    private fun handleStreamUpload(r: Request): Response {
        if (!AuthSecurity.browserAllowed(r.method, r.headers)) {
            return error(403, "Ungültiger Ursprung für Stream-Upload")
        }
        val id = r.query["id"].orEmpty()
        val idx = r.query["idx"]?.toIntOrNull() ?: return error(400, "Dateiindex fehlt")
        val secret = r.query["secret"].orEmpty()
        val slot = try {
            core.openPipe(id, idx, secret, isSender = true)
        } catch (e: LanDropCore.Problem) {
            return error(e.status, e.message.orEmpty())
        }
        if (r.length != slot.file.size) {
            core.abortPipe(slot)
            return error(400, "Dateigröße stimmt nicht überein")
        }
        var ok = false
        try {
            val pipeOut = object : OutputStream() {
                private val single = ByteArray(1)
                override fun write(b: Int) {
                    single[0] = b.toByte()
                    write(single, 0, 1)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (len <= 0) return
                    if (!slot.push(b, off, len, STREAM_IO_MS)) {
                        throw IOException("Empfänger getrennt")
                    }
                }
            }
            val readAll = r.bodyTo(pipeOut)
            ok = readAll && slot.finishSender(STREAM_IO_MS)
            if (!ok) {
                core.abortPipe(slot)
                return error(409, "Übertragung wurde unterbrochen")
            }
            return Response.json(JSONObject().put("ok", true), headers = NO_STORE)
        } catch (_: IOException) {
            core.abortPipe(slot)
            return error(409, "Stream-Upload abgebrochen")
        } finally {
            if (!ok) core.abortPipe(slot)
        }
    }

    private fun handleStreamDownload(r: Request): Response {
        val id = r.query["id"].orEmpty()
        val idx = r.query["idx"]?.toIntOrNull() ?: return error(400, "Dateiindex fehlt")
        val secret = r.query["secret"].orEmpty()
        val slot = try {
            core.openPipe(id, idx, secret, isSender = false)
        } catch (e: LanDropCore.Problem) {
            return error(e.status, e.message.orEmpty())
        }
        val safeName = LanDropCore.safeFileName(slot.file.name)
        val asciiName = safeName.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }.joinToString("")
        val utf8Name = URLEncoder.encode(safeName, "UTF-8").replace("+", "%20")
        val disposition = "attachment; filename=\"$asciiName\"; filename*=UTF-8''$utf8Name"
        val headers = NO_STORE + mapOf("Content-Disposition" to disposition)
        var finished = false
        return Response(
            status = 200,
            body = ByteArray(0),
            contentType = slot.file.mime,
            headers = headers,
            length = slot.file.size,
            stream = { out ->
                var written = 0L
                while (true) {
                    val chunk = slot.pull(STREAM_IO_MS) ?: throw IOException("Stream unterbrochen")
                    if (chunk === LanDropCore.PipeSlot.EOF) break
                    val len = chunk.len
                    out.write(chunk.data, 0, len)
                    slot.recycle(chunk)
                    written += len
                    core.noteStreamProgress(slot, len.toLong())
                }
                if (written != slot.file.size) {
                    throw IOException("Unvollständiger Stream ($written / ${slot.file.size})")
                }
                out.flush()
                finished = true
                core.finishPipeFile(slot)
            },
            onClose = {
                if (!finished) core.abortPipe(slot)
            },
        )
    }

    fun close() = core.closeAll()

    private fun error(status: Int, message: String) =
        Response.json(JSONObject().put("error", message), status, NO_STORE)

    companion object {
        const val API = "/api/drop"
        private const val MAX_JSON_REQUEST = 64 * 1024
        private const val STREAM_IO_MS = 45_000L
        private val JSON_ACTIONS = setOf(
            "join", "rename", "poll", "leave",
            "offer", "respond", "signal", "fallback", "complete", "cancel",
            "text",
        )
        private val NO_STORE = mapOf("Cache-Control" to "no-store", "Referrer-Policy" to "no-referrer")
        val PAGE_HEADERS = NO_STORE + mapOf(
            "Content-Security-Policy" to "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'",
            "X-Frame-Options" to "DENY",
        )
    }
}

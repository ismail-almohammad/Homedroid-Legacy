package dev.homedroid

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Local-LAN HTTP adapter and atomic file persistence for [CalendarCore] (`/api/calendar/...`).
 * Accessible without login from local network devices; blocked from public internet / Cloudflare.
 */
class CalendarStore(
    private val file: File,
    private val lanNetworks: () -> List<Cidr> = { emptyList() },
) {
    private val core = CalendarCore(
        initialJson = runCatching { if (file.isFile) file.readText() else "" }.getOrDefault(""),
        persist = { json -> writeAtomic(json) },
    )

    fun handle(r: Request): Response {
        if (!LanDropCore.isLocalRequest(r.remote, r.headers, lanNetworks())) {
            return error(403, "Der Kalender ist nur im lokalen Netzwerk erreichbar")
        }
        val rel = r.path.removePrefix("$API").trimStart('/')
        val seg = if (rel.isEmpty()) emptyList() else rel.split('/')
        if (r.method == "GET" && seg == listOf("events")) {
            val tag = core.etag()
            val hdrs = NO_STORE + ("ETag" to tag)
            if (r.headers["if-none-match"] == tag) return Response(304, ByteArray(0), "application/json", hdrs)
            return Response.json(core.listJson(), headers = hdrs)
        }
        if (r.method == "GET" && seg == listOf("export.ics")) {
            val bytes = core.exportIcs().toByteArray(Charsets.UTF_8)
            val hdrs = NO_STORE + ("Content-Disposition" to "attachment; filename=\"kalender.ics\"")
            return Response(200, bytes, "text/calendar; charset=utf-8", hdrs)
        }
        if (!AuthSecurity.browserAllowed(r.method, r.headers)) {
            return error(403, "Bitte den Kalender direkt über seine lokale Adresse öffnen")
        }
        return try {
            when {
                r.method == "POST" && seg == listOf("events") -> {
                    requireSmallJson(r)
                    val ev = core.create(r.json())
                    Response.json(JSONObject().put("event", ev.json()).put("revision", core.currentRevision()), 201, NO_STORE)
                }
                r.method == "PUT" && seg.size == 2 && seg[0] == "events" -> {
                    requireSmallJson(r)
                    val ev = core.update(seg[1], r.json())
                    Response.json(JSONObject().put("event", ev.json()).put("revision", core.currentRevision()), 200, NO_STORE)
                }
                r.method == "DELETE" && seg.size == 2 && seg[0] == "events" -> {
                    core.delete(seg[1])
                    Response.json(JSONObject().put("ok", true).put("revision", core.currentRevision()), 200, NO_STORE)
                }
                r.method == "POST" && seg == listOf("import") -> {
                    if (r.length !in 1..CalendarCore.MAX_ICS_BYTES.toLong()) {
                        return error(400, "Ungültige Kalenderdatei (max. 512 KB)")
                    }
                    Response.json(core.importIcs(String(r.body, Charsets.UTF_8)), 200, NO_STORE)
                }
                else -> error(404, "Unbekannter Kalender-Endpunkt")
            }
        } catch (e: CalendarCore.Problem) {
            error(e.status, e.message.orEmpty())
        } catch (_: JSONException) {
            error(400, "Ungültige JSON-Daten")
        } catch (_: IOException) {
            error(400, "Anfrage konnte nicht gelesen werden")
        }
    }

    private fun requireSmallJson(r: Request) {
        if (r.length !in 2..MAX_JSON_REQUEST.toLong() ||
            r.headers["content-type"]?.substringBefore(';')?.trim()?.equals("application/json", ignoreCase = true) != true) {
            throw CalendarCore.Problem(400, "Ungültige JSON-Anfrage")
        }
    }

    private fun writeAtomic(text: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun error(status: Int, message: String) =
        Response.json(JSONObject().put("error", message), status, NO_STORE)

    companion object {
        const val API = "/api/calendar"
        private const val MAX_JSON_REQUEST = 32 * 1024
        private val NO_STORE = mapOf("Cache-Control" to "no-store", "Referrer-Policy" to "no-referrer")
        val PAGE_HEADERS = NO_STORE + mapOf(
            "Content-Security-Policy" to "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'",
            "X-Frame-Options" to "DENY",
        )
    }
}

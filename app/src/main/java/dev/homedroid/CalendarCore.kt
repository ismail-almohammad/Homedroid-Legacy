package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Pure-JVM shared local calendar engine with atomic JSON serialization, ETag revisioning,
 * recurrence metadata, and RFC 5545 iCalendar (.ics) import/export.
 * Zero Android dependencies, zero extra processes, minimal memory footprint.
 */
class CalendarCore(
    initialJson: String = "",
    private val clock: () -> Long = System::currentTimeMillis,
    private val persist: (String) -> Unit = {},
) {
    class Problem(val status: Int, message: String) : RuntimeException(message)

    data class Event(
        val id: String,
        val title: String,
        val date: String,
        val endDate: String,
        val allDay: Boolean,
        val startTime: String,
        val endTime: String,
        val category: String,
        val repeat: String,
        val location: String,
        val note: String,
        val author: String,
        val updatedAt: Long,
    ) {
        fun json(): JSONObject = JSONObject()
            .put("id", id)
            .put("title", title)
            .put("date", date)
            .put("endDate", endDate)
            .put("allDay", allDay)
            .put("startTime", startTime)
            .put("endTime", endTime)
            .put("category", category)
            .put("repeat", repeat)
            .put("location", location)
            .put("note", note)
            .put("author", author)
            .put("updatedAt", updatedAt)
    }

    private val random = SecureRandom()
    private val events = LinkedHashMap<String, Event>()
    private var revision: Long = 1L

    init {
        if (initialJson.isNotBlank()) loadFromJson(initialJson)
    }

    @Synchronized fun currentRevision(): Long = revision

    @Synchronized fun etag(): String = "\"cal-$revision\""

    @Synchronized fun listJson(): JSONObject {
        val sorted = events.values.sortedWith(compareBy<Event>({ it.date }, { if (it.allDay) "" else it.startTime }, { it.title }))
        val arr = JSONArray()
        sorted.forEach { arr.put(it.json()) }
        return JSONObject().put("revision", revision).put("events", arr)
    }

    @Synchronized fun create(body: JSONObject): Event {
        if (events.size >= MAX_EVENTS) throw Problem(429, "Maximal $MAX_EVENTS Termine erreicht")
        var id = newId()
        while (id in events) id = newId()
        val ev = parseEvent(id, body, clock())
        events[id] = ev
        bumpAndPersist()
        return ev
    }

    @Synchronized fun update(id: String, body: JSONObject): Event {
        if (!ID_RE.matches(id) || id !in events) throw Problem(404, "Termin nicht gefunden")
        val ev = parseEvent(id, body, clock())
        events[id] = ev
        bumpAndPersist()
        return ev
    }

    @Synchronized fun delete(id: String) {
        if (!ID_RE.matches(id) || events.remove(id) == null) throw Problem(404, "Termin nicht gefunden")
        bumpAndPersist()
    }

    @Synchronized fun exportIcs(): String {
        val sb = StringBuilder(1024)
        sb.append("BEGIN:VCALENDAR\r\n")
        sb.append("VERSION:2.0\r\n")
        sb.append("PRODID:-//Homedroid//Kalender//DE\r\n")
        sb.append("CALSCALE:GREGORIAN\r\n")
        val sorted = events.values.sortedWith(compareBy<Event>({ it.date }, { it.startTime }))
        for (e in sorted) {
            sb.append("BEGIN:VEVENT\r\n")
            sb.append("UID:").append(e.id).append("@smarthome.local\r\n")
            if (e.allDay) {
                val dStart = e.date.replace("-", "")
                val dEndExcl = nextDayIso(e.endDate).replace("-", "")
                sb.append("DTSTART;VALUE=DATE:").append(dStart).append("\r\n")
                sb.append("DTEND;VALUE=DATE:").append(dEndExcl).append("\r\n")
            } else {
                val st = (e.startTime.ifEmpty { "09:00" }).replace(":", "") + "00"
                val et = (e.endTime.ifEmpty { addOneHour(e.startTime.ifEmpty { "09:00" }) }).replace(":", "") + "00"
                sb.append("DTSTART:").append(e.date.replace("-", "")).append('T').append(st).append("\r\n")
                sb.append("DTEND:").append(e.endDate.replace("-", "")).append('T').append(et).append("\r\n")
            }
            when (e.repeat) {
                "weekly" -> sb.append("RRULE:FREQ=WEEKLY\r\n")
                "monthly" -> sb.append("RRULE:FREQ=MONTHLY\r\n")
                "yearly" -> sb.append("RRULE:FREQ=YEARLY\r\n")
            }
            sb.append("SUMMARY:").append(icsEscape(e.title)).append("\r\n")
            if (e.location.isNotEmpty()) sb.append("LOCATION:").append(icsEscape(e.location)).append("\r\n")
            val desc = buildString {
                if (e.note.isNotEmpty()) append(e.note)
                if (e.author.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("Von: ").append(e.author)
                }
            }
            if (desc.isNotEmpty()) sb.append("DESCRIPTION:").append(icsEscape(desc)).append("\r\n")
            sb.append("CATEGORIES:").append(e.category).append("\r\n")
            sb.append("END:VEVENT\r\n")
        }
        sb.append("END:VCALENDAR\r\n")
        return sb.toString()
    }

    @Synchronized fun importIcs(raw: String): JSONObject {
        if (raw.length > MAX_ICS_BYTES) throw Problem(400, "Kalenderdatei zu groß (max. 512 KB)")
        // RFC 5545 unfold continuation lines
        val unfolded = raw.replace("\r\n ", "").replace("\r\n\t", "").replace("\n ", "").replace("\n\t", "")
        val lines = unfolded.split("\r\n", "\n")
        var inEvent = false
        var summary = ""
        var dtStart = ""
        var dtStartParams = ""
        var dtEnd = ""
        var location = ""
        var description = ""
        var rrule = ""
        var category = "allgemein"
        var added = 0
        var skipped = 0
        val existingKeys = events.values.mapTo(HashSet()) { "${it.title}|${it.date}|${it.startTime}" }

        fun flush() {
            val title = cleanText(icsUnescape(summary), 120)
            val parsedStart = parseIcsDateTime(dtStart, dtStartParams)
            if (title.isEmpty() || parsedStart == null) {
                if (summary.isNotEmpty() || dtStart.isNotEmpty()) skipped++
                return
            }
            val (date, allDay, startTime) = parsedStart
            val parsedEnd = parseIcsDateTime(dtEnd, dtStartParams)
            val endDate = if (parsedEnd != null) {
                val rawEnd = if (allDay && parsedEnd.first > date) prevDayIso(parsedEnd.first) else parsedEnd.first
                if (rawEnd >= date) rawEnd else date
            } else date
            val endTime = if (!allDay && parsedEnd != null && parsedEnd.third.isNotEmpty()) parsedEnd.third else ""
            val rep = when {
                "FREQ=WEEKLY" in rrule.uppercase() -> "weekly"
                "FREQ=MONTHLY" in rrule.uppercase() -> "monthly"
                "FREQ=YEARLY" in rrule.uppercase() -> "yearly"
                else -> "none"
            }
            val key = "$title|$date|$startTime"
            if (key in existingKeys || events.size >= MAX_EVENTS) {
                skipped++
                return
            }
            var id = newId()
            while (id in events) id = newId()
            val cat = category.lowercase().takeIf { it in CATEGORIES } ?: "allgemein"
            events[id] = Event(
                id = id,
                title = title,
                date = date,
                endDate = endDate,
                allDay = allDay,
                startTime = startTime,
                endTime = endTime,
                category = cat,
                repeat = rep,
                location = cleanText(icsUnescape(location), 120),
                note = cleanMultiline(icsUnescape(description), 1000),
                author = "",
                updatedAt = clock(),
            )
            existingKeys.add(key)
            added++
        }

        for (line in lines) {
            when {
                line.equals("BEGIN:VEVENT", ignoreCase = true) -> {
                    inEvent = true; summary = ""; dtStart = ""; dtStartParams = ""; dtEnd = ""
                    location = ""; description = ""; rrule = ""; category = "allgemein"
                }
                line.equals("END:VEVENT", ignoreCase = true) -> {
                    if (inEvent) flush()
                    inEvent = false
                }
                inEvent -> {
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val head = line.substring(0, colon)
                    val value = line.substring(colon + 1)
                    val prop = head.substringBefore(';').uppercase()
                    val params = head.substringAfter(';', "").uppercase()
                    when (prop) {
                        "SUMMARY" -> summary = value
                        "DTSTART" -> { dtStart = value; dtStartParams = params }
                        "DTEND" -> dtEnd = value
                        "LOCATION" -> location = value
                        "DESCRIPTION" -> description = value
                        "RRULE" -> rrule = value
                        "CATEGORIES" -> category = value.substringBefore(',').trim()
                    }
                }
            }
        }
        if (added > 0) bumpAndPersist()
        return JSONObject().put("ok", true).put("added", added).put("skipped", skipped).put("revision", revision)
    }

    private fun bumpAndPersist() {
        revision++
        persist(serialize())
    }

    private fun serialize(): String {
        val arr = JSONArray()
        events.values.forEach { arr.put(it.json()) }
        return JSONObject().put("revision", revision).put("events", arr).toString()
    }

    private fun loadFromJson(raw: String) {
        try {
            val root = JSONObject(raw)
            revision = root.optLong("revision", 1L).coerceAtLeast(1L)
            val arr = root.optJSONArray("events") ?: return
            for (i in 0 until minOf(arr.length(), MAX_EVENTS)) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").takeIf { ID_RE.matches(it) } ?: continue
                runCatching { parseEvent(id, o, o.optLong("updatedAt", 0L)) }.getOrNull()?.let { events[id] = it }
            }
        } catch (_: Exception) {
            // Corrupt file is ignored cleanly so calendar still boots
        }
    }

    private fun parseEvent(id: String, body: JSONObject, updatedAt: Long): Event {
        val title = cleanText(body.optString("title", ""), 120)
        if (title.isEmpty()) throw Problem(400, "Bitte einen Titel eingeben")
        val date = body.optString("date", "").trim()
        if (!isValidIsoDate(date)) throw Problem(400, "Ungültiges Datum (JJJJ-MM-TT)")
        val rawEnd = body.optString("endDate", "").trim().ifEmpty { date }
        if (!isValidIsoDate(rawEnd)) throw Problem(400, "Ungültiges Enddatum")
        val endDate = if (rawEnd < date) throw Problem(400, "Enddatum liegt vor dem Startdatum") else rawEnd
        val allDay = body.optBoolean("allDay", true)
        val startTime = if (allDay) "" else body.optString("startTime", "").trim().also {
            if (it.isNotEmpty() && !isValidTime(it)) throw Problem(400, "Ungültige Startzeit (HH:MM)")
        }
        val endTime = if (allDay) "" else body.optString("endTime", "").trim().also {
            if (it.isNotEmpty() && !isValidTime(it)) throw Problem(400, "Ungültige Endzeit (HH:MM)")
        }
        if (!allDay && endDate == date && startTime.isNotEmpty() && endTime.isNotEmpty() && endTime < startTime) {
            throw Problem(400, "Endzeit liegt vor der Startzeit")
        }
        val category = body.optString("category", "allgemein").trim().lowercase().takeIf { it in CATEGORIES } ?: "allgemein"
        val repeat = body.optString("repeat", "none").trim().lowercase().takeIf { it in REPEATS } ?: "none"
        val location = cleanText(body.optString("location", ""), 120)
        val note = cleanMultiline(body.optString("note", ""), 1000)
        val author = cleanText(body.optString("author", ""), 40)
        return Event(id, title, date, endDate, allDay, startTime, endTime, category, repeat, location, note, author, updatedAt)
    }

    private fun newId(): String = ByteArray(8).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val MAX_EVENTS = 1000
        const val MAX_ICS_BYTES = 512 * 1024
        private val ID_RE = Regex("[0-9a-f]{16}")
        private val DATE_RE = Regex("(\\d{4})-(\\d{2})-(\\d{2})")
        private val TIME_RE = Regex("([01]\\d|2[0-3]):([0-5]\\d)")
        val CATEGORIES = setOf("allgemein", "familie", "arbeit", "wichtig", "geburtstag")
        val REPEATS = setOf("none", "weekly", "monthly", "yearly")

        fun isValidIsoDate(s: String): Boolean {
            val m = DATE_RE.matchEntire(s) ?: return false
            val y = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val d = m.groupValues[3].toInt()
            if (y !in 1970..2199 || mo !in 1..12) return false
            return d in 1..daysInMonth(y, mo)
        }

        fun isValidTime(s: String): Boolean = TIME_RE.matches(s)

        fun daysInMonth(year: Int, month: Int): Int = when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0) 29 else 28
            else -> 0
        }

        fun nextDayIso(date: String): String {
            val m = DATE_RE.matchEntire(date) ?: return date
            var y = m.groupValues[1].toInt()
            var mo = m.groupValues[2].toInt()
            var d = m.groupValues[3].toInt() + 1
            if (d > daysInMonth(y, mo)) {
                d = 1; mo++
                if (mo > 12) { mo = 1; y++ }
            }
            return "%04d-%02d-%02d".format(y, mo, d)
        }

        fun prevDayIso(date: String): String {
            val m = DATE_RE.matchEntire(date) ?: return date
            var y = m.groupValues[1].toInt()
            var mo = m.groupValues[2].toInt()
            var d = m.groupValues[3].toInt() - 1
            if (d < 1) {
                mo--
                if (mo < 1) { mo = 12; y-- }
                d = daysInMonth(y, mo)
            }
            return "%04d-%02d-%02d".format(y, mo, d)
        }

        private fun addOneHour(hhmm: String): String {
            val m = TIME_RE.matchEntire(hhmm) ?: return "10:00"
            val h = (m.groupValues[1].toInt() + 1).coerceAtMost(23)
            val mi = m.groupValues[2].toInt()
            return "%02d:%02d".format(h, mi)
        }

        private fun parseIcsDateTime(raw: String, params: String): Triple<String, Boolean, String>? {
            val v = raw.trim().removeSuffix("Z")
            if (v.length == 8 && v.all(Char::isDigit)) {
                val iso = "${v.substring(0, 4)}-${v.substring(4, 6)}-${v.substring(6, 8)}"
                return if (isValidIsoDate(iso)) Triple(iso, true, "") else null
            }
            if (v.length >= 13 && v[8] == 'T') {
                val dPart = v.substring(0, 8)
                val tPart = v.substring(9, 13)
                if (!dPart.all(Char::isDigit) || !tPart.all(Char::isDigit)) return null
                val iso = "${dPart.substring(0, 4)}-${dPart.substring(4, 6)}-${dPart.substring(6, 8)}"
                val tm = "${tPart.substring(0, 2)}:${tPart.substring(2, 4)}"
                val allDay = "VALUE=DATE" in params
                return if (isValidIsoDate(iso) && isValidTime(tm)) Triple(iso, allDay, if (allDay) "" else tm) else null
            }
            return null
        }

        private fun cleanText(s: String, max: Int): String =
            s.replace(Regex("[\\x00-\\x1f\\x7f\\u202a-\\u202e\\u2066-\\u2069]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(max)

        private fun cleanMultiline(s: String, max: Int): String =
            s.replace("\r\n", "\n")
                .replace("\r", "\n")
                .replace(Regex("[\\x00-\\x09\\x0b-\\x1f\\x7f\\u202a-\\u202e\\u2066-\\u2069]"), "")
                .trim()
                .take(max)

        private fun icsEscape(s: String): String = s
            .replace("\\", "\\\\")
            .replace("\n", "\\n")
            .replace(",", "\\,")
            .replace(";", "\\;")

        private fun icsUnescape(s: String): String = s
            .replace("\\n", "\n")
            .replace("\\N", "\n")
            .replace("\\,", ",")
            .replace("\\;", ";")
            .replace("\\\\", "\\")
    }
}

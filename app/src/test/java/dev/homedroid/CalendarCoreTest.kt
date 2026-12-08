package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class CalendarCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun req(
        method: String,
        path: String,
        remote: String = "192.168.0.104",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
    ): Request = Request(
        method = method,
        path = path,
        query = emptyMap(),
        headers = headers,
        input = ByteArrayInputStream(body),
        length = body.size.toLong(),
        remote = remote,
    )

    @Test fun crudSortingAndValidationWorkCorrectly() {
        var saved = ""
        val core = CalendarCore(clock = { 1_700_000_000_000L }, persist = { saved = it })
        assertEquals(1L, core.currentRevision())

        val e1 = core.create(JSONObject()
            .put("title", "Zahnarzt")
            .put("date", "2026-12-10")
            .put("allDay", false)
            .put("startTime", "10:30")
            .put("endTime", "11:15")
            .put("category", "wichtig")
            .put("location", "Marktplatz 4")
            .put("author", "Ismail"))
        assertEquals(2L, core.currentRevision())
        assertTrue(saved.contains("Zahnarzt"))

        val e2 = core.create(JSONObject()
            .put("title", "Schaltjahr-Termin")
            .put("date", "2028-02-29")
            .put("allDay", true)
            .put("category", "familie")
            .put("repeat", "yearly"))
        assertEquals("2028-02-29", e2.date)
        assertEquals("yearly", e2.repeat)

        val e0 = core.create(JSONObject()
            .put("title", "Morgensport")
            .put("date", "2026-12-10")
            .put("allDay", true)
            .put("category", "unknown-cat"))
        assertEquals("allgemein", e0.category)

        // All-day event sorts before timed event on the same date
        val listed = core.listJson().getJSONArray("events")
        assertEquals(3, listed.length())
        assertEquals("Morgensport", listed.getJSONObject(0).getString("title"))
        assertEquals("Zahnarzt", listed.getJSONObject(1).getString("title"))
        assertEquals("Schaltjahr-Termin", listed.getJSONObject(2).getString("title"))

        // Update
        val updated = core.update(e1.id, JSONObject()
            .put("title", "Zahnarzt verschoben")
            .put("date", "2026-12-11")
            .put("allDay", false)
            .put("startTime", "14:00")
            .put("endTime", "14:45")
            .put("category", "wichtig"))
        assertEquals("Zahnarzt verschoben", updated.title)
        assertEquals("2026-12-11", updated.date)

        // Reject invalid dates & blank title
        val invalidPayloads = listOf(
            JSONObject().put("title", "   ").put("date", "2026-12-10"),
            JSONObject().put("title", "Kein Schaltjahr").put("date", "2026-02-29"),
            JSONObject().put("title", "Ende vor Start").put("date", "2026-12-12").put("endDate", "2026-12-10"),
            JSONObject().put("title", "Falsche Zeit").put("date", "2026-12-10").put("allDay", false).put("startTime", "25:99"),
        )
        for (bad in invalidPayloads) {
            val threw = runCatching { core.create(bad) }.exceptionOrNull()
            assertTrue("Expected 400 Problem for $bad", threw is CalendarCore.Problem && threw.status == 400)
        }

        // Delete & 404
        core.delete(e0.id)
        assertEquals(2, core.listJson().getJSONArray("events").length())
        val notFound = runCatching { core.delete(e0.id) }.exceptionOrNull()
        assertTrue(notFound is CalendarCore.Problem && notFound.status == 404)
    }

    @Test fun icsExportAndImportRoundTripWithDeduplication() {
        val core = CalendarCore(clock = { 1_700_000_000_000L })
        core.create(JSONObject()
            .put("title", "Wocheneinkauf, Markt")
            .put("date", "2026-12-08")
            .put("endDate", "2026-12-08")
            .put("allDay", false)
            .put("startTime", "17:30")
            .put("endTime", "18:30")
            .put("category", "familie")
            .put("repeat", "weekly")
            .put("location", "Rewe; Mitte")
            .put("note", "Milch\nBrot"))
        core.create(JSONObject()
            .put("title", "Urlaub")
            .put("date", "2026-12-20")
            .put("endDate", "2026-12-22")
            .put("allDay", true)
            .put("category", "familie"))

        val ics = core.exportIcs()
        assertTrue(ics.startsWith("BEGIN:VCALENDAR\r\n"))
        assertTrue(ics.contains("RRULE:FREQ=WEEKLY\r\n"))
        assertTrue(ics.contains("DTSTART;VALUE=DATE:20261220\r\n"))
        assertTrue(ics.contains("DTEND;VALUE=DATE:20261223\r\n"))
        assertTrue(ics.contains("SUMMARY:Wocheneinkauf\\, Markt\r\n"))

        // Import into a fresh instance
        val restored = CalendarCore(clock = { 1_700_000_000_000L })
        val first = restored.importIcs(ics)
        assertEquals(2, first.getInt("added"))
        assertEquals(0, first.getInt("skipped"))

        // Re-importing the exact same .ics deduplicates cleanly
        val second = restored.importIcs(ics)
        assertEquals(0, second.getInt("added"))
        assertEquals(2, second.getInt("skipped"))

        val events = restored.listJson().getJSONArray("events")
        assertEquals("Wocheneinkauf, Markt", events.getJSONObject(0).getString("title"))
        assertEquals("weekly", events.getJSONObject(0).getString("repeat"))
        assertEquals("2026-12-22", events.getJSONObject(1).getString("endDate"))
        assertTrue(events.getJSONObject(1).getBoolean("allDay"))
    }

    @Test fun storePersistsAtomicallyEnforcesLanOnlyAndSupportsEtag304() {
        val file = File(tmp.root, "calendar-events.json")
        val store = CalendarStore(file)

        // Blocked from public internet and Cloudflare Tunnel
        val pubRes = store.handle(req("GET", "/api/calendar/events", remote = "8.8.8.8"))
        assertEquals(403, pubRes.status)
        val cfRes = store.handle(req("GET", "/api/calendar/events", remote = "127.0.0.1", headers = mapOf("cf-connecting-ip" to "1.2.3.4")))
        assertEquals(403, cfRes.status)

        // Initial GET returns ETag, matching If-None-Match returns 304 Not Modified
        val list1 = store.handle(req("GET", "/api/calendar/events"))
        assertEquals(200, list1.status)
        val etag1 = list1.headers["ETag"]!!
        val notMod = store.handle(req("GET", "/api/calendar/events", headers = mapOf("if-none-match" to etag1)))
        assertEquals(304, notMod.status)

        // Write without X-Homedroid-Request header is rejected (CSRF protection)
        val payload = JSONObject().put("title", "Arzttermin").put("date", "2026-12-15").toString().toByteArray()
        val csrfBlocked = store.handle(req("POST", "/api/calendar/events", headers = mapOf("content-type" to "application/json"), body = payload))
        assertEquals(403, csrfBlocked.status)

        // Authorized local LAN write (no dashboard cookie needed!) succeeds and persists to disk
        val created = store.handle(req(
            method = "POST",
            path = "/api/calendar/events",
            headers = mapOf("content-type" to "application/json", "x-homedroid-request" to "1"),
            body = payload,
        ))
        assertEquals(201, created.status)
        assertTrue(file.isFile)
        assertFalse(File(tmp.root, "calendar-events.json.tmp").exists())

        // Reloading from disk preserves the saved event
        val reloaded = CalendarStore(file)
        val list2 = reloaded.handle(req("GET", "/api/calendar/events"))
        assertEquals(200, list2.status)
        val arr = JSONObject(String(list2.body)).getJSONArray("events")
        assertEquals(1, arr.length())
        assertEquals("Arzttermin", arr.getJSONObject(0).getString("title"))

        // Export .ics returns text/calendar
        val icsRes = reloaded.handle(req("GET", "/api/calendar/export.ics"))
        assertEquals(200, icsRes.status)
        assertTrue(icsRes.contentType.startsWith("text/calendar"))
        assertTrue(String(icsRes.body).contains("SUMMARY:Arzttermin"))
    }
}

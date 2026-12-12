package com.doloh.marstekwidget.outage

import com.doloh.marstekwidget.testutil.Fixtures
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate

/**
 * Second sources after the ua-outages aggregate disappeared (26.11.2026): DTEK mirror outage-data-ua and the
 * Kharkivoblenergo Telegram channel; regions try their sources in order. Same cases as server
 * tests/test_outage_fallback.py (keep in sync).
 */
class OutageFallbackTest {
    private val today = LocalDate.of(2026, 12, 1)
    private val day = 1796076000L // 2026-12-01 00:00 Kyiv

    private class FakeFetcher(private val routes: Map<String, () -> HttpResponse>) : HttpFetcher {
        val urls = mutableListOf<String>()
        override fun get(url: String, headers: Map<String, String>): HttpResponse {
            urls += url
            return routes[url]?.invoke() ?: throw IOException("no route $url")
        }
    }

    private fun ok(body: String) = { HttpResponse(200, body, null, null) }

    private fun mirror(groups: Map<String, Map<String, String>>, ok: Boolean = true, update: String = "01.12.2026 10:27"): String {
        val byGroup = JSONObject()
        for ((g, hours) in groups) byGroup.put(g, JSONObject(hours))
        return JSONObject()
            .put("lastUpdateStatus", JSONObject().put("ok", ok))
            .put("fact", JSONObject().put("data", JSONObject().put(day.toString(), byGroup)).put("update", update).put("today", day))
            .toString()
    }

    private fun allYes() = (1..24).associate { "$it" to "yes" }.toMutableMap()

    private fun windows(s: OutageSchedule, maybe: Boolean = false) =
        s.windows.filter { it.maybe == maybe }.map { "%02d:%02d".format(it.start.hour, it.start.minute) to "%02d:%02d".format(it.end.hour, it.end.minute) }

    private fun mirrorSchedule(region: String, queue: String, body: String): OutageSchedule {
        val source = OfficialSources.listFor(region).filterIsInstance<OfficialSource.DtekMirror>().single()
        return OfficialOutageProvider(FakeFetcher(mapOf(source.url to ok(body)))).fetchFrom(source, queue, today)
    }

    // --- DTEK mirror ---

    @Test
    fun hourCellsToWindows() {
        val hours = allYes().apply { putAll(mapOf("9" to "no", "10" to "no", "11" to "first", "18" to "second", "19" to "no", "24" to "no")) }
        val body = mirror(mapOf("GPV1.1" to hours))
        val s = mirrorSchedule("odesa", "1.1", body)
        assertEquals(listOf("08:00" to "10:30", "17:30" to "19:00", "23:00" to "00:00"), windows(s))
        assertEquals(listOf(today), s.publishedDates)
        assertEquals("2026-12-01T10:27:00+02:00", s.updatedAt)
        assertEquals(OutageSourceKind.DTEK_MIRROR, s.source)
        assertTrue(DtekMirrorParser.parse(body).ok) // not stale
    }

    @Test
    fun maybeCellsAndNoOutageDay() {
        val hours = allYes().apply { putAll(mapOf("7" to "maybe", "8" to "mfirst")) }
        val s = mirrorSchedule("odesa", "2.2", mirror(mapOf("GPV2.2" to hours, "GPV1.1" to emptyMap())))
        assertEquals(emptyList<Pair<String, String>>(), windows(s))
        assertEquals(listOf("06:00" to "07:30"), windows(s, maybe = true))
        assertFalse(s.isEmpty) // published, just no definite outage
    }

    @Test
    fun cekGroupsLiveInDniproFileWithOffset() {
        val cek = (1..24).associate { "$it" to if (it == 5) "no" else "yes" }
        val dnem = (1..24).associate { "$it" to if (it == 20) "no" else "yes" }
        val body = mirror(mapOf("GPV1.1" to dnem, "GPV1001.1" to cek))
        val cekSource = OfficialSources.listFor("dnipro-cek").filterIsInstance<OfficialSource.DtekMirror>().single()
        val fetcher = FakeFetcher(mapOf(cekSource.url to ok(body)))
        val provider = OfficialOutageProvider(fetcher)
        assertEquals(listOf("04:00" to "05:00"), windows(provider.fetchFrom(cekSource, "1.1", today)))
        val dnipro = OfficialSources.listFor("dnipro").filterIsInstance<OfficialSource.DtekMirror>().single()
        assertEquals(listOf("19:00" to "20:00"), windows(provider.fetchFrom(dnipro, "1.1", today)))
        assertTrue(fetcher.urls[0].endsWith("/data/dnipro.json"))
    }

    @Test
    fun mirrorNotRefreshedIsStaleAndEmptyDataIsUnpublished() {
        val stale = mirror(mapOf("GPV1.1" to mapOf("1" to "no")), ok = false)
        assertFalse(DtekMirrorParser.parse(stale).ok)
        assertEquals(listOf("00:00" to "01:00"), windows(mirrorSchedule("odesa", "1.1", stale))) // still used
        val empty = JSONObject()
            .put("lastUpdateStatus", JSONObject().put("ok", true))
            .put("fact", JSONObject().put("data", JSONArray()).put("update", "01.12.2026 00:47"))
            .toString()
        assertTrue(mirrorSchedule("odesa", "1.1", empty).publishedDates.isEmpty())
    }

    @Test
    fun unknownQueueAndRealFixture() {
        val payload = Fixtures.text("outage_data_ua_kyiv_region.json")
        val parsed = DtekMirrorParser.parse(payload)
        assertEquals((1..6).flatMap { listOf("$it.1", "$it.2") }, parsed.days.groups)
        assertTrue(parsed.ok)
        val s = mirrorSchedule("kyiv-region", "3.1", payload)
        assertEquals(listOf("00:00" to "02:00", "08:30" to "13:30", "18:30" to "23:30"), windows(s))
        val missing = runCatching { mirrorSchedule("kyiv-region", "9.1", payload) }.exceptionOrNull()
        assertTrue(missing is OutageSourceException)
    }

    // --- Kharkivoblenergo Telegram ---

    private val page = Fixtures.text("kharkiv_telegram.html")

    @Test
    fun realChannelPage() {
        val days = OblenergoParsers.kharkivTelegram(page, today)
        assertTrue(today in days.days.keys)
        // «3.1 01:30-05:00; 08:30-15:30; 19:00-24:00»
        assertEquals(listOf("01:30" to "05:00", "08:30" to "15:30", "19:00" to "00:00"),
            windows(days.toSchedule(OutageSourceKind.KHARKIV_TG, "3.1", today)))
        assertEquals(listOf("06:00" to "08:30", "12:00" to "19:00"),
            windows(days.toSchedule(OutageSourceKind.KHARKIV_TG, "6.2", today)))
        // through the chain: the Telegram channel is kharkiv's first source
        val chained = OutageProviderChain.standard(FakeFetcher(mapOf(OblenergoParsers.KHARKIV_TG_URL to ok(page))))
            .fetch("kharkiv", "3.1", today)
        assertEquals(OutageSourceKind.KHARKIV_TG, chained.schedule!!.source)
        assertEquals("Харківобленерго (Telegram)", chained.schedule!!.source.displayName)
    }

    @Test
    fun pageWithoutMessagesFails() {
        val error = runCatching { OblenergoParsers.kharkivTelegram("<html></html>", today) }.exceptionOrNull()
        assertTrue(error is OutageSourceException)
    }

    // --- source order ---

    private fun tags(id: String) = OfficialSources.chainTags(OutageRegions.byId(id)!!)

    @Test
    fun regionSourcesInOrder() {
        assertEquals(listOf("YASNO", "dtek-mirror", "ua-outages"), tags("kyiv"))
        assertEquals(listOf("dtek-mirror", "ua-outages"), tags("kyiv-region"))
        assertEquals(listOf("dtek-mirror", "ua-outages"), tags("odesa"))
        assertEquals(listOf("kharkiv-tg", "Kharkiv", "ua-outages"), tags("kharkiv"))
        assertEquals(listOf("LOE", "ua-outages"), tags("lviv"))
        assertEquals(listOf("zakarpattia", "ua-outages"), tags("zakarpattia"))
        assertEquals(listOf("mykolaiv", "ua-outages"), tags("mykolaiv"))
        assertEquals(emptyList<String>(), tags("vinnytsia"))
        assertEquals("ДТЕК (дзеркало outage-data-ua)", OutageSourceKind.DTEK_MIRROR.displayName)
    }

    @Test
    fun queueListsWithoutAggregate() {
        val kyiv = OutageRegions.byId("kyiv")!!.defaultQueues
        assertEquals("60.1", kyiv.last())
        assertEquals(60, kyiv.size)
        assertEquals("18.1", OutageRegions.byId("dnipro")!!.defaultQueues.last())
        assertEquals("6.2", OutageRegions.byId("odesa")!!.defaultQueues.last())
        assertEquals(listOf(OfficialSource.DtekMirror("kyiv-region")), OfficialSources.listFor("kyiv-region"))
        // the queue picker reads the mirror's group list when the first source (YASNO) has none
        val hours = mapOf("1" to "yes")
        val body = mirror((1..60).associate { "GPV$it.1" to hours })
        val groups = OfficialOutageProvider(FakeFetcher(mapOf(DtekMirrorParser.urlFor("kyiv") to ok(body))))
            .groups(OutageRegions.byId("kyiv")!!, today)
        assertEquals(OutageRegions.KYIV_QUEUES, groups)
    }

    @Test
    fun mirrorOriginalRepoThenCdn() {
        val hours = allYes().apply { put("20", "no") }
        val urls = DtekMirrorParser.urlsFor("kyiv-region")
        assertEquals(listOf(
            "https://raw.githubusercontent.com/uapowerguardkit/outage-data-ua/main/data/kyiv-region.json",
            "https://cdn.jsdelivr.net/gh/uapowerguardkit/outage-data-ua@main/data/kyiv-region.json"), urls)
        val fetcher = FakeFetcher(mapOf(
            urls[0] to { HttpResponse(404, "404: Not Found", null, null) },
            urls[1] to ok(mirror(mapOf("GPV2.1" to hours))),
        ))
        val result = OutageProviderChain.standard(fetcher).fetch("kyiv-region", "2.1", today)
        assertEquals(OutageSourceKind.DTEK_MIRROR, result.schedule!!.source)
        assertEquals(urls, fetcher.urls.take(2))
    }

    @Test
    fun secondSourceUsedWhenFirstFails() {
        val hours = allYes().apply { putAll(mapOf("21" to "no", "22" to "no")) }
        val fetcher = FakeFetcher(mapOf(
            OfficialSource.Yasno(25, 902).url to { HttpResponse(503, null, null, null) },
            DtekMirrorParser.urlFor("kyiv") to ok(mirror(mapOf("GPV1.1" to hours))),
        ))
        val result = OutageProviderChain.standard(fetcher).fetch("kyiv", "1.1", today)
        assertEquals(OutageSourceKind.DTEK_MIRROR, result.schedule!!.source)
        assertEquals(listOf("YASNO: HTTP 503"), result.notes)
        assertEquals("20:00" to "22:00", windows(result.schedule!!).first())
        assertTrue(fetcher.urls.none { it == UaOutagesParser.URL })
    }

    @Test
    fun allSourcesDownGivesNoScheduleSoTheCacheIsKept() {
        // OutageRepository / ExtraScheduleRepository keep the last good schedule when the chain returns none
        val result = OutageProviderChain.standard(FakeFetcher(emptyMap())).fetch("odesa", "1.1", today)
        assertNull(result.schedule)
        assertEquals(2, result.notes.size)
        assertTrue(result.notes[0].startsWith("dtek-mirror:"))
        assertTrue(result.notes[1].startsWith("ua-outages:"))
    }
}

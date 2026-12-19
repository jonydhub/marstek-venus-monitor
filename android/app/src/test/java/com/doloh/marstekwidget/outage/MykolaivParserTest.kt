package com.doloh.marstekwidget.outage

import com.doloh.marstekwidget.domain.OutageSourceLinks
import com.doloh.marstekwidget.testutil.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDate
import java.time.ZonedDateTime

/**
 * Mykolaivoblenergo JSON API. Same fixtures (live 2026-12-12 08:38 Kyiv) and the same expected windows as server
 * tests/test_mykolaiv.py (keep in sync).
 */
class MykolaivParserTest {
    private val today = LocalDate.of(2026, 12, 12)
    private val groups = (1..6).flatMap { listOf("$it.1", "$it.2") }
    private val queues = MykolaivParser.parseQueues(Fixtures.text("mykolaiv_queues.json"))
    private val slots = MykolaivParser.parseSlots(Fixtures.text("mykolaiv_time_series.json"))
    private val active = Fixtures.text("mykolaiv_active.json")

    private fun o(a: Int, b: Int) = DaySlot(a, b)
    private fun p(a: Int, b: Int) = DaySlot(a, b, maybe = true)
    private fun at(h: Int, m: Int = 0, day: Int = 12) = ZonedDateTime.of(2026, 12, day, h, m, 0, 0, KYIV)

    private val live = mapOf(
        "1.1" to listOf(p(570, 600), o(600, 750), p(750, 780), p(990, 1020), o(1020, 1170), p(1170, 1200), p(1410, 1440)),
        "2.1" to listOf(p(360, 390), o(390, 540), p(540, 570), p(780, 810), o(810, 960), p(960, 990),
            p(1200, 1230), o(1230, 1320), p(1320, 1350)),
        "3.1" to listOf(p(0, 30), p(780, 810), o(810, 960), p(960, 990), p(1200, 1230), o(1230, 1380), p(1380, 1410)),
        "3.2" to listOf(p(690, 720), o(720, 960), p(960, 990)),
        "4.2" to listOf(p(360, 390), o(390, 540), p(540, 570), p(1410, 1440)),
    )

    private fun cell(queue: Int, slot: Int, type: String = "OFF") =
        """{"time_series_id":$slot,"outage_queue_id":$queue,"type":"$type","updated_at":"2026-12-11T20:07:46.000000Z"}"""

    private fun day(from: String, vararg cells: String) = """{"id":1,"from":"$from","to":"$from","series":[${cells.joinToString(",")}]}"""
    private fun parse(vararg days: String) = MykolaivParser.parseActive("[${days.joinToString(",")}]", queues, slots)

    @Test
    fun lists() {
        assertEquals(groups, queues.values.sortedWith(compareBy({ MykolaivParser.groupKey(it)[0] }, { MykolaivParser.groupKey(it)[1] })))
        assertEquals(listOf("1.1", "2.1", "6.2"), listOf(queues[14], queues[16], queues[27]))
        assertEquals(48, slots.size)
        assertEquals(listOf(0 to 30, 390 to 420, 1410 to 1440), listOf(slots[1], slots[14], slots[48]))
    }

    @Test
    fun liveDayAllQueues() {
        val days = MykolaivParser.parseActive(active, queues, slots)
        assertEquals(groups, days.groups)
        assertEquals(listOf(today), days.days.keys.toList()) // from 2026-12-11T22:00Z = 00:00 Kyiv
        assertEquals("2026-12-11T22:07:46+02:00", days.updatedAt)
        val day = days.days.getValue(today)
        for ((group, expected) in live) assertEquals(group, DayEntry('s', expected), day[group])
        assertTrue(groups.all { day.getValue(it).status == 's' })
    }

    /** 19.12.2026: new type POSSIBLE_OUTAGE («Відключення можливе») — maybe; before the fix the whole region was empty. */
    @Test
    fun possibleOutageIsMaybeLive20261219() {
        val days = MykolaivParser.parseActive(Fixtures.text("mykolaiv_active_2026-12-19.json"), queues, slots)
        val day = days.days.getValue(LocalDate.of(2026, 12, 19))
        assertEquals(groups, day.keys.sortedWith(compareBy({ MykolaivParser.groupKey(it)[0] }, { MykolaivParser.groupKey(it)[1] })))
        assertEquals(DayEntry('s', listOf(p(120, 360), p(480, 720), p(840, 1080), p(1200, 1230), o(1230, 1290), p(1290, 1440))),
            day["2.1"])
    }

    @Test
    fun scheduleWindowsAndMaybe() {
        val s = MykolaivParser.parseActive(active, queues, slots).toSchedule(OutageSourceKind.MYKOLAIV, "2.1", today)
        assertEquals(listOf(today), s.publishedDates)
        assertEquals(listOf(at(6, 30) to at(9), at(13, 30) to at(16), at(20, 30) to at(22)),
            s.windows.filter { !it.maybe }.map { it.start to it.end })
        assertEquals(listOf(at(6) to at(6, 30), at(9) to at(9, 30), at(13) to at(13, 30), at(16) to at(16, 30),
            at(20) to at(20, 30), at(22) to at(22, 30)), s.windows.filter { it.maybe }.map { it.start to it.end })
        val last = MykolaivParser.parseActive(active, queues, slots).toSchedule(OutageSourceKind.MYKOLAIV, "1.1", today).windows.last()
        assertEquals(at(23, 30) to at(0, day = 13), last.start to last.end)
        assertTrue(last.maybe)
    }

    @Test
    fun sureOffIsOffEnableIsPower() {
        val days = parse(day("2026-12-11T22:00:00.000000Z", cell(16, 1, "SURE_OFF"), cell(16, 2, "SURE_OFF"),
            cell(16, 3, "ENABLE"), cell(16, 4, "PROBABLY_OFF"), cell(16, 5, "OFF"), cell(16, 5, "PROBABLY_OFF")))
        assertEquals(DayEntry('s', listOf(o(0, 60), p(90, 120), o(120, 150))), days.days.getValue(today)["2.1"])
    }

    @Test
    fun twoDaysAndPublishedWithoutOutages() {
        val days = parse(day("2026-12-11T22:00:00.000000Z", cell(16, 14), cell(14, 20)),
            day("2026-12-12T22:00:00.000000Z", cell(14, 1, "PROBABLY_OFF")))
        val tomorrow = today.plusDays(1)
        assertEquals(listOf(today, tomorrow), days.days.keys.toList())
        assertEquals(DayEntry('n', emptyList()), days.days.getValue(tomorrow)["2.1"])
        assertEquals(DayEntry('s', listOf(p(0, 30))), days.days.getValue(tomorrow)["1.1"])
        val s = days.toSchedule(OutageSourceKind.MYKOLAIV, "2.1", today)
        assertEquals(listOf(today, tomorrow), s.publishedDates)
        assertEquals(listOf(at(6, 30) to at(7)), s.windows.map { it.start to it.end })
        val empty = parse(day("2026-12-11T22:00:00.000000Z")).toSchedule(OutageSourceKind.MYKOLAIV, "2.1", today)
        assertEquals(listOf(today), empty.publishedDates) // published day without outages
        assertTrue(empty.windows.isEmpty())
    }

    @Test
    fun emptyArrayIsNotPublished() {
        val s = MykolaivParser.parseActive("[]", queues, slots).toSchedule(OutageSourceKind.MYKOLAIV, "2.1", today)
        assertTrue(s.isEmpty)
    }

    @Test
    fun utcToKyivDayBoundaries() {
        assertEquals(listOf(LocalDate.of(2026, 7, 15)), parse(day("2026-07-14T21:00:00.000000Z", cell(16, 48))).days.keys.toList())
        assertEquals(listOf(LocalDate.of(2026, 12, 13)), parse(day("2026-12-12T22:00:00Z", cell(16, 1))).days.keys.toList())
        val dstDay = LocalDate.of(2026, 10, 25) // 25 h: slots are wall-clock minutes of that Kyiv day
        val dst = parse(day("2026-10-24T21:00:00Z", cell(16, 13)))
        assertEquals(DayEntry('s', listOf(o(360, 390))), dst.days.getValue(dstDay)["2.1"])
        val w = dst.toSchedule(OutageSourceKind.MYKOLAIV, "2.1", dstDay).windows.single()
        assertEquals("2026-10-25T06:00+02:00[Europe/Kyiv]", w.start.toString())
        assertEquals("2026-10-25T06:30+02:00[Europe/Kyiv]", w.end.toString())
        val old = parse(day("2026-12-10T22:00:00Z", cell(16, 1))).toSchedule(OutageSourceKind.MYKOLAIV, "2.1", today)
        assertTrue(old.isEmpty) // yesterday's element is not shown
    }

    @Test
    fun unknownQueueIdsIgnoredUnreadableCellsHideTheGroup() {
        val days = parse(day("2026-12-11T22:00:00Z", cell(99, 1), cell(16, 2), cell(14, 3, "STRANGE"), cell(15, 77)))
        val d = days.days.getValue(today)
        assertEquals(DayEntry('s', listOf(o(30, 60))), d["2.1"])
        assertEquals(DayEntry('u', emptyList()), d["1.1"]) // unknown type
        assertEquals(DayEntry('u', emptyList()), d["1.2"]) // unknown time slot
        assertEquals(groups, days.groups)
        assertTrue(days.toSchedule(OutageSourceKind.MYKOLAIV, "1.1", today).isEmpty)
    }

    @Test
    fun malformedResponsesFail() {
        for (bad in listOf("""{"data":[]}""", "[1]", """[{"from":"x","series":[]}]""", """[{"from":"2026-12-11T22:00:00Z"}]""",
            "[" + day("2026-12-11T22:00:00Z", """{"outage_queue_id":"16","time_series_id":1,"type":"OFF"}""") + "]")) {
            try {
                MykolaivParser.parseActive(bad, queues, slots)
                fail(bad)
            } catch (_: OutageSourceException) {
            }
        }
        try {
            MykolaivParser.parseQueues("[]")
            fail("no queues")
        } catch (_: OutageSourceException) {
        }
    }

    @Test
    fun unknownQueueAndRegistration() {
        val days = MykolaivParser.parseActive(active, queues, slots)
        try {
            days.toSchedule(OutageSourceKind.MYKOLAIV, "7.1", today)
            fail("7.1")
        } catch (_: OutageSourceException) {
        }
        assertEquals(listOf(OfficialSource.Oblenergo(OutageSourceKind.MYKOLAIV)), OfficialSources.listFor("mykolaiv"))
        assertEquals("Миколаївобленерго", OutageSourceKind.MYKOLAIV.displayName)
        assertEquals("mykolaiv", OutageSourceKind.MYKOLAIV.tag)
        assertEquals("https://off.energy.mk.ua/", OutageSourceLinks.url("mykolaiv"))
        assertEquals("https://off.energy.mk.ua/", OutageSourceLinks.url(null, "Миколаївобленерго"))
    }

    @Test
    fun chainFetchesTheThreeEndpoints() {
        val bodies = mapOf(
            MykolaivParser.QUEUES_URL to Fixtures.text("mykolaiv_queues.json"),
            MykolaivParser.SLOTS_URL to Fixtures.text("mykolaiv_time_series.json"),
            MykolaivParser.ACTIVE_URL to active,
        )
        val calls = mutableListOf<String>()
        val fetcher = HttpFetcher { url, _ -> calls += url; HttpResponse(if (url in bodies) 200 else 404, bodies[url], null, null) }
        val result = OutageProviderChain.standard(fetcher).fetch("mykolaiv", "2.1", today)
        val s = result.schedule!!
        assertEquals(OutageSourceKind.MYKOLAIV, s.source)
        assertEquals(listOf(at(6, 30) to at(9), at(13, 30) to at(16), at(20, 30) to at(22)),
            s.windows.filter { !it.maybe }.map { it.start to it.end })
        assertEquals(listOf(MykolaivParser.QUEUES_URL, MykolaivParser.SLOTS_URL, MykolaivParser.ACTIVE_URL), calls)
        assertEquals(groups, OfficialOutageProvider(fetcher).groups(OutageRegions.byId("mykolaiv")!!, today))
    }
}

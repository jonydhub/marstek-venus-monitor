package com.doloh.marstekwidget.outage

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * Mykolaivoblenergo: the official JSON API behind https://off.energy.mk.ua/ (same rules as server mykolaiv.py —
 * keep in sync).
 *
 *     GET /api/outage-queue/by-type/3  → [{"id": 14, "name": "1.1", "enabled": 0|1, "deleted": 0}, …]
 *     GET /api/schedule/time-series    → [{"id": 1, "start": "00:00:00", "end": "00:30:00"}, …]  (48 half hours)
 *     GET /api/v2/schedule/active      → [{"from": "2026-12-11T22:00:00.000000Z", "series":
 *                                          [{"time_series_id": 14, "outage_queue_id": 16, "type": "OFF"}, …]}, …]
 *
 * One element of `active` = one Kyiv day (`from` = Kyiv midnight in UTC); tomorrow is a second element once
 * published. OFF / SURE_OFF = no power, PROBABLY_OFF = maybe, ENABLE = power on. A queue without cells in a
 * published day has no outages; an empty array = nothing published. Non-ГПВ queue ids are skipped; a cell with an
 * unknown type or slot makes that queue's day unknown; a malformed response fails. `enabled` only says whether
 * the queue is off right now. Edge cases follow fastiuk/ukraine-energy-monitor (MIT) providers/mykolaiv.py.
 */
object MykolaivParser {
    const val BASE_URL = "https://off.energy.mk.ua"
    const val QUEUES_URL = "$BASE_URL/api/outage-queue/by-type/3"
    const val SLOTS_URL = "$BASE_URL/api/schedule/time-series"
    const val ACTIVE_URL = "$BASE_URL/api/v2/schedule/active"
    const val WEBSITE = "$BASE_URL/"
    private const val MAX_ITEMS = 5000
    private val groupName = Regex("\\d{1,2}\\.\\d")
    private val clock = Regex("(\\d{2}):(\\d{2})(?::\\d{2})?")
    private val stamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")

    /** OFF / SURE_OFF → off (false), PROBABLY_OFF / POSSIBLE_OUTAGE («Відключення можливе», 19.12.2026) → maybe (true),
     *  ENABLE → power on (null). */
    private val kinds: Map<String, Boolean?> = mapOf("OFF" to false, "SURE_OFF" to false, "PROBABLY_OFF" to true,
        "POSSIBLE_OUTAGE" to true, "ENABLE" to null)

    private fun fail(message: String): Nothing = throw OutageSourceException("Mykolaiv: $message")

    private fun list(text: String, what: String): JSONArray {
        val value = runCatching { JSONTokener(text).nextValue() }.getOrNull()
        if (value !is JSONArray || value.length() > MAX_ITEMS) fail("$what is not a list")
        return value
    }

    private fun list(value: Any?, what: String): JSONArray {
        if (value !is JSONArray || value.length() > MAX_ITEMS) fail("$what is not a list")
        return value
    }

    fun groupKey(group: String): List<Int> = group.split(".").map { it.toIntOrNull() ?: 0 }
    private val groupOrder = Comparator<String> { a, b ->
        val ka = groupKey(a)
        val kb = groupKey(b)
        (0 until maxOf(ka.size, kb.size)).map { (ka.getOrNull(it) ?: -1).compareTo(kb.getOrNull(it) ?: -1) }.firstOrNull { it != 0 } ?: 0
    }

    /** {queue id: "1.1"} of the ГПВ queues (deleted ones dropped). */
    fun parseQueues(text: String): Map<Int, String> {
        val out = mutableMapOf<Int, String>()
        val items = list(text, "queues")
        for (i in 0 until items.length()) {
            val q = items.opt(i) as? JSONObject ?: continue
            val deleted = q.opt("deleted")
            if (deleted != null && deleted != JSONObject.NULL && deleted != 0 && deleted != false) continue
            val id = q.opt("id") as? Int ?: continue
            val name = (q.opt("name") as? String)?.trim() ?: continue
            if (groupName.matches(name)) out[id] = name
        }
        if (out.isEmpty()) fail("no queues")
        return out
    }

    private fun minutes(value: Any?): Int? {
        val m = clock.matchEntire(value?.toString() ?: return null) ?: return null
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        if (h > 24 || min > 59) return null
        return h * 60 + min
    }

    /** {slot id: start to end} in minutes from Kyiv midnight; an end of 00:00 is 1440. */
    fun parseSlots(text: String): Map<Int, Pair<Int, Int>> {
        val out = mutableMapOf<Int, Pair<Int, Int>>()
        val items = list(text, "time series")
        for (i in 0 until items.length()) {
            val s = items.opt(i) as? JSONObject ?: continue
            val id = s.opt("id") as? Int ?: continue
            val start = minutes(s.opt("start")) ?: continue
            var end = minutes(s.opt("end")) ?: continue
            if (end == 0) end = 1440
            if (end > start) out[id] = start to end
        }
        if (out.isEmpty()) fail("no time slots")
        return out
    }

    private fun utc(value: Any?): OffsetDateTime? =
        (value as? String)?.takeIf { it.length <= 40 }?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() }

    /** Cells of one day → merged slots; off beats maybe on overlap. */
    private fun merge(cells: List<Triple<Int, Int, Boolean>>): List<DaySlot> {
        val level = IntArray(1440) // 0 on, 1 maybe, 2 off
        for ((start, end, maybe) in cells) {
            val value = if (maybe) 1 else 2
            for (i in start.coerceAtLeast(0) until end.coerceAtMost(1440)) if (level[i] < value) level[i] = value
        }
        val out = mutableListOf<DaySlot>()
        var i = 0
        while (i < 1440) {
            if (level[i] == 0) { i++; continue }
            var j = i
            while (j < 1440 && level[j] == level[i]) j++
            out += DaySlot(i, j, maybe = level[i] == 1)
            i = j
        }
        return out
    }

    fun parseActive(text: String, queues: Map<Int, String>, slots: Map<Int, Pair<Int, Int>>): RegionDays {
        val groups = queues.values.toSortedSet(groupOrder).toList()
        val days = sortedMapOf<LocalDate, Map<String, DayEntry>>()
        var newest: OffsetDateTime? = null
        val items = list(text, "active schedules")
        for (n in 0 until items.length()) {
            val item = items.opt(n) as? JSONObject ?: fail("schedule is not an object")
            val from = utc(item.opt("from")) ?: fail("schedule has no valid 'from'")
            // `from` = Kyiv midnight in UTC (22:00Z winter, 21:00Z summer); the Kyiv midday after it names the day
            val day = from.plusHours(12).atZoneSameInstant(KYIV).toLocalDate()
            val cells = mutableMapOf<String, MutableList<Triple<Int, Int, Boolean>>>()
            val unreadable = mutableSetOf<String>()
            val series = list(item.opt("series"), "series")
            for (k in 0 until series.length()) {
                val cell = series.opt(k) as? JSONObject ?: fail("series cell is not an object")
                val queueId = cell.opt("outage_queue_id") as? Int
                val slotId = cell.opt("time_series_id") as? Int
                if (queueId == null || slotId == null) fail("series cell has an invalid queue or time slot id")
                val group = queues[queueId] ?: continue // not a ГПВ queue (СГАВ etc.)
                val type = cell.opt("type") as? String
                val slot = slots[slotId]
                if (slot == null || type == null || type !in kinds) {
                    unreadable += group
                    continue
                }
                val changed = utc(cell.opt("updated_at"))
                val last = newest
                if (changed != null && (last == null || changed.isAfter(last))) newest = changed
                val maybe = kinds[type] ?: continue // ENABLE: power on
                cells.getOrPut(group) { mutableListOf() } += Triple(slot.first, slot.second, maybe)
            }
            days[day] = groups.associateWith { g ->
                when {
                    g in unreadable -> DayEntry('u', emptyList())
                    cells[g].isNullOrEmpty() -> DayEntry('n', emptyList())
                    else -> DayEntry('s', merge(cells.getValue(g)))
                }
            }
        }
        return RegionDays(groups, days, newest?.atZoneSameInstant(KYIV)?.format(stamp))
    }

    fun fetch(fetcher: HttpFetcher): RegionDays {
        val queues = parseQueues(fetcher.fetchText(QUEUES_URL))
        val slots = parseSlots(fetcher.fetchText(SLOTS_URL))
        return parseActive(fetcher.fetchText(ACTIVE_URL), queues, slots)
    }
}

package com.doloh.marstekwidget.outage

import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * DTEK schedules through the public mirror Baskerville42/outage-data-ua (MIT, refreshed ~every 5 min).
 * Same rules as server dtekmirror.py (keep in sync).
 *
 * The DTEK sites (КЕМ, КРЕМ, ОЕМ, ДнЕМ) embed `DisconSchedule.fact` — hourly cells per group — and Kyiv region's
 * site is behind a WAF we do not bypass; the mirror republishes that object as JSON:
 *   {"lastUpdateStatus": {"ok": bool}, "fact": {"data": {"<kyiv-midnight epoch>": {"GPV1.1": {"1": "yes", …}}},
 *    "update": "01.12.2026 10:27", "today": <epoch>}}
 * Hour key h (1…24) covers [h-1, h): yes = light, no = off, first/second = off in that half,
 * maybe/mfirst/msecond = possible outage (whole hour / half). ЦЕК groups sit in the Dnipro file as GPV1001.1….
 * «"data": []» = nothing published. A file the mirror could not refresh (`ok` false) is still used ([ok] = false).
 */
object DtekMirrorParser {
    const val URL_TEMPLATE = "https://raw.githubusercontent.com/Baskerville42/outage-data-ua/main/data/%s.json"
    private val iso = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")
    private val stampFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")

    fun urlFor(file: String) = URL_TEMPLATE.format(file)

    private val CELLS: Map<String, List<DaySlot>> = mapOf(
        "no" to listOf(DaySlot(0, 60)),
        "first" to listOf(DaySlot(0, 30)),
        "second" to listOf(DaySlot(30, 60)),
        "maybe" to listOf(DaySlot(0, 60, maybe = true)),
        "mfirst" to listOf(DaySlot(0, 30, maybe = true)),
        "msecond" to listOf(DaySlot(30, 60, maybe = true)),
    )

    data class MirrorDays(val days: RegionDays, val ok: Boolean)

    /** «GPV1001.1» → «1.1» for offset 1000; null for groups of the other operator in the same file. */
    internal fun groupKey(group: String, offset: Int): String? {
        if (!group.startsWith("GPV")) return null
        val rest = group.substring(3)
        val head = rest.substringBefore('.')
        val sub = if ('.' in rest) rest.substringAfter('.') else ""
        val number = (head.toIntOrNull() ?: return null) - offset
        if (number < 1 || (offset == 0 && number > 1000)) return null
        return if (sub.isNotEmpty()) "$number.$sub" else number.toString()
    }

    private fun slots(hours: JSONObject?): List<DaySlot> {
        if (hours == null) return emptyList()
        val out = mutableListOf<DaySlot>()
        for (key in hours.keys()) {
            val hour = key.toIntOrNull() ?: continue
            if (hour !in 1..24) continue
            val base = (hour - 1) * 60
            CELLS[hours.optString(key)]?.forEach { out += DaySlot(base + it.start, base + it.end, it.maybe) }
        }
        return out.sortedWith(compareBy({ it.start }, { it.end }, { it.maybe }))
    }

    fun parse(text: String, offset: Int = 0): MirrorDays {
        val root = runCatching { JSONObject(text) }.getOrElse { throw OutageSourceException("outage-data-ua: not an object") }
        val fact = root.optJSONObject("fact") ?: JSONObject()
        val data = fact.optJSONObject("data") // «"data": []» = nothing published
        val days = sortedMapOf<LocalDate, Map<String, DayEntry>>()
        val groups = mutableSetOf<String>()
        if (data != null) for (epoch in data.keys()) {
            val seconds = epoch.toLongOrNull() ?: continue
            val day = Instant.ofEpochSecond(seconds).atZone(KYIV).toLocalDate()
            val byGroup = data.optJSONObject(epoch) ?: continue
            val entry = linkedMapOf<String, DayEntry>()
            for (raw in byGroup.keys()) {
                val group = groupKey(raw, offset) ?: continue
                groups += group
                val slots = slots(byGroup.optJSONObject(raw))
                entry[group] = DayEntry(if (slots.isEmpty()) 'n' else 's', slots)
            }
            if (entry.isNotEmpty()) days[day] = entry
        }
        val updated = fact.optString("update").takeIf { it.isNotBlank() && !fact.isNull("update") }?.let { stamp ->
            runCatching { LocalDateTime.parse(stamp, stampFormat).atZone(KYIV).format(iso) }.getOrNull()
        }
        val ok = root.optJSONObject("lastUpdateStatus")?.optBoolean("ok", false) ?: false
        return MirrorDays(RegionDays(groups.sortedWith(UaScheduleText.groupOrder), days, updated), ok)
    }

    /** The queue's schedule from [today] on; throws when the file lists groups and [queue] is not one. */
    fun schedule(text: String, offset: Int, queue: String, today: LocalDate): OutageSchedule =
        parse(text, offset).days.toSchedule(OutageSourceKind.DTEK_MIRROR, queue, today)
}

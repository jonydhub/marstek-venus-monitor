package com.doloh.marstekwidget.outage

import org.json.JSONObject
import java.time.OffsetDateTime

sealed interface OfficialSource {
    val kind: OutageSourceKind

    data object Loe : OfficialSource {
        override val kind get() = OutageSourceKind.LOE
    }
    data class Yasno(val regionId: Int, val dsoId: Int) : OfficialSource {
        override val kind get() = OutageSourceKind.YASNO
        val url: String get() = "https://app.yasno.ua/api/blackout-service/public/shutdowns/regions/$regionId/dsos/$dsoId/planned-outages"
    }
    /** Oblenergo website (or its Telegram channel) read directly (see [OblenergoParsers]). */
    data class Oblenergo(override val kind: OutageSourceKind) : OfficialSource
    /** DTEK schedules via the outage-data-ua mirror (see [DtekMirrorParser]); [offset] 1000 = ЦЕК groups. */
    data class DtekMirror(val file: String, val offset: Int = 0) : OfficialSource {
        override val kind get() = OutageSourceKind.DTEK_MIRROR
        val url: String get() = DtekMirrorParser.urlFor(file)
    }
}

/**
 * Direct sources per region, tried in order (same table as server regions.py `official`): the next one is used
 * when the previous fails or has nothing published; ua-outages (gone since 26.11.2026) stays the last fallback.
 * DTEK regional sites are behind bot protection and are not scraped — the outage-data-ua mirror republishes them.
 * Vinnytsiaoblenergo publishes only images and a captcha lookup.
 */
object OfficialSources {
    fun listFor(regionId: String): List<OfficialSource> = when (regionId) {
        "lviv" -> listOf(OfficialSource.Loe)
        "kyiv" -> listOf(OfficialSource.Yasno(25, 902), OfficialSource.DtekMirror("kyiv"))
        "kyiv-region" -> listOf(OfficialSource.DtekMirror("kyiv-region"))
        "dnipro" -> listOf(OfficialSource.Yasno(3, 301), OfficialSource.DtekMirror("dnipro"))
        "dnipro-cek" -> listOf(OfficialSource.Yasno(3, 303), OfficialSource.DtekMirror("dnipro", 1000))
        "odesa" -> listOf(OfficialSource.DtekMirror("odesa"))
        "kharkiv" -> listOf(OfficialSource.Oblenergo(OutageSourceKind.KHARKIV_TG), OfficialSource.Oblenergo(OutageSourceKind.KHARKIV))
        "poltava" -> listOf(OfficialSource.Oblenergo(OutageSourceKind.POLTAVA))
        "zaporizhzhia" -> listOf(OfficialSource.Oblenergo(OutageSourceKind.ZAPORIZHZHIA))
        "chernivtsi" -> listOf(OfficialSource.Oblenergo(OutageSourceKind.CHERNIVTSI))
        "zakarpattia" -> listOf(OfficialSource.Oblenergo(OutageSourceKind.ZAKARPATTIA)) // PNG tables (ZakarpattiaParser)
        "mykolaiv" -> listOf(OfficialSource.Oblenergo(OutageSourceKind.MYKOLAIV)) // off.energy.mk.ua JSON (MykolaivParser)
        else -> emptyList()
    }

    /** The first (preferred) direct source. */
    fun forRegion(regionId: String): OfficialSource? = listFor(regionId).firstOrNull()

    /** Tags in chain order including ua-outages (server `sources_for`), e.g. kyiv → [YASNO, dtek-mirror, ua-outages]. */
    fun chainTags(region: OutageRegion): List<String> =
        listFor(region.id).map { it.kind.tag } + if (region.inUaOutages) listOf(OutageSourceKind.UA_OUTAGES.tag) else emptyList()
}

/** YASNO public planned-outages JSON: {queue: {today|tomorrow: {slots:[{start,end,type}], date, status}, updatedOn}}. */
object YasnoParser {
    fun parse(text: String, queue: String): OutageSchedule {
        val root = runCatching { JSONObject(text) }.getOrElse { throw OutageSourceException("bad JSON") }
        val group = root.optJSONObject(queue)
            ?: return OutageSchedule(OutageSourceKind.YASNO, queue, emptyList(), emptyList())
        val windows = mutableListOf<OutageWindow>()
        val dates = mutableListOf<java.time.LocalDate>()
        var emergency = false
        for (key in listOf("today", "tomorrow")) {
            val day = group.optJSONObject(key) ?: continue
            val date = runCatching { OffsetDateTime.parse(day.getString("date")).toLocalDate() }.getOrNull() ?: continue
            when (day.optString("status")) {
                "EmergencyShutdowns" -> emergency = true
                "ScheduleApplies" -> {
                    dates += date
                    val slots = day.optJSONArray("slots")
                    if (slots != null) for (i in 0 until slots.length()) {
                        val slot = slots.optJSONObject(i) ?: continue
                        val type = slot.optString("type")
                        val maybe = type.contains("Possible", ignoreCase = true)
                        if (type != "Definite" && !maybe) continue
                        windows += OutageWindow(kyivAt(date, slot.optInt("start")), kyivAt(date, slot.optInt("end")), maybe)
                    }
                }
            }
        }
        return OutageSchedule(
            source = OutageSourceKind.YASNO,
            queue = queue,
            windows = OutageWindowMerger.merge(windows),
            publishedDates = dates.distinct().sorted(),
            emergency = emergency,
            updatedAt = group.optString("updatedOn").takeIf { it.isNotBlank() },
        )
    }
}

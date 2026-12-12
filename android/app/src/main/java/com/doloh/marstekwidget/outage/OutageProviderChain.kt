package com.doloh.marstekwidget.outage

import com.doloh.marstekwidget.data.AndroidPngDecoder
import java.time.LocalDate

interface OutageProvider {
    val tag: String
    fun appliesTo(region: OutageRegion): Boolean
    /** Throws on transport/format failure; may return an empty schedule. */
    fun fetch(region: OutageRegion, queue: String, today: LocalDate): OutageSchedule
}

/** Every direct source of the region, in order ([OfficialSources.listFor]); the chain tries them one by one. */
class OfficialOutageProvider(
    private val fetcher: HttpFetcher,
    /** Zakarpattia's schedule PNGs; JVM tests pass an ImageIO decoder. */
    private val pngDecoder: PngDecoder = AndroidPngDecoder,
) : OutageProvider {
    override val tag = "official"
    override fun appliesTo(region: OutageRegion) = OfficialSources.listFor(region.id).isNotEmpty()
    fun tagFor(region: OutageRegion) = OfficialSources.forRegion(region.id)?.kind?.tag ?: tag
    fun sources(region: OutageRegion): List<OfficialSource> = OfficialSources.listFor(region.id)

    /** The region's first direct source (the chain uses [fetchFrom] for each source in turn). */
    override fun fetch(region: OutageRegion, queue: String, today: LocalDate): OutageSchedule =
        fetchFrom(OfficialSources.forRegion(region.id) ?: throw OutageSourceException("no official source"), queue, today)

    fun fetchFrom(source: OfficialSource, queue: String, today: LocalDate): OutageSchedule = when (source) {
        OfficialSource.Loe -> LoeParser.parseMenus(fetcher.fetchText(LoeParser.URL, "application/ld+json"), queue)
        is OfficialSource.Yasno -> YasnoParser.parse(fetcher.fetchText(source.url), queue)
        is OfficialSource.DtekMirror -> DtekMirrorParser.schedule(DtekMirrorParser.fetchText(fetcher, source.file), source.offset, queue, today)
        is OfficialSource.Oblenergo -> oblenergoDays(source.kind, today).toSchedule(source.kind, queue, today)
    }

    /**
     * The operator's group list (for the queue picker) from the first source that lists groups (oblenergo pages,
     * DTEK mirror); empty when none does; throws when every such source is unreachable.
     */
    fun groups(region: OutageRegion, today: LocalDate): List<String> {
        var error: Exception? = null
        for (source in OfficialSources.listFor(region.id)) {
            try {
                val groups = when (source) {
                    is OfficialSource.Oblenergo -> oblenergoDays(source.kind, today).groups
                    is OfficialSource.DtekMirror -> DtekMirrorParser.parse(DtekMirrorParser.fetchText(fetcher, source.file), source.offset).days.groups
                    else -> continue
                }
                if (groups.isNotEmpty()) return groups
            } catch (e: Exception) {
                error = e
            }
        }
        error?.let { throw it }
        return emptyList()
    }

    private fun oblenergoDays(kind: OutageSourceKind, today: LocalDate): RegionDays = when (kind) {
        OutageSourceKind.KHARKIV_TG -> OblenergoParsers.kharkivTelegram(fetcher.fetchText(OblenergoParsers.KHARKIV_TG_URL, HTML), today)
        OutageSourceKind.KHARKIV ->
            OblenergoParsers.kharkiv(fetcher.fetchText(OblenergoParsers.KHARKIV_URL, "application/vnd.api+json"), today)
        OutageSourceKind.POLTAVA -> OblenergoParsers.poltava(fetcher.fetchText(OblenergoParsers.POLTAVA_URL, HTML), today)
        OutageSourceKind.ZAPORIZHZHIA ->
            OblenergoParsers.zaporizhzhia(fetcher.fetchText(OblenergoParsers.ZAPORIZHZHIA_URL, HTML), today)
        OutageSourceKind.CHERNIVTSI -> {
            val page = fetcher.fetchText(OblenergoParsers.CHERNIVTSI_URL, HTML)
            // the link to tomorrow appears only once it is published
            val pages = if (page.contains(OblenergoParsers.CHERNIVTSI_NEXT_LINK)) {
                listOf(page, fetcher.fetchText(OblenergoParsers.CHERNIVTSI_NEXT_URL, HTML))
            } else listOf(page)
            OblenergoParsers.chernivtsi(pages)
        }
        OutageSourceKind.ZAKARPATTIA -> ZakarpattiaSource.fetch(fetcher, pngDecoder, today)
        OutageSourceKind.MYKOLAIV -> MykolaivParser.fetch(fetcher)
        else -> throw OutageSourceException("not an oblenergo source: $kind")
    }

    private companion object {
        const val HTML = "text/html"
    }
}

class UaOutagesProvider(private val fetcher: HttpFetcher) : OutageProvider {
    override val tag = OutageSourceKind.UA_OUTAGES.tag
    override fun appliesTo(region: OutageRegion) = region.inUaOutages
    override fun fetch(region: OutageRegion, queue: String, today: LocalDate) =
        UaOutagesParser.parse(fetcher.fetchText(UaOutagesParser.URL), region.id, queue)
}

data class OutageChainResult(val schedule: OutageSchedule?, val notes: List<String>)

/**
 * Per-region chain: the region's direct sources in order (e.g. kyiv: YASNO → DTEK mirror; kharkiv: Telegram →
 * site) → ua-outages (official data, aggregated); first non-empty wins, a failing or empty source falls through.
 */
class OutageProviderChain(private val providers: List<OutageProvider>) {
    fun fetch(regionId: String, queue: String, today: LocalDate): OutageChainResult {
        val region = OutageRegions.byId(regionId) ?: return OutageChainResult(null, listOf("unknown region $regionId"))
        val notes = mutableListOf<String>()
        var lastEmpty: OutageSchedule? = null
        val steps = providers.filter { it.appliesTo(region) }.flatMap { provider ->
            if (provider is OfficialOutageProvider) {
                provider.sources(region).map { source -> source.kind.tag to { provider.fetchFrom(source, queue, today) } }
            } else listOf(provider.tag to { provider.fetch(region, queue, today) })
        }
        for ((tag, step) in steps) {
            try {
                val schedule = step()
                if (!schedule.isEmpty) return OutageChainResult(schedule, notes)
                lastEmpty = schedule
                notes += "$tag: empty"
            } catch (e: Exception) {
                notes += "$tag: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        if (notes.isEmpty()) notes += NO_SOURCE
        return OutageChainResult(lastEmpty, notes)
    }

    companion object {
        const val NO_SOURCE = "no schedule source for region"

        fun standard(fetcher: HttpFetcher, pngDecoder: PngDecoder = AndroidPngDecoder) =
            OutageProviderChain(listOf(OfficialOutageProvider(fetcher, pngDecoder), UaOutagesProvider(fetcher)))
    }
}

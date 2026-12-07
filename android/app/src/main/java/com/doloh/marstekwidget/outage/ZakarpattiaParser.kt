package com.doloh.marstekwidget.outage

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * Zakarpattiaoblenergo publishes schedules only as PNG tables on the inneti platform (same rules as server
 * zakarpattia.py — keep in sync). Image parser ported from fastiuk/ukraine-energy-monitor (MIT License,
 * Copyright (c) 2026 Yevhen Fastiuk, https://github.com/fastiuk/ukraine-energy-monitor),
 * src/ua_outages/providers/zakarpattia.py, rewritten for raw ARGB pixel arrays:
 *  - the grid is located from its black lines (26 columns: «Черга», «Підчерга», 24 hours; 12 subqueue rows whose
 *    «Підчерга» cell is coloured; title + header bands right above them);
 *  - a half-hour cell is white (on) or the row's «Підчерга» colour (off); any other colour leaves that subqueue
 *    unrecognised (absent from the day), never guessed;
 *  - the title's «DD.MM.YYYY» is matched against the header's bold rotated «HH:00» digits at the best sub-pixel
 *    alignment (×3 bilinear upscale with Pillow's exact resampling); a digit matching no template closely, or two
 *    alike, fails the image — a wrong day is worse than none.
 */

/** Decoded pixels, ARGB (non-premultiplied), row-major. */
class PixelImage(val width: Int, val height: Int, val argb: IntArray)

/** PNG bytes → pixels: BitmapFactory in the app (data/AndroidPng.kt), ImageIO in JVM tests. */
fun interface PngDecoder {
    fun decode(png: ByteArray): PixelImage
}

object ZakarpattiaParser {
    val GROUPS: List<String> = (1..6).flatMap { listOf("$it.1", "$it.2") }
    private const val HOURS = 24
    val WIDTHS = 1000..3000 // 2020×530 since 20.11.2026
    val HEIGHTS = 260..1000
    const val MAX_BYTES = 2 * 1024 * 1024
    private const val LINE_LEVEL = 64
    private const val INK_LEVEL = 160
    private const val WHITE = 0xFFFFFF
    private const val COLOR_TOLERANCE = 24
    private const val MIN_CELL = 8
    private const val INSET = 3
    private const val UP = 3
    const val MATCH = 0.08
    const val MARGIN = 0.05
    private const val TEMPLATES_PER_DIGIT = 4

    data class Span(val start: Int, val end: Int) {
        val size get() = end - start
    }

    data class Grid(
        val title: Span, val header: Span, val label: Span, val hours: List<Span>, val rows: List<Span>, val colours: List<Int>,
    )

    /** [groups]: off windows per recognised group (GROUPS order); [unknown]: unrecognised groups. */
    data class Parsed(val day: LocalDate, val groups: Map<String, List<DaySlot>>, val unknown: List<String>)

    /** Composited on white (Pillow's rounding) as 0xRRGGBB, plus Pillow "L" luminance. */
    class Pixels(val width: Int, val height: Int, val rgb: IntArray, val lum: IntArray)

    class Grey(val w: Int, val h: Int, val d: IntArray) {
        /** Pillow crop: outside the image reads as 0. */
        fun crop(x0: Int, y0: Int, x1: Int, y1: Int): Grey {
            val cw = max(0, x1 - x0)
            val ch = max(0, y1 - y0)
            val out = IntArray(cw * ch)
            for (y in max(y0, 0) until min(y1, h)) for (x in max(x0, 0) until min(x1, w)) out[(y - y0) * cw + x - x0] = d[y * w + x]
            return Grey(cw, ch, out)
        }

        /** rotate(-90, expand=True) = transpose ROTATE_270 (clockwise). */
        fun rotateCw(): Grey {
            val out = IntArray(w * h)
            for (ny in 0 until w) for (nx in 0 until h) out[ny * h + nx] = d[(h - 1 - nx) * w + ny]
            return Grey(h, w, out)
        }
    }

    class Prepared(val w: Int, val h: Int, val d: IntArray) {
        val ink: Long = d.fold(0L) { acc, v -> acc + v }
    }

    private fun fail(message: String): Nothing = throw OutageSourceException("Zakarpattia: $message")

    /** PNG signature + IHDR size within the schedule ranges, before any pixel data is decoded. */
    fun checkHeader(png: ByteArray) {
        if (png.size > MAX_BYTES) fail("image is ${png.size} bytes, over $MAX_BYTES")
        val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        if (png.size < 33 || !png.copyOfRange(0, 8).contentEquals(signature) || String(png, 12, 4, Charsets.ISO_8859_1) != "IHDR") {
            fail("not a PNG")
        }
        fun u32(at: Int) = ((png[at].toLong() and 0xFF) shl 24) or ((png[at + 1].toLong() and 0xFF) shl 16) or
            ((png[at + 2].toLong() and 0xFF) shl 8) or (png[at + 3].toLong() and 0xFF)
        val width = u32(16)
        val height = u32(20)
        if (width !in WIDTHS.first.toLong()..WIDTHS.last.toLong() || height !in HEIGHTS.first.toLong()..HEIGHTS.last.toLong()) {
            fail("image is ${width}×$height, not a schedule size")
        }
    }

    fun pixels(image: PixelImage): Pixels {
        val n = image.width * image.height
        if (image.argb.size != n) fail("pixel buffer does not match the size")
        val rgb = IntArray(n)
        val lum = IntArray(n)
        for (i in 0 until n) {
            val p = image.argb[i]
            val a = p ushr 24
            var r = (p shr 16) and 0xFF
            var g = (p shr 8) and 0xFF
            var b = p and 0xFF
            if (a != 255) { // Pillow paste-with-mask onto the white page: DIV255(255 * (255 - a) + c * a)
                r = blend(r, a); g = blend(g, a); b = blend(b, a)
            }
            rgb[i] = (r shl 16) or (g shl 8) or b
            lum[i] = (r * 19595 + g * 38470 + b * 7471 + 0x8000) shr 16
        }
        return Pixels(image.width, image.height, rgb, lum)
    }

    private fun blend(c: Int, a: Int): Int {
        val t = 255 * (255 - a) + c * a + 128
        return (((t shr 8) + t) shr 8) and 0xFF
    }

    fun runs(flags: BooleanArray): List<Span> {
        val found = mutableListOf<Span>()
        var start = -1
        for (i in flags.indices) {
            if (flags[i] && start < 0) start = i
            else if (!flags[i] && start >= 0) { found += Span(start, i); start = -1 }
        }
        if (start >= 0) found += Span(start, flags.size)
        return found
    }

    // --- the table ---

    private fun near(c: Int, ref: Int): Boolean =
        abs(((c shr 16) and 0xFF) - ((ref shr 16) and 0xFF)) <= COLOR_TOLERANCE &&
            abs(((c shr 8) and 0xFF) - ((ref shr 8) and 0xFF)) <= COLOR_TOLERANCE &&
            abs((c and 0xFF) - (ref and 0xFF)) <= COLOR_TOLERANCE

    private fun cells(lines: List<Span>): List<Span> =
        lines.zipWithNext().filter { (a, b) -> b.start - a.end >= MIN_CELL }.map { (a, b) -> Span(a.end, b.start) }

    private fun even(spans: List<Span>, what: String, smallest: Int) {
        val sizes = spans.map { it.size }
        val lo = sizes.min()
        if (lo < smallest || sizes.max() - lo > max(3, lo / 10)) fail("uneven $what in the schedule table")
    }

    /** The colour filling [share] of a cell (inset) or more, or null if no one colour does. */
    private fun fill(px: Pixels, columns: Span, rows: Span, share: Double = 0.9): Int? {
        val x0 = columns.start + INSET
        val y0 = rows.start + INSET
        val x1 = columns.end - INSET
        val y1 = rows.end - INSET
        if (x1 <= x0 || y1 <= y0) return null
        val area = (x1 - x0) * (y1 - y0)
        val counts = HashMap<Int, Int>()
        for (y in y0 until y1) for (x in x0 until x1) {
            val c = px.rgb[y * px.width + x]
            counts[c] = (counts[c] ?: 0) + 1
        }
        var bestColour = -1
        var bestCount = -1
        for ((c, n) in counts) if (n > bestCount || (n == bestCount && c > bestColour)) { bestColour = c; bestCount = n }
        return if (bestCount >= share * area) bestColour else null
    }

    fun locateGrid(px: Pixels): Grid {
        val w = px.width
        val h = px.height
        val line = BooleanArray(w * h) { px.lum[it] < LINE_LEVEL }
        val colCounts = IntArray(w)
        for (y in 0 until h) for (x in 0 until w) if (line[y * w + x]) colCounts[x]++
        val columns = cells(runs(BooleanArray(w) { colCounts[it] > 0.6 * h }))
        if (columns.size != HOURS + 2) fail("expected ${HOURS + 2} table columns, found ${columns.size}")
        val label = columns[1]
        val hours = columns.subList(2, columns.size)
        even(hours, "hour columns", 4 * INSET + 8)
        val left = hours.first().start
        val right = hours.last().end
        val rowFlags = BooleanArray(h) { y ->
            var count = 0
            for (x in left until right) if (line[y * w + x]) count++
            count > 0.6 * (right - left)
        }
        val bands = cells(runs(rowFlags))
        val found = bands.mapNotNull { band ->
            val colour = fill(px, label, band, 0.6) // a label cell holds its name ("1-1") too
            if (colour != null && !near(colour, WHITE)) band to colour else null
        }
        if (found.size != GROUPS.size) fail("expected ${GROUPS.size} subqueue rows, found ${found.size}")
        val rows = found.map { it.first }
        val colours = found.map { it.second }
        even(rows, "subqueue rows", 2 * INSET + 4)
        val queues = colours.filterIndexed { i, _ -> i % 2 == 0 }
        val pairsDiffer = (0 until colours.size / 2).any { !near(colours[2 * it], colours[2 * it + 1]) }
        val queuesAlike = queues.indices.any { i -> (i + 1 until queues.size).any { j -> near(queues[i], queues[j]) } }
        if (pairsDiffer || queuesAlike) fail("the subqueue colours are not one per queue")
        val first = bands.indexOf(rows[0])
        if (first < 2 || first + rows.size > bands.size || bands.subList(first, first + rows.size) != rows) {
            fail("no title and header above the subqueues")
        }
        return Grid(bands[first - 2], bands[first - 1], label, hours, rows, colours)
    }

    private fun halves(span: Span): List<Span> {
        val middle = (span.start + span.end) / 2
        return listOf(Span(span.start, middle), Span(middle, span.end))
    }

    /** true = off, false = on, null = unrecognised. */
    private fun slot(px: Pixels, columns: Span, row: Span, colour: Int): Boolean? {
        val c = fill(px, columns, row) ?: return null
        return when {
            near(c, WHITE) -> false
            near(c, colour) -> true
            else -> null
        }
    }

    // --- the date ---

    private fun glyphs(strip: Grey): List<Grey> {
        val ink = BooleanArray(strip.d.size) { strip.d[it] < INK_LEVEL }
        val columns = BooleanArray(strip.w) { x -> (0 until strip.h).any { y -> ink[y * strip.w + x] } }
        return runs(columns).map { (x0, x1) ->
            val inked = (0 until strip.h).filter { y -> (x0 until x1).any { x -> ink[y * strip.w + x] } }
            strip.crop(x0, inked.first(), x1, inked.last() + 1)
        }
    }

    /** Two touching digits ("11" in bold) as two glyphs, cut at the column with the least ink. */
    private fun split(glyph: Grey, digitWidth: Int): List<Grey> {
        if (!(1.7 * digitWidth <= glyph.w && glyph.w <= 2.4 * digitWidth)) return listOf(glyph)
        val third = glyph.w / 3
        val cut = (third until glyph.w - third).minBy { x -> (0 until glyph.h).count { y -> glyph.d[y * glyph.w + x] < INK_LEVEL } }
        return listOf(glyph.crop(0, 0, cut, glyph.h), glyph.crop(cut, 0, glyph.w, glyph.h))
    }

    private class Coeff(val min: Int, val k: IntArray)

    /** Pillow Resample.c precompute_coeffs (bilinear) + 8-bit fixed-point normalisation. */
    private fun coeffs(inSize: Int, outSize: Int): List<Coeff> {
        val scale = inSize.toDouble() / outSize
        val filterscale = max(scale, 1.0)
        val support = 1.0 * filterscale
        val ss = 1.0 / filterscale
        return (0 until outSize).map { xx ->
            val center = (xx + 0.5) * scale
            val xmin = max((center - support + 0.5).toInt(), 0)
            val xmax = min((center + support + 0.5).toInt(), inSize) - xmin
            val ws = DoubleArray(max(xmax, 0)) { x ->
                val t = abs((x + xmin - center + 0.5) * ss)
                if (t < 1.0) 1.0 - t else 0.0
            }
            val total = ws.sum()
            if (total != 0.0) for (i in ws.indices) ws[i] /= total
            Coeff(xmin, IntArray(ws.size) { i -> if (ws[i] < 0) (-0.5 + ws[i] * (1 shl 22)).toInt() else (0.5 + ws[i] * (1 shl 22)).toInt() })
        }
    }

    private fun clip8(value: Int): Int {
        val v = value shr 22
        return if (v < 0) 0 else if (v > 255) 255 else v
    }

    /** Image.resize(size, BILINEAR) for "L": horizontal pass, then vertical. */
    fun resizeBilinear(img: Grey, outW: Int, outH: Int): Grey {
        val half = 1 shl 21
        var tmp = img
        if (outW != img.w) {
            val cx = coeffs(img.w, outW)
            val out = IntArray(outW * img.h)
            for (y in 0 until img.h) for (xx in 0 until outW) {
                val c = cx[xx]
                var s = half
                for (i in c.k.indices) s += img.d[y * img.w + c.min + i] * c.k[i]
                out[y * outW + xx] = clip8(s)
            }
            tmp = Grey(outW, img.h, out)
        }
        if (outH != img.h) {
            val cy = coeffs(img.h, outH)
            val out = IntArray(outW * outH)
            for (yy in 0 until outH) {
                val c = cy[yy]
                for (x in 0 until outW) {
                    var s = half
                    for (i in c.k.indices) s += tmp.d[(c.min + i) * outW + x] * c.k[i]
                    out[yy * outW + x] = clip8(s)
                }
            }
            tmp = Grey(outW, outH, out)
        }
        return tmp
    }

    /** Ink as light on black, padded by a pixel, ×UP bilinear. */
    private fun prepared(glyph: Grey): Prepared {
        val pw = glyph.w + 2
        val ph = glyph.h + 2
        val padded = IntArray(pw * ph) { 255 }
        for (y in 0 until glyph.h) for (x in 0 until glyph.w) padded[(y + 1) * pw + x + 1] = glyph.d[y * glyph.w + x]
        val big = resizeBilinear(Grey(pw, ph, padded), pw * UP, ph * UP)
        return Prepared(big.w, big.h, IntArray(big.d.size) { 255 - big.d[it] })
    }

    /**
     * The share of two glyphs' ink that differs at their best alignment within a pixel (±UP steps). Values at or
     * above [cap] come back as [cap] (sum|a-b| ≥ |ink a − ink b| prunes those) — they never decide a digit.
     */
    fun distance(a: Prepared, b: Prepared, cap: Double = 1.0): Double {
        if (abs(a.w - b.w) > UP || abs(a.h - b.h) > UP) return min(1.0, cap)
        val ink = max(a.ink + b.ink, 1L)
        if (abs(a.ink - b.ink).toDouble() / ink >= cap) return cap
        val cw = max(a.w, b.w) + 2 * UP
        val ch = max(a.h, b.h) + 2 * UP
        val base = IntArray(cw * ch)
        for (y in 0 until a.h) for (x in 0 until a.w) base[(y + UP) * cw + x + UP] = a.d[y * a.w + x]
        var best = cap
        val other = IntArray(cw * ch)
        for (dx in -UP..UP) for (dy in -UP..UP) {
            other.fill(0)
            for (y in 0 until b.h) for (x in 0 until b.w) other[(y + UP + dy) * cw + x + UP + dx] = b.d[y * b.w + x]
            var total = 0L
            for (i in base.indices) total += abs(base[i] - other[i])
            best = min(best, total.toDouble() / ink)
        }
        return best
    }

    private fun templates(grey: Grey, grid: Grid): Pair<Map<Char, List<Prepared>>, Grey> {
        val templates = sortedMapOf<Char, MutableList<Prepared>>()
        var sample: Grey? = null
        for ((hour, column) in grid.hours.withIndex()) {
            val onTheHour = halves(column)[0]
            val cell = grey.crop(onTheHour.start + 1, grid.header.start + 1, onTheHour.end - 1, grid.header.end - 1)
            var found = glyphs(cell.rotateCw()) // the labels read upwards
            if (found.size < 4) continue
            val size = sample ?: found.last().also { sample = it } // the last "0" of "HH:00"
            found = found.flatMap { split(it, size.w) }
            if (found.size != 5 || found[2].h > size.h * 0.9) continue // "HH:00", the colon short
            for ((character, glyph) in (hour.toString().padStart(2, '0') + ":00").toList().zip(found)) {
                if (character == ':') continue
                val list = templates.getOrPut(character) { mutableListOf() }
                if (list.size < TEMPLATES_PER_DIGIT) list += prepared(glyph)
            }
        }
        val result = sample
        if (result == null || templates.size != 10) fail("the header's time labels do not show every digit")
        return templates to result
    }

    /** (score, digit) best first; scores at or above MATCH + MARGIN are capped unless [cap] says otherwise. */
    fun digitScores(glyph: Grey, templates: Map<Char, List<Prepared>>, cap: Double = MATCH + MARGIN): List<Pair<Double, Char>> {
        val p = prepared(glyph)
        return templates.map { (digit, found) -> found.minOf { distance(p, it, cap) } to digit }
            .sortedWith(compareBy<Pair<Double, Char>>({ it.first }, { it.second }))
    }

    private fun digit(glyph: Grey, templates: Map<Char, List<Prepared>>): Char? {
        val scores = digitScores(glyph, templates)
        val (best, d) = scores[0]
        val second = scores[1].first
        return if (best <= MATCH && second - best >= MARGIN) d else null
    }

    /** The title's date glyphs (8 digits) and the header templates; for [readDay] and the oracle tests. */
    fun dateGlyphs(px: Pixels, grid: Grid): Pair<List<Grey>, Map<Char, List<Prepared>>> {
        val grey = Grey(px.width, px.height, px.lum)
        val (templates, sample) = templates(grey, grid)
        val strip = grey.crop(grid.hours.first().start, grid.title.start + 1, grid.hours.last().end, grid.title.end - 1)
        val all = glyphs(strip).flatMap { split(it, sample.w) }
        val kinds = all.joinToString("") { g ->
            when {
                abs(g.h - sample.h) <= 1 && g.w <= 1.4 * sample.w -> "d" // a digit or a capital letter
                g.w <= sample.w / 2.0 && g.h <= sample.h / 3.0 -> "."
                else -> "?"
            }
        }
        val places = Regex("(?=dd\\.dd\\.dddd)").findAll(kinds).map { it.range.first }.toList()
        if (places.size != 1) fail("no date DD.MM.YYYY in the image's title")
        val digits = all.subList(places[0], places[0] + 10).filterIndexed { i, _ -> i != 2 && i != 5 }
        return digits to templates
    }

    fun readDay(px: Pixels, grid: Grid): LocalDate {
        val (glyphs, templates) = dateGlyphs(px, grid)
        val digits = glyphs.map { digit(it, templates) }
        if (digits.any { it == null }) fail("the date in the image's title is not readable")
        val text = digits.joinToString("")
        return runCatching { LocalDate.of(text.substring(4).toInt(), text.substring(2, 4).toInt(), text.substring(0, 2).toInt()) }
            .getOrElse { fail("the image's title has no such day: ${text.substring(0, 2)}.${text.substring(2, 4)}.${text.substring(4)}") }
    }

    fun parsePixels(image: PixelImage): Parsed {
        val px = pixels(image)
        if (px.width !in WIDTHS || px.height !in HEIGHTS) fail("image is ${px.width}×${px.height}, not a schedule size")
        val grid = locateGrid(px)
        val day = readDay(px, grid)
        val groups = linkedMapOf<String, List<DaySlot>>()
        val unknown = mutableListOf<String>()
        for ((i, group) in GROUPS.withIndex()) {
            val row = grid.rows[i]
            val slots = grid.hours.flatMap { halves(it) }.map { slot(px, it, row, grid.colours[i]) }
            if (slots.any { it == null }) { unknown += group; continue }
            groups[group] = runs(BooleanArray(slots.size) { slots[it] == true }).map { DaySlot(it.start * 30, it.end * 30) }
        }
        return Parsed(day, groups, unknown)
    }

    fun parsePng(png: ByteArray, decoder: PngDecoder): Parsed {
        checkHeader(png)
        return parsePixels(decoder.decode(png))
    }
}

/** The inneti options API + decoded images cached by path (every upload gets a new file name). */
object ZakarpattiaSource {
    const val BASE_URL = "https://api-outage-zakarpat-energy.inneti.net"
    const val OPTIONS_URL = "$BASE_URL/api/options?option_key%5B%5D=pw_gpv_image_today&option_key%5B%5D=pw_gpv_image_tomorrow"
    private val OPTION_KEYS = listOf("pw_gpv_image_today", "pw_gpv_image_tomorrow")
    private const val MAX_MEMBERS = 100
    private const val MAX_AHEAD_DAYS = 7L
    private val plainPath = Regex("/[A-Za-z0-9_.-][A-Za-z0-9_./-]{0,299}")
    private val stamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")

    data class Shown(val path: String, val setAt: ZonedDateTime?)

    private val decoded = object : LinkedHashMap<String, ZakarpattiaParser.Parsed>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ZakarpattiaParser.Parsed>?) = size > 8
    }

    private fun fail(message: String): Nothing = throw OutageSourceException("Zakarpattia: $message")

    /** Kyiv wall-clock time labelled UTC: "10:10:33+00:00" was set at 10:10 in Kyiv. */
    private fun setAt(value: Any?): ZonedDateTime? {
        if (value !is String || value.length > 40) return null
        return runCatching { OffsetDateTime.parse(value).toLocalDateTime().atZone(KYIV) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(value).atZone(KYIV) }.getOrNull()
    }

    /** The images on show, today's slot first; empty while there are none. */
    fun parseOptions(text: String): List<Shown> {
        val root = runCatching { JSONTokener(text).nextValue() }.getOrNull()
        val members = when (root) {
            is JSONObject -> root.optJSONArray("hydra:member")
            is JSONArray -> root
            else -> null
        }
        if (members == null || members.length() > MAX_MEMBERS) fail("options response has no list of options")
        val options = mutableMapOf<String, JSONObject>()
        for (i in 0 until members.length()) {
            val m = members.optJSONObject(i) ?: continue
            val key = m.opt("option_key")
            if (key is String && key in OPTION_KEYS) options[key] = m
        }
        if (options.isEmpty()) fail("no schedule image options")
        return OPTION_KEYS.mapNotNull { key ->
            val option = options[key] ?: return@mapNotNull null
            val value = option.opt("value")
            if (value == null || value == JSONObject.NULL || value == "") return@mapNotNull null
            if (value !is String || !plainPath.matches(value) || "//" in value) fail("$key is not a plain path: ${value.toString().take(80)}")
            Shown(value, setAt(option.opt("date")))
        }
    }

    /** Today's and tomorrow's tables (the day read from each image); one day in both slots → the one set later. */
    fun days(shown: List<Shown>, today: LocalDate, load: (String) -> ZakarpattiaParser.Parsed): RegionDays {
        val latest = sortedMapOf<LocalDate, Pair<ZonedDateTime?, ZakarpattiaParser.Parsed>>()
        for (image in shown) {
            val parsed = load(image.path)
            val day = parsed.day
            if (day.isAfter(today.plusDays(MAX_AHEAD_DAYS))) fail("an image is for $day, which is not near")
            if (day.isBefore(today) || day.isAfter(today.plusDays(1))) continue
            val previous = latest[day]
            val before = previous?.first?.toInstant() ?: java.time.Instant.MIN
            val now = image.setAt?.toInstant() ?: java.time.Instant.MIN
            if (previous == null || before < now) latest[day] = image.setAt to parsed
        }
        val days = latest.mapValues { (_, value) ->
            value.second.groups.mapValues { (_, slots) -> DayEntry(if (slots.isEmpty()) 'n' else 's', slots) }
        }
        val updated = latest.values.mapNotNull { it.first }.maxByOrNull { it.toInstant() }
        return RegionDays(ZakarpattiaParser.GROUPS, days, updated?.format(stamp))
    }

    fun fetch(fetcher: HttpFetcher, decoder: PngDecoder, today: LocalDate): RegionDays {
        val shown = parseOptions(fetcher.fetchText(OPTIONS_URL, "application/ld+json"))
        return days(shown, today) { path ->
            synchronized(decoded) {
                decoded[path] ?: ZakarpattiaParser.parsePng(fetcher.fetchBytes(BASE_URL + path, "image/png"), decoder)
                    .also { decoded[path] = it }
            }
        }
    }

    /** Tests: forget decoded images. */
    fun clearCache() = synchronized(decoded) { decoded.clear() }
}

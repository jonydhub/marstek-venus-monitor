package com.doloh.marstekwidget.outage

import com.doloh.marstekwidget.testutil.Fixtures
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Zakarpattiaoblenergo PNG tables. Same cases and the same oracle numbers as server tests/test_zakarpattia.py (keep in
 * sync): the expected day, off windows (all 12 groups) and digit scores are the output of the reference Pillow parser
 * (fastiuk/ukraine-energy-monitor, MIT) on the same two images.
 */
class ZakarpattiaParserTest {
    /**
     * JVM stand-in for BitmapFactory: javax.imageio → non-premultiplied ARGB. Called reflectively: the unit-test
     * compile classpath is android.jar (no java.desktop), the JVM running the tests has it.
     */
    private val imageIo = PngDecoder { png ->
        val image = runCatching {
            Class.forName("javax.imageio.ImageIO").getMethod("read", InputStream::class.java).invoke(null, ByteArrayInputStream(png))
        }.getOrNull() ?: throw OutageSourceException("not a readable PNG")
        val cls = image.javaClass
        val w = cls.getMethod("getWidth").invoke(image) as Int
        val h = cls.getMethod("getHeight").invoke(image) as Int
        val argb = cls.getMethod("getRGB", Int::class.java, Int::class.java, Int::class.java, Int::class.java, IntArray::class.java, Int::class.java, Int::class.java)
            .invoke(image, 0, 0, w, h, null, 0, w) as IntArray
        PixelImage(w, h, argb)
    }

    private val nov20Png = Fixtures.bytes("zakarpattia_2026-11-20.png")
    private val dec07Png = Fixtures.bytes("zakarpattia_2026-12-07.png")

    private fun spans(vararg pairs: Pair<Int, Int>) = pairs.map { DaySlot(it.first, it.second) }

    private val nov20 = mapOf(
        "1.1" to spans(510 to 690, 960 to 1230), "1.2" to spans(510 to 690, 960 to 1230),
        "2.1" to spans(630 to 870, 1140 to 1410), "2.2" to spans(630 to 870, 1140 to 1410),
        "3.1" to spans(780 to 1050, 1410 to 1440), "3.2" to spans(780 to 1050, 1410 to 1440),
        "4.1" to spans(510 to 780, 1050 to 1320), "4.2" to spans(510 to 780, 1050 to 1320),
        "5.1" to spans(690 to 960, 1230 to 1440), "5.2" to spans(690 to 960, 1230 to 1440),
        "6.1" to spans(870 to 1140, 1320 to 1440), "6.2" to spans(870 to 1140, 1320 to 1440),
    )
    private val dec07 = mapOf(
        "1.1" to spans(720 to 900, 1080 to 1260),
        "1.2" to spans(810 to 990, 1170 to 1350),
        "2.1" to spans(630 to 810, 990 to 1170, 1350 to 1440),
        "2.2" to spans(780 to 960, 1140 to 1320),
        "3.1" to spans(630 to 810, 990 to 1170, 1320 to 1440),
        "3.2" to spans(630 to 810, 990 to 1170, 1320 to 1440),
        "4.1" to spans(780 to 960, 1140 to 1320),
        "4.2" to spans(480 to 630, 960 to 1140, 1320 to 1440),
        "5.1" to spans(900 to 1080, 1260 to 1440),
        "5.2" to spans(600 to 720, 960 to 1140, 1320 to 1440),
        "6.1" to spans(480 to 630, 810 to 990, 1170 to 1320),
        "6.2" to spans(480 to 630, 810 to 990, 1170 to 1320),
    )

    // Oracle (best digit, score, runner-up, score) of the 8 date digits.
    private val digitsNov20 = listOf(
        Triple('2', 0.0019, 0.2041), Triple('0', 0.0009, 0.1195), Triple('1', 0.0738, 0.3276), Triple('1', 0.0738, 0.3276),
        Triple('2', 0.0632, 0.2196), Triple('0', 0.0669, 0.1514), Triple('2', 0.0632, 0.2196), Triple('6', 0.0629, 0.125),
    )
    private val digitsDec07 = listOf(
        Triple('0', 0.0009, 0.1195), Triple('7', 0.0003, 0.3134), Triple('1', 0.0738, 0.3276), Triple('2', 0.0502, 0.2182),
        Triple('2', 0.0632, 0.2196), Triple('0', 0.0669, 0.1514), Triple('2', 0.0632, 0.2196), Triple('6', 0.0629, 0.125),
    )

    @Before
    @After
    fun clear() = ZakarpattiaSource.clearCache()

    private fun image(png: ByteArray = nov20Png) = imageIo.decode(png)

    private fun rectangle(img: PixelImage, x0: Int, y0: Int, x1: Int, y1: Int, rgb: Int): PixelImage {
        val argb = img.argb.copyOf()
        for (y in y0..minOf(y1, img.height - 1)) for (x in x0..minOf(x1, img.width - 1)) argb[y * img.width + x] = (0xFF shl 24) or rgb
        return PixelImage(img.width, img.height, argb)
    }

    /** «на 21.11.2026р.»: the "1" of ".11" pasted over the "0" of "20". */
    private fun tomorrow(img: PixelImage): PixelImage {
        val white = rectangle(img, 1326, 22, 1334, 38, 0xFFFFFF)
        val argb = white.argb.copyOf()
        for (y in 0 until 16) for (x in 0 until 8) argb[(22 + y) * img.width + 1326 + x] = img.argb[(22 + y) * img.width + 1339 + x]
        return PixelImage(img.width, img.height, argb)
    }

    private fun assertFails(message: String, block: () -> Unit) {
        try {
            block()
            fail("expected an error containing «$message»")
        } catch (e: OutageSourceException) {
            assertTrue(e.message, e.message!!.contains(message))
        }
    }

    // --- oracle ---

    @Test
    fun nov20MatchesTheReferenceParser() {
        val parsed = ZakarpattiaParser.parsePng(nov20Png, imageIo)
        assertEquals(LocalDate.of(2026, 11, 20), parsed.day)
        assertEquals(nov20, parsed.groups)
        assertEquals(emptyList<String>(), parsed.unknown)
    }

    @Test
    fun dec07MatchesTheReferenceParser() {
        val parsed = ZakarpattiaParser.parsePng(dec07Png, imageIo)
        assertEquals(LocalDate.of(2026, 12, 7), parsed.day)
        assertEquals(dec07, parsed.groups)
        assertEquals(ZakarpattiaParser.GROUPS, parsed.groups.keys.toList())
    }

    @Test
    fun digitScoresMatchTheReferenceExactly() {
        for ((png, expected) in listOf(nov20Png to digitsNov20, dec07Png to digitsDec07)) {
            val px = ZakarpattiaParser.pixels(image(png))
            val grid = ZakarpattiaParser.locateGrid(px)
            val (glyphs, templates) = ZakarpattiaParser.dateGlyphs(px, grid)
            assertEquals(8, glyphs.size)
            for ((glyph, want) in glyphs.zip(expected)) {
                val scores = ZakarpattiaParser.digitScores(glyph, templates, cap = 1.0)
                assertEquals(want.first, scores[0].second)
                assertEquals(want.second, scores[0].first, 0.00006)
                assertEquals(want.third, scores[1].first, 0.00006)
                assertTrue(scores[0].first <= ZakarpattiaParser.MATCH)
                assertTrue(scores[1].first - scores[0].first >= ZakarpattiaParser.MARGIN)
            }
        }
    }

    // --- edited images (the reference project's cases) ---

    @Test
    fun dayIsReadFromTheTitle() {
        val parsed = ZakarpattiaParser.parsePixels(tomorrow(image()))
        assertEquals(LocalDate.of(2026, 11, 21), parsed.day)
        assertEquals(nov20, parsed.groups)
    }

    @Test
    fun noDateAndSmudgedDigitFail() {
        assertFails("no date") { ZakarpattiaParser.parsePixels(rectangle(image(), 1300, 20, 1420, 40, 0xFFFFFF)) }
        assertFails("not readable") { ZakarpattiaParser.parsePixels(rectangle(image(), 1328, 26, 1330, 33, 0x000000)) }
    }

    @Test
    fun unknownColourLeavesOnlyThatGroupOut() {
        val parsed = ZakarpattiaParser.parsePixels(rectangle(image(), 210, 200, 270, 215, 0x808080))
        assertEquals(listOf("2.1"), parsed.unknown)
        assertEquals(11, parsed.groups.size)
        assertEquals(nov20["2.2"], parsed.groups["2.2"])
    }

    @Test
    fun unexpectedTablesFail() {
        assertFails("table columns") { ZakarpattiaParser.parsePixels(rectangle(image(), 0, 0, 2020, 530, 0xFFFFFF)) }
        assertFails("one per queue") { ZakarpattiaParser.parsePixels(rectangle(image(), 106, 158, 194, 184, 0x94CF51)) }
        assertFails("12 subqueue rows") { ZakarpattiaParser.parsePixels(rectangle(image(), 106, 158, 194, 184, 0xFFFFFF)) }
    }

    @Test
    fun headerIsCheckedBeforeDecoding() {
        val wrongSize = nov20Png.copyOf().also { it[20] = 0; it[21] = 0; it[22] = 0x13; it[23] = 0x88.toByte() } // 2020×5000
        val neverCalled = PngDecoder { throw AssertionError("decoded") }
        assertFails("2020×5000") { ZakarpattiaParser.parsePng(wrongSize, neverCalled) }
        assertFails("not a PNG") { ZakarpattiaParser.parsePng("<html>502</html>".toByteArray(), neverCalled) }
        assertFails("not a PNG") { ZakarpattiaParser.parsePng(ByteArray(0), neverCalled) }
        assertFails("over") { ZakarpattiaParser.parsePng(ByteArray(3 * 1024 * 1024), neverCalled) }
        // a truncated image: the decoder fails, cleanly
        assertFails("readable") { ZakarpattiaParser.parsePng(nov20Png.copyOf(200), imageIo) }
    }

    @Test
    fun transparencyIsCompositedOnWhiteLikePillow() {
        val img = PixelImage(4, 1, intArrayOf(0x000064FF, (128 shl 24) or 0x0064FF, (255 shl 24) or 0x0064FF, (200 shl 24) or 0x070707))
        val px = ZakarpattiaParser.pixels(img)
        assertArrayEquals(intArrayOf(0xFFFFFF, 0x7FB1FF, 0x0064FF, 0x3C3C3C), px.rgb)
        assertArrayEquals(intArrayOf(255, 171, 88, 60), px.lum) // Pillow convert("L")
    }

    // --- options and days ---

    private fun options(today: String, tomorrow: String, todaySet: String = "2026-11-20T10:10:33+00:00", tomorrowSet: String = "2026-11-20T18:40:00+00:00") =
        """{"hydra:member":[{"option_key":"successful_last_synk","value":""},
        {"option_key":"pw_gpv_image_today","value":"$today","date":"$todaySet"},
        {"option_key":"pw_gpv_image_tomorrow","value":"$tomorrow","date":"$tomorrowSet"}]}"""

    @Test
    fun parseOptions() {
        val shown = ZakarpattiaSource.parseOptions(options("/media/a_GPV.png", ""))
        assertEquals(listOf(ZakarpattiaSource.Shown("/media/a_GPV.png", ZonedDateTime.of(2026, 11, 20, 10, 10, 33, 0, ZoneId.of("Europe/Kyiv")))), shown)
        assertEquals(emptyList<ZakarpattiaSource.Shown>(), ZakarpattiaSource.parseOptions(options("", "")))
        assertEquals(2, ZakarpattiaSource.parseOptions("""[{"option_key":"pw_gpv_image_today","value":"/a.png"},{"option_key":"pw_gpv_image_tomorrow","value":"/b.png"}]""").size)
        for (hostile in listOf("""{"hydra:member":[]}""", """["x"]""", """{"x":1}""", "not json", options("https://evil.example/a.png", ""),
            options("//evil.example/a.png", ""), options("/media/../..//x", ""))) {
            assertFails("Zakarpattia") { ZakarpattiaSource.parseOptions(hostile) }
        }
    }

    @Test
    fun daysFromImages() {
        val nov20 = LocalDate.of(2026, 11, 20)
        val nov21 = LocalDate.of(2026, 11, 21)
        val results = mapOf(
            "/t.png" to ZakarpattiaParser.Parsed(nov20, mapOf("1.1" to spans(0 to 30)), emptyList()),
            "/m.png" to ZakarpattiaParser.Parsed(nov21, mapOf("1.1" to emptyList()), listOf("1.2")),
            "/again.png" to ZakarpattiaParser.Parsed(nov20, mapOf("1.1" to spans(60 to 90)), emptyList()),
            "/far.png" to ZakarpattiaParser.Parsed(LocalDate.of(2026, 12, 1), emptyMap(), emptyList()),
            "/old.png" to ZakarpattiaParser.Parsed(LocalDate.of(2026, 11, 19), emptyMap(), emptyList()),
        )
        val load = { path: String -> results.getValue(path) }
        val days = ZakarpattiaSource.days(ZakarpattiaSource.parseOptions(options("/t.png", "/m.png")), nov20, load)
        assertEquals(listOf(nov20, nov21), days.days.keys.toList())
        assertEquals(DayEntry('s', spans(0 to 30)), days.days[nov20]!!["1.1"])
        assertEquals(mapOf("1.1" to DayEntry('n', emptyList())), days.days[nov21]) // 1.2 unrecognised: absent
        assertEquals("2026-11-20T18:40:00+02:00", days.updatedAt)
        assertEquals(ZakarpattiaParser.GROUPS, days.groups)
        // one day in both slots: the one set later wins, whatever the slot
        val later = ZakarpattiaSource.days(ZakarpattiaSource.parseOptions(options("/t.png", "/again.png", tomorrowSet = "2026-11-20T12:00:00+00:00")), nov20, load)
        assertEquals(spans(60 to 90), later.days[nov20]!!["1.1"]!!.slots)
        val earlier = ZakarpattiaSource.days(ZakarpattiaSource.parseOptions(options("/t.png", "/again.png", tomorrowSet = "2026-11-20T09:00:00+00:00")), nov20, load)
        assertEquals(spans(0 to 30), earlier.days[nov20]!!["1.1"]!!.slots)
        // tomorrow's image in "today" late in the evening is still tomorrow's; yesterday's is skipped
        val late = ZakarpattiaSource.days(ZakarpattiaSource.parseOptions(options("/m.png", "/old.png")), nov20, load)
        assertEquals(listOf(nov21), late.days.keys.toList())
        assertFails("not near") { ZakarpattiaSource.days(ZakarpattiaSource.parseOptions(options("/far.png", "")), nov20, load) }
    }

    // --- chain end to end ---

    private class FakeFetcher(private val text: Map<String, String>, private val bytes: Map<String, ByteArray>) : HttpFetcher {
        val urls = mutableListOf<String>()
        override fun get(url: String, headers: Map<String, String>): HttpResponse {
            urls += url
            return HttpResponse(200, text[url] ?: throw IOException("no route $url"), null, null)
        }

        override fun getBytes(url: String, headers: Map<String, String>): HttpResponse {
            urls += url
            return HttpResponse(200, null, null, null, bytes[url] ?: throw IOException("no route $url"))
        }
    }

    @Test
    fun chainFetchesLiveCaptureAndCachesDecodedImageByPath() {
        val path = "/media/2026/12/6b168d0dc5f97_GPV.png"
        val opts = options(path, "", todaySet = "2026-12-07T12:12:14+00:00", tomorrowSet = "2026-12-06T20:08:33+00:00")
        val today = LocalDate.of(2026, 12, 7)
        val fetcher = FakeFetcher(mapOf(ZakarpattiaSource.OPTIONS_URL to opts), mapOf(ZakarpattiaSource.BASE_URL + path to dec07Png))
        val result = OutageProviderChain.standard(fetcher, imageIo).fetch("zakarpattia", "4.1", today)
        val s = result.schedule!!
        assertEquals(OutageSourceKind.ZAKARPATTIA, s.source)
        assertEquals(listOf(today), s.publishedDates)
        assertEquals(listOf("13:00" to "16:00", "19:00" to "22:00"), s.windows.map { "%02d:%02d".format(it.start.hour, it.start.minute) to "%02d:%02d".format(it.end.hour, it.end.minute) })
        assertEquals("2026-12-07T12:12:14+02:00", s.updatedAt)
        assertEquals(listOf(ZakarpattiaSource.OPTIONS_URL, ZakarpattiaSource.BASE_URL + path), fetcher.urls)
        // another queue («Інші графіки»): the image is not downloaded or decoded again
        val other = FakeFetcher(mapOf(ZakarpattiaSource.OPTIONS_URL to opts), emptyMap())
        val second = OutageProviderChain.standard(other, PngDecoder { throw AssertionError("decoded again") }).fetch("zakarpattia", "4.2", today)
        assertEquals(listOf(ZakarpattiaSource.OPTIONS_URL), other.urls)
        assertEquals(8, second.schedule!!.windows.first().start.hour)
    }

    @Test
    fun nothingPublishedFallsThroughAndUnknownQueueFails() {
        val fetcher = FakeFetcher(mapOf(ZakarpattiaSource.OPTIONS_URL to options("", "")), emptyMap())
        val result = OutageProviderChain.standard(fetcher, imageIo).fetch("zakarpattia", "1.1", LocalDate.of(2026, 12, 7))
        assertTrue(result.notes.toString(), result.notes.first().startsWith("zakarpattia: empty"))
        val provider = OfficialOutageProvider(fetcher, imageIo)
        val source = OfficialSources.listFor("zakarpattia").single()
        assertFails("queue 7.1 not found") { provider.fetchFrom(source, "7.1", LocalDate.of(2026, 12, 7)) }
    }

    @Test
    fun brokenImageIsAnErrorAndNotCached() {
        val path = "/media/x_GPV.png"
        val fetcher = FakeFetcher(mapOf(ZakarpattiaSource.OPTIONS_URL to options(path, "")), mapOf(ZakarpattiaSource.BASE_URL + path to "junk".toByteArray()))
        val result = OutageProviderChain.standard(fetcher, imageIo).fetch("zakarpattia", "1.1", LocalDate.of(2026, 11, 20))
        assertTrue(result.notes.toString(), result.notes.first().startsWith("zakarpattia: Zakarpattia: not a PNG"))
        OutageProviderChain.standard(fetcher, imageIo).fetch("zakarpattia", "1.1", LocalDate.of(2026, 11, 20))
        assertEquals(2, fetcher.urls.count { it.endsWith(path) })
    }

    // --- binary bodies through the 10-minute cache ---

    @Test
    fun cachingFetcherKeepsBinaryBodiesIntactAsBase64() {
        val all = ByteArray(256) { it.toByte() } + nov20Png.copyOf(64)
        var now = 0L
        val requests = mutableListOf<Map<String, String>>()
        var next = HttpResponse(200, null, "\"png\"", null, all)
        val recorder = object : HttpFetcher {
            override fun get(url: String, headers: Map<String, String>): HttpResponse = throw AssertionError("text path")
            override fun getBytes(url: String, headers: Map<String, String>): HttpResponse {
                requests += headers
                return next
            }
        }
        val store = HttpCache.InMemory()
        val cache = CachingHttpFetcher(recorder, store, minIntervalMillis = 600_000, clock = { now })
        assertArrayEquals(all, cache.getBytes("u", emptyMap()).bytes)
        assertEquals(null, store.get("u")) // not under the text key
        assertArrayEquals(all, java.util.Base64.getDecoder().decode(store.get(CachingHttpFetcher.BYTES_PREFIX + "u")!!.body))
        now = 300_000
        assertArrayEquals(all, cache.getBytes("u", emptyMap()).bytes)
        assertEquals(1, requests.size) // within 10 minutes: no network
        now = 700_000
        next = HttpResponse(304, null, null, null)
        val revalidated = cache.getBytes("u", emptyMap())
        assertEquals(200, revalidated.code)
        assertArrayEquals(all, revalidated.bytes)
        assertEquals("\"png\"", requests[1]["If-None-Match"])
        assertTrue(requests.all { it["User-Agent"]!!.startsWith("MarstekEnergy/") })
    }
}

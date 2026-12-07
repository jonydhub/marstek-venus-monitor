"""Zakarpattiaoblenergo PNG schedules: stdlib PNG reader + table/date parser (port of fastiuk/ukraine-energy-monitor,
MIT) checked against that project's Pillow parser run as an oracle on the same images:

  ~/.hermes/cache/scratch/uem/run_oracle.sh tests/fixtures/zakarpattia_2026-11-20.png tests/fixtures/zakarpattia_2026-12-07.png

The expected day and off windows below are the oracle's output, all 12 groups, for both images
(20.11.2026 = the reference project's fixture, 07.12.2026 = live image /media/2026/12/6b168d0dc5f97_GPV.png).
"""
import struct
import time
import unittest
import zlib
from datetime import date, datetime
from pathlib import Path
from zoneinfo import ZoneInfo

import zakarpattia as z
from netcache import CachedJsonClient
from oblenergo import DIRECT_FETCHERS
from pngread import Image, PngError, decode_png

KYIV = ZoneInfo("Europe/Kyiv")
FIXTURES = Path(__file__).resolve().parent / "fixtures"
PNG_NOV20 = (FIXTURES / "zakarpattia_2026-11-20.png").read_bytes()
PNG_DEC07 = (FIXTURES / "zakarpattia_2026-12-07.png").read_bytes()

# Oracle output (minutes from Kyiv midnight, off windows).
NOV20 = {
    "1.1": [[510, 690], [960, 1230]],
    "1.2": [[510, 690], [960, 1230]],
    "2.1": [[630, 870], [1140, 1410]],
    "2.2": [[630, 870], [1140, 1410]],
    "3.1": [[780, 1050], [1410, 1440]],
    "3.2": [[780, 1050], [1410, 1440]],
    "4.1": [[510, 780], [1050, 1320]],
    "4.2": [[510, 780], [1050, 1320]],
    "5.1": [[690, 960], [1230, 1440]],
    "5.2": [[690, 960], [1230, 1440]],
    "6.1": [[870, 1140], [1320, 1440]],
    "6.2": [[870, 1140], [1320, 1440]],
}
DEC07 = {
    "1.1": [[720, 900], [1080, 1260]],
    "1.2": [[810, 990], [1170, 1350]],
    "2.1": [[630, 810], [990, 1170], [1350, 1440]],
    "2.2": [[780, 960], [1140, 1320]],
    "3.1": [[630, 810], [990, 1170], [1320, 1440]],
    "3.2": [[630, 810], [990, 1170], [1320, 1440]],
    "4.1": [[780, 960], [1140, 1320]],
    "4.2": [[480, 630], [960, 1140], [1320, 1440]],
    "5.1": [[900, 1080], [1260, 1440]],
    "5.2": [[600, 720], [960, 1140], [1320, 1440]],
    "6.1": [[480, 630], [810, 990], [1170, 1320]],
    "6.2": [[480, 630], [810, 990], [1170, 1320]],
}
# Oracle's (best digit, score, runner-up, score) for the 8 date digits of each title.
DIGITS_NOV20 = [["2", 0.0019, "3", 0.2041], ["0", 0.0009, "9", 0.1195], ["1", 0.0738, "2", 0.3276],
                ["1", 0.0738, "2", 0.3276], ["2", 0.0632, "3", 0.2196], ["0", 0.0669, "9", 0.1514],
                ["2", 0.0632, "3", 0.2196], ["6", 0.0629, "0", 0.125]]
DIGITS_DEC07 = [["0", 0.0009, "9", 0.1195], ["7", 0.0003, "2", 0.3134], ["1", 0.0738, "2", 0.3276],
                ["2", 0.0502, "3", 0.2182], ["2", 0.0632, "3", 0.2196], ["0", 0.0669, "9", 0.1514],
                ["2", 0.0632, "3", 0.2196], ["6", 0.0629, "0", 0.125]]


# --- helpers: a tiny PNG encoder and Pillow-like edits on decoded pixels ---

def _chunk(kind, body):
    return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))


def _filter_row(kind, row, prior, bpp):
    out = bytearray(len(row))
    for i, value in enumerate(row):
        a = row[i - bpp] if i >= bpp else 0
        b = prior[i]
        c = prior[i - bpp] if i >= bpp else 0
        if kind == 0:
            pred = 0
        elif kind == 1:
            pred = a
        elif kind == 2:
            pred = b
        elif kind == 3:
            pred = (a + b) >> 1
        else:
            p = a + b - c
            pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
            pred = a if pa <= pb and pa <= pc else (b if pb <= pc else c)
        out[i] = (value - pred) & 255
    return bytes(out)


def encode_png(width, height, pixels, colour=2, filters=(0,)):
    bpp = {0: 1, 2: 3, 4: 2, 6: 4}[colour]
    stride = width * bpp
    raw, prior = bytearray(), bytes(stride)
    for y in range(height):
        row = bytes(pixels[y * stride:(y + 1) * stride])
        kind = filters[y % len(filters)]
        raw += bytes([kind]) + (row if kind == 0 else _filter_row(kind, row, prior, bpp))
        prior = row
    header = struct.pack(">IIBBBBB", width, height, 8, colour, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", header) + _chunk(b"IDAT", zlib.compress(bytes(raw)))
            + _chunk(b"IEND", b""))


def rectangle(image, box, colour):
    """ImageDraw.rectangle: both corners inclusive."""
    x0, y0, x1, y1 = box
    rgb = bytearray(image.rgb)
    for y in range(max(y0, 0), min(y1, image.height - 1) + 1):
        for x in range(max(x0, 0), min(x1, image.width - 1) + 1):
            rgb[(y * image.width + x) * 3:(y * image.width + x) * 3 + 3] = bytes(colour)
    return Image(image.width, image.height, rgb)


def paste(image, box, to):
    """image.paste(image.crop(box), to)."""
    x0, y0, x1, y1 = box
    rgb = bytearray(image.rgb)
    for y in range(y1 - y0):
        src = ((y0 + y) * image.width + x0) * 3
        dst = ((to[1] + y) * image.width + to[0]) * 3
        rgb[dst:dst + (x1 - x0) * 3] = image.rgb[src:src + (x1 - x0) * 3]
    return Image(image.width, image.height, rgb)


WHITE, BLACK = (255, 255, 255), (0, 0, 0)
ZAK_ZERO, ZAK_ONE = (1326, 22, 1334, 38), (1339, 22, 1347, 38)  # "0" of "20" and "1" of ".11" in the title


def tomorrow(image):
    """«на 21.11.2026р.»: the "1" pasted over the "0" (as the reference project's test)."""
    return paste(rectangle(image, ZAK_ZERO, WHITE), ZAK_ONE, ZAK_ZERO[:2])


def fixture_image(png=PNG_NOV20):
    return decode_png(png)


class PngReaderTests(unittest.TestCase):
    def test_all_five_filters_and_colour_types_round_trip(self):
        width, height = 13, 7
        for colour, bpp in ((0, 1), (2, 3), (4, 2), (6, 4)):
            pixels = bytes((x * 37 + y * 11 + c * 101 + (x * y) % 7) & 255
                           for y in range(height) for x in range(width) for c in range(bpp))
            if colour in (4, 6):  # opaque alpha: the colours come through unchanged
                pixels = bytes(255 if i % bpp == bpp - 1 else v for i, v in enumerate(pixels))
            image = decode_png(encode_png(width, height, pixels, colour, filters=(0, 1, 2, 3, 4)))
            self.assertEqual((image.width, image.height), (width, height))
            for y in range(height):
                for x in range(width):
                    p = pixels[(y * width + x) * bpp:(y * width + x + 1) * bpp]
                    expected = (p[0],) * 3 if colour in (0, 4) else tuple(p[:3])
                    self.assertEqual(image.pixel(x, y), expected, (colour, x, y))

    def test_transparency_is_composited_on_white_like_pillow(self):
        pixels = bytes([0, 100, 255, 0, 0, 100, 255, 128, 0, 100, 255, 255, 7, 7, 7, 200])
        image = decode_png(encode_png(4, 1, pixels, colour=6))
        # Pillow paste-with-mask onto white: DIV255(255 * (255 - a) + c * a)
        self.assertEqual([image.pixel(x, 0) for x in range(4)],
                         [(255, 255, 255), (127, 177, 255), (0, 100, 255), (60, 60, 60)])  # checked with Pillow

    def test_luminance_matches_pillow_l(self):
        image = Image(3, 1, bytes([255, 0, 0, 0, 255, 0, 10, 20, 30]))
        self.assertEqual(list(image.lum), [76, 150, 18])  # Pillow: Image.new("RGB", ...).convert("L")

    def test_fixtures_are_rgba_2020x530(self):
        for png in (PNG_NOV20, PNG_DEC07):
            image = decode_png(png, z.WIDTHS, z.HEIGHTS)
            self.assertEqual((image.width, image.height), (2020, 530))

    def test_garbage_fails_cleanly_and_fast(self):
        good = PNG_NOV20
        cases = {
            "empty": b"",
            "text": b"<html>502 Bad Gateway</html>",
            "truncated": good[:len(good) // 2],
            "bad crc": good[:40] + bytes([good[40] ^ 0xFF]) + good[41:],
            "not png": b"GIF89a" + good[6:],
            "huge": encode_png(1, 1, b"\0\0\0")[:16] + struct.pack(">II", 50000, 50000) + b"\x08\x02\0\0\0",
            "too large": b"\x89PNG\r\n\x1a\n" + b"\0" * (3 * 1024 * 1024),
            "palette": b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 3, 0, 0, 0))
                       + _chunk(b"PLTE", b"\0\0\0") + _chunk(b"IDAT", zlib.compress(b"\0\0")) + _chunk(b"IEND", b""),
            "16-bit": b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 16, 2, 0, 0, 0)),
            "no IEND": encode_png(2, 2, bytes(12))[:-12],
            "short data": b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", struct.pack(">IIBBBBB", 4, 4, 8, 2, 0, 0, 0))
                          + _chunk(b"IDAT", zlib.compress(b"\0" * 10)) + _chunk(b"IEND", b""),
            "bad zlib": b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
                        + _chunk(b"IDAT", b"not zlib") + _chunk(b"IEND", b""),
            "bad filter": b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
                          + _chunk(b"IDAT", zlib.compress(b"\x07\0\0\0")) + _chunk(b"IEND", b""),
        }
        started = time.monotonic()
        for name, data in cases.items():
            with self.subTest(name), self.assertRaises(PngError):
                decode_png(data, z.WIDTHS if name == "huge" else None)
        # A decompression bomb: 1×1 declared, megabytes of zeros inflated → refused, not inflated whole.
        bomb = (b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
                + _chunk(b"IDAT", zlib.compress(bytes(50_000_000), 9)) + _chunk(b"IEND", b""))
        with self.assertRaises(PngError):
            decode_png(bomb)
        self.assertLess(time.monotonic() - started, 5)

    def test_wrong_size_is_refused_from_the_header(self):
        png = encode_png(10, 10, bytes(300))
        with self.assertRaisesRegex(PngError, "10×10"):
            z.parse_image(png)


class OracleTests(unittest.TestCase):
    def test_20_11_2026_matches_the_reference_parser(self):
        day, groups, unknown = z.parse_image(PNG_NOV20)
        self.assertEqual(day, date(2026, 11, 20))
        self.assertEqual(groups, NOV20)
        self.assertEqual(unknown, [])

    def test_07_12_2026_matches_the_reference_parser(self):
        day, groups, unknown = z.parse_image(PNG_DEC07)
        self.assertEqual(day, date(2026, 12, 7))
        self.assertEqual(groups, DEC07)
        self.assertEqual(unknown, [])

    def test_digit_scores_match_the_reference_exactly(self):
        for png, expected in ((PNG_NOV20, DIGITS_NOV20), (PNG_DEC07, DIGITS_DEC07)):
            image = decode_png(png)
            grid = z.locate_grid(image)
            grey = z.Grey(image.width, image.height, image.lum)
            templates, sample = z._templates(grey, grid)
            strip = grey.crop(grid["hours"][0][0], grid["title"][0] + 1, grid["hours"][-1][1], grid["title"][1] - 1)
            glyphs = [p for g in z._glyphs(strip) for p in z._split(g, sample.w)]
            kinds = "".join("d" if abs(g.h - sample.h) <= 1 and g.w <= 1.4 * sample.w
                            else "." if g.w <= sample.w / 2 and g.h <= sample.h / 3 else "?" for g in glyphs)
            at = kinds.index("dd.dd.dddd")
            digits = [g for i, g in enumerate(glyphs[at:at + 10]) if i not in (2, 5)]
            got = []
            for glyph in digits:
                prepared = z._prepared(glyph)
                scores = sorted((min(z._distance(prepared, t) for t in found), d) for d, found in templates.items())
                got.append([scores[0][1], round(scores[0][0], 4), scores[1][1], round(scores[1][0], 4)])
            self.assertEqual(got, expected)
            for best_digit, best, _second_digit, second in got:  # every digit with a clear margin
                self.assertLessEqual(best, z.MATCH)
                self.assertGreaterEqual(second - best, z.MARGIN)


class EditedImageTests(unittest.TestCase):
    """The reference project's edited-fixture cases, edits applied to the decoded pixels."""

    def test_day_is_read_from_the_title(self):
        day, groups, _ = z.parse_pixels(tomorrow(fixture_image()))
        self.assertEqual(day, date(2026, 11, 21))
        self.assertEqual(groups, NOV20)

    def test_no_date(self):
        with self.assertRaisesRegex(z.ZakarpattiaFormatError, "no date"):
            z.parse_pixels(rectangle(fixture_image(), (1300, 20, 1420, 40), WHITE))

    def test_smudged_digit_is_not_guessed(self):
        with self.assertRaisesRegex(z.ZakarpattiaFormatError, "not readable"):
            z.parse_pixels(rectangle(fixture_image(), (1328, 26, 1330, 33), BLACK))

    def test_unknown_colour_leaves_only_that_group_out(self):
        day, groups, unknown = z.parse_pixels(rectangle(fixture_image(), (210, 200, 270, 215), (128, 128, 128)))
        self.assertEqual(unknown, ["2.1"])
        self.assertEqual(len(groups), 11)
        self.assertNotIn("2.1", groups)
        self.assertEqual(groups["2.2"], NOV20["2.2"])

    def test_unexpected_tables(self):
        for box, colour, error in (((0, 0, 2020, 530), WHITE, "table columns"),
                                   ((106, 158, 194, 184), (148, 207, 81), "one per queue"),
                                   ((106, 158, 194, 184), WHITE, "12 subqueue rows")):
            with self.subTest(error), self.assertRaisesRegex(z.ZakarpattiaFormatError, error):
                z.parse_pixels(rectangle(fixture_image(), box, colour))


def options(today, tomorrow_path, today_set="2026-11-20T10:10:33+00:00", tomorrow_set="2026-11-20T18:40:00+00:00"):
    return {"hydra:member": [
        {"option_key": "successful_last_synk", "value": ""},
        {"option_key": "pw_gpv_image_today", "value": today, "date": today_set},
        {"option_key": "pw_gpv_image_tomorrow", "value": tomorrow_path, "date": tomorrow_set},
    ]}


class OptionsTests(unittest.TestCase):
    def test_parse_options(self):
        shown = z.parse_options(options("/media/a_GPV.png", ""))
        self.assertEqual(shown, [("/media/a_GPV.png", datetime(2026, 11, 20, 10, 10, 33, tzinfo=KYIV))])
        self.assertEqual(z.parse_options(options("", "")), [])
        self.assertEqual(len(z.parse_options(options("/a.png", "/b.png")["hydra:member"])), 2)  # plain list
        for hostile in ({"hydra:member": []}, ["x"], {"x": 1}, options("https://evil.example/a.png", ""),
                        options("//evil.example/a.png", ""), options("/media/../..//x", "")):
            with self.subTest(hostile), self.assertRaises(z.ZakarpattiaFormatError):
                z.parse_options(hostile)

    def results(self, mapping):
        return lambda path: mapping[path]

    def test_entry_days(self):
        now = datetime(2026, 11, 20, 19, 0, tzinfo=KYIV)
        nov20, nov21 = date(2026, 11, 20), date(2026, 11, 21)
        load = self.results({"/t.png": (nov20, {"1.1": [[0, 30]]}, []), "/m.png": (nov21, {"1.1": []}, ["1.2"]),
                             "/again.png": (nov20, {"1.1": [[60, 90]]}, []),
                             "/far.png": (date(2026, 12, 1), {}, []), "/old.png": (date(2026, 11, 19), {}, [])})
        entry = z.entry_from_images(z.parse_options(options("/t.png", "/m.png")), load, now)
        self.assertEqual(list(entry["days"]), ["2026-11-20", "2026-11-21"])
        self.assertEqual(entry["days"]["2026-11-20"]["1.1"], {"s": "s", "i": [[0, 30, 0]]})
        self.assertEqual(entry["days"]["2026-11-21"], {"1.1": {"s": "n", "i": []}})  # 1.2 unrecognised: absent
        self.assertEqual(entry["updatedAt"], "2026-11-20T18:40:00+02:00")
        self.assertEqual(entry["groups"], list(z.GROUPS))
        # One day in both slots: the one set later wins (whatever the slot).
        both = options("/t.png", "/again.png", tomorrow_set="2026-11-20T12:00:00+00:00")
        self.assertEqual(z.entry_from_images(z.parse_options(both), load, now)["days"]["2026-11-20"]["1.1"]["i"],
                         [[60, 90, 0]])
        earlier = options("/t.png", "/again.png", tomorrow_set="2026-11-20T09:00:00+00:00")
        self.assertEqual(z.entry_from_images(z.parse_options(earlier), load, now)["days"]["2026-11-20"]["1.1"]["i"],
                         [[0, 30, 0]])
        # Tomorrow's image put in "today" late in the evening is still tomorrow's; yesterday's is skipped.
        late = z.entry_from_images(z.parse_options(options("/m.png", "/old.png")), load, now)
        self.assertEqual(list(late["days"]), ["2026-11-21"])
        with self.assertRaisesRegex(z.ZakarpattiaFormatError, "not near"):
            z.entry_from_images(z.parse_options(options("/far.png", "")), load, now)
        self.assertEqual(z.entry_from_images([], load, now)["days"], {})


class FakeClient:
    def __init__(self, json_by_url, bytes_by_url):
        self.json_by_url, self.bytes_by_url, self.calls = json_by_url, bytes_by_url, []

    def get(self, url):
        self.calls.append(url)
        return self.json_by_url[url]

    def get_bytes(self, url, accept="*/*"):
        self.calls.append(url)
        return self.bytes_by_url[url]


class FetcherTests(unittest.TestCase):
    def setUp(self):
        z._DECODED.clear()

    def test_registered_with_the_direct_fetchers(self):
        self.assertIs(DIRECT_FETCHERS["zakarpattia"], z.ZakarpattiaFetcher)
        self.assertEqual(z.ZakarpattiaFetcher.label, "Закарпаттяобленерго")
        self.assertTrue(z.OPTIONS_URL.endswith("?option_key[]=pw_gpv_image_today&option_key[]=pw_gpv_image_tomorrow"))

    def test_end_to_end_with_live_capture_and_decoded_cache(self):
        path = "/media/2026/12/6b168d0dc5f97_GPV.png"
        payload = options(path, "", today_set="2026-12-07T12:12:14+00:00", tomorrow_set="2026-12-06T20:08:33+00:00")
        client = FakeClient({z.OPTIONS_URL: payload}, {z.BASE_URL + path: PNG_DEC07})
        now = datetime(2026, 12, 7, 13, 0, tzinfo=KYIV)
        result = z.ZakarpattiaFetcher("4.1", client=client).fetch(now=now)
        self.assertEqual(result["schedules"], [{"date": "2026-12-07", "updated_at": "2026-12-07T12:12:14+02:00",
                                                "groups": {"4.1": [
                                                    ("2026-12-07T13:00:00+02:00", "2026-12-07T16:00:00+02:00"),
                                                    ("2026-12-07T19:00:00+02:00", "2026-12-07T22:00:00+02:00")]}}])
        self.assertEqual((result["maybe"], result["emergency"], result["stale"]), ([], False, False))
        self.assertEqual(client.calls, [z.OPTIONS_URL, z.BASE_URL + path])
        # Another queue (another fetcher/client, as «Інші графіки» creates): the image is not downloaded again.
        other = FakeClient({z.OPTIONS_URL: payload}, {})
        result = z.ZakarpattiaFetcher("4.2", client=other).fetch(now=now)
        self.assertEqual(other.calls, [z.OPTIONS_URL])
        self.assertEqual(result["schedules"][0]["groups"]["4.2"][0],
                         ("2026-12-07T08:00:00+02:00", "2026-12-07T10:30:00+02:00"))

    def test_nothing_published_and_unknown_queue(self):
        client = FakeClient({z.OPTIONS_URL: options("", "")}, {})
        self.assertEqual(z.ZakarpattiaFetcher("1.1", client=client).fetch(now=datetime(2026, 12, 7, tzinfo=KYIV))
                         ["schedules"], [])
        with self.assertRaises(LookupError):
            z.ZakarpattiaFetcher("7.1", client=client).fetch()

    def test_broken_image_raises_and_is_not_cached(self):
        client = FakeClient({z.OPTIONS_URL: options("/media/x_GPV.png", "")}, {z.BASE_URL + "/media/x_GPV.png": b"junk"})
        with self.assertRaises(PngError):
            z.ZakarpattiaFetcher("1.1", client=client).fetch(now=datetime(2026, 11, 20, 12, tzinfo=KYIV))
        self.assertNotIn("/media/x_GPV.png", z._DECODED)


class BytesClientTests(unittest.TestCase):
    def test_get_bytes_returns_raw_body_with_conditional_requests(self):
        calls = []

        def opener(url, headers, timeout):
            calls.append(dict(headers))
            if len(calls) == 1:
                return 200, {"ETag": '"png"'}, PNG_NOV20
            return 304, {}, b""

        clock = [0.0]
        client = CachedJsonClient(opener=opener, ttl=600, clock=lambda: clock[0], accept="application/ld+json")
        self.assertEqual(client.get_bytes("https://x.test/a.png", accept="image/png"), PNG_NOV20)
        self.assertEqual(calls[0]["Accept"], "image/png")
        clock[0] = 700
        self.assertEqual(client.get_bytes("https://x.test/a.png"), PNG_NOV20)  # 304 -> cached bytes
        self.assertEqual(calls[1]["If-None-Match"], '"png"')


if __name__ == "__main__":
    unittest.main()

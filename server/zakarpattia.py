"""Zakarpattiaoblenergo: schedules published only as PNG tables on the inneti platform.

    GET https://api-outage-zakarpat-energy.inneti.net/api/options?option_key[]=pw_gpv_image_today&option_key[]=pw_gpv_image_tomorrow
        (Accept: application/ld+json)
    -> {"hydra:member": [{"option_key": "pw_gpv_image_today", "value": "/media/2026/12/6b168d0dc5f97_GPV.png",
                          "date": "2026-12-07T12:12:14+00:00"}, ...]}

`value` "" = no image; `date` = when the option was set, Kyiv wall-clock time labelled UTC. Which slot
holds which day is up to whoever uploads, so the day is read from the image title
«Прогнозовані години включення/відключення електроенергії на 07.12.2026р.».

Image parser ported from fastiuk/ukraine-energy-monitor (MIT License, Copyright (c) 2026 Yevhen Fastiuk,
https://github.com/fastiuk/ukraine-energy-monitor) src/ua_outages/providers/zakarpattia.py, rewritten for
raw pixel arrays (stdlib only, `pngread`). Same steps and thresholds:

- the grid is located from its black lines: 26 columns («Черга», «Підчерга», 24 hours) and 12 subqueue
  rows whose «Підчерга» cell is coloured, title + header bands right above them;
- each half-hour cell is white (power on) or the row's «Підчерга» colour (off); any other colour leaves
  that subqueue unrecognised (absent from the day), never guessed;
- the date is read without OCR: the header's bold rotated «HH:00» labels are the digit templates the
  title's «DD.MM.YYYY» is matched against at the best sub-pixel alignment (×3 bilinear upscale, Pillow's
  exact resampling); a digit matching no template closely, or two alike, fails the image — a wrong day
  is worse than none. Days more than 7 days ahead are an error; only today/tomorrow are kept; one day in
  both slots → the one set later.

Output: a ua-outages-style entry {"updatedAt", "groups", "days": {date: {group: {"s", "i"}}}} for
`uaoutages.parse_region_days`, like the other oblenergo fetchers.
"""
from __future__ import annotations

import re
import threading
from collections import Counter, OrderedDict
from datetime import date, datetime, timedelta
from itertools import combinations
from typing import NoReturn
from zoneinfo import ZoneInfo

from netcache import CachedJsonClient
from pngread import decode_png
from uaoutages import parse_region_days

KYIV = ZoneInfo("Europe/Kyiv")
BASE_URL = "https://api-outage-zakarpat-energy.inneti.net"
OPTION_KEYS = ("pw_gpv_image_today", "pw_gpv_image_tomorrow")
OPTIONS_URL = f"{BASE_URL}/api/options?" + "&".join(f"option_key[]={key}" for key in OPTION_KEYS)
MAX_MEMBERS = 100

GROUPS = tuple(f"{q}.{s}" for q in range(1, 7) for s in (1, 2))
HOURS = 24
WIDTHS, HEIGHTS = range(1000, 3001), range(260, 1001)  # 2020×530 since 20.11.2026
LINE_LEVEL = 64  # luminance below = grid line
INK_LEVEL = 160  # luminance below = text ink
WHITE = (255, 255, 255)
COLOR_TOLERANCE = 24
MIN_CELL = 8  # narrower spans between lines are gaps of double borders
INSET = 3  # pixels trimmed from each side of a cell before reading its colour
UP = 3  # sub-pixel steps per pixel when aligning a glyph with a template
MATCH = 0.08  # same digit: 0.00–0.07 on real images; different digits: 0.12 and more
MARGIN = 0.05  # every other digit's templates must differ by this much more
TEMPLATES_PER_DIGIT = 4
MAX_AHEAD = timedelta(days=7)
_PLAIN_PATH = re.compile(r"/[A-Za-z0-9_.-][A-Za-z0-9_./-]{0,299}")
_LINE_TABLE = bytes(1 if v < LINE_LEVEL else 0 for v in range(256))
_INK_TABLE = bytes(1 if v < INK_LEVEL else 0 for v in range(256))
_INVERT = bytes(255 - v for v in range(256))


class ZakarpattiaFormatError(ValueError):
    pass


def fail(message) -> NoReturn:
    raise ZakarpattiaFormatError("Zakarpattia: " + message)


def runs(flags):
    """[start, end) of every run of true values."""
    found, start = [], None
    for i, flag in enumerate(flags):
        if flag and start is None:
            start = i
        elif not flag and start is not None:
            found.append((start, i))
            start = None
    if start is not None:
        found.append((start, len(flags)))
    return found


# --- options ---

def _set_at(value):
    if not isinstance(value, str) or len(value) > 40:
        return None
    try:
        moment = datetime.fromisoformat(value)
    except ValueError:
        return None
    return moment.replace(tzinfo=KYIV)  # Kyiv wall-clock labelled UTC


def parse_options(payload):
    """[(path, set_at|None)] of the images on show, today's slot first; [] while there are none."""
    members = payload.get("hydra:member") if isinstance(payload, dict) else payload
    if not isinstance(members, list) or len(members) > MAX_MEMBERS:
        fail("options response has no list of options")
    options = {m["option_key"]: m for m in members if isinstance(m, dict) and m.get("option_key") in OPTION_KEYS}
    if not options:
        fail("no schedule image options")
    shown = []
    for key in OPTION_KEYS:
        option = options.get(key, {})
        value = option.get("value")
        if value in (None, ""):
            continue
        if not isinstance(value, str) or not _PLAIN_PATH.fullmatch(value) or "//" in value:
            fail(f"{key} is not a plain path: {str(value)[:80]!r}")
        shown.append((value, _set_at(option.get("date"))))
    return shown


# --- greyscale helpers (Pillow "L" semantics) ---

class Grey:
    __slots__ = ("w", "h", "d")

    def __init__(self, w, h, d):
        self.w, self.h, self.d = w, h, bytes(d)

    def crop(self, x0, y0, x1, y1):
        """Pillow crop: areas outside the image read as 0."""
        w, h = max(0, x1 - x0), max(0, y1 - y0)
        out = bytearray(w * h)
        cx0, cx1 = max(x0, 0), min(x1, self.w)
        for y in range(max(y0, 0), min(y1, self.h)):
            if cx1 > cx0:
                out[(y - y0) * w + cx0 - x0:(y - y0) * w + cx1 - x0] = self.d[y * self.w + cx0:y * self.w + cx1]
        return Grey(w, h, out)

    def rotate_cw(self):
        """rotate(-90, expand=True) = transpose ROTATE_270."""
        return Grey(self.h, self.w, b"".join(self.d[x::self.w][::-1] for x in range(self.w)))


def _coeffs(in_size, out_size):
    """Pillow's bilinear resampling coefficients (Resample.c precompute_coeffs + 8-bit normalisation)."""
    scale = in_size / out_size
    filterscale = max(scale, 1.0)
    support = 1.0 * filterscale
    ss = 1.0 / filterscale
    out = []
    for xx in range(out_size):
        center = (xx + 0.5) * scale
        xmin = max(int(center - support + 0.5), 0)
        xmax = min(int(center + support + 0.5), in_size) - xmin
        ws = []
        for x in range(xmax):
            t = abs((x + xmin - center + 0.5) * ss)
            ws.append(1.0 - t if t < 1.0 else 0.0)
        total = sum(ws)
        ws = [w / total for w in ws] if total else ws
        out.append((xmin, [int(-0.5 + w * (1 << 22)) if w < 0 else int(0.5 + w * (1 << 22)) for w in ws]))
    return out


def _clip8(value):
    value >>= 22
    return 0 if value < 0 else 255 if value > 255 else value


def resize_bilinear(img, out_w, out_h):
    """Image.resize((out_w, out_h), BILINEAR) for "L": horizontal pass, then vertical, fixed point."""
    half = 1 << 21
    tmp = img
    if out_w != img.w:
        cx = _coeffs(img.w, out_w)
        rows = bytearray(out_w * img.h)
        for y in range(img.h):
            row = img.d[y * img.w:(y + 1) * img.w]
            base = y * out_w
            for xx, (xmin, ks) in enumerate(cx):
                ss = half
                for i, k in enumerate(ks):
                    ss += row[xmin + i] * k
                rows[base + xx] = _clip8(ss)
        tmp = Grey(out_w, img.h, rows)
    if out_h != img.h:
        cy = _coeffs(img.h, out_h)
        out = bytearray(out_w * out_h)
        w, d = tmp.w, tmp.d
        for yy, (ymin, ks) in enumerate(cy):
            base = yy * w
            for x in range(w):
                ss = half
                for i, k in enumerate(ks):
                    ss += d[(ymin + i) * w + x] * k
                out[base + x] = _clip8(ss)
        tmp = Grey(out_w, out_h, out)
    return tmp


# --- the table ---

def _near(color, reference):
    return all(abs(a - b) <= COLOR_TOLERANCE for a, b in zip(color, reference))


def _cells(lines):
    return [(a[1], b[0]) for a, b in zip(lines, lines[1:]) if b[0] - a[1] >= MIN_CELL]


def _even(spans, what, smallest):
    sizes = [end - start for start, end in spans]
    if min(sizes) < smallest or max(sizes) - min(sizes) > max(3, min(sizes) // 10):
        fail(f"uneven {what} in the schedule table")


def _fill(image, columns, rows, share=0.9):
    """The colour filling `share` of a cell (inset) or more, or None if no one colour does."""
    x0, y0, x1, y1 = columns[0] + INSET, rows[0] + INSET, columns[1] - INSET, rows[1] - INSET
    area = max(1, (x1 - x0) * (y1 - y0))
    if x1 <= x0 or y1 <= y0:
        return None
    counts = Counter()
    rgb, width = image.rgb, image.width
    for y in range(y0, y1):
        segment = iter(rgb[(y * width + x0) * 3:(y * width + x1) * 3])
        counts.update(zip(segment, segment, segment))
    count, color = max((n, c) for c, n in counts.items())
    return color if count >= share * area else None


def locate_grid(image):
    """-> dict(title, header, label, hours, rows, colours) as spans [start, end) in pixels."""
    width, height = image.width, image.height
    line = image.lum.translate(_LINE_TABLE)
    counts = [sum(line[x::width]) for x in range(width)]
    columns = _cells(runs([count > 0.6 * height for count in counts]))
    if len(columns) != HOURS + 2:
        fail(f"expected {HOURS + 2} table columns, found {len(columns)}")
    label, hours = columns[1], columns[2:]
    _even(hours, "hour columns", 4 * INSET + 8)
    left, right = hours[0][0], hours[-1][1]
    counts = [sum(line[y * width + left:y * width + right]) for y in range(height)]
    bands = _cells(runs([count > 0.6 * (right - left) for count in counts]))
    found = []
    for band in bands:
        colour = _fill(image, label, band, share=0.6)  # a label cell holds its name ("1-1") too
        if colour and not _near(colour, WHITE):
            found.append((band, colour))
    if len(found) != len(GROUPS):
        fail(f"expected {len(GROUPS)} subqueue rows, found {len(found)}")
    rows, colours = [b for b, _ in found], [c for _, c in found]
    _even(rows, "subqueue rows", 2 * INSET + 4)
    queues = colours[::2]
    if any(not _near(a, b) for a, b in zip(colours[::2], colours[1::2])) or any(
            _near(a, b) for a, b in combinations(queues, 2)):
        fail("the subqueue colours are not one per queue")
    first = bands.index(rows[0])
    if first < 2 or bands[first:first + len(rows)] != rows:
        fail("no title and header above the subqueues")
    return {"title": bands[first - 2], "header": bands[first - 1], "label": label, "hours": hours,
            "rows": rows, "colours": colours}


def _halves(span):
    middle = (span[0] + span[1]) // 2
    return (span[0], middle), (middle, span[1])


def _slot(image, columns, row, colour):
    """True = off, False = on, None = unrecognised."""
    fill = _fill(image, columns, row)
    if fill is None:
        return None
    if _near(fill, WHITE):
        return False
    if _near(fill, colour):
        return True
    return None


# --- the date ---

def _glyphs(strip):
    """Each run of inked columns, left to right, cropped to its ink: [(w, h, Grey)]."""
    ink = strip.d.translate(_INK_TABLE)
    w = strip.w
    glyphs = []
    for x0, x1 in runs([any(ink[x::w]) for x in range(w)]):
        inked = [y for y in range(strip.h) if any(ink[y * w + x0:y * w + x1])]
        top, bottom = inked[0], inked[-1] + 1
        glyphs.append(strip.crop(x0, top, x1, bottom))
    return glyphs


def _split(glyph, digit_width):
    """Two touching digits ("11" in bold) as two glyphs, cut at the column with the least ink."""
    if not 1.7 * digit_width <= glyph.w <= 2.4 * digit_width:
        return [glyph]
    ink = glyph.d.translate(_INK_TABLE)
    third = glyph.w // 3
    cut = min(range(third, glyph.w - third), key=lambda x: sum(ink[x::glyph.w]))
    return [glyph.crop(0, 0, cut, glyph.h), glyph.crop(cut, 0, glyph.w, glyph.h)]


class Prepared:
    """A glyph as light ink on black, ×UP bilinear, with its ink total and 16-bit-lane int form."""
    __slots__ = ("w", "h", "d", "ink")

    def __init__(self, grey):
        self.w, self.h, self.d = grey.w, grey.h, grey.d
        self.ink = sum(grey.d)


def _prepared(glyph):
    padded = Grey(glyph.w + 2, glyph.h + 2, b"\xff" * ((glyph.w + 2) * (glyph.h + 2)))
    data = bytearray(padded.d)
    for y in range(glyph.h):
        data[(y + 1) * padded.w + 1:(y + 1) * padded.w + 1 + glyph.w] = glyph.d[y * glyph.w:(y + 1) * glyph.w]
    padded = Grey(padded.w, padded.h, data)
    big = resize_bilinear(padded, padded.w * UP, padded.h * UP)
    return Prepared(Grey(big.w, big.h, big.d.translate(_INVERT)))


def _canvas_int(p, cw, ch, ox, oy):
    """`p` placed at (ox, oy) on a black cw×ch canvas, as 16-bit little-endian lanes of one int."""
    buf = bytearray(cw * ch * 2)
    for y in range(p.h):
        start = ((oy + y) * cw + ox) * 2
        buf[start:start + p.w * 2:2] = p.d[y * p.w:(y + 1) * p.w]
    return int.from_bytes(buf, "little")


def _lanes16(n, value):
    return int.from_bytes(value.to_bytes(2, "little") * n, "little")


def _distance(a, b, cap=1.0):
    """The share of two glyphs' ink that differs at their best alignment within a pixel (±UP steps).
    Values at or above `cap` are returned as `cap` (sum|a-b| >= |ink a - ink b| prunes those)."""
    if abs(a.w - b.w) > UP or abs(a.h - b.h) > UP:
        return min(1.0, cap)
    ink = max(a.ink + b.ink, 1)
    if abs(a.ink - b.ink) / ink >= cap:
        return cap
    cw, ch = max(a.w, b.w) + 2 * UP, max(a.h, b.h) + 2 * UP
    n = cw * ch
    base = _canvas_int(a, cw, ch, UP, UP)
    b0 = _canvas_int(b, cw, ch, 0, 0)
    k, ones = _lanes16(n, 256), _lanes16(n, 1)
    lifted = base + k
    best = cap
    for dx in range(-UP, UP + 1):
        for dy in range(-UP, UP + 1):
            other = b0 << (16 * ((UP + dy) * cw + UP + dx))
            d = lifted - other  # lane: a - b + 256, 1..511, no borrows
            s = (d >> 8) & ones  # 1 where a >= b
            m, nm = s * 0x1FF, (ones - s) * 0x1FF
            diff = ((d & m) - (k & m)) + ((k & nm) - (d & nm))
            raw = diff.to_bytes(n * 2, "little")
            total = sum(raw[0::2]) + 256 * sum(raw[1::2])
            best = min(best, total / ink)
    return best


def _templates(grey, grid):
    """Each digit as the header's bold «HH:00» labels draw it, and one of them for its size."""
    templates, sample = {}, None
    header = grid["header"]
    for hour, column in enumerate(grid["hours"]):
        on_the_hour, _ = _halves(column)
        cell = grey.crop(on_the_hour[0] + 1, header[0] + 1, on_the_hour[1] - 1, header[1] - 1)
        glyphs = _glyphs(cell.rotate_cw())  # the labels read upwards
        if len(glyphs) < 4:
            continue
        sample = sample or glyphs[-1]  # the last "0" of "HH:00"
        glyphs = [part for glyph in glyphs for part in _split(glyph, sample.w)]
        if len(glyphs) != 5 or glyphs[2].h > sample.h * 0.9:  # "HH:00", the colon short
            continue
        for character, glyph in zip(f"{hour:02d}:00", glyphs):
            if character != ":":
                found = templates.setdefault(character, [])
                if len(found) < TEMPLATES_PER_DIGIT:
                    found.append(_prepared(glyph))
    if sample is None or len(templates) != 10:
        fail("the header's time labels do not show every digit")
    return templates, sample


def digit_scores(glyph, templates):
    """[(score, digit)] best first; scores >= MATCH + MARGIN are capped (they never decide)."""
    prepared = _prepared(glyph)
    cap = MATCH + MARGIN
    return sorted((min(_distance(prepared, t, cap) for t in found), digit) for digit, found in templates.items())


def _digit(glyph, templates):
    (best, digit), (second, _) = digit_scores(glyph, templates)[:2]
    return digit if best <= MATCH and second - best >= MARGIN else None


def read_day(image, grid):
    """The day in the title's «на DD.MM.YYYYр.»."""
    grey = Grey(image.width, image.height, image.lum)
    templates, sample = _templates(grey, grid)
    hours, title = grid["hours"], grid["title"]
    strip = grey.crop(hours[0][0], title[0] + 1, hours[-1][1], title[1] - 1)
    glyphs = [part for glyph in _glyphs(strip) for part in _split(glyph, sample.w)]

    def kind(glyph):
        if abs(glyph.h - sample.h) <= 1 and glyph.w <= 1.4 * sample.w:
            return "d"  # sized as a digit: a digit or a capital letter
        if glyph.w <= sample.w / 2 and glyph.h <= sample.h / 3:
            return "."
        return "?"

    places = [m.start() for m in re.finditer(r"(?=dd\.dd\.dddd)", "".join(kind(g) for g in glyphs))]
    if len(places) != 1:
        fail("no date DD.MM.YYYY in the image's title")
    digits = [_digit(g, templates) for i, g in enumerate(glyphs[places[0]:places[0] + 10]) if i not in (2, 5)]
    if None in digits:
        fail("the date in the image's title is not readable")
    text = "".join(digits)
    try:
        return date(int(text[4:]), int(text[2:4]), int(text[:2]))
    except ValueError:
        fail(f"the image's title has no such day: {text[:2]}.{text[2:4]}.{text[4:]}")


def parse_pixels(image):
    """-> (day, {group: [[start_min, end_min], ...]}, unrecognised groups) for a decoded image."""
    grid = locate_grid(image)
    day = read_day(image, grid)
    groups, unknown = {}, []
    for group, row, colour in zip(GROUPS, grid["rows"], grid["colours"]):
        slots = [_slot(image, half, row, colour) for column in grid["hours"] for half in _halves(column)]
        if None in slots:
            unknown.append(group)
            continue
        groups[group] = [[start * 30, end * 30] for start, end in runs(slots)]
    return day, groups, unknown


def parse_image(png):
    return parse_pixels(decode_png(png, WIDTHS, HEIGHTS, "Zakarpattia"))


# --- decoded images by path: every upload gets a new file name, so a seen path is not downloaded again ---

_DECODED: "OrderedDict[str, tuple]" = OrderedDict()
_DECODED_LOCK = threading.Lock()
_DECODED_MAX = 8


def entry_from_images(shown, load, now):
    """Build the ua-outages-style entry from [(path, set_at)]; `load(path)` -> parse result."""
    today = now.astimezone(KYIV).date()
    latest = {}
    for path, set_at in shown:
        day, groups, _unknown = load(path)
        if day > today + MAX_AHEAD:
            fail(f"an image is for {day:%d.%m.%Y}, which is not near")
        if not today <= day <= today + timedelta(days=1):
            continue
        floor = datetime.min.replace(tzinfo=KYIV)
        if day not in latest or (latest[day][0] or floor) < (set_at or floor):
            latest[day] = (set_at, groups)
    days = {}
    for day, (_set, groups) in sorted(latest.items()):
        days[day.isoformat()] = {g: {"s": "s" if spans else "n", "i": [[a, b, 0] for a, b in spans]}
                                 for g, spans in groups.items()}
    stamps = [s for s, _ in latest.values() if s]
    return {"updatedAt": max(stamps).isoformat(timespec="seconds") if stamps else None,
            "groups": list(GROUPS), "days": days}


class ZakarpattiaFetcher:
    """Same contract as oblenergo._DirectFetcher (listed in oblenergo.DIRECT_FETCHERS)."""
    name, label, website = "zakarpattia", "Закарпаттяобленерго", OPTIONS_URL

    def __init__(self, queue, client=None):
        self.queue = queue
        self.client = client or CachedJsonClient(ttl=600, accept="application/ld+json")

    def fetch(self, now=None) -> dict:
        now = (now or datetime.now(KYIV)).astimezone(KYIV)
        if self.queue not in GROUPS:
            raise LookupError("queue_not_found")
        entry = self.entry(now)
        parsed = parse_region_days(entry, self.queue, today=now.date().isoformat())
        return {**parsed, "accidents": [], "stale": False, "detail": self.website}

    def _load(self, path):
        with _DECODED_LOCK:
            if path in _DECODED:
                _DECODED.move_to_end(path)
                return _DECODED[path]
            result = parse_image(self.client.get_bytes(BASE_URL + path, accept="image/png"))
            _DECODED[path] = result
            while len(_DECODED) > _DECODED_MAX:
                _DECODED.popitem(last=False)
            return result

    def entry(self, now):
        return entry_from_images(parse_options(self.client.get(OPTIONS_URL)), self._load, now)

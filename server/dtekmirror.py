"""DTEK schedules through the public mirror uapowerguardkit/outage-data-ua (MIT, refreshed ~every 5 min).

The fork Baskerville42/outage-data-ua we used first was deleted on ~30.11.2026; the original repo is read through
two hosts in turn: raw.githubusercontent (fresh) and the jsDelivr CDN (lags up to ~2 h, different host).

The DTEK sites (КЕМ, КРЕМ, ОЕМ, ДнЕМ) embed `DisconSchedule.fact` — hourly cells per group — and Kyiv
region's site is behind a WAF we do not bypass; the mirror republishes that object as JSON:
  {"lastUpdateStatus": {"ok": bool}, "fact": {"data": {"<kyiv-midnight epoch>": {"GPV1.1": {"1": "yes", …}}},
   "update": "01.12.2026 10:27", "today": <epoch>}}
Hour key h (1…24) covers [h-1, h): yes = light, no = off, first/second = off in that half,
maybe/mfirst/msecond = possible outage (whole hour / half). ЦЕК groups sit in the Dnipro file as GPV1001.1….

Only source for Kyiv region; fallback for Kyiv/Dnipro (after YASNO) and Odesa. A file the mirror could not
refresh (`ok` false) is still used but marked stale; past days are dropped by parse_region_days.
"""
from __future__ import annotations

from datetime import datetime

from netcache import CachedJsonClient
from oblenergo import KYIV, MAYBE, OFF
from uaoutages import parse_region_days

MIRROR_URLS = (
    "https://raw.githubusercontent.com/uapowerguardkit/outage-data-ua/main/data/{file}.json",
    "https://cdn.jsdelivr.net/gh/uapowerguardkit/outage-data-ua@main/data/{file}.json",
)
MIRROR_URL = MIRROR_URLS[0]
WEBSITE = "https://github.com/uapowerguardkit/outage-data-ua"
# region id → (mirror file, group-number offset); ЦЕК groups are 1001.1… in the Dnipro file
MIRROR_REGIONS = {
    "kyiv": ("kyiv", 0),
    "kyiv-region": ("kyiv-region", 0),
    "odesa": ("odesa", 0),
    "dnipro": ("dnipro", 0),
    "dnipro-cek": ("dnipro", 1000),
}
_CELLS = {"no": ((0, 60, OFF),), "first": ((0, 30, OFF),), "second": ((30, 60, OFF),),
          "maybe": ((0, 60, MAYBE),), "mfirst": ((0, 30, MAYBE),), "msecond": ((30, 60, MAYBE),)}


def _group_key(group: str, offset: int):
    """«GPV1001.1» → «1.1» for offset 1000; None for groups of the other operator in the same file."""
    if not group.startswith("GPV"):
        return None
    head, _, sub = group[3:].partition(".")
    try:
        number = int(head) - offset
    except ValueError:
        return None
    if number < 1 or (offset == 0 and number > 1000):
        return None
    return f"{number}.{sub}" if sub else str(number)


def _intervals(hours: dict) -> list:
    out = []
    for key, value in (hours or {}).items():
        try:
            hour = int(key)
        except (TypeError, ValueError):
            continue
        if not 1 <= hour <= 24:
            continue
        for a, b, kind in _CELLS.get(value, ()):
            out.append([(hour - 1) * 60 + a, (hour - 1) * 60 + b, kind])
    return sorted(out)


def parse_mirror(payload: dict, offset: int = 0) -> dict:
    """Mirror JSON → ua-outages-style entry {"updatedAt", "groups", "days": {date: {group: {"s", "i"}}}, "ok"}."""
    if not isinstance(payload, dict):
        raise ValueError("outage-data-ua: not an object")
    fact = payload.get("fact") or {}
    data = fact.get("data")
    days, groups = {}, set()
    if isinstance(data, dict):  # «"data": []» = nothing published
        for epoch, by_group in data.items():
            try:
                day = datetime.fromtimestamp(int(epoch), KYIV).date().isoformat()
            except (TypeError, ValueError, OSError):
                continue
            if not isinstance(by_group, dict):
                continue
            entry = {}
            for raw, hours in by_group.items():
                group = _group_key(str(raw), offset)
                if group is None:
                    continue
                groups.add(group)
                intervals = _intervals(hours)
                entry[group] = {"s": "s" if intervals else "n", "i": intervals}
            if entry:
                days[day] = entry
    updated = None
    stamp = fact.get("update")
    if isinstance(stamp, str):
        try:
            updated = datetime.strptime(stamp, "%d.%m.%Y %H:%M").replace(tzinfo=KYIV).isoformat()
        except ValueError:
            updated = None
    ok = bool((payload.get("lastUpdateStatus") or {}).get("ok"))
    natural = lambda g: [int(p) for p in g.split(".") if p.isdigit()]  # noqa: E731
    return {"updatedAt": updated, "groups": sorted(groups, key=natural), "days": dict(sorted(days.items())), "ok": ok}


class DtekMirrorFetcher:
    name = "dtek-mirror"
    label = "ДТЕК (дзеркало outage-data-ua)"

    def __init__(self, region, queue, client=None):
        if region not in MIRROR_REGIONS:
            raise ValueError(f"outage-data-ua does not cover region {region!r}")
        self.region, self.queue = region, queue
        self.file, self.offset = MIRROR_REGIONS[region]
        self.client = client or CachedJsonClient(ttl=300)

    def fetch(self, now=None) -> dict:
        now = (now or datetime.now(KYIV)).astimezone(KYIV)
        entry, error = None, None
        for url in MIRROR_URLS:  # first host that answers with a parsable file
            try:
                entry = parse_mirror(self.client.get(url.format(file=self.file)), self.offset)
                break
            except Exception as exc:  # noqa: BLE001 — try the next host, re-raise the last error
                error = exc
        if entry is None:
            raise error or OSError("outage-data-ua unavailable")
        if entry["groups"] and self.queue not in entry["groups"]:
            raise LookupError("queue_not_found")
        parsed = parse_region_days(entry, self.queue, today=now.date().isoformat())
        return {**parsed, "accidents": [], "stale": not entry["ok"], "detail": WEBSITE}

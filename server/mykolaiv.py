"""Mykolaivoblenergo: the official JSON API behind https://off.energy.mk.ua/ (read directly).

    GET /api/outage-queue/by-type/3  -> [{"id": 14, "name": "1.1", "enabled": 0|1, "deleted": 0, ...}, ...]
    GET /api/schedule/time-series    -> [{"id": 1, "start": "00:00:00", "end": "00:30:00"}, ...]  (48 half hours)
    GET /api/v2/schedule/active      -> [{"id": 220, "from": "2026-12-11T22:00:00.000000Z", "to": "...21:59:00Z",
                                          "series": [{"time_series_id": 14, "outage_queue_id": 16,
                                                      "type": "OFF", "updated_at": "..."}, ...]}, ...]

One element of `active` is one Kyiv day (`from` = Kyiv midnight in UTC); tomorrow is a second element once
published. `type` (site legend): OFF «Прогнозоване відключення» and SURE_OFF «Додаткове відключення» = no power,
PROBABLY_OFF «Заживлення/знеструмлення» and POSSIBLE_OUTAGE «Відключення можливе» (since 19.12.2026) = maybe
(«можливе»), ENABLE = power on. A queue
without cells in a published day has no outages that day; an empty array = nothing published. Queue ids that
are not ГПВ (`by-type/3` lists only the ГПВ queues) are skipped. A cell with an unknown type or time slot makes
that queue's day unknown (never partly powered); a malformed response fails. `enabled` = the queue is switched
off right now (it follows the current half hour), not whether the queue is in use.

Edge cases follow fastiuk/ukraine-energy-monitor (MIT, Yevhen Fastiuk) src/ua_outages/providers/mykolaiv.py;
the code is written for this project. The result is a ua-outages-style region entry for
`uaoutages.parse_region_days` (same contract as oblenergo._DirectFetcher; listed in oblenergo.DIRECT_FETCHERS).
"""
from __future__ import annotations

import re
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

from netcache import CachedJsonClient
from uaoutages import parse_region_days

KYIV = ZoneInfo("Europe/Kyiv")
OFF, MAYBE = 0, 1
BASE_URL = "https://off.energy.mk.ua"
QUEUES_URL = BASE_URL + "/api/outage-queue/by-type/3"
SLOTS_URL = BASE_URL + "/api/schedule/time-series"
ACTIVE_URL = BASE_URL + "/api/v2/schedule/active"
WEBSITE = BASE_URL + "/"
KINDS = {"OFF": OFF, "SURE_OFF": OFF, "PROBABLY_OFF": MAYBE, "POSSIBLE_OUTAGE": MAYBE, "ENABLE": None}
MAX_ITEMS = 5000
_GROUP = re.compile(r"\d{1,2}\.\d")
_CLOCK = re.compile(r"(\d{2}):(\d{2})(?::\d{2})?")

# Shared by every queue's fetcher («Інші графіки» may hold several Mykolaiv queues): queues and time slots
# change rarely (6 h), the active schedule is re-read every 10 min.
_META_CLIENT = CachedJsonClient(ttl=6 * 3600)
_ACTIVE_CLIENT = CachedJsonClient(ttl=600)


def _list(value, what):
    if not isinstance(value, list) or len(value) > MAX_ITEMS:
        raise ValueError(f"Mykolaiv: {what} is not a list")
    return value


def _group_key(group):
    return [int(p) for p in group.split(".")]


def parse_queues(payload) -> dict:
    """{queue id: "1.1"} of the ГПВ queues (deleted ones dropped)."""
    out = {}
    for q in _list(payload, "queues"):
        if not isinstance(q, dict) or q.get("deleted") not in (None, 0, False):
            continue
        name, qid = q.get("name"), q.get("id")
        if type(qid) is int and isinstance(name, str) and _GROUP.fullmatch(name.strip()):
            out[qid] = name.strip()
    if not out:
        raise ValueError("Mykolaiv: no queues")
    return out


def _clock(value):
    m = _CLOCK.fullmatch(str(value))
    if not m or int(m.group(1)) > 24 or int(m.group(2)) > 59:
        return None
    return int(m.group(1)) * 60 + int(m.group(2))


def parse_slots(payload) -> dict:
    """{time slot id: (start, end)} in minutes from Kyiv midnight; an end of 00:00 is 1440."""
    out = {}
    for s in _list(payload, "time series"):
        if not isinstance(s, dict) or type(s.get("id")) is not int:
            continue
        start, end = _clock(s.get("start")), _clock(s.get("end"))
        if start is None or end is None:
            continue
        if end == 0:
            end = 1440
        if end > start:
            out[s["id"]] = (start, end)
    if not out:
        raise ValueError("Mykolaiv: no time slots")
    return out


def _utc(value):
    try:
        parsed = datetime.fromisoformat(str(value).replace("Z", "+00:00"))
    except (TypeError, ValueError):
        return None
    return parsed if parsed.tzinfo else None


def _merge(cells):
    """[(start, end, kind)] of one day -> sorted merged [start, end, kind]; off beats maybe on overlap."""
    level = [0] * 1440  # 0 on, 1 maybe, 2 off
    for start, end, kind in cells:
        value = 2 if kind == OFF else 1
        for i in range(start, end):
            if level[i] < value:
                level[i] = value
    out, i = [], 0
    while i < 1440:
        if not level[i]:
            i += 1
            continue
        j = i
        while j < 1440 and level[j] == level[i]:
            j += 1
        out.append([i, j, OFF if level[i] == 2 else MAYBE])
        i = j
    return out


def parse_active(payload, queues: dict, slots: dict) -> dict:
    """The active schedule -> ua-outages-style entry {"updatedAt", "groups", "days"}."""
    groups = sorted(set(queues.values()), key=_group_key)
    days, newest = {}, None
    for item in _list(payload, "active schedules"):
        if not isinstance(item, dict):
            raise ValueError("Mykolaiv: schedule is not an object")
        start = _utc(item.get("from"))
        if start is None:
            raise ValueError("Mykolaiv: schedule has no valid 'from'")
        # `from` is Kyiv midnight in UTC (22:00Z in winter, 21:00Z in summer); the Kyiv midday after it names
        # the day even if an edge is off by an hour.
        day = (start + timedelta(hours=12)).astimezone(KYIV).date().isoformat()
        cells, unreadable = {}, set()
        for cell in _list(item.get("series"), "series"):
            if not isinstance(cell, dict):
                raise ValueError("Mykolaiv: series cell is not an object")
            queue_id, slot_id = cell.get("outage_queue_id"), cell.get("time_series_id")
            if type(queue_id) is not int or type(slot_id) is not int:
                raise ValueError("Mykolaiv: series cell has an invalid queue or time slot id")
            group = queues.get(queue_id)
            if group is None:
                continue  # not a ГПВ queue (СГАВ etc.) or unknown: not the hourly schedule
            kind, slot = cell.get("type"), slots.get(slot_id)
            if slot is None or kind not in KINDS:
                unreadable.add(group)
                continue
            stamp = _utc(cell.get("updated_at"))
            if stamp and (newest is None or stamp > newest):
                newest = stamp
            if KINDS[kind] is not None:
                cells.setdefault(group, []).append((slot[0], slot[1], KINDS[kind]))
        entry = {}
        for group in groups:
            if group in unreadable:
                entry[group] = {"s": "u", "i": []}
            elif cells.get(group):
                entry[group] = {"s": "s", "i": _merge(cells[group])}
            else:
                entry[group] = {"s": "n", "i": []}
        days[day] = entry  # a later element for the same day replaces the earlier one
    return {"updatedAt": newest.astimezone(KYIV).isoformat(timespec="seconds") if newest else None,
            "groups": groups, "days": dict(sorted(days.items()))}


class MykolaivFetcher:
    """Same contract as oblenergo._DirectFetcher (listed in oblenergo.DIRECT_FETCHERS).

    `client`: HTTP client for the active schedule (and the lists, unless `meta_client` is given)."""
    name, label, website = "mykolaiv", "Миколаївобленерго", WEBSITE

    def __init__(self, queue, client=None, meta_client=None):
        self.queue = queue
        self.client = client or _ACTIVE_CLIENT
        self.meta_client = meta_client or client or _META_CLIENT

    def entry(self, now=None):
        queues = parse_queues(self.meta_client.get(QUEUES_URL))
        slots = parse_slots(self.meta_client.get(SLOTS_URL))
        return parse_active(self.client.get(ACTIVE_URL), queues, slots)

    def fetch(self, now=None) -> dict:
        now = (now or datetime.now(KYIV)).astimezone(KYIV)
        entry = self.entry(now)
        if self.queue not in entry["groups"]:
            raise LookupError("queue_not_found")
        parsed = parse_region_days(entry, self.queue, today=now.date().isoformat())
        return {**parsed, "accidents": [], "stale": False, "detail": self.website}

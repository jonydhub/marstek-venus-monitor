"""Mykolaivoblenergo off.energy.mk.ua JSON API (server/mykolaiv.py).

Fixtures saved from the live API on 2026-12-12 08:38 Kyiv: mykolaiv_queues.json (/api/outage-queue/by-type/3),
mykolaiv_time_series.json (/api/schedule/time-series), mykolaiv_active.json (/api/v2/schedule/active, one day,
OFF + PROBABLY_OFF cells). The same files and expected windows are in the Android MykolaivParserTest.
Expected minutes were read by hand from the raw cells (time_series_id n = minutes (n-1)*30 … n*30).
"""
import copy
import json
import unittest
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

import mykolaiv as m
from oblenergo import DIRECT_FETCHERS

KYIV = ZoneInfo("Europe/Kyiv")
FIXTURES = Path(__file__).resolve().parent / "fixtures"
QUEUES = json.loads((FIXTURES / "mykolaiv_queues.json").read_text(encoding="utf-8"))
SLOTS = json.loads((FIXTURES / "mykolaiv_time_series.json").read_text(encoding="utf-8"))
ACTIVE = json.loads((FIXTURES / "mykolaiv_active.json").read_text(encoding="utf-8"))
NOW = datetime(2026, 12, 12, 8, 38, tzinfo=KYIV)
GROUPS = ["1.1", "1.2", "2.1", "2.2", "3.1", "3.2", "4.1", "4.2", "5.1", "5.2", "6.1", "6.2"]
O, P = m.OFF, m.MAYBE

LIVE = {  # 2026-12-12, [start, end, kind] in minutes from Kyiv midnight
    "1.1": [[570, 600, P], [600, 750, O], [750, 780, P], [990, 1020, P], [1020, 1170, O], [1170, 1200, P],
            [1410, 1440, P]],
    "2.1": [[360, 390, P], [390, 540, O], [540, 570, P], [780, 810, P], [810, 960, O], [960, 990, P],
            [1200, 1230, P], [1230, 1320, O], [1320, 1350, P]],
    "3.1": [[0, 30, P], [780, 810, P], [810, 960, O], [960, 990, P], [1200, 1230, P], [1230, 1380, O],
            [1380, 1410, P]],
    "3.2": [[690, 720, P], [720, 960, O], [960, 990, P]],
    "4.2": [[360, 390, P], [390, 540, O], [540, 570, P], [1410, 1440, P]],
}


class FakeClient:
    def __init__(self, payloads):
        self.payloads, self.calls = payloads, []

    def get(self, url):
        self.calls.append(url)
        value = self.payloads[url]
        if isinstance(value, Exception):
            raise value
        return copy.deepcopy(value)


def client(active=ACTIVE, queues=QUEUES, slots=SLOTS):
    return FakeClient({m.QUEUES_URL: queues, m.SLOTS_URL: slots, m.ACTIVE_URL: active})


def cell(queue_id, slot_id, kind="OFF"):
    return {"time_series_id": slot_id, "outage_queue_id": queue_id, "type": kind,
            "updated_at": "2026-12-11T20:07:46.000000Z"}


def day(start, series, end=None):
    return {"id": 1, "from": start, "to": end or start, "series": series}


def hm(value):
    return value[11:16]


class ParseTest(unittest.TestCase):
    def test_lists(self):
        queues = m.parse_queues(QUEUES)
        self.assertEqual(sorted(queues.values(), key=m._group_key), GROUPS)
        self.assertEqual((queues[14], queues[16], queues[27]), ("1.1", "2.1", "6.2"))  # ids not contiguous
        slots = m.parse_slots(SLOTS)
        self.assertEqual(len(slots), 48)
        self.assertEqual((slots[1], slots[14], slots[48]), ((0, 30), (390, 420), (1410, 1440)))  # 23:30–00:00

    def test_live_day_all_queues(self):
        entry = m.parse_active(ACTIVE, m.parse_queues(QUEUES), m.parse_slots(SLOTS))
        self.assertEqual(entry["groups"], GROUPS)
        self.assertEqual(list(entry["days"]), ["2026-12-12"])  # from 2026-12-11T22:00Z = 00:00 Kyiv
        self.assertEqual(entry["updatedAt"], "2026-12-11T22:07:46+02:00")
        today = entry["days"]["2026-12-12"]
        self.assertEqual(sorted(today, key=m._group_key), GROUPS)
        for group, expected in LIVE.items():
            self.assertEqual(today[group], {"s": "s", "i": expected}, group)
        self.assertTrue(all(today[g]["s"] == "s" for g in GROUPS))

    def test_possible_outage_is_maybe_live_2026_12_19(self):
        # 19.12.2026 the operator added POSSIBLE_OUTAGE («Відключення можливе», new legend colour); before the fix every
        # queue's day became unknown and the region showed nothing
        active = json.loads((FIXTURES / "mykolaiv_active_2026-12-19.json").read_text(encoding="utf-8"))
        result = m.MykolaivFetcher("2.1", client=client(active=active)).fetch(datetime(2026, 12, 19, 15, 0, tzinfo=KYIV))
        self.assertEqual([s["date"] for s in result["schedules"]], ["2026-12-19"])
        self.assertEqual([(hm(a), hm(b)) for a, b in result["schedules"][0]["groups"]["2.1"]], [("20:30", "21:30")])
        self.assertEqual([(hm(a), hm(b)) for a, b in result["maybe"]],
                         [("02:00", "06:00"), ("08:00", "12:00"), ("14:00", "18:00"), ("20:00", "20:30"),
                          ("21:30", "00:00")])
        entry = m.parse_active(active, m.parse_queues(QUEUES), m.parse_slots(SLOTS))
        self.assertEqual(sorted(entry["days"]["2026-12-19"], key=m._group_key), GROUPS)

    def test_enabled_flag_does_not_drop_queues(self):
        # enabled=0 for 1.1 and 3.1 (not off at 08:38), both still have a schedule
        self.assertEqual([q["enabled"] for q in QUEUES if q["name"] in ("1.1", "3.1")], [0, 0])
        self.assertIn("1.1", m.parse_queues(QUEUES).values())

    def test_fetcher_windows_and_maybe(self):
        result = m.MykolaivFetcher("2.1", client=client()).fetch(NOW)
        self.assertEqual([s["date"] for s in result["schedules"]], ["2026-12-12"])
        self.assertEqual([(hm(a), hm(b)) for a, b in result["schedules"][0]["groups"]["2.1"]],
                         [("06:30", "09:00"), ("13:30", "16:00"), ("20:30", "22:00")])
        self.assertEqual([(hm(a), hm(b)) for a, b in result["maybe"]],
                         [("06:00", "06:30"), ("09:00", "09:30"), ("13:00", "13:30"), ("16:00", "16:30"),
                          ("20:00", "20:30"), ("22:00", "22:30")])
        self.assertFalse(result["emergency"])
        self.assertEqual(result["detail"], "https://off.energy.mk.ua/")
        last = m.MykolaivFetcher("1.1", client=client()).fetch(NOW)["maybe"][-1]
        self.assertEqual((last[0], last[1]), ("2026-12-12T23:30:00+02:00", "2026-12-13T00:00:00+02:00"))

    def test_sure_off_is_off_and_enable_is_power(self):
        active = [day("2026-12-11T22:00:00.000000Z",
                      [cell(16, 1, "SURE_OFF"), cell(16, 2, "SURE_OFF"), cell(16, 3, "ENABLE"),
                       cell(16, 4, "PROBABLY_OFF"), cell(16, 5, "OFF"), cell(16, 5, "PROBABLY_OFF")])]
        entry = m.parse_active(active, m.parse_queues(QUEUES), m.parse_slots(SLOTS))
        # SURE_OFF = off, ENABLE = power on, off beats maybe in the same slot
        self.assertEqual(entry["days"]["2026-12-12"]["2.1"], {"s": "s", "i": [[0, 60, O], [90, 120, P], [120, 150, O]]})

    def test_two_days_and_published_without_outages(self):
        active = [day("2026-12-11T22:00:00.000000Z", [cell(16, 14), cell(14, 20)]),
                  day("2026-12-12T22:00:00.000000Z", [cell(14, 1, "PROBABLY_OFF")])]
        f = m.MykolaivFetcher("2.1", client=client(active))
        result = f.fetch(NOW)
        self.assertEqual([s["date"] for s in result["schedules"]], ["2026-12-12", "2026-12-13"])
        self.assertEqual(result["schedules"][1]["groups"]["2.1"], [])  # tomorrow published, 2.1 has no outages
        entry = f.entry(NOW)
        self.assertEqual(entry["days"]["2026-12-13"]["2.1"], {"s": "n", "i": []})
        self.assertEqual(entry["days"]["2026-12-13"]["1.1"], {"s": "s", "i": [[0, 30, P]]})
        empty_day = [day("2026-12-11T22:00:00.000000Z", [])]
        result = m.MykolaivFetcher("2.1", client=client(empty_day)).fetch(NOW)
        self.assertEqual(result["schedules"][0]["groups"]["2.1"], [])  # published day, no outages at all

    def test_empty_array_is_not_published(self):
        result = m.MykolaivFetcher("2.1", client=client([])).fetch(NOW)
        self.assertEqual((result["schedules"], result["maybe"]), ([], []))

    def test_utc_to_kyiv_day_boundaries(self):
        queues, slots = m.parse_queues(QUEUES), m.parse_slots(SLOTS)
        summer = m.parse_active([day("2026-07-14T21:00:00.000000Z", [cell(16, 48)], "2026-07-15T20:59:00.000000Z")],
                                queues, slots)
        self.assertEqual(list(summer["days"]), ["2026-07-15"])  # 21:00Z = 00:00 Kyiv (UTC+3)
        winter = m.parse_active([day("2026-12-12T22:00:00Z", [cell(16, 1)])], queues, slots)
        self.assertEqual(list(winter["days"]), ["2026-12-13"])  # 22:00Z = 00:00 Kyiv (UTC+2)
        # DST night 2026-10-25 (25 h): half-hour slots are wall-clock minutes of that Kyiv day
        dst = m.parse_active([day("2026-10-24T21:00:00Z", [cell(16, 13)], "2026-10-25T21:59:00Z")], queues, slots)
        self.assertEqual(dst["days"]["2026-10-25"]["2.1"]["i"], [[360, 390, O]])
        f = m.MykolaivFetcher("2.1", client=client([day("2026-10-24T21:00:00Z", [cell(16, 13)])]))
        a, b = f.fetch(datetime(2026, 10, 25, 1, 0, tzinfo=KYIV))["schedules"][0]["groups"]["2.1"][0]
        self.assertEqual((a, b), ("2026-10-25T06:00:00+02:00", "2026-10-25T06:30:00+02:00"))
        # yesterday's element is not shown
        old = m.MykolaivFetcher("2.1", client=client([day("2026-12-10T22:00:00Z", [cell(16, 1)])])).fetch(NOW)
        self.assertEqual(old["schedules"], [])

    def test_unknown_queue_ids_are_ignored_unreadable_cells_hide_the_group(self):
        active = [day("2026-12-11T22:00:00Z", [cell(99, 1), cell(16, 2), cell(14, 3, "STRANGE"), cell(15, 77)])]
        entry = m.parse_active(active, m.parse_queues(QUEUES), m.parse_slots(SLOTS))
        today = entry["days"]["2026-12-12"]
        self.assertEqual(today["2.1"], {"s": "s", "i": [[30, 60, O]]})
        self.assertEqual(today["1.1"], {"s": "u", "i": []})  # unknown type
        self.assertEqual(today["1.2"], {"s": "u", "i": []})  # unknown time slot
        self.assertNotIn("99", entry["groups"])
        result = m.MykolaivFetcher("1.1", client=client(active)).fetch(NOW)
        self.assertEqual(result["schedules"], [])  # not shown as «no outages»

    def test_malformed_responses_fail(self):
        queues, slots = m.parse_queues(QUEUES), m.parse_slots(SLOTS)
        for bad in ({"data": []}, [1], [{"from": "x", "series": []}], [{"from": "2026-12-11T22:00:00Z"}],
                    [day("2026-12-11T22:00:00Z", [{"outage_queue_id": "16", "time_series_id": 1, "type": "OFF"}])]):
            with self.assertRaises(ValueError, msg=bad):
                m.parse_active(bad, queues, slots)
        with self.assertRaises(ValueError):
            m.parse_queues([])
        with self.assertRaises(ValueError):
            m.parse_slots([{"id": 1, "start": "bad", "end": "00:30:00"}])

    def test_unknown_queue_and_registration(self):
        with self.assertRaises(LookupError):
            m.MykolaivFetcher("7.1", client=client()).fetch(NOW)
        self.assertIs(DIRECT_FETCHERS["mykolaiv"], m.MykolaivFetcher)
        self.assertEqual(m.MykolaivFetcher.label, "Миколаївобленерго")

    def test_lists_cached_longer_than_the_schedule(self):
        self.assertEqual((m._META_CLIENT.ttl, m._ACTIVE_CLIENT.ttl), (6 * 3600, 600))
        meta, active = client(), client()
        f = m.MykolaivFetcher("2.1", client=active, meta_client=meta)
        f.fetch(NOW)
        self.assertEqual(meta.calls, [m.QUEUES_URL, m.SLOTS_URL])
        self.assertEqual(active.calls, [m.ACTIVE_URL])
        default = m.MykolaivFetcher("2.1")
        self.assertIs(default.client, m._ACTIVE_CLIENT)
        self.assertIs(default.meta_client, m._META_CLIENT)

    def test_transport_error_propagates(self):
        broken = client(active=OSError("HTTP 503"))
        with self.assertRaises(OSError):
            m.MykolaivFetcher("2.1", client=broken).fetch(NOW)


if __name__ == "__main__":
    unittest.main()

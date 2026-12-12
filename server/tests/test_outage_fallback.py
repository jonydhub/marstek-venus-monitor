"""Second sources after the ua-outages aggregate disappeared (26.11.2026): DTEK mirror outage-data-ua and the
Kharkivoblenergo Telegram channel; regions try their sources in order (same cases as Android OutageFallbackTest)."""
import json
import unittest
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

from dtekmirror import DtekMirrorFetcher, parse_mirror
from oblenergo import KharkivTelegramFetcher, parse_kharkiv_telegram
from outage import OutageService
from regions import REGIONS, build_region_catalog, sources_for

KYIV = ZoneInfo("Europe/Kyiv")
FIX = Path(__file__).parent / "fixtures"
NOW = datetime(2026, 12, 1, 12, 0, tzinfo=KYIV)
DAY = 1796076000  # 2026-12-01 00:00 Kyiv


class Client:
    def __init__(self, payload=None, error=None):
        self.payload, self.error, self.urls = payload, error, []

    def get(self, url):
        self.urls.append(url)
        if self.error:
            raise self.error
        return self.payload


def mirror(groups, ok=True, update="01.12.2026 10:27"):
    return {"lastUpdateStatus": {"ok": ok}, "fact": {"data": {str(DAY): groups}, "update": update, "today": DAY}}


def windows(result, queue):
    return [(a[11:16], b[11:16]) for s in result["schedules"] for a, b in s["groups"][queue]]


class MirrorParseTests(unittest.TestCase):
    def test_hour_cells_to_windows(self):
        hours = {str(h): "yes" for h in range(1, 25)}
        hours.update({"9": "no", "10": "no", "11": "first", "18": "second", "19": "no", "24": "no"})
        r = DtekMirrorFetcher("odesa", "1.1", client=Client(mirror({"GPV1.1": hours}))).fetch(NOW)
        self.assertEqual(windows(r, "1.1"), [("08:00", "10:30"), ("17:30", "19:00"), ("23:00", "00:00")])
        self.assertEqual(r["schedules"][0]["date"], "2026-12-01")
        self.assertEqual(r["schedules"][0]["updated_at"], "2026-12-01T10:27:00+02:00")
        self.assertFalse(r["stale"])

    def test_maybe_cells_and_no_outage_day(self):
        hours = {str(h): "yes" for h in range(1, 25)}
        hours.update({"7": "maybe", "8": "mfirst"})
        r = DtekMirrorFetcher("odesa", "2.2", client=Client(mirror({"GPV2.2": hours, "GPV1.1": {}}))).fetch(NOW)
        self.assertEqual(windows(r, "2.2"), [])
        self.assertEqual([(a[11:16], b[11:16]) for a, b in r["maybe"]], [("06:00", "07:30")])
        self.assertTrue(r["schedules"])  # published, just no definite outage

    def test_cek_groups_live_in_dnipro_file_with_offset(self):
        cek = {str(h): ("no" if h == 5 else "yes") for h in range(1, 25)}
        dnem = {str(h): ("no" if h == 20 else "yes") for h in range(1, 25)}
        client = Client(mirror({"GPV1.1": dnem, "GPV1001.1": cek}))
        self.assertEqual(windows(DtekMirrorFetcher("dnipro-cek", "1.1", client=client).fetch(NOW), "1.1"), [("04:00", "05:00")])
        self.assertEqual(windows(DtekMirrorFetcher("dnipro", "1.1", client=client).fetch(NOW), "1.1"), [("19:00", "20:00")])
        self.assertTrue(client.urls[0].endswith("/data/dnipro.json"))

    def test_mirror_not_refreshed_is_stale_and_empty_data_is_unpublished(self):
        r = DtekMirrorFetcher("odesa", "1.1", client=Client(mirror({"GPV1.1": {"1": "no"}}, ok=False))).fetch(NOW)
        self.assertTrue(r["stale"])
        empty = {"lastUpdateStatus": {"ok": True}, "fact": {"data": [], "update": "01.12.2026 00:47"}}
        r = DtekMirrorFetcher("odesa", "1.1", client=Client(empty)).fetch(NOW)
        self.assertEqual(r["schedules"], [])

    def test_unknown_queue_and_real_fixture(self):
        payload = json.loads((FIX / "outage_data_ua_kyiv_region.json").read_text(encoding="utf-8"))
        entry = parse_mirror(payload)
        self.assertEqual(entry["groups"], [f"{n}.{s}" for n in range(1, 7) for s in (1, 2)])
        self.assertTrue(entry["ok"])
        r = DtekMirrorFetcher("kyiv-region", "3.1", client=Client(payload)).fetch(NOW)
        self.assertEqual(windows(r, "3.1"), [("00:00", "02:00"), ("08:30", "13:30"), ("18:30", "23:30")])
        with self.assertRaises(LookupError):
            DtekMirrorFetcher("kyiv-region", "9.1", client=Client(payload)).fetch(NOW)


class MirrorHostsTests(unittest.TestCase):
    def test_original_repo_then_cdn(self):
        class Hosts:
            def __init__(self):
                self.urls = []

            def get(self, url):
                self.urls.append(url)
                if "raw.githubusercontent.com" in url:
                    raise OSError("404")
                return mirror({"GPV1.1": {"20": "no"}})
        client = Hosts()
        r = DtekMirrorFetcher("kyiv-region", "1.1", client=client).fetch(NOW)
        self.assertEqual(windows(r, "1.1"), [("19:00", "20:00")])
        self.assertEqual(client.urls, [
            "https://raw.githubusercontent.com/uapowerguardkit/outage-data-ua/main/data/kyiv-region.json",
            "https://cdn.jsdelivr.net/gh/uapowerguardkit/outage-data-ua@main/data/kyiv-region.json"])

    def test_all_hosts_down_raises_last_error(self):
        with self.assertRaises(OSError):
            DtekMirrorFetcher("odesa", "1.1", client=Client(error=OSError("down"))).fetch(NOW)


class KharkivTelegramTests(unittest.TestCase):
    PAGE = (FIX / "kharkiv_telegram.html").read_text(encoding="utf-8")

    def test_real_channel_page(self):
        entry = parse_kharkiv_telegram(self.PAGE, NOW)
        self.assertIn("2026-12-01", entry["days"])
        r = KharkivTelegramFetcher("3.1", client=Client(self.PAGE)).fetch(NOW)
        # «3.1 01:30-05:00; 08:30-15:30; 19:00-24:00»
        self.assertEqual(windows(r, "3.1"), [("01:30", "05:00"), ("08:30", "15:30"), ("19:00", "00:00")])
        r = KharkivTelegramFetcher("6.2", client=Client(self.PAGE)).fetch(NOW)
        self.assertEqual(windows(r, "6.2"), [("06:00", "08:30"), ("12:00", "19:00")])

    def test_page_without_messages_fails(self):
        with self.assertRaises(ValueError):
            parse_kharkiv_telegram("<html></html>", NOW)


class Fake:
    def __init__(self, name, result=None, error=None):
        self.name, self.label, self.result, self.error, self.calls = name, name, result, error, 0

    def fetch(self, now=None):
        self.calls += 1
        if self.error:
            raise self.error
        return self.result


class FallbackOrderTests(unittest.TestCase):
    def test_region_sources_in_order(self):
        self.assertEqual(sources_for("kyiv"), ["yasno", "dtek-mirror", "ua-outages"])
        self.assertEqual(sources_for("kyiv-region"), ["dtek-mirror", "ua-outages"])
        self.assertEqual(sources_for("odesa"), ["dtek-mirror", "ua-outages"])
        self.assertEqual(sources_for("kharkiv"), ["kharkiv-tg", "kharkiv", "ua-outages"])
        self.assertEqual(sources_for("lviv"), ["loe", "ua-outages"])
        self.assertEqual(sources_for("zakarpattia"), ["zakarpattia", "ua-outages"])
        self.assertEqual(sources_for("mykolaiv"), ["mykolaiv", "ua-outages"])
        self.assertEqual(sources_for("vinnytsia"), [])

    def test_queue_lists_without_aggregate(self):
        catalog = {r["id"]: r for r in build_region_catalog(None)}
        self.assertEqual(catalog["kyiv"]["queues"][-1], "60.1")
        self.assertEqual(len(catalog["kyiv"]["queues"]), 60)
        self.assertEqual(catalog["dnipro"]["queues"][-1], "18.1")
        self.assertEqual(catalog["odesa"]["queues"][-1], "6.2")
        self.assertEqual(REGIONS["kyiv-region"]["official"], ("dtek-mirror",))

    def test_second_source_used_when_first_fails(self):
        schedule = {"schedules": [{"date": "2026-12-01", "updated_at": None,
                                   "groups": {"1.1": [("2026-12-01T20:00:00+02:00", "2026-12-01T22:00:00+02:00")]}}],
                    "accidents": [], "emergency": False}
        first, second = Fake("yasno", error=OSError("503")), Fake("dtek-mirror", schedule)
        svc = OutageService("auto", [first, second], queue="1.1", region="kyiv")
        svc.refresh_if_due(now=NOW)
        st = svc.status(grid_state="on", stored_wh=1000, battery_flow={}, expected_load_w=None, now=NOW)
        self.assertEqual(st["source"], "dtek-mirror")
        self.assertEqual(st["source_errors"], {"yasno": "OSError"})
        self.assertEqual(st["next_outage"]["start"], "2026-12-01T20:00:00+02:00")

    def test_all_sources_down_keeps_last_good_schedule(self):
        schedule = {"schedules": [{"date": "2026-12-01", "updated_at": None,
                                   "groups": {"1.1": [("2026-12-01T20:00:00+02:00", "2026-12-01T22:00:00+02:00")]}}],
                    "accidents": [], "emergency": False}
        src = Fake("dtek-mirror", schedule)
        svc = OutageService("auto", [src], queue="1.1", region="odesa", interval=0)
        svc.refresh_if_due(now=NOW)
        src.error = OSError("down")
        svc.refresh_if_due(now=NOW.replace(hour=13))
        st = svc.status(grid_state="on", stored_wh=1000, battery_flow={}, expected_load_w=None, now=NOW)
        self.assertEqual(st["next_outage"]["start"], "2026-12-01T20:00:00+02:00")
        self.assertEqual(st["error"], "OSError")


if __name__ == "__main__":
    unittest.main()

"""Real outage on a learned-bypass unit whose bat_capacity moves in whole SOC steps (field report after 1.4.21).

Venus E 3.0, fw ~151, direct mode, Manual, UPS bypass learned. The outage began ~20:48; at 21:28 the station read
SOC 96 %, 4.92 kWh, ongrid 0, backup 205 W, yet the app showed «Світло є», «Розряджається ≈ 169 Вт» (trend) and
«З мережі 204 Вт». bat_capacity there is rated/100 = 51.2-Wh steps (≈ 15 min each at 205 W); the old «no discharge»
window was 30 Wh — less than one step — so between two steps a real outage looked like bypass and the light flipped
back ON (back-dated), and 15-min background polls restarted the window at every poll. Rules now (gridstate, «Capacity
resolution»): the resolution is learned, quantized windows need 2 steps flat for «bypass» and a 2-step drop for a
loss, the window survives gaps. Same cases as Android QuantizedOutageTest (keep in sync).
"""
import math
import os
import tempfile
import unittest
from datetime import datetime
from unittest.mock import patch

import gridstate
from history import HistoryStore, grid_draw, today_durations
from server import calculate_battery_flow
from tests.test_history import KYIV

RATED = 5120.0
Q = RATED / 100.0
T0 = datetime(2026, 12, 10, 20, 48, tzinfo=KYIV).timestamp()   # the real outage starts
START = T0 - 3 * 3600                                          # 3 h of light before it
FIRST_STEP_S = 7 * 60                                           # first SOC step 7 min into the outage …
STEP_S = 15 * 60                                                # … then one every 15 min (205 W)


def station(ts):
    """(offgrid, ongrid, bat_wh) at ``ts``: a charge to 100 % (pass-through 250 W while charging), hours of
    pass-through at 100 % (ongrid 0, bat_wh flat), then the outage (205 W from the battery, one step per 15 min)."""
    if ts < START + 240:
        k = int((ts - START) // 60)                             # 4966.4 → 5120 in 3 steps
        return 250.0, -400.0, RATED - Q * max(0, 3 - k)
    if ts < T0:
        return 250.0, 0.0, RATED
    k = 0 if ts - T0 < FIRST_STEP_S else 1 + int((ts - T0 - FIRST_STEP_S) // STEP_S)
    return 205.0, 0.0, RATED - Q * k


def times(cadence, end=T0 + 3600):
    out, t = [], START
    while t < end:
        out.append(t)
        if cadence == "mixed":                                  # app open 30 min, background 30 min, …
            t += 60 if int((t - START) // 1800) % 2 == 0 else 900
        else:
            t += cadence
    return out


def polls(cadence, end=T0 + 3600):
    return [(t,) + station(t) for t in times(cadence, end)]


def run(points, bypass="auto", seen=True):
    tracker = gridstate._seed(None, seen)
    log = []
    for ts, off, on, wh in points:
        tracker, signal = gridstate.step(tracker, ts, off, on, wh, bypass=bypass)
        log.append((ts, tracker, signal))
    return tracker, log


def rows_of(points):
    return [{"ts": ts, "offgrid_w": off, "ongrid_w": on, "bat_wh": wh, "soc": round(wh / Q)}
            for ts, off, on, wh in points]


class FieldOutageTests(unittest.TestCase):
    def check(self, cadence, max_confirm_min, back_tolerance_min=10):
        t, log = run(polls(cadence))
        before = [e for e in log if e[0] < T0]
        self.assertTrue(all(e[1].state == "on" for e in before[1:]))        # hours of pass-through: light ON
        self.assertFalse(any(e[2].lost for e in before))
        lost = [e for e in log if e[2].lost]
        self.assertEqual(1, len(lost))                                       # confirmed once, never flips back
        confirm = lost[0]
        self.assertLessEqual(confirm[0] - T0, max_confirm_min * 60)
        self.assertLessEqual(abs(confirm[2].lost_at - T0), back_tolerance_min * 60)  # back-dated ≈ the real start
        self.assertTrue(all(e[1].state == "off" for e in log if e[0] >= confirm[0]))
        self.assertFalse(any(e[2].returned_at for e in log if e[0] >= T0))
        self.assertEqual("battery_discharge", t.lost_by)
        self.assertAlmostEqual(Q, t.wh_res, places=6)
        return confirm

    def test_foreground_60_s(self):
        confirm = self.check(60, 25)
        self.assertEqual(T0 + 22 * 60, confirm[0])                           # 2nd step at +22 min

    def test_background_15_min(self):
        self.check(900, 35, back_tolerance_min=15)                           # ± one poll interval

    def test_mixed_cadence(self):
        self.check("mixed", 25)

    def test_failed_polls_do_not_hide_it(self):
        points = [(ts, None, None, None) if i % 4 == 3 else (ts, off, on, wh)
                  for i, (ts, off, on, wh) in enumerate(polls(60))]
        t, log = run(points)
        lost = [e for e in log if e[2].lost]
        self.assertEqual(1, len(lost))
        self.assertLessEqual(lost[0][0] - T0, 25 * 60)

    def test_unknown_resolution_flat_history(self):
        # no step seen before the outage (no charge in the history): the first step teaches 51.2 Wh
        points = [p for p in polls(60) if p[0] >= START + 300]
        t, log = run(points)
        lost = [e for e in log if e[2].lost]
        self.assertEqual(1, len(lost))
        self.assertLessEqual(lost[0][0] - T0, 25 * 60)
        self.assertEqual("off", t.state)

    def test_top_up_ending_without_grid_import_moves_the_anchor(self):
        # emulator find: the last grid-import poll still read 99 %, 100 % came with ongrid 0 — the drop must be judged
        # from 100 %, or the outage needs a third step
        pre = [(T0 - 900 + i * 60, 300.0, -500.0, RATED - Q) for i in range(5)]
        flat = [(T0 - 600 + i * 60, 300.0, 0.0, RATED) for i in range(10)]
        out = [(T0 + i * 60, 205.0, 0.0, RATED - Q * (i // 2)) for i in range(1, 8)]   # one step per 2 min
        t, log = run([(T0 - 1200, 0.0, -500.0, RATED - 2 * Q)] + pre + flat + out, bypass="yes", seen=False)
        lost = next(e for e in log if e[2].lost)
        self.assertEqual(T0 + 4 * 60, lost[0])                               # 2 steps below 100 %

    def test_forced_yes_same(self):
        t, log = run(polls(60), bypass="yes", seen=False)
        self.assertEqual(1, sum(1 for e in log if e[2].lost))
        self.assertEqual("off", t.state)

    def test_timeline_and_day_counters_count_the_outage(self):
        rows = rows_of(polls(60))
        now = T0 + 3600
        spans = gridstate.timeline(rows, start=T0 - 3600, now=now, bypass_seen=True)
        off = [s for s in spans if s["state"] == "off"]
        self.assertEqual(1, len(off))
        self.assertLessEqual(abs(off[0]["start"] - T0), 10 * 60)
        self.assertEqual(now, off[0]["end"])
        today = today_durations(rows, now=now, bypass_seen=True, rated_wh=RATED)
        self.assertGreaterEqual(today["outage_seconds"], 50 * 60)
        self.assertGreaterEqual(today["discharge_seconds"], 50 * 60)
        self.assertGreater(today["discharge_wh"], 150)                        # ≈ 205 W × ~1 h
        self.assertEqual(1, len(today["outages"]))


class NoFalseOutageTests(unittest.TestCase):
    def prelude(self):
        return [(START - 600 + i * 60, 250.0, -400.0, RATED - Q * max(0, 3 - i)) for i in range(4)]

    def test_standby_top_up_dip_under_passthrough(self):
        # 100 % for 60 min, one step down (99 %) for 25 min, top-up from the grid, 100 % again — for 24 h
        def at(ts):
            c = (ts - START) % 5400
            if c < 3600:
                return 250.0, 0.0, RATED
            if c < 3600 + 1500:
                return 250.0, 0.0, RATED - Q
            return 250.0, -400.0, RATED - Q if c < 5300 else RATED
        for cadence in (15, 60, 900):
            points = self.prelude() + [(ts,) + at(ts) for ts in range(int(START), int(START + 86400), cadence)]
            t, log = run(points)
            self.assertFalse(any(e[2].lost for e in log), cadence)
            self.assertEqual("on", t.state)

    def test_self_consumption_drift_at_80_percent(self):
        # held at 80 % with the grid, pass-through 250 W, one step of self-consumption every 3 h
        base = 0.8 * RATED
        points = [(START - 600 + i * 60, 0.0, -300.0, base - 3 * Q + Q * min(i, 3)) for i in range(5)]
        for cadence in (60, 900):
            pts = points + [(ts, 250.0, 0.0, base - Q * int((ts - START) // 10800))
                            for ts in range(int(START), int(START + 86400), cadence)]
            t, log = run(pts)
            self.assertFalse(any(e[2].lost for e in log), cadence)

    def test_standby_flat_passthrough_stays_on_and_idle(self):
        points = polls(60, end=T0)
        t, log = run(points)
        self.assertTrue(all(e[1].state == "on" for e in log[1:]))
        rows = rows_of(points)
        today = today_durations(rows, now=T0, bypass_seen=True, rated_wh=RATED)
        self.assertEqual(0, today["outage_seconds"])


class ResolutionTests(unittest.TestCase):
    def test_merge_resolution(self):
        self.assertEqual(102.4, gridstate.merge_resolution(None, 102.4))
        self.assertAlmostEqual(51.2, gridstate.merge_resolution(102.4, 153.6), places=6)
        self.assertEqual(51.0, gridstate.merge_resolution(51.0, 52.0))
        self.assertEqual(5.0, gridstate.merge_resolution(5.0, 6.0))
        self.assertEqual(5.0, gridstate.merge_resolution(5.0, 0.3))           # noise below 0.5 Wh ignored
        self.assertEqual(51.2, gridstate.quantum_of(gridstate.GridTracker(wh_res=51.2)))
        self.assertIsNone(gridstate.quantum_of(gridstate.GridTracker(wh_res=5.0)))

    def test_capacity_falling_marks(self):
        rows = rows_of(polls(60))
        marks = gridstate.capacity_falling_marks(rows)
        first = next(r["ts"] for r, m in zip(rows, marks) if m)
        self.assertEqual(T0 + 22 * 60, first)                                # 2 steps within 30 min
        self.assertFalse(any(m for r, m in zip(rows, marks) if r["ts"] < T0))
        fine = [dict(r, bat_wh=4000.0 - 5.0 * i) for i, r in enumerate(rows)]
        self.assertFalse(any(gridstate.capacity_falling_marks(fine)))        # fine units: the stored flow decides


class ConsistencyTests(unittest.TestCase):
    def test_passthrough_not_while_discharging(self):
        self.assertTrue(gridstate.light_passthrough("on", 205.0))
        self.assertFalse(gridstate.light_passthrough("on", 205.0, discharging=True))

    def test_grid_draw_null_while_discharging_or_off(self):
        self.assertIsNone(grid_draw(0.0, 204.0, "on", bypass_active=True, flow_direction="discharging"))
        self.assertIsNone(grid_draw(0.0, 204.0, "off", bypass_active=True))
        self.assertEqual({"w": 204, "charge_w": 0, "passthrough_w": 204},
                         grid_draw(0.0, 204.0, "on", bypass_active=True, flow_direction="idle"))

    def test_trend_discharging_overrides_passthrough_in_the_flow(self):
        # two steps within 30 min: the battery pays → measured discharge, not «idle + З мережі»
        samples = [(T0 + i * 60, station(T0 + i * 60)[2]) for i in range(0, 23)]
        flow = calculate_battery_flow(samples, samples[-1][1], RATED, ongrid_w=0.0, offgrid_w=205.0,
                                      bypass_active=True)
        self.assertEqual(("discharging", -205.0, "measured_ac_power"), (flow["direction"], flow["power_w"], flow["method"]))
        self.assertIsNone(grid_draw(0.0, 205.0, "on", bypass_active=True, flow_method=flow["method"],
                                    flow_direction=flow["direction"]))
        # one step (top-up dip) is not a trend: pass-through kept
        flow = calculate_battery_flow(samples[:10], samples[9][1], RATED, ongrid_w=0.0, offgrid_w=205.0,
                                      bypass_active=True)
        self.assertEqual(("idle", "battery_capacity_soc_steps"), (flow["direction"], flow["method"]))

    def test_grid_charging_passthrough_unchanged(self):
        samples = [(T0 + i * 60, RATED - Q * (3 - min(i // 5, 3))) for i in range(20)]
        flow = calculate_battery_flow(samples, samples[-1][1], RATED, ongrid_w=-500.0, offgrid_w=1500.0,
                                      bypass_active=True)
        self.assertEqual(("charging", 500.0), (flow["direction"], flow["power_w"]))


class PollerQuantizedOutageTests(unittest.TestCase):
    """End to end through the server poller: learned bypass, 60-s polls, the field outage."""

    def setUp(self):
        from server import poller
        self.poller = poller
        self.tmp = tempfile.TemporaryDirectory()
        self.store = HistoryStore(os.path.join(self.tmp.name, "h.db"))
        self._reset()

    def tearDown(self):
        self._reset()
        self.store.close()
        self.tmp.cleanup()

    def _reset(self):
        p = self.poller
        p.detector, p.initial_journaled = None, False
        p.grid, p.grid_seeded, p.bypass_seen_cache, p.recent_points = None, False, None, None
        p.load_stats = p.load_stats_at = None
        p.battery_samples.clear()

    def poll(self, ts, off, on, wh):
        def response(method):
            if method == "Bat.GetStatus":
                return {"ok": True, "data": {"soc": round(wh / Q), "bat_capacity": wh, "rated_capacity": RATED,
                                             "bat_temp": 20}}
            if method == "ES.GetStatus":
                return {"ok": True, "data": {"offgrid_power": off, "ongrid_power": on, "bat_soc": round(wh / Q)}}
            if method == "ES.GetMode":
                return {"ok": True, "data": {"mode": "Manual"}}
            return {"ok": True, "data": {}}
        with patch.object(self.poller, "history", self.store), patch("server.time.sleep"), \
                patch.object(self.poller, "query", side_effect=response), patch("server.time.time", return_value=ts), \
                patch("server.time.monotonic", return_value=ts):
            self.poller.poll_once()
            return self.poller.snapshot()

    def test_field_outage(self):
        self.store.set_meta(self.poller._bypass_key(), "1")
        points = [p for p in polls(60, end=T0 + 30 * 60) if p[0] >= T0 - 40 * 60 or p[0] < START + 300]
        for ts, off, on, wh in points:
            snap = self.poll(ts, off, on, wh)
            if ts < T0:
                self.assertEqual("on", snap["power_outage"]["grid_state"])
                self.assertNotEqual("discharging", snap["battery_flow"]["direction"])
            if snap["battery_flow"]["direction"] == "discharging":
                self.assertIsNone(snap["grid_draw"])                          # never «З мережі» while discharging
        self.assertEqual("off", snap["power_outage"]["grid_state"])
        self.assertEqual(("discharging", -205.0), (snap["battery_flow"]["direction"], snap["battery_flow"]["power_w"]))
        self.assertIsNone(snap["grid_draw"])
        self.assertGreaterEqual(snap["insights"]["today"]["outage_seconds"], 20 * 60)
        self.assertGreater(snap["insights"]["today"]["discharge_seconds"], 20 * 60)


if __name__ == "__main__":
    unittest.main()

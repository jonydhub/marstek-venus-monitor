"""UPS bypass at 100 %: the light is ON, the backup load is fed by the grid — not «Розряджається» (1.4.19 field report).

Venus E 3.0, direct mode, Manual, UPS bypass: SOC 100 %, bat_capacity 5120 Wh steady, ongrid ≈ 0, backup 1.59 kW
(Marstek app: Standby 100 %, Backup 1.59 kW, Grid 0 W). The app showed «Світло є» but «Розряджається ↓ 1,6 кВт»,
«До 12 % ≈ 2 год 49 хв» and «Розряд 3 год 59 хв»: the tracker kept the light ON as a learned-bypass *pending loss*
while ``bypass_active`` (= bypass_now, the only flag the flow used) was false — it is cleared by every poll gap >
confirm_gap (15-min background polls) and stays false for the first ≥ 30 Wh of every new window.

Rules: the light ON while the backup draws → pass-through (gridstate.light_passthrough), plus the capacity guard
(bat_wh flat under a draw worth ≥ 2 SOC steps, gridstate.capacity_flat_marks); day statistics apply the same rules to
the stored rows. Same cases as Android StandbyPassthroughTest (keep in sync).
"""
import dataclasses
import math
import os
import tempfile
import unittest
from datetime import datetime
from unittest.mock import patch

import gridstate
from history import HistoryStore, grid_draw, stats, today_durations
from server import calculate_battery_flow
from tests.test_history import KYIV

RATED = 5120.0
Q = RATED / 100.0                       # one SOC step, 51.2 Wh
T0 = datetime(2026, 12, 9, 8, 0, tzinfo=KYIV).timestamp()   # load starts at 08:00 Kyiv, the light ON since 07:00


def prelude():
    """An hour of light (no backup load, 60-s polls), SOC 100 %."""
    return [(T0 - 3600 + i * 60, 0.0, 0.0, RATED) for i in range(60)]


def field_polls():
    """1590 W on the backup port, ongrid 0, bat_capacity flat: app open (15 s), background (15 min), app again."""
    times = [T0 + i * 15 for i in range(9)]                   # 0 … 120 s
    times += [T0 + 120 + 900, T0 + 120 + 1800]                # two background polls
    times += [T0 + 1920 + i * 15 for i in range(1, 9)]        # reopened: 1935 … 2040 s (34 min)
    return [(t, 1590.0, 0.0, RATED) for t in times]


def outage_polls(seconds=600, load=1590.0, step_wh=5.0):
    """A real outage: bat_capacity falls with the load, reported in ``step_wh`` steps (floor; fw148: ~5 Wh)."""
    out = []
    for i in range(0, seconds, 15):
        used = load * i / 3600.0
        out.append((T0 + i, load, 0.0, RATED - math.floor(used / step_wh) * step_wh))
    return out


def simulate(polls, *, bypass="auto", seen=False, guard=True):
    """The live poll path (server poll_once / Android DirectEngine.poll) over (ts, offgrid, ongrid, bat_wh) polls.

    → per poll {state, direction, power, discharge_eta, grid_draw, method} and the stored rows."""
    tracker = gridstate._seed(None, seen and gridstate.normalize_bypass_mode(bypass) != "no")
    rows, out, samples = [], [], []
    for ts, off, on, wh in polls:
        tracker, _ = gridstate.step(tracker, ts, off, on, wh, confirm_gap=120.0, bypass=bypass)
        through = gridstate.light_passthrough(tracker.state, off, bypass=bypass)
        point = {"ts": ts, "offgrid_w": off, "ongrid_w": on, "bat_wh": wh, "soc": round(wh / Q)}
        flat = guard and gridstate.capacity_flat_now(rows + [point], Q)
        samples = [s for s in samples if ts - s[0] <= 1800] + [(ts, wh)]
        flow = calculate_battery_flow(samples, wh, RATED, ongrid_w=on, offgrid_w=off, bypass_active=through,
                                      capacity_flat=flat)
        draw = grid_draw(on, off, tracker.state, bypass_active=through or flat, flow_method=flow["method"])
        rows.append({**point, "flow_w": flow["power_w"] if flow["available"] else None, "flow_dir": flow["direction"]})
        out.append({"state": tracker.state, "direction": flow["direction"], "power": flow["power_w"],
                    "discharge_eta": flow["discharge_eta_seconds"], "draw": draw, "method": flow["method"]})
    return out, rows


class FieldStandbyTests(unittest.TestCase):
    def check_field(self, **kwargs):
        polls = prelude() + field_polls()
        out, rows = simulate(polls, **kwargs)
        for poll in out[60:]:
            self.assertEqual("on", poll["state"])
            self.assertNotEqual("discharging", poll["direction"])
            self.assertIsNone(poll["discharge_eta"])
            self.assertEqual({"w": 1590, "charge_w": 0, "passthrough_w": 1590}, poll["draw"])
        self.assertEqual("idle", out[-1]["direction"])
        now = polls[-1][0]
        today = today_durations(rows, now=now, bypass=kwargs.get("bypass", "auto"), bypass_seen=kwargs.get("seen", False))
        self.assertEqual((0, 0.0), (today["discharge_seconds"], today["discharge_wh"]))
        day = stats(rows, now=now, days=1, bypass=kwargs.get("bypass", "auto"), bypass_seen=kwargs.get("seen", False))
        self.assertEqual(0.0, day["days"][0]["discharge_wh"])
        return rows, now

    def test_learned_bypass_light_on_is_idle_with_grid_draw(self):
        rows, now = self.check_field(bypass="auto", seen=True)
        # rows stored by 1.4.19 (live flow «discharging −1590») are not counted either
        old = [dict(r, flow_dir="discharging", flow_w=-1590.0) if r["offgrid_w"] else r for r in rows]
        today = today_durations(old, now=now, bypass_seen=True)
        self.assertEqual((0, 0.0), (today["discharge_seconds"], today["discharge_wh"]))
        self.assertEqual(0.0, stats(old, now=now, days=1, bypass_seen=True)["days"][0]["discharge_wh"])

    def test_forced_bypass_yes_same(self):
        self.check_field(bypass="yes", seen=False)

    def test_tracker_alone_explains_the_bug(self):
        # 1.4.19 root cause: bypass_active was false at every background poll (gap > confirm_gap) although the light
        # was ON. Since the gap-tolerant window (quantized outage fix) the background poll integrates the 15-min gap
        # and confirms the flat battery as bypass; the light rule (light_passthrough) still covers the first polls.
        tracker = gridstate._seed(None, True)
        flags = []
        for ts, off, on, wh in prelude() + field_polls():
            tracker, _ = gridstate.step(tracker, ts, off, on, wh, confirm_gap=120.0)
            flags.append((tracker.state, tracker.bypass_active))
        self.assertEqual(("on", False), flags[60])        # first load poll: pending loss
        self.assertEqual(("on", True), flags[60 + 9])     # background poll 15 min later: flat over 397 Wh → bypass
        self.assertTrue(gridstate.light_passthrough("on", 1590.0))
        self.assertFalse(gridstate.light_passthrough("on", 1590.0, discharging=True))


class RealDischargeTests(unittest.TestCase):
    def test_outage_light_off_discharging(self):
        polls = prelude() + outage_polls()
        out, rows = simulate(polls)                       # bypass not learned: the draw means no light at once
        for poll in out[60:]:
            self.assertEqual(("off", "discharging", -1590.0), (poll["state"], poll["direction"], poll["power"]))
            self.assertIsNotNone(poll["discharge_eta"])
            self.assertIsNone(poll["draw"])
        today = today_durations(rows, now=polls[-1][0])
        self.assertAlmostEqual(1590.0 * 585 / 3600.0, today["discharge_wh"], delta=1)   # 258.4 Wh
        self.assertEqual(585, today["discharge_seconds"])

    def test_learned_bypass_outage_confirmed_by_discharge(self):
        polls = prelude() + outage_polls()
        out, rows = simulate(polls, seen=True)
        # pending until bat_wh visibly drops (≥ 10 Wh, 30 s at 1590 W): light ON → the draw is pass-through, trend idle
        self.assertEqual(("on", "idle"), (out[60]["state"], out[60]["direction"]))
        self.assertEqual(("off", "discharging", -1590.0), (out[60 + 8]["state"], out[60 + 8]["direction"], out[68]["power"]))
        self.assertEqual(("off", "discharging"), (out[-1]["state"], out[-1]["direction"]))
        # statistics: the loss is back-dated to the start of the draw → the whole draw was battery output
        today = today_durations(rows, now=polls[-1][0], bypass_seen=True)
        self.assertAlmostEqual(1590.0 * 585 / 3600.0, today["discharge_wh"], delta=1)
        self.assertEqual(585, today["discharge_seconds"])

    def test_bypass_no_light_on_then_inverter_fed_load_discharges(self):
        polls = prelude() + outage_polls()
        out, rows = simulate(polls, bypass="no")
        self.assertEqual("on", out[59]["state"])
        for poll in out[60:]:
            self.assertEqual(("discharging", -1590.0), (poll["direction"], poll["power"]))
        today = today_durations(rows, now=polls[-1][0], bypass="no")
        self.assertAlmostEqual(1590.0 * 585 / 3600.0, today["discharge_wh"], delta=1)


class GridChargingUnchangedTests(unittest.TestCase):
    def test_charging_500_with_backup_1500(self):
        polls = prelude() + [(T0 + i * 15, 1500.0, -500.0, 4470.0 + i) for i in range(8)]
        out, _ = simulate(polls)
        self.assertEqual(("on", "charging", 500.0, "measured_ac_power_bypass"),
                         (out[-1]["state"], out[-1]["direction"], out[-1]["power"], out[-1]["method"]))
        self.assertEqual({"w": 2000, "charge_w": 500, "passthrough_w": 1500}, out[-1]["draw"])


class CapacityGuardTests(unittest.TestCase):
    """The guard alone: bypass not learned, light unknown — only the stored polls."""

    def points(self, seconds, wh=lambda i: RATED, load=1590.0, step=15):
        return [{"ts": T0 + i, "offgrid_w": load, "ongrid_w": 0.0, "bat_wh": wh(i)} for i in range(0, seconds + 1, step)]

    def test_flat_after_two_soc_steps_is_passthrough(self):
        # 2 steps = 102.4 Wh = 232 s at 1590 W
        self.assertFalse(gridstate.capacity_flat_now(self.points(225), Q))
        self.assertTrue(gridstate.capacity_flat_now(self.points(240), Q))
        out = calculate_battery_flow([(T0 + i, RATED) for i in range(0, 241, 15)], RATED, RATED, ongrid_w=0,
                                     offgrid_w=1590, capacity_flat=True)
        self.assertEqual(("idle", 0.0, "capacity_flat_passthrough"), (out["direction"], out["power_w"], out["method"]))
        self.assertIsNone(out["discharge_eta_seconds"])

    def test_too_short_window_unchanged(self):
        out = calculate_battery_flow([(T0, RATED), (T0 + 225, RATED)], RATED, RATED, ongrid_w=0, offgrid_w=1590,
                                     capacity_flat=gridstate.capacity_flat_now(self.points(225), Q))
        self.assertEqual(("discharging", -1590.0, "measured_ac_power"), (out["direction"], out["power_w"], out["method"]))

    def test_dropping_capacity_is_not_passthrough(self):
        pts = self.points(600, wh=lambda i: RATED - math.floor(1590.0 * i / 3600.0 / Q) * Q)
        self.assertFalse(any(gridstate.capacity_flat_marks(pts, Q)))
        # 5-Wh reporting (our fw148 unit) too
        pts = self.points(600, wh=lambda i: RATED - math.floor(1590.0 * i / 3600.0 / 5.0) * 5.0)
        self.assertFalse(any(gridstate.capacity_flat_marks(pts, Q)))

    def test_gap_or_pause_restarts_the_run(self):
        pts = self.points(225) + [{"ts": T0 + 225 + 1300, "offgrid_w": 1590.0, "ongrid_w": 0.0, "bat_wh": RATED}]
        self.assertFalse(gridstate.capacity_flat_now(pts, Q))          # > 20 min apart
        pts = self.points(225) + [{"ts": T0 + 240, "offgrid_w": 0.0, "ongrid_w": 0.0, "bat_wh": RATED}] + \
            [dict(p, ts=p["ts"] + 255) for p in self.points(100)]
        self.assertFalse(gridstate.capacity_flat_now(pts, Q))          # the load paused
        self.assertFalse(gridstate.capacity_flat_now(self.points(600), None))  # quantum unknown

    def test_background_polls_15_min_apart(self):
        pts = [{"ts": T0 + i * 900, "offgrid_w": 1590.0, "ongrid_w": 0.0, "bat_wh": RATED} for i in range(2)]
        self.assertTrue(gridstate.capacity_flat_now(pts, Q))            # 397 Wh expected, none paid by the battery

    def test_stats_guard_without_light(self):
        rows = [dict(p, soc=100, flow_dir="discharging", flow_w=-1590.0) for p in self.points(600)]
        out = today_durations(rows, now=T0 + 600, bypass="no")
        self.assertAlmostEqual(1590.0 * 240 / 3600.0, out["discharge_wh"], delta=0.5)  # only the 4 min before the guard

    def test_soc_quantum(self):
        self.assertEqual(51.2, gridstate.soc_quantum(5120))
        self.assertEqual(51.2, gridstate.soc_quantum(None, [{"soc": 50, "bat_wh": 2560.0}, {"soc": 10, "bat_wh": 1.0}]))
        self.assertIsNone(gridstate.soc_quantum(None, []))


class PollerStandbyTests(unittest.TestCase):
    """End to end through the server poller: learned bypass, 15-min polls, then the app cadence."""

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
                return {"ok": True, "data": {"soc": 100, "bat_capacity": wh, "rated_capacity": RATED, "bat_temp": 20}}
            if method == "ES.GetStatus":
                return {"ok": True, "data": {"offgrid_power": off, "ongrid_power": on, "bat_soc": 100}}
            if method == "ES.GetMode":
                return {"ok": True, "data": {"mode": "Manual"}}
            return {"ok": True, "data": {}}
        with patch.object(self.poller, "history", self.store), patch("server.time.sleep"), \
                patch.object(self.poller, "query", side_effect=response), patch("server.time.time", return_value=ts), \
                patch("server.time.monotonic", return_value=ts):
            self.poller.poll_once()
            return self.poller.snapshot()

    def test_field_sequence(self):
        self.store.set_meta(self.poller._bypass_key(), "1")
        for ts, off, on, wh in prelude():
            self.poll(ts, off, on, wh)
        for ts, off, on, wh in field_polls():
            snap = self.poll(ts, off, on, wh)
            self.assertEqual("on", snap["power_outage"]["grid_state"])
            self.assertNotEqual("discharging", snap["battery_flow"]["direction"])
            self.assertIsNone(snap["battery_flow"]["discharge_eta_seconds"])
            self.assertEqual(1590, snap["grid_draw"]["passthrough_w"])
        self.assertEqual("idle", snap["battery_flow"]["direction"])
        self.assertEqual(0.0, snap["insights"]["today"]["discharge_wh"])
        self.assertEqual(0, snap["insights"]["today"]["discharge_seconds"])

    def test_bypass_no_real_discharge(self):
        import server
        with patch("server.SETTINGS", dataclasses.replace(server.SETTINGS, bypass_load="no")):
            for ts, off, on, wh in prelude() + outage_polls():
                snap = self.poll(ts, off, on, wh)
        self.assertEqual(("discharging", -1590.0), (snap["battery_flow"]["direction"], snap["battery_flow"]["power_w"]))
        self.assertGreater(snap["insights"]["today"]["discharge_wh"], 250)


if __name__ == "__main__":
    unittest.main()

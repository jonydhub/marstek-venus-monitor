"""Battery flow while the UPS bypass passes grid power to the backup output (Venus E 3.0 field report, 1.4.17).

Marstek's app: «Charging 87 %», Backup 1.5 kW, Grid 498 W. ES.GetStatus: ongrid −500 W, offgrid 1500 W. The old
formula −ongrid − offgrid = −1000 W showed «Розряджається 1 кВт» and «До 12 % ≈ 3 год 43 хв». With the grid present
the inverter cannot discharge: the backup load is pass-through. Same cases as Android BatteryFlowPassthroughTest.
"""
import os
import tempfile
import unittest
from unittest.mock import patch

from history import HistoryStore, ac_battery_power, today_durations
from server import calculate_battery_flow

RATED = 5120.0
STORED = 4470.0  # 87 %


class PassthroughFlowTests(unittest.TestCase):
    def test_grid_charging_with_backup_load_is_charging(self):
        out = calculate_battery_flow([], STORED, RATED, ongrid_w=-500, offgrid_w=1500)
        self.assertEqual("charging", out["direction"])
        self.assertEqual(500.0, out["power_w"])
        self.assertFalse(out["estimated"])
        self.assertEqual("measured_ac_power_bypass", out["method"])
        self.assertAlmostEqual((RATED - STORED) / 500.0 * 3600.0, out["charge_eta_seconds"])  # 4680 s = 1 h 18 min
        self.assertIsNone(out["discharge_eta_seconds"])

    def test_grid_charging_without_backup_load_unchanged(self):
        out = calculate_battery_flow([], STORED, RATED, ongrid_w=-500, offgrid_w=0)
        self.assertEqual(("charging", 500.0, "measured_ac_power"), (out["direction"], out["power_w"], out["method"]))

    def test_backup_draw_without_bypass_is_discharge(self):
        out = calculate_battery_flow([], STORED, RATED, ongrid_w=0, offgrid_w=1500)
        self.assertEqual(("discharging", -1500.0, "measured_ac_power"), (out["direction"], out["power_w"], out["method"]))
        self.assertAlmostEqual(STORED / 1500.0 * 3600.0, out["discharge_eta_seconds"])

    def test_backup_draw_in_active_bypass_falls_back_to_trend(self):
        out = calculate_battery_flow([], STORED, RATED, ongrid_w=0, offgrid_w=1500, bypass_active=True)
        self.assertNotEqual("discharging", out["direction"])
        self.assertTrue(out["estimated"])
        flat = [(float(t), STORED) for t in range(0, 301, 30)]  # bat_capacity flat for 5 min → idle
        out = calculate_battery_flow(flat, STORED, RATED, ongrid_w=0, offgrid_w=1500, bypass_active=True)
        self.assertEqual(("idle", 0.0), (out["direction"], out["power_w"]))
        self.assertIsNone(out["discharge_eta_seconds"])

    def test_grid_side_discharge_unchanged(self):
        out = calculate_battery_flow([], STORED, RATED, ongrid_w=300, offgrid_w=0)
        self.assertEqual(("discharging", -300.0, "measured_ac_power"), (out["direction"], out["power_w"], out["method"]))

    def test_small_negative_ongrid_is_not_proof_of_grid(self):
        # −14 W is a known noise reading; only ongrid < −50 W (gridstate.GRID_CHARGE_W) proves grid charging
        self.assertEqual((-1486.0, False), ac_battery_power(-14, 1500))
        self.assertEqual((60.0, True), ac_battery_power(-60, 1500))

    def test_today_energy_counts_passthrough_as_charge_not_discharge(self):
        now = 1_765_000_000.0
        start = now - 1800
        rows = [{"ts": start + i, "ongrid_w": -500.0, "offgrid_w": 1500.0, "flow_dir": "discharging", "flow_w": -1000.0,
                 "soc": 87, "bat_wh": STORED} for i in range(0, 1800, 30)]
        out = today_durations(rows, now=now)
        self.assertGreater(out["charge_wh"], 0)
        self.assertEqual(0, out["discharge_wh"])
        # active bypass without grid charging: the live poll stored «idle» → the backup draw is not discharge
        rows = [dict(r, ongrid_w=0.0, flow_dir="idle", flow_w=0.0) for r in rows]
        out = today_durations(rows, now=now)
        self.assertEqual((0, 0), (out["charge_wh"], out["discharge_wh"]))


class PollerPassthroughTests(unittest.TestCase):
    """End to end: the light tracker runs before the flow, so a learned bypass draw is not «Розряджається»."""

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

    def poll(self, ts, off, on, wh=STORED):
        def response(method):
            if method == "Bat.GetStatus":
                return {"ok": True, "data": {"soc": 87, "bat_capacity": wh, "rated_capacity": RATED, "bat_temp": 20}}
            if method == "ES.GetStatus":
                return {"ok": True, "data": {"offgrid_power": off, "ongrid_power": on, "bat_soc": 87}}
            if method == "ES.GetMode":
                return {"ok": True, "data": {"mode": "UPS"}}
            return {"ok": True, "data": {}}
        with patch.object(self.poller, "history", self.store), patch("server.time.sleep"), \
                patch.object(self.poller, "query", side_effect=response), patch("server.time.time", return_value=ts):
            self.poller.poll_once()
            return self.poller.snapshot()

    def test_field_report_reads_charging_with_eta(self):
        snap = self.poll(1_765_000_000.0, 1500.0, -500.0)
        flow = snap["battery_flow"]
        self.assertEqual(("charging", 500.0), (flow["direction"], flow["power_w"]))
        self.assertIsNotNone(flow["charge_eta_seconds"])
        self.assertEqual("on", snap["power_outage"]["grid_state"])

    def test_bypass_draw_after_grid_charging_is_not_discharge(self):
        t = 1_765_000_000.0
        self.poll(t, 1500.0, -500.0)                     # rule A: grid present, bypass learned and active
        snap = self.poll(t + 30, 1500.0, 0.0)            # full enough to stop charging, the load is still fed
        self.assertTrue(snap["power_outage"]["grid_detail"]["bypass_now"])
        self.assertNotEqual("discharging", snap["battery_flow"]["direction"])
        self.assertEqual("on", snap["power_outage"]["grid_state"])


if __name__ == "__main__":
    unittest.main()

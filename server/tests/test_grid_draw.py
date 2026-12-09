"""«З мережі разом»: battery charge from the grid + the backup load the UPS bypass passes through.

Venus E 3.0 field report: ES ongrid −498 W, offgrid 1569 W, Marstek app «Grid 498 W, Backup 1.57 kW» → 2067 W.
Same cases as Android GridDrawTest.
"""
import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from history import HistoryStore, grid_draw


class GridDrawTests(unittest.TestCase):
    def test_bypass_charge_adds_passthrough(self):
        self.assertEqual({"w": 2067, "charge_w": 498, "passthrough_w": 1569}, grid_draw(-498, 1569, "on"))

    def test_charge_only(self):
        self.assertEqual({"w": 500, "charge_w": 500, "passthrough_w": 0}, grid_draw(-500, 0, "on"))

    def test_battery_feeds_backup_without_bypass(self):
        self.assertEqual({"w": 0, "charge_w": 0, "passthrough_w": 0}, grid_draw(0, 300, "on"))

    def test_active_bypass_without_charging(self):
        self.assertEqual({"w": 1500, "charge_w": 0, "passthrough_w": 1500}, grid_draw(0, 1500, "on", bypass_active=True))

    def test_flow_method_marks_passthrough(self):
        self.assertEqual(1500, grid_draw(0, 1500, "on", flow_method="measured_ac_power_bypass")["w"])

    def test_light_off_or_unknown(self):
        self.assertIsNone(grid_draw(-498, 1569, "off"))
        self.assertIsNone(grid_draw(-498, 1569, "unknown"))
        self.assertIsNone(grid_draw(-498, 1569, None))

    def test_battery_exporting_counts_passthrough_only(self):
        self.assertEqual({"w": 1500, "charge_w": 0, "passthrough_w": 1500}, grid_draw(300, 1500, "on", bypass_active=True))
        self.assertEqual({"w": 0, "charge_w": 0, "passthrough_w": 0}, grid_draw(300, 0, "on"))

    def test_noise_below_10_w(self):
        self.assertEqual({"w": 0, "charge_w": 0, "passthrough_w": 0}, grid_draw(-8, 5, "on", bypass_active=True))
        self.assertEqual({"w": 0, "charge_w": 0, "passthrough_w": 0}, grid_draw(None, None, "on"))


class StatusGridDrawTests(unittest.TestCase):
    """/api/status carries grid_draw_w + grid_draw next to battery_flow."""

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

    def poll(self, ts, off, on):
        def response(method):
            if method == "Bat.GetStatus":
                return {"ok": True, "data": {"soc": 87, "bat_capacity": 4470.0, "rated_capacity": 5120.0, "bat_temp": 20}}
            if method == "ES.GetStatus":
                return {"ok": True, "data": {"offgrid_power": off, "ongrid_power": on, "bat_soc": 87}}
            return {"ok": True, "data": {"mode": "UPS"}}
        with patch.object(self.poller, "history", self.store), patch("server.time.sleep"), \
                patch.object(self.poller, "query", side_effect=response), patch("server.time.time", return_value=ts):
            self.poller.poll_once()
            return self.poller.snapshot()

    def test_status_field_in_bypass(self):
        t = 1_765_000_000.0
        snap = self.poll(t, 1569.0, -498.0)
        self.assertEqual("on", snap["power_outage"]["grid_state"])
        self.assertEqual(2067, snap["grid_draw_w"])
        self.assertEqual({"w": 2067, "charge_w": 498, "passthrough_w": 1569}, snap["grid_draw"])
        snap = self.poll(t + 30, 1500.0, 0.0)  # charging stopped, the learned bypass still feeds the load
        self.assertEqual({"w": 1500, "charge_w": 0, "passthrough_w": 1500}, snap["grid_draw"])


SCRIPT = (Path(__file__).resolve().parents[1] / "app.js").read_text(encoding="utf-8")
NODE = shutil.which("node") or "node"


def web_text(data, light):
    src = re.search(r"function gridDrawText\(.*?\n}\n", SCRIPT, re.S).group(0)
    code = src + f"process.stdout.write(JSON.stringify(gridDrawText({json.dumps(data)}, {json.dumps(light)})));"
    out = subprocess.run([NODE, "-e", code], capture_output=True, text=True, encoding="utf-8", timeout=20, check=True)
    return json.loads(out.stdout).replace("\u00a0", " ")


@unittest.skipUnless(shutil.which("node"), "node not installed")
class WebGridDrawTextTests(unittest.TestCase):
    """app.js gridDrawText — same cases as Android GridDrawTextTest."""

    def test_bypass_kw(self):
        self.assertEqual("З мережі 2,1 кВт", web_text({"grid_draw": grid_draw(-498, 1569, "on")}, "on"))

    def test_watts_below_1000(self):
        self.assertEqual("З мережі 600 Вт", web_text({"grid_draw": grid_draw(0, 600, "on", bypass_active=True)}, "on"))

    def test_hidden_without_passthrough_or_light(self):
        self.assertEqual("", web_text({"grid_draw": grid_draw(-500, 0, "on")}, "on"))
        self.assertEqual("", web_text({"grid_draw": grid_draw(0, 300, "on")}, "on"))
        self.assertEqual("", web_text({"grid_draw": None}, "off"))
        self.assertEqual("", web_text({"grid_draw": grid_draw(-498, 1569, "on")}, "nolink"))
        self.assertEqual("", web_text({}, "on"))


if __name__ == "__main__":
    unittest.main()

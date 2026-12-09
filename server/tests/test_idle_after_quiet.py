import unittest

from server import calculate_battery_flow


class IdleAfterQuietTests(unittest.TestCase):
    """After the client was idle (one fresh sample), a flat or full battery is idle, not «unknown» (field 1.4.20)."""

    def test_one_fresh_sample_after_15_min_flat_is_idle(self):
        # background poll 15 min ago + the poll now, same capacity, bypass pass-through (ongrid 0, offgrid left out)
        samples = [(0.0, 3000.0), (900.0, 3000.0)]
        result = calculate_battery_flow(samples, 3000.0, 5120.0, ongrid_w=0, offgrid_w=300, bypass_active=True)
        self.assertTrue(result["available"])
        self.assertEqual(result["direction"], "idle")

    def test_single_sample_full_battery_is_idle(self):
        result = calculate_battery_flow([(0.0, 5120.0)], 5120.0, 5120.0, ongrid_w=0, offgrid_w=300, bypass_active=True)
        self.assertEqual(result["direction"], "idle")

    def test_single_sample_partial_battery_still_collecting(self):
        result = calculate_battery_flow([(0.0, 3000.0)], 3000.0, 5120.0)
        self.assertFalse(result["available"])
        self.assertEqual(result["direction"], "unknown")

    def test_short_span_partial_battery_still_collecting(self):
        result = calculate_battery_flow([(0.0, 1000.0), (119.0, 1020.0)], 1020.0, 5120.0)
        self.assertFalse(result["available"])

    def test_old_samples_that_changed_are_not_flat(self):
        # capacity moved by a non-SOC-step amount 20 min ago → not flat; one fresh sample → still collecting
        samples = [(0.0, 3000.0), (1200.0, 2970.0)]
        result = calculate_battery_flow(samples, 2970.0, 5120.0)
        self.assertNotEqual(result["direction"], "idle")

    def test_real_discharge_measured_is_unchanged(self):
        result = calculate_battery_flow([(0.0, 5120.0)], 5120.0, 5120.0, ongrid_w=0, offgrid_w=1500)
        self.assertEqual(result["direction"], "discharging")


if __name__ == "__main__":
    unittest.main()

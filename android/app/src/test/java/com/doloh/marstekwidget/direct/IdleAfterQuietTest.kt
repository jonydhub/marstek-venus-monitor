package com.doloh.marstekwidget.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** After the app was idle (one fresh sample), a flat or full battery is idle, not «Стан невідомий» (same cases as server). */
class IdleAfterQuietTest {
    private fun s(vararg p: Pair<Double, Double>) = p.map { CapacitySample(it.first, it.second) }

    @Test
    fun oneFreshSampleAfter15MinFlatIsIdle() {
        val f = BatteryFlowCalculator.calculate(s(0.0 to 3000.0, 900.0 to 3000.0), 3000.0, 5120.0,
            ongridW = 0.0, offgridW = 300.0, bypassActive = true)
        assertTrue(f.available)
        assertEquals("idle", f.direction)
    }

    @Test
    fun singleSampleFullBatteryIsIdle() {
        val f = BatteryFlowCalculator.calculate(s(0.0 to 5120.0), 5120.0, 5120.0, ongridW = 0.0, offgridW = 300.0, bypassActive = true)
        assertEquals("idle", f.direction)
    }

    @Test
    fun singleSamplePartialBatteryStillCollecting() {
        val f = BatteryFlowCalculator.calculate(s(0.0 to 3000.0), 3000.0, 5120.0)
        assertFalse(f.available)
        assertEquals("unknown", f.direction)
    }

    @Test
    fun shortSpanPartialBatteryStillCollecting() {
        assertFalse(BatteryFlowCalculator.calculate(s(0.0 to 1000.0, 119.0 to 1020.0), 1020.0, 5120.0).available)
    }

    @Test
    fun oldSamplesThatChangedAreNotFlat() {
        val f = BatteryFlowCalculator.calculate(s(0.0 to 3000.0, 1200.0 to 2970.0), 2970.0, 5120.0)
        assertNotEquals("idle", f.direction)
    }

    @Test
    fun realDischargeMeasuredIsUnchanged() {
        val f = BatteryFlowCalculator.calculate(s(0.0 to 5120.0), 5120.0, 5120.0, ongridW = 0.0, offgridW = 1500.0)
        assertEquals("discharging", f.direction)
    }
}

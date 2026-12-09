package com.doloh.marstekwidget.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «З мережі разом» — same cases as server tests/test_grid_draw.py (Venus E 3.0: −498 / +1569 → 2067 W). */
class GridDrawTest {
    private fun draw(on: Double?, off: Double?, light: String? = "on", bypass: Boolean = false, method: String? = null) =
        GridDrawCalculator.compute(on, off, light, bypass, method)

    @Test fun bypassChargeAddsPassthrough() = assertEquals(GridDraw(2067, 498, 1569), draw(-498.0, 1569.0))
    @Test fun chargeOnly() = assertEquals(GridDraw(500, 500, 0), draw(-500.0, 0.0))
    @Test fun batteryFeedsBackupWithoutBypass() = assertEquals(GridDraw(0, 0, 0), draw(0.0, 300.0))
    @Test fun activeBypassWithoutCharging() = assertEquals(GridDraw(1500, 0, 1500), draw(0.0, 1500.0, bypass = true))
    @Test fun flowMethodMarksPassthrough() = assertEquals(1500L, draw(0.0, 1500.0, method = "measured_ac_power_bypass")!!.watts)

    @Test fun lightOffOrUnknown() {
        assertNull(draw(-498.0, 1569.0, "off"))
        assertNull(draw(-498.0, 1569.0, "unknown"))
        assertNull(draw(-498.0, 1569.0, null))
    }

    @Test fun batteryExportingCountsPassthroughOnly() {
        assertEquals(GridDraw(1500, 0, 1500), draw(300.0, 1500.0, bypass = true))
        assertEquals(GridDraw(0, 0, 0), draw(300.0, 0.0))
    }

    @Test fun noiseBelow10W() {
        assertEquals(GridDraw(0, 0, 0), draw(-8.0, 5.0, bypass = true))
        assertEquals(GridDraw(0, 0, 0), draw(null, null))
    }

    @Test fun composerCarriesTheStatusFields() {
        val flow = BatteryFlowCalculator.calculate(emptyList(), 4470.0, 5120.0, ongridW = -498.0, offgridW = 1569.0)
        val root = DirectStatusComposer.compose(emptyMap(), flow, null, null, "2026-12-09T13:00:00Z", null,
            gridDraw = GridDrawCalculator.compute(-498.0, 1569.0, "on", false, flow.method))
        assertEquals(2067L, root.getLong("grid_draw_w"))
        assertEquals(1569L, root.getJSONObject("grid_draw").getLong("passthrough_w"))
        assertEquals(498L, root.getJSONObject("grid_draw").getLong("charge_w"))
        val off = DirectStatusComposer.compose(emptyMap(), flow, null, null, "2026-12-09T13:00:00Z", null, gridDraw = null)
        assertTrue(off.isNull("grid_draw_w"))
        assertTrue(off.isNull("grid_draw"))
    }
}

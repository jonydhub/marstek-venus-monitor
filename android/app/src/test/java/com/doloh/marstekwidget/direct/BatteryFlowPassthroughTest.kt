package com.doloh.marstekwidget.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Venus E 3.0 field report (1.4.17): the station charges from the grid at ~500 W and passes 1.5 kW through its UPS
 * bypass to the backup output (ongrid −500, offgrid 1500). The old −ongrid − offgrid read «Розряджається 1 кВт».
 * Same cases as server tests/test_bypass_flow.py.
 */
class BatteryFlowPassthroughTest {
    private val rated = 5120.0
    private val stored = 4470.0 // 87 %

    @Test
    fun gridChargingWithBackupLoadIsCharging() {
        val flow = BatteryFlowCalculator.calculate(emptyList(), stored, rated, ongridW = -500.0, offgridW = 1500.0)
        assertEquals("charging", flow.direction)
        assertEquals(500.0, flow.powerW!!, 0.0)
        assertFalse(flow.estimated)
        assertEquals("measured_ac_power_bypass", flow.method)
        assertEquals((rated - stored) / 500.0 * 3600.0, flow.chargeEtaSeconds!!, 1e-6) // 4680 s
        assertNull(flow.dischargeEtaSeconds)
    }

    @Test
    fun gridChargingWithoutBackupLoadUnchanged() {
        val flow = BatteryFlowCalculator.calculate(emptyList(), stored, rated, ongridW = -500.0, offgridW = 0.0)
        assertEquals("charging", flow.direction)
        assertEquals(500.0, flow.powerW!!, 0.0)
        assertEquals("measured_ac_power", flow.method)
    }

    @Test
    fun backupDrawWithoutBypassIsDischarge() {
        val flow = BatteryFlowCalculator.calculate(emptyList(), stored, rated, ongridW = 0.0, offgridW = 1500.0)
        assertEquals("discharging", flow.direction)
        assertEquals(-1500.0, flow.powerW!!, 0.0)
        assertEquals("measured_ac_power", flow.method)
        assertEquals(stored / 1500.0 * 3600.0, flow.dischargeEtaSeconds!!, 1e-6)
    }

    @Test
    fun backupDrawInActiveBypassFallsBackToTrend() {
        val none = BatteryFlowCalculator.calculate(emptyList(), stored, rated, ongridW = 0.0, offgridW = 1500.0, bypassActive = true)
        assertNotEquals("discharging", none.direction)
        assertTrue(none.estimated)
        val flat = (0..10).map { CapacitySample(it * 30.0, stored) } // bat_capacity flat for 5 min → idle
        val flow = BatteryFlowCalculator.calculate(flat, stored, rated, ongridW = 0.0, offgridW = 1500.0, bypassActive = true)
        assertEquals("idle", flow.direction)
        assertEquals(0.0, flow.powerW!!, 0.0)
        assertNull(flow.dischargeEtaSeconds)
    }

    @Test
    fun gridSideDischargeUnchanged() {
        val flow = BatteryFlowCalculator.calculate(emptyList(), stored, rated, ongridW = 300.0, offgridW = 0.0)
        assertEquals("discharging", flow.direction)
        assertEquals(-300.0, flow.powerW!!, 0.0)
        assertEquals("measured_ac_power", flow.method)
    }

    @Test
    fun smallNegativeOngridIsNotProofOfGrid() {
        assertEquals(-1486.0 to false, BatteryFlowCalculator.measuredAc(-14.0, 1500.0))
        assertEquals(60.0 to true, BatteryFlowCalculator.measuredAc(-60.0, 1500.0))
    }

    @Test
    fun todayEnergyCountsPassthroughAsChargeNotDischarge() {
        val now = 1_765_000_000.0
        val start = now - 1800
        val rows = (0 until 1800 step 30).map {
            HistorySample(start + it, 87, stored, -1000.0, "discharging", 1500.0, -500.0, 20.0)
        }
        val stats = HistoryMath.todayStats(rows, now)
        assertTrue(stats.chargeWh > 0)
        assertEquals(0.0, stats.dischargeWh, 0.0)
        // active bypass without grid charging: the live poll stored «idle» → the backup draw is not discharge
        val bypass = rows.map { it.copy(ongridW = 0.0, flowDir = "idle", flowW = 0.0) }
        val idle = HistoryMath.todayStats(bypass, now)
        assertEquals(0.0, idle.chargeWh, 0.0)
        assertEquals(0.0, idle.dischargeWh, 0.0)
    }

    @Test
    fun bypassTrackerMakesTheBackupDrawPassthrough() {
        // rule A: grid charging with a backup draw → light ON, bypass active (what DirectEngine passes to the flow)
        val (t, _) = GridHysteresis.replay(listOf(GridPoint(1000.0, 1500.0, -500.0, stored), GridPoint(1030.0, 1500.0, 0.0, stored)),
            5.0, 120.0, GridBypass())
        assertEquals("on", t.state)
        assertTrue(t.bypassActive)
        val flow = BatteryFlowCalculator.calculate(emptyList(), stored, rated, ongridW = 0.0, offgridW = 1500.0,
            bypassActive = t.bypassActive && t.state == "on")
        assertNotEquals("discharging", flow.direction)
    }
}

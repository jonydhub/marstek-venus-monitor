package com.doloh.marstekwidget.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.floor

/**
 * UPS bypass at 100 %: the light is ON, the backup load is fed by the grid — not «Розряджається» (1.4.19 field report).
 * Venus E 3.0, direct mode, UPS bypass: SOC 100 %, bat_capacity 5120 steady, ongrid ≈ 0, backup 1.59 kW. The app showed
 * «Світло є» + «Розряджається ↓ 1,6 кВт» + «До 12 %» + «Розряд 3 год 59 хв»: the tracker kept the light ON as a learned
 * pending loss while bypassActive (the only flag the flow used) was false — reset by every poll gap > confirmGap.
 * Same cases as server tests/test_standby_passthrough.py (keep in sync).
 */
class StandbyPassthroughTest {
    private val rated = 5120.0
    private val q = rated / 100.0
    private val t0 = ZonedDateTime.of(2026, 12, 9, 8, 0, 0, 0, ZoneId.of("Europe/Kyiv")).toEpochSecond().toDouble()

    private data class Poll(val ts: Double, val off: Double, val on: Double, val wh: Double)
    private data class Out(val state: String?, val direction: String, val power: Double?, val dischargeEta: Double?,
                           val draw: GridDraw?, val method: String)

    private fun prelude() = (0 until 60).map { Poll(t0 - 3600 + it * 60, 0.0, 0.0, rated) }

    private fun fieldPolls(): List<Poll> {
        val times = (0 until 9).map { t0 + it * 15 } + listOf(t0 + 120 + 900, t0 + 120 + 1800) + (1..8).map { t0 + 1920 + it * 15 }
        return times.map { Poll(it, 1590.0, 0.0, rated) }
    }

    private fun outagePolls(seconds: Int = 600, load: Double = 1590.0, stepWh: Double = 5.0) = (0 until seconds step 15).map {
        val used = load * it / 3600.0
        Poll(t0 + it, load, 0.0, rated - floor(used / stepWh) * stepWh)
    }

    /** The live poll path (DirectEngine.poll / server poll_once) → per poll outputs and the stored rows. */
    private fun simulate(polls: List<Poll>, bypass: String = GridBypass.AUTO, seen: Boolean = false): Pair<List<Out>, List<HistorySample>> {
        var tracker: GridTracker? = if (seen && GridBypass.normalize(bypass) != GridBypass.NO) GridTracker(bypassLoadSeen = true) else null
        val rows = mutableListOf<HistorySample>()
        val out = mutableListOf<Out>()
        var samples = listOf<CapacitySample>()
        polls.forEach { p ->
            val (t, _) = GridHysteresis.step(tracker, p.ts, p.off, p.on, 5.0, 120.0, p.wh, bypass)
            tracker = t
            val through = GridHysteresis.lightPassthrough(t.state, p.off, 5.0, bypass)
            val points = HistoryMath.gridPoints(rows) + GridPoint(p.ts, p.off, p.on, p.wh)
            val flat = GridHysteresis.capacityFlatNow(points, q)
            samples = samples.filter { p.ts - it.t <= 1800 } + CapacitySample(p.ts, p.wh)
            val flow = BatteryFlowCalculator.calculate(samples, p.wh, rated, ongridW = p.on, offgridW = p.off,
                bypassActive = through, capacityFlat = flat)
            val draw = GridDrawCalculator.compute(p.on, p.off, t.state, through || flat, flow.method)
            rows += HistorySample(p.ts, Math.round(p.wh / q).toInt(), p.wh, flow.powerW.takeIf { flow.available }, flow.direction, p.off, p.on, 20.0)
            out += Out(t.state, flow.direction, flow.powerW, flow.dischargeEtaSeconds, draw, flow.method)
        }
        return out to rows
    }

    private fun checkField(bypass: String, seen: Boolean): Pair<List<HistorySample>, Double> {
        val polls = prelude() + fieldPolls()
        val (out, rows) = simulate(polls, bypass, seen)
        out.drop(60).forEach {
            assertEquals("on", it.state)
            assertNotEquals("discharging", it.direction)
            assertNull(it.dischargeEta)
            assertEquals(GridDraw(1590, 0, 1590), it.draw)
        }
        assertEquals("idle", out.last().direction)
        val now = polls.last().ts
        val gb = GridBypass(bypass, seen)
        val today = HistoryMath.todayStats(rows, now, bypass = gb)
        assertEquals(0L, today.dischargeSeconds)
        assertEquals(0.0, today.dischargeWh, 0.0)
        assertEquals(0.0, HistoryMath.stats(rows, now, 1, bypass = gb).days[0].dischargeWh, 0.0)
        return rows to now
    }

    @Test
    fun learnedBypassLightOnIsIdleWithGridDraw() {
        val (rows, now) = checkField(GridBypass.AUTO, true)
        // rows stored by 1.4.19 (live flow «discharging −1590») are not counted either
        val old = rows.map { if ((it.offgridW ?: 0.0) > 0) it.copy(flowDir = "discharging", flowW = -1590.0) else it }
        val today = HistoryMath.todayStats(old, now, bypass = GridBypass(seen = true))
        assertEquals(0L, today.dischargeSeconds)
        assertEquals(0.0, today.dischargeWh, 0.0)
        assertEquals(0.0, HistoryMath.stats(old, now, 1, bypass = GridBypass(seen = true)).days[0].dischargeWh, 0.0)
    }

    @Test
    fun forcedBypassYesSame() {
        checkField(GridBypass.YES, false)
    }

    @Test
    fun trackerAloneExplainsTheBug() {
        var tracker: GridTracker? = GridTracker(bypassLoadSeen = true)
        val flags = (prelude() + fieldPolls()).map { p ->
            tracker = GridHysteresis.step(tracker, p.ts, p.off, p.on, 5.0, 120.0, p.wh).first
            tracker!!.state to tracker!!.bypassActive
        }
        // 1.4.19: bypassActive was false at every background poll. Since the gap-tolerant window (quantized outage fix)
        // the background poll integrates the 15-min gap and confirms the flat battery as bypass.
        assertEquals("on" to false, flags[60])      // first load poll: pending loss
        assertEquals("on" to true, flags[60 + 9])   // background poll 15 min later: flat over 397 Wh → bypass
        assertTrue(GridHysteresis.lightPassthrough("on", 1590.0))
        assertFalse(GridHysteresis.lightPassthrough("on", 1590.0, discharging = true))
    }

    @Test
    fun outageLightOffDischarging() {
        val polls = prelude() + outagePolls()
        val (out, rows) = simulate(polls)
        out.drop(60).forEach {
            assertEquals("off", it.state)
            assertEquals("discharging", it.direction)
            assertEquals(-1590.0, it.power!!, 0.0)
            assertNotNull(it.dischargeEta)
            assertNull(it.draw)
        }
        val today = HistoryMath.todayStats(rows, polls.last().ts)
        assertEquals(1590.0 * 585 / 3600.0, today.dischargeWh, 1.0) // 258.4 Wh
        assertEquals(585L, today.dischargeSeconds)
    }

    @Test
    fun learnedBypassOutageConfirmedByDischarge() {
        val polls = prelude() + outagePolls()
        val (out, rows) = simulate(polls, seen = true)
        // pending until bat_wh visibly drops (≥ 10 Wh, 30 s at 1590 W): light ON → the draw is pass-through, trend idle
        assertEquals("on" to "idle", out[60].state to out[60].direction)
        assertEquals("off", out[68].state)
        assertEquals("discharging", out[68].direction)
        assertEquals(-1590.0, out[68].power!!, 0.0)
        assertEquals("off" to "discharging", out.last().state to out.last().direction)
        // statistics: the loss is back-dated to the start of the draw → the whole draw was battery output
        val today = HistoryMath.todayStats(rows, polls.last().ts, bypass = GridBypass(seen = true))
        assertEquals(1590.0 * 585 / 3600.0, today.dischargeWh, 1.0)
        assertEquals(585L, today.dischargeSeconds)
    }

    @Test
    fun bypassNoLightOnThenInverterFedLoadDischarges() {
        val polls = prelude() + outagePolls()
        val (out, rows) = simulate(polls, bypass = GridBypass.NO)
        assertEquals("on", out[59].state)
        out.drop(60).forEach {
            assertEquals("discharging", it.direction)
            assertEquals(-1590.0, it.power!!, 0.0)
        }
        val today = HistoryMath.todayStats(rows, polls.last().ts, bypass = GridBypass(GridBypass.NO))
        assertEquals(1590.0 * 585 / 3600.0, today.dischargeWh, 1.0)
    }

    @Test
    fun charging500WithBackup1500() {
        val polls = prelude() + (0 until 8).map { Poll(t0 + it * 15, 1500.0, -500.0, 4470.0 + it) }
        val (out, _) = simulate(polls)
        val last = out.last()
        assertEquals("on", last.state)
        assertEquals("charging", last.direction)
        assertEquals(500.0, last.power!!, 0.0)
        assertEquals("measured_ac_power_bypass", last.method)
        assertEquals(GridDraw(2000, 500, 1500), last.draw)
    }

    // ---- the capacity guard alone: bypass not learned, light unknown — only the stored polls ----

    private fun points(seconds: Int, load: Double = 1590.0, step: Int = 15, wh: (Int) -> Double = { rated }) =
        (0..seconds step step).map { GridPoint(t0 + it, load, 0.0, wh(it)) }

    @Test
    fun flatAfterTwoSocStepsIsPassthrough() {
        assertFalse(GridHysteresis.capacityFlatNow(points(225), q)) // 2 steps = 102.4 Wh = 232 s at 1590 W
        assertTrue(GridHysteresis.capacityFlatNow(points(240), q))
        val flow = BatteryFlowCalculator.calculate((0..240 step 15).map { CapacitySample(t0 + it, rated) }, rated, rated,
            ongridW = 0.0, offgridW = 1590.0, capacityFlat = true)
        assertEquals("idle", flow.direction)
        assertEquals(0.0, flow.powerW!!, 0.0)
        assertEquals("capacity_flat_passthrough", flow.method)
        assertNull(flow.dischargeEtaSeconds)
    }

    @Test
    fun tooShortWindowUnchanged() {
        val flow = BatteryFlowCalculator.calculate(listOf(CapacitySample(t0, rated), CapacitySample(t0 + 225, rated)), rated, rated,
            ongridW = 0.0, offgridW = 1590.0, capacityFlat = GridHysteresis.capacityFlatNow(points(225), q))
        assertEquals("discharging", flow.direction)
        assertEquals(-1590.0, flow.powerW!!, 0.0)
        assertEquals("measured_ac_power", flow.method)
    }

    @Test
    fun droppingCapacityIsNotPassthrough() {
        val soc = points(600) { rated - floor(1590.0 * it / 3600.0 / q) * q }
        assertFalse(GridHysteresis.capacityFlatMarks(soc, q).any { it })
        val fine = points(600) { rated - floor(1590.0 * it / 3600.0 / 5.0) * 5.0 } // 5-Wh reporting (our fw148 unit)
        assertFalse(GridHysteresis.capacityFlatMarks(fine, q).any { it })
    }

    @Test
    fun gapOrPauseRestartsTheRun() {
        assertFalse(GridHysteresis.capacityFlatNow(points(225) + GridPoint(t0 + 225 + 1300, 1590.0, 0.0, rated), q)) // > 20 min
        val paused = points(225) + GridPoint(t0 + 240, 0.0, 0.0, rated) + points(100).map { it.copy(ts = it.ts + 255) }
        assertFalse(GridHysteresis.capacityFlatNow(paused, q))
        assertFalse(GridHysteresis.capacityFlatNow(points(600), null)) // quantum unknown
    }

    @Test
    fun backgroundPolls15MinApart() {
        val pts = (0 until 2).map { GridPoint(t0 + it * 900, 1590.0, 0.0, rated) }
        assertTrue(GridHysteresis.capacityFlatNow(pts, q)) // 397 Wh expected, none paid by the battery
    }

    @Test
    fun statsGuardWithoutLight() {
        val rows = points(600).map { HistorySample(it.ts, 100, it.batWh, -1590.0, "discharging", it.offgridW, it.ongridW, 20.0) }
        val out = HistoryMath.todayStats(rows, t0 + 600, bypass = GridBypass(GridBypass.NO))
        assertEquals(1590.0 * 240 / 3600.0, out.dischargeWh, 0.5) // only the 4 min before the guard
    }

    @Test
    fun socQuantum() {
        assertEquals(51.2, GridHysteresis.socQuantum(5120.0)!!, 1e-9)
        assertEquals(51.2, GridHysteresis.socQuantum(null, listOf(50 to 2560.0, 10 to 1.0))!!, 1e-9)
        assertNull(GridHysteresis.socQuantum(null, emptyList()))
    }
}

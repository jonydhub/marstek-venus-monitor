package com.doloh.marstekwidget.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.abs

/**
 * Real outage on a learned-bypass unit whose bat_capacity moves in whole SOC steps (field report after 1.4.21).
 * Venus E 3.0 fw ~151, direct mode, UPS bypass learned: the outage began ~20:48; at 21:28 SOC 96 %, ongrid 0, backup
 * 205 W, yet «Світло є», «Розряджається ≈ 169 Вт» and «З мережі 204 Вт». bat_capacity = 51.2-Wh steps (~15 min each at
 * 205 W); the old 30-Wh «no discharge» window was less than one step, so between two steps the outage looked like
 * bypass and the light flipped back ON, and 15-min background polls restarted the window every time.
 * Same cases as server tests/test_outage_quantized.py (keep in sync).
 */
class QuantizedOutageTest {
    private val rated = 5120.0
    private val q = rated / 100.0
    private val t0 = ZonedDateTime.of(2026, 12, 10, 20, 48, 0, 0, ZoneId.of("Europe/Kyiv")).toEpochSecond().toDouble()
    private val start = t0 - 3 * 3600
    private val firstStepS = 7 * 60
    private val stepS = 15 * 60

    private data class P(val ts: Double, val off: Double?, val on: Double?, val wh: Double?)
    private data class E(val ts: Double, val t: GridTracker, val s: GridSignal)

    /** Charge to 100 % (pass-through 250 W while charging), hours of pass-through at 100 %, then the outage. */
    private fun station(ts: Double): P {
        if (ts < start + 240) {
            val k = ((ts - start) / 60).toInt()
            return P(ts, 250.0, -400.0, rated - q * maxOf(0, 3 - k))
        }
        if (ts < t0) return P(ts, 250.0, 0.0, rated)
        val k = if (ts - t0 < firstStepS) 0 else 1 + ((ts - t0 - firstStepS) / stepS).toInt()
        return P(ts, 205.0, 0.0, rated - q * k)
    }

    /** cadence: seconds, or 0 = mixed (app open 30 min at 60 s, background 30 min at 15 min, …). */
    private fun polls(cadence: Int, end: Double = t0 + 3600): List<P> {
        val out = mutableListOf<P>()
        var t = start
        while (t < end) {
            out += station(t)
            t += if (cadence == 0) (if (((t - start) / 1800).toInt() % 2 == 0) 60 else 900) else cadence
        }
        return out
    }

    private fun run(points: List<P>, bypass: String = GridBypass.AUTO, seen: Boolean = true): Pair<GridTracker, List<E>> {
        var t: GridTracker? = if (seen) GridTracker(bypassLoadSeen = true) else null
        val log = points.map { p ->
            val (nt, s) = GridHysteresis.step(t, p.ts, p.off, p.on, 5.0, GridHysteresis.DEFAULT_CONFIRM_GAP_SECONDS, p.wh, bypass)
            t = nt
            E(p.ts, nt, s)
        }
        return t!! to log
    }

    private fun rows(points: List<P>) = points.map {
        HistorySample(it.ts, it.wh?.let { wh -> Math.round(wh / q).toInt() }, it.wh, null, null, it.off, it.on, 20.0)
    }

    private fun check(cadence: Int, maxConfirmMin: Int, backToleranceMin: Int = 10): E {
        val (t, log) = run(polls(cadence))
        val before = log.filter { it.ts < t0 }
        assertTrue(before.drop(1).all { it.t.state == "on" })
        assertFalse(before.any { it.s.lost })
        val lost = log.filter { it.s.lost }
        assertEquals(1, lost.size)
        val confirm = lost[0]
        assertTrue(confirm.ts - t0 <= maxConfirmMin * 60)
        assertTrue(abs(confirm.s.lostAt!! - t0) <= backToleranceMin * 60)
        assertTrue(log.filter { it.ts >= confirm.ts }.all { it.t.state == "off" })
        assertFalse(log.any { it.ts >= t0 && it.s.returnedAt != null })
        assertEquals("battery_discharge", t.lostBy)
        assertEquals(q, t.whRes!!, 1e-6)
        return confirm
    }

    @Test fun foreground60s() = assertEquals(t0 + 22 * 60, check(60, 25).ts, 0.0)

    @Test fun background15min() { check(900, 35, backToleranceMin = 15) } // ± one poll interval

    @Test fun mixedCadence() { check(0, 25) }

    @Test
    fun failedPollsDoNotHideIt() {
        val points = polls(60).mapIndexed { i, p -> if (i % 4 == 3) P(p.ts, null, null, null) else p }
        val (_, log) = run(points)
        val lost = log.filter { it.s.lost }
        assertEquals(1, lost.size)
        assertTrue(lost[0].ts - t0 <= 25 * 60)
    }

    @Test
    fun unknownResolutionFlatHistory() {
        val (t, log) = run(polls(60).filter { it.ts >= start + 300 })
        val lost = log.filter { it.s.lost }
        assertEquals(1, lost.size)
        assertTrue(lost[0].ts - t0 <= 25 * 60)
        assertEquals("off", t.state)
    }

    @Test
    fun topUpEndingWithoutGridImportMovesTheAnchor() {
        // emulator find: the last grid-import poll still read 99 %, 100 % came with ongrid 0 — judge the drop from 100 %
        val pre = (0 until 5).map { P(t0 - 900 + it * 60, 300.0, -500.0, rated - q) }
        val flat = (0 until 10).map { P(t0 - 600 + it * 60, 300.0, 0.0, rated) }
        val out = (1 until 8).map { P(t0 + it * 60, 205.0, 0.0, rated - q * (it / 2)) }
        val (_, log) = run(listOf(P(t0 - 1200, 0.0, -500.0, rated - 2 * q)) + pre + flat + out, GridBypass.YES, false)
        assertEquals(t0 + 4 * 60, log.first { it.s.lost }.ts, 0.0)
    }

    @Test
    fun forcedYesSame() {
        val (t, log) = run(polls(60), GridBypass.YES, false)
        assertEquals(1, log.count { it.s.lost })
        assertEquals("off", t.state)
    }

    @Test
    fun timelineAndDayCountersCountTheOutage() {
        val r = rows(polls(60))
        val now = t0 + 3600
        val bypass = GridBypass(seen = true)
        val off = HistoryMath.gridTimeline(r, t0 - 3600, now, bypass = bypass).filter { it.state == "off" }
        assertEquals(1, off.size)
        assertTrue(abs(off[0].start - t0) <= 10 * 60)
        assertEquals(now, off[0].end, 0.0)
        val today = HistoryMath.todayStats(r, now, bypass = bypass, ratedWh = rated)
        assertTrue(today.outageSeconds >= 50 * 60)
        assertTrue(today.dischargeSeconds >= 50 * 60)
        assertTrue(today.dischargeWh > 150)
    }

    private fun prelude() = (0 until 4).map { P(start - 600 + it * 60, 250.0, -400.0, rated - q * maxOf(0, 3 - it)) }

    @Test
    fun standbyTopUpDipUnderPassthrough() {
        fun at(ts: Double): P {
            val c = (ts - start) % 5400
            return when {
                c < 3600 -> P(ts, 250.0, 0.0, rated)
                c < 3600 + 1500 -> P(ts, 250.0, 0.0, rated - q)
                else -> P(ts, 250.0, -400.0, if (c < 5300) rated - q else rated)
            }
        }
        for (cadence in listOf(15, 60, 900)) {
            val points = prelude() + (start.toLong() until (start + 86400).toLong() step cadence.toLong()).map { at(it.toDouble()) }
            val (t, log) = run(points)
            assertFalse("cadence $cadence", log.any { it.s.lost })
            assertEquals("on", t.state)
        }
    }

    @Test
    fun selfConsumptionDriftAt80Percent() {
        val base = 0.8 * rated
        val pre = (0 until 5).map { P(start - 600 + it * 60, 0.0, -300.0, base - 3 * q + q * minOf(it, 3)) }
        for (cadence in listOf(60, 900)) {
            val points = pre + (start.toLong() until (start + 86400).toLong() step cadence.toLong()).map {
                P(it.toDouble(), 250.0, 0.0, base - q * ((it - start) / 10800).toInt())
            }
            val (_, log) = run(points)
            assertFalse("cadence $cadence", log.any { it.s.lost })
        }
    }

    @Test
    fun standbyFlatPassthroughStaysOnAndIdle() {
        val points = polls(60, end = t0)
        val (_, log) = run(points)
        assertTrue(log.drop(1).all { it.t.state == "on" })
        val today = HistoryMath.todayStats(rows(points), t0, bypass = GridBypass(seen = true), ratedWh = rated)
        assertEquals(0L, today.outageSeconds)
    }

    @Test
    fun mergeResolution() {
        assertEquals(102.4, GridHysteresis.mergeResolution(null, 102.4)!!, 0.0)
        assertEquals(51.2, GridHysteresis.mergeResolution(102.4, 153.6)!!, 1e-6)
        assertEquals(51.0, GridHysteresis.mergeResolution(51.0, 52.0)!!, 0.0)
        assertEquals(5.0, GridHysteresis.mergeResolution(5.0, 6.0)!!, 0.0)
        assertEquals(5.0, GridHysteresis.mergeResolution(5.0, 0.3)!!, 0.0)
        assertEquals(51.2, GridHysteresis.quantumOf(GridTracker(whRes = 51.2))!!, 0.0)
        assertNull(GridHysteresis.quantumOf(GridTracker(whRes = 5.0)))
    }

    @Test
    fun capacityFallingMarks() {
        val points = polls(60).map { GridPoint(it.ts, it.off, it.on, it.wh) }
        val marks = GridHysteresis.capacityFallingMarks(points)
        assertEquals(t0 + 22 * 60, points.indices.first { marks[it] }.let { points[it].ts }, 0.0)
        assertFalse(points.indices.any { marks[it] && points[it].ts < t0 })
        val fine = points.mapIndexed { i, p -> p.copy(batWh = 4000.0 - 5.0 * i) }
        assertFalse(GridHysteresis.capacityFallingMarks(fine).any { it })
    }

    @Test
    fun passthroughNotWhileDischarging() {
        assertTrue(GridHysteresis.lightPassthrough("on", 205.0))
        assertFalse(GridHysteresis.lightPassthrough("on", 205.0, discharging = true))
    }

    @Test
    fun gridDrawNullWhileDischargingOrOff() {
        assertNull(GridDrawCalculator.compute(0.0, 204.0, "on", true, flowDirection = "discharging"))
        assertNull(GridDrawCalculator.compute(0.0, 204.0, "off", true))
        assertEquals(GridDraw(204, 0, 204), GridDrawCalculator.compute(0.0, 204.0, "on", true, flowDirection = "idle"))
    }

    @Test
    fun trendDischargingOverridesPassthroughInTheFlow() {
        val samples = (0 until 23).map { CapacitySample(t0 + it * 60, station(t0 + it * 60).wh!!) }
        var flow = BatteryFlowCalculator.calculate(samples, samples.last().wh, rated, ongridW = 0.0, offgridW = 205.0, bypassActive = true)
        assertEquals(Triple("discharging", -205.0, "measured_ac_power"), Triple(flow.direction, flow.powerW, flow.method))
        assertNull(GridDrawCalculator.compute(0.0, 205.0, "on", true, flow.method, flow.direction))
        // one step (top-up dip) is not a trend: pass-through kept
        flow = BatteryFlowCalculator.calculate(samples.take(10), samples[9].wh, rated, ongridW = 0.0, offgridW = 205.0, bypassActive = true)
        assertEquals("idle" to "battery_capacity_soc_steps", flow.direction to flow.method)
    }

    @Test
    fun gridChargingPassthroughUnchanged() {
        val samples = (0 until 20).map { CapacitySample(t0 + it * 60, rated - q * (3 - minOf(it / 5, 3))) }
        val flow = BatteryFlowCalculator.calculate(samples, samples.last().wh, rated, ongridW = -500.0, offgridW = 1500.0, bypassActive = true)
        assertEquals("charging" to 500.0, flow.direction to flow.powerW)
    }

    /** The live path (DirectEngine.poll order): tracker → light pass-through → flow → grid draw, 60-s polls. */
    @Test
    fun livePathFieldOutage() {
        val points = polls(60, end = t0 + 30 * 60).filter { it.ts >= t0 - 40 * 60 || it.ts < start + 300 }
        var tracker: GridTracker? = GridTracker(bypassLoadSeen = true)
        var samples = listOf<CapacitySample>()
        var last: Triple<String?, BatteryFlow, GridDraw?>? = null
        points.forEach { p ->
            tracker = GridHysteresis.step(tracker, p.ts, p.off, p.on, 5.0, 120.0, p.wh).first
            val through = GridHysteresis.lightPassthrough(tracker!!.state, p.off)
            samples = samples.filter { p.ts - it.t <= 1800 } + CapacitySample(p.ts, p.wh!!)
            val flow = BatteryFlowCalculator.calculate(samples, p.wh, rated, ongridW = p.on, offgridW = p.off, bypassActive = through)
            val draw = GridDrawCalculator.compute(p.on, p.off, tracker!!.state, through, flow.method, flow.direction)
            if (p.ts < t0) {
                assertEquals("on", tracker!!.state)
                assertNotEquals("discharging", flow.direction)
            }
            if (flow.direction == "discharging") assertNull(draw)
            last = Triple(tracker!!.state, flow, draw)
        }
        assertEquals("off", last!!.first)
        assertEquals("discharging" to -205.0, last!!.second.direction to last!!.second.powerW)
        assertNull(last!!.third)
    }
}

package com.doloh.marstekwidget.direct

import com.doloh.marstekwidget.domain.ChargeSession
import com.doloh.marstekwidget.domain.OutageDetail
import com.doloh.marstekwidget.domain.StatsDay
import com.doloh.marstekwidget.domain.StatsReport
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** One stored poll; [ts] = epoch seconds. Mirrors the server's SQLite `samples` row. */
data class HistorySample(
    val ts: Double,
    val soc: Int?,
    val batWh: Double?,
    val flowW: Double?,
    val flowDir: String?,
    val offgridW: Double?,
    val ongridW: Double?,
    val tempC: Double?,
) {
    fun encode(): String = listOf(ts, soc, batWh, flowW, flowDir, offgridW, ongridW, tempC)
        .joinToString(",") { it?.toString() ?: "" }

    companion object {
        fun decode(line: String): HistorySample? {
            val p = line.split(',')
            if (p.size != 8) return null
            val ts = p[0].toDoubleOrNull() ?: return null
            return HistorySample(ts, p[1].toIntOrNull(), p[2].toDoubleOrNull(), p[3].toDoubleOrNull(),
                p[4].ifBlank { null }, p[5].toDoubleOrNull(), p[6].toDoubleOrNull(), p[7].toDoubleOrNull())
        }
    }
}

/** Today since local midnight: durations (s), battery energy in/out (Wh; `*Estimated` = partly the capacity-trend
 * estimate) and the confirmed light timeline (see [GridHysteresis.timeline]). */
data class TodayStats(
    val chargeSeconds: Long,
    val dischargeSeconds: Long,
    val outageSeconds: Long,
    val chargeWh: Double,
    val dischargeWh: Double,
    val chargeEstimated: Boolean,
    val dischargeEstimated: Boolean,
    val timeline: List<GridSpan>,
)

/**
 * Port of server history.py. Differences: MAX_GAP is 20 min (not 5) because a phone polls every ~15 min in the
 * background; longer gaps are still never bridged. A poll the battery did not answer is stored as a sample with
 * only `ts` (and the ES powers missing) — it breaks the light-return run of [GridHysteresis].
 */
object HistoryMath {
    const val RETENTION_SECONDS = 48 * 3600.0
    const val WINDOW_SECONDS = 24 * 3600.0
    const val MAX_GAP_SECONDS = 1200.0
    const val MIN_AVG_COVERAGE_SECONDS = 3600.0
    const val MIN_DRAW_COVERAGE_SECONDS = 1800.0
    const val BACKUP_DRAW_THRESHOLD_W = 5.0
    const val SOC_BUCKET_SECONDS = 1800.0
    const val SOC_MAX_POINTS = 48
    const val STANDBY_MAX_INTERVAL_SECONDS = 6 * 3600.0
    const val SMOOTH_WINDOW_SECONDS = 600.0
    /** Run continuity for the idle rule: 15 s foreground polls (2.5 × 15 s → 120 s); background polls are too sparse
     * for it, so after an outage in the background only grid charging confirms the light. */
    val CONFIRM_GAP_SECONDS = GridHysteresis.confirmGapSeconds(15.0)
    private val kyiv: ZoneId = ZoneId.of("Europe/Kyiv")
    private val iso = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")

    private data class Interval(val t0: Double, val t1: Double, val v0: Double, val v1: Double)

    private fun intervals(rows: List<HistorySample>, start: Double): List<Interval> {
        val points = rows.filter { it.ts >= start && it.offgridW?.isFinite() == true }
            .map { it.ts to it.offgridW!! }.sortedBy { it.first }
        return points.zipWithNext().mapNotNull { (a, b) ->
            val dt = b.first - a.first
            if (dt > 0 && dt <= MAX_GAP_SECONDS) Interval(a.first, b.first, a.second, b.second) else null
        }
    }

    private fun integral(list: List<Interval>): Pair<Double, Double> {
        var energyWs = 0.0
        var covered = 0.0
        list.forEach { energyWs += (it.v0.coerceAtLeast(0.0) + it.v1.coerceAtLeast(0.0)) / 2.0 * (it.t1 - it.t0); covered += it.t1 - it.t0 }
        return energyWs to covered
    }

    /** Mean backup-output draw over 24 h, only while it was actually drawing; null before 30 min of draw. */
    fun measuredBackupLoad(rows: List<HistorySample>, now: Double, thresholdW: Double = BACKUP_DRAW_THRESHOLD_W): Double? {
        val draw = intervals(rows, now - WINDOW_SECONDS).filter { it.v0 >= thresholdW && it.v1 >= thresholdW }
        val (energy, covered) = integral(draw)
        if (covered < MIN_DRAW_COVERAGE_SECONDS) return null
        return Math.round(energy / covered * 10.0) / 10.0
    }

    /** (epochSeconds, soc) – latest sample per 30-min bucket over the last 24 h. */
    fun socHistory(rows: List<HistorySample>, now: Double): List<Pair<Long, Int>> {
        val start = now - WINDOW_SECONDS
        val buckets = sortedMapOf<Long, Pair<Double, Int>>()
        rows.forEach { r ->
            val soc = r.soc ?: return@forEach
            if (r.ts < start || r.ts > now) return@forEach
            val key = floor(r.ts / SOC_BUCKET_SECONDS).toLong()
            val existing = buckets[key]
            if (existing == null || r.ts >= existing.first) buckets[key] = r.ts to soc
        }
        return buckets.values.toList().takeLast(SOC_MAX_POINTS).map { Math.round(it.first) to it.second }
    }

    private data class StateSpan(val t0: Double, val t1: Double, val sample: HistorySample)

    /** Consecutive samples ≤ MAX_GAP apart, clipped to [start, now]; the state is the earlier sample's. */
    private fun stateSpans(rows: List<HistorySample>, start: Double, now: Double): List<StateSpan> =
        rows.sortedBy { it.ts }.zipWithNext().mapNotNull { (a, b) ->
            val dt = b.ts - a.ts
            if (dt <= 0 || dt > MAX_GAP_SECONDS) return@mapNotNull null
            val t0 = maxOf(a.ts, start)
            val t1 = minOf(b.ts, now)
            if (t1 > t0) StateSpan(t0, t1, a) else null
        }

    private fun outage(sample: HistorySample, thresholdW: Double) = sample.offgridW?.takeIf(Double::isFinite)?.let { it >= thresholdW } == true

    fun localMidnight(now: Double): Double = ZonedDateTime.ofInstant(Instant.ofEpochMilli((now * 1000).toLong()), kyiv)
        .toLocalDate().atStartOfDay(kyiv).toEpochSecond().toDouble()

    fun gridPoints(rows: List<HistorySample>): List<GridPoint> = rows.map { GridPoint(it.ts, it.offgridW, it.ongridW, it.batWh) }

    /** Confirmed light on/off/unknown spans over [start, now] (the «Фактично» row; same rules as the server). */
    fun gridTimeline(rows: List<HistorySample>, start: Double, now: Double, thresholdW: Double = BACKUP_DRAW_THRESHOLD_W,
                     confirmGap: Double = CONFIRM_GAP_SECONDS, bypass: GridBypass = GridBypass()): List<GridSpan> =
        GridHysteresis.timeline(gridPoints(rows), start, now, thresholdW, confirmGap, MAX_GAP_SECONDS, bypass)

    /** Battery flow of a stored row: W from the AC ports (+ charging, − discharging) or the stored estimate. */
    internal data class RowFlow(val powerW: Double?, val estimated: Boolean, val direction: String?)

    private fun direction(power: Double?) = when {
        power != null && power > 0 -> "charging"
        power != null && power < 0 -> "discharging"
        else -> "idle"
    }

    /**
     * Port of server history._row_flow (keep in sync). [passthrough] (from [passthroughMarks]: light ON with the draw
     * attributed to the grid, or bat_wh flat under a draw worth ≥ 2 SOC steps) leaves the backup draw out; false = it
     * was battery output whatever the live poll stored. null (no marks) falls back to the stored direction: a draw the
     * live poll did NOT count as discharge (flowDir idle / charging) was pass-through. A row the old live flow stored as
     * «discharging» from this very port reading (flowW = −ongrid − offgrid) becomes idle; a stored trend estimate is
     * kept. Power null = both ports idle (the stored flowW is used for charging / discharging rows, estimated).
     */
    internal fun rowFlow(row: HistorySample, passthrough: Boolean? = null): RowFlow {
        var dir = row.flowDir
        var power = BatteryFlowCalculator.measuredPower(row.ongridW, row.offgridW)
        if (power != null && power < 0) {
            val through = passthrough ?: (dir == "idle" || dir == "charging")
            if (through) {
                val raw = power
                power = BatteryFlowCalculator.measuredPower(row.ongridW, row.offgridW, bypassActive = true)
                val stored = row.flowW?.takeIf(Double::isFinite)
                if (dir == "discharging" && stored != null && abs(stored - raw) <= 1.0) dir = direction(power)
            } else if (passthrough != null) {
                dir = "discharging" // the draw was battery output (e.g. a learned-bypass outage before it was confirmed)
            }
        }
        if (power == null && (dir == "charging" || dir == "discharging")) return RowFlow(row.flowW?.takeIf(Double::isFinite), true, dir)
        return RowFlow(power, false, dir)
    }

    /** Stored rows whose backup draw was grid pass-through ([GridHysteresis.passthroughMarks]); quantum from [ratedWh]
     *  or the rows' bat_wh / soc. */
    fun passthroughMarks(rows: List<HistorySample>, thresholdW: Double = BACKUP_DRAW_THRESHOLD_W,
                         bypass: GridBypass = GridBypass(), ratedWh: Double? = null,
                         states: List<Pair<Double, String>>? = null, confirmGap: Double = CONFIRM_GAP_SECONDS): Set<Double> =
        GridHysteresis.passthroughMarks(gridPoints(rows), GridHysteresis.socQuantum(ratedWh, rows.map { it.soc to it.batWh }),
            thresholdW, confirmGap, bypass, states)

    /** Since local midnight: charging / discharging / no-light seconds, energy in/out and the light timeline.
     *  A backup draw that was grid pass-through ([passthroughMarks]) is neither discharge time nor energy. */
    fun todayStats(rows: List<HistorySample>, now: Double, thresholdW: Double = BACKUP_DRAW_THRESHOLD_W,
                   confirmGap: Double = CONFIRM_GAP_SECONDS, bypass: GridBypass = GridBypass(), ratedWh: Double? = null): TodayStats {
        var charge = 0.0
        var discharge = 0.0
        var inWh = 0.0
        var outWh = 0.0
        var inEst = 0.0
        var outEst = 0.0
        val midnight = localMidnight(now)
        val states = GridHysteresis.lightStates(gridPoints(rows), thresholdW, confirmGap, bypass, now)
        val marks = passthroughMarks(rows, thresholdW, bypass, ratedWh, states)
        stateSpans(rows, midnight, now).forEach { s ->
            val span = s.t1 - s.t0
            val flow = rowFlow(s.sample, s.sample.ts in marks)
            when (flow.direction) {
                "charging" -> charge += span
                "discharging" -> discharge += span
            }
            val power = flow.powerW
            if (power != null && power != 0.0) {
                val wh = abs(power) * span / 3600.0
                if (power > 0) { inWh += wh; if (flow.estimated) inEst += wh } else { outWh += wh; if (flow.estimated) outEst += wh }
            }
        }
        val timeline = GridHysteresis.timeline(gridPoints(rows), midnight, now, thresholdW, confirmGap, MAX_GAP_SECONDS, bypass, states)
        val off = timeline.filter { it.state == "off" }.sumOf { it.end - it.start }
        return TodayStats(Math.round(charge), Math.round(discharge), Math.round(off), Math.round(inWh * 10.0) / 10.0,
            Math.round(outWh * 10.0) / 10.0, inEst > 1.0, outEst > 1.0, timeline)
    }

    /** Seconds since local midnight charging / discharging / without light (confirmed timeline). Gaps count as nothing. */
    fun todayDurations(rows: List<HistorySample>, now: Double, thresholdW: Double = BACKUP_DRAW_THRESHOLD_W): Triple<Long, Long, Long> =
        todayStats(rows, now, thresholdW).let { Triple(it.chargeSeconds, it.dischargeSeconds, it.outageSeconds) }

    /** Confirmed no-light periods in the last 24 h as (startEpochS, endEpochS); unknown gaps split periods. */
    fun outagePeriods(rows: List<HistorySample>, now: Double, thresholdW: Double = BACKUP_DRAW_THRESHOLD_W,
                      bypass: GridBypass = GridBypass()): List<Pair<Long, Long>> =
        gridTimeline(rows, now - WINDOW_SECONDS, now, thresholdW, bypass = bypass).filter { it.state == "off" && it.end - it.start >= 60 }
            .map { Math.round(it.start) to Math.round(it.end) }

    /** Energy-weighted mean backup draw (W) over the last 10 min of the outage that began at [since]; ≥ 2 samples. */
    fun smoothedBackupLoad(rows: List<HistorySample>, now: Double, since: Double?, window: Double = SMOOTH_WINDOW_SECONDS): Double? {
        since ?: return null
        val start = maxOf(since, now - window)
        val points = rows.filter { it.ts in start..now && it.offgridW?.isFinite() == true }
            .map { it.ts to it.offgridW!!.coerceAtLeast(0.0) }.sortedBy { it.first }
        if (points.size < 2) return null
        var energy = 0.0
        var covered = 0.0
        points.zipWithNext().forEach { (a, b) ->
            val dt = b.first - a.first
            if (dt > 0 && dt <= MAX_GAP_SECONDS) { energy += (a.second + b.second) / 2.0 * dt; covered += dt }
        }
        if (covered <= 0) return null
        return Math.round(energy / covered * 10.0) / 10.0
    }

    /** Last poll in 24 h that charged from the grid (UPS top-up / recharge): (watts, epochS). */
    fun lastGridCharge(rows: List<HistorySample>, now: Double, thresholdW: Double = BACKUP_DRAW_THRESHOLD_W): Pair<Long, Long>? =
        rows.filter { it.ts in (now - WINDOW_SECONDS)..now }.sortedByDescending { it.ts }.firstOrNull {
            val ongrid = it.ongridW?.takeIf(Double::isFinite)
            ongrid != null && ongrid < GridHysteresis.GRID_CHARGE_W && (it.offgridW == null || it.offgridW < thresholdW)
        }?.let { Math.round(-it.ongridW!!) to Math.round(it.ts) }

    /** Wh and seconds of real backup draw (both samples ≥ threshold) between two consecutive samples, for the 7-day stats. */
    fun drawIncrement(prev: HistorySample?, cur: HistorySample, thresholdW: Double = BACKUP_DRAW_THRESHOLD_W): Pair<Double, Double>? {
        prev ?: return null
        val a = prev.offgridW?.takeIf(Double::isFinite) ?: return null
        val b = cur.offgridW?.takeIf(Double::isFinite) ?: return null
        val dt = cur.ts - prev.ts
        if (dt <= 0 || dt > MAX_GAP_SECONDS || a < thresholdW || b < thresholdW) return null
        return (a + b) / 2.0 * dt / 3600.0 to dt
    }

    /**
     * Standby self-consumption (W) from the top-up cadence while held at 100 % with the grid present: one SOC step
     * (Δ bat_wh) is lost between the end of a top-up (back at 100 %) and the next drop to 99 %. Median over 24 h.
     */
    fun standbyConsumption(rows: List<HistorySample>, now: Double, thresholdW: Double = BACKUP_DRAW_THRESHOLD_W): Int? {
        val points = rows.filter { it.ts >= now - WINDOW_SECONDS && it.ts <= now }.sortedBy { it.ts }
        val estimates = mutableListOf<Double>()
        var backAt: Double? = null
        var backWh: Double? = null
        points.zipWithNext().forEach { (prev, row) ->
            val soc = row.soc
            val prevSoc = prev.soc
            when {
                soc == null || prevSoc == null || outage(row, thresholdW) -> backAt = null
                prevSoc >= 100 && soc == 99 -> {
                    val whNow = row.batWh
                    val start = backAt
                    val full = backWh
                    if (start != null && whNow != null && full != null && full > whNow) {
                        val span = row.ts - start
                        if (span > 0 && span <= STANDBY_MAX_INTERVAL_SECONDS) estimates += (full - whNow) / (span / 3600.0)
                    }
                    backAt = null
                }
                prevSoc == 99 && soc >= 100 -> { backAt = row.ts; backWh = row.batWh }
                soc < 99 -> backAt = null
            }
        }
        if (estimates.isEmpty()) return null
        val sorted = estimates.sorted()
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
        return median.roundToInt()
    }

    private fun isoAt(epochS: Long): String = ZonedDateTime.ofInstant(Instant.ofEpochSecond(epochS), kyiv).format(iso)

    fun insights(
        rows: List<HistorySample>,
        now: Double,
        currentOffgridW: Double?,
        temperatureC: Double?,
        thresholdW: Double = BACKUP_DRAW_THRESHOLD_W,
        chartEvents: List<Pair<Long, String>> = emptyList(),
        /** 7-day backup draw (mean W, covered s), see [LoadStatsAccumulator]. */
        loadStats: Pair<Double?, Double> = null to 0.0,
        /** Bypass setting + learned flag for the light timeline (see [GridHysteresis]). */
        bypass: GridBypass = GridBypass(),
        /** Rated capacity (Wh): one SOC step for the capacity-flat pass-through guard (null = from the rows). */
        ratedWh: Double? = null,
    ): JSONObject {
        val (energy, covered) = integral(intervals(rows, now - WINDOW_SECONDS))
        val average = if (covered >= MIN_AVG_COVERAGE_SECONDS) Math.round(energy / covered * 10.0) / 10.0 else null
        val midnight = ZonedDateTime.ofInstant(Instant.ofEpochMilli((now * 1000).toLong()), kyiv)
            .toLocalDate().atStartOfDay(kyiv).toEpochSecond().toDouble()
        val today = intervals(rows, midnight)
        val (todayWs, _) = integral(today)
        val history = JSONArray()
        socHistory(rows, now).forEach { (t, soc) ->
            history.put(JSONObject().put("t", ZonedDateTime.ofInstant(Instant.ofEpochSecond(t), kyiv).format(iso)).put("soc", soc))
        }
        return JSONObject()
            .put("backup_output_w", currentOffgridW?.takeIf(Double::isFinite) ?: JSONObject.NULL)
            .put("backup_avg_w_24h", average ?: JSONObject.NULL)
            .put("backup_avg_coverage_hours", Math.round(covered / 3600.0 * 100.0) / 100.0)
            .put("backup_energy_today_wh", if (today.isNotEmpty()) Math.round(todayWs / 3600.0 * 10.0) / 10.0 else JSONObject.NULL)
            .put("temperature_c", temperatureC?.takeIf(Double::isFinite) ?: JSONObject.NULL)
            .put("soc_history", history)
            .put("today", todayStats(rows, now, thresholdW, bypass = bypass, ratedWh = ratedWh).let { t ->
                val outages = outageDetails(rows, t.timeline, now)
                JSONObject().put("charge_seconds", t.chargeSeconds).put("discharge_seconds", t.dischargeSeconds)
                    .put("outages", JSONArray().apply { outages.forEach { put(outageJson(it)) } })
                    .put("outage_energy_wh", Math.round(outages.sumOf { it.energyWh ?: 0.0 } * 10.0) / 10.0)
                    .put("outage_seconds", t.outageSeconds).put("charge_wh", t.chargeWh).put("discharge_wh", t.dischargeWh)
                    .put("charge_estimated", t.chargeEstimated).put("discharge_estimated", t.dischargeEstimated)
                    .put("grid_timeline", JSONArray().apply {
                        t.timeline.forEach { s ->
                            put(JSONObject().put("start", isoAt(Math.round(s.start))).put("end", isoAt(Math.round(s.end))).put("state", s.state))
                        }
                    })
            })
            .put("outage_periods", JSONArray().apply {
                outagePeriods(rows, now, thresholdW, bypass).forEach { (a, b) -> put(JSONObject().put("start", isoAt(a)).put("end", isoAt(b))) }
            })
            .put("chart_events", JSONArray().apply {
                chartEvents.forEach { (millis, kind) -> put(JSONObject().put("t", isoAt(millis / 1000)).put("kind", kind)) }
            })
            .put("standby_w", standbyConsumption(rows, now, thresholdW) ?: JSONObject.NULL)
            .put("last_grid_charge", lastGridCharge(rows, now, thresholdW)?.let { (w, t) -> JSONObject().put("w", w).put("t", isoAt(t)) }
                ?: JSONObject.NULL)
            .put("backup_load_mean_w_7d", loadStats.first ?: JSONObject.NULL)
            .put("backup_load_coverage_seconds_7d", Math.round(loadStats.second))
    }

    fun prune(rows: List<HistorySample>, now: Double): List<HistorySample> = rows.filter { it.ts >= now - RETENTION_SECONDS }

    // ---- «Статистика» / today's outages (port of server history.py outage_details / charge_sessions / stats) ----
    const val CHARGE_JOIN_SECONDS = 600.0
    const val CHARGE_MIN_WH = 100.0
    const val CHARGE_MIN_SOC = 3
    const val OUTAGE_MIN_SECONDS = 60.0

    /** SOC of the first sample at/after [t] (or the last at/before it) within MAX_GAP (phone: 20 min, server: 5). */
    private fun socNear(rows: List<HistorySample>, t: Double, after: Boolean): Int? {
        var best: HistorySample? = null
        rows.forEach { r ->
            r.soc ?: return@forEach
            if (after && r.ts >= t && r.ts <= t + MAX_GAP_SECONDS && (best == null || r.ts < best!!.ts)) best = r
            if (!after && r.ts <= t && r.ts >= t - MAX_GAP_SECONDS && (best == null || r.ts > best!!.ts)) best = r
        }
        return best?.soc
    }

    /** Energy from the backup output over [a, b] (Wh, step integral of offgrid_w > 0). */
    private fun backupWh(rows: List<HistorySample>, a: Double, b: Double): Double =
        stateSpans(rows, a, b).sumOf { s -> (s.sample.offgridW?.takeIf { it.isFinite() && it > 0 } ?: 0.0) * (s.t1 - s.t0) } / 3600.0

    private fun ms(t: Double) = Math.round(t * 1000)

    /** Confirmed outages (≥ 60 s) of [timeline], oldest first, with energy, average W, SOC and ongoing. */
    fun outageDetails(rows: List<HistorySample>, timeline: List<GridSpan>, now: Double): List<OutageDetail> =
        timeline.filter { it.state == "off" && it.end - it.start >= OUTAGE_MIN_SECONDS }.map { s ->
            val wh = backupWh(rows, s.start, s.end)
            val seconds = s.end - s.start
            OutageDetail(ms(s.start), ms(s.end), Math.round(seconds), Math.round(wh * 10.0) / 10.0,
                if (seconds > 0 && wh > 0) Math.round(wh * 3600.0 / seconds).toInt() else null,
                socNear(rows, s.start, true), socNear(rows, s.end, false), now - s.end < MAX_GAP_SECONDS)
        }

    /** Charge sessions over [start, now], oldest first: runs ≤ 10 min apart merge, standby top-ups dropped. */
    fun chargeSessions(rows: List<HistorySample>, start: Double, now: Double, marks: Set<Double>? = null): List<ChargeSession> {
        data class Acc(val a: Double, var b: Double, var wh: Double, var est: Double, var active: Double)
        val sessions = mutableListOf<Acc>()
        stateSpans(rows, start, now).forEach { s ->
            if (s.sample.flowDir != "charging") return@forEach
            val flow = rowFlow(s.sample, marks?.let { s.sample.ts in it })
            var power = flow.powerW
            var estimated = flow.estimated
            if (power == null || power <= 0) { power = s.sample.flowW?.takeIf(Double::isFinite); estimated = true }
            val wh = (power ?: 0.0).coerceAtLeast(0.0) * (s.t1 - s.t0) / 3600.0
            val cur = sessions.lastOrNull()
            if (cur != null && s.t0 - cur.b <= CHARGE_JOIN_SECONDS) {
                cur.b = s.t1; cur.wh += wh; if (estimated) cur.est += wh; cur.active += s.t1 - s.t0
            } else sessions += Acc(s.t0, s.t1, wh, if (estimated) wh else 0.0, s.t1 - s.t0)
        }
        return sessions.mapNotNull { c ->
            val socA = socNear(rows, c.a, true)
            val socB = socNear(rows, c.b, false)
            val rise = if (socA != null && socB != null) socB - socA else 0
            if (c.wh < CHARGE_MIN_WH && rise < CHARGE_MIN_SOC) return@mapNotNull null
            ChargeSession(ms(c.a), ms(c.b), Math.round(c.b - c.a), Math.round(c.wh * 10.0) / 10.0,
                if (c.active > 0) Math.round(c.wh * 3600.0 / c.active).toInt() else null, socA, socB,
                c.est > 0.5 * c.wh, now - c.b < MAX_GAP_SECONDS)
        }
    }

    /** «Статистика» for today and the previous [days] − 1 Kyiv days (direct mode: 2, the 48 h history). */
    fun stats(rows: List<HistorySample>, now: Double, days: Int = 2, thresholdW: Double = BACKUP_DRAW_THRESHOLD_W,
              confirmGap: Double = CONFIRM_GAP_SECONDS, bypass: GridBypass = GridBypass(), ratedWh: Double? = null): StatsReport {
        val today = Instant.ofEpochMilli(ms(now)).atZone(kyiv).toLocalDate()
        val starts = (0 until days).map { today.minusDays(it.toLong()).atStartOfDay(kyiv).toEpochSecond().toDouble() }
        val first = starts.last()
        val states = GridHysteresis.lightStates(gridPoints(rows), thresholdW, confirmGap, bypass, now)
        val marks = passthroughMarks(rows, thresholdW, bypass, ratedWh, states)
        val timeline = GridHysteresis.timeline(gridPoints(rows), first, now, thresholdW, confirmGap, MAX_GAP_SECONDS, bypass, states)
        val offSpans = timeline.filter { it.state == "off" }
        val outages = outageDetails(rows, timeline, now)
        val charges = chargeSessions(rows, first, now, marks)
        val perDay = starts.mapIndexed { i, a ->
            val b = if (i == 0) now else starts[i - 1]
            val off = offSpans.sumOf { (minOf(it.end, b) - maxOf(it.start, a)).coerceAtLeast(0.0) }
            var backup = 0.0
            var charge = 0.0
            var discharge = 0.0
            stateSpans(rows, a, b).forEach { s ->
                val span = s.t1 - s.t0
                val w = s.sample.offgridW?.takeIf(Double::isFinite)
                if (w != null && w > 0 && offSpans.any { it.start <= s.t0 && s.t0 < it.end }) backup += w * span / 3600.0
                val power = rowFlow(s.sample, s.sample.ts in marks).powerW
                if (power != null && power > 0) charge += power * span / 3600.0
                if (power != null && power < 0) discharge += -power * span / 3600.0
            }
            val date = today.minusDays(i.toLong())
            StatsDay(date, i == 0, Math.round(off),
                outages.count { Instant.ofEpochMilli(it.startMillis).atZone(kyiv).toLocalDate() == date },
                Math.round(backup * 10.0) / 10.0, Math.round(charge * 10.0) / 10.0, Math.round(discharge * 10.0) / 10.0)
        }
        return StatsReport(perDay, outages.reversed(), charges.reversed())
    }

    /** One outage as the server's insights.today.outages item. */
    private fun outageJson(o: OutageDetail): JSONObject = JSONObject()
        .put("start", isoAt(o.startMillis / 1000)).put("end", isoAt(o.endMillis / 1000)).put("seconds", o.seconds)
        .put("energy_wh", o.energyWh ?: JSONObject.NULL).put("avg_w", o.avgW ?: JSONObject.NULL)
        .put("soc_start", o.socStart ?: JSONObject.NULL).put("soc_end", o.socEnd ?: JSONObject.NULL).put("ongoing", o.ongoing)
}

/**
 * 7-day backup-load statistics without keeping 7 days of samples on the phone: per local day, the Wh and seconds of
 * real draw (zero-load excluded). Encoded as one small JSON string in preferences.
 */
object LoadStatsAccumulator {
    private const val DAYS = 7

    fun add(raw: String?, day: String, wh: Double, seconds: Double, keepFrom: String): String {
        val json = runCatching { JSONObject(raw ?: "{}") }.getOrDefault(JSONObject())
        val cur = json.optJSONArray(day)
        val total = JSONArray().put((cur?.optDouble(0) ?: 0.0) + wh).put((cur?.optDouble(1) ?: 0.0) + seconds)
        json.put(day, total)
        json.keys().asSequence().toList().filter { it < keepFrom }.forEach(json::remove)
        return json.toString()
    }

    /** (mean W, covered s) over the days ≥ [fromDay] (yyyy-MM-dd). */
    fun stats(raw: String?, fromDay: String): Pair<Double?, Double> {
        val json = runCatching { JSONObject(raw ?: "{}") }.getOrDefault(JSONObject())
        var wh = 0.0
        var seconds = 0.0
        json.keys().forEach { k ->
            if (k >= fromDay) json.optJSONArray(k)?.let { wh += it.optDouble(0); seconds += it.optDouble(1) }
        }
        if (seconds <= 0) return null to 0.0
        return Math.round(wh / (seconds / 3600.0) * 10.0) / 10.0 to seconds
    }

    fun windowStart(today: java.time.LocalDate): String = today.minusDays((DAYS - 1).toLong()).toString()

}

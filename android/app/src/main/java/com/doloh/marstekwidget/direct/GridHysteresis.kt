package com.doloh.marstekwidget.direct

/**
 * Port of server/gridstate.py (keep in sync): the confirmed light state from the backup output, with hysteresis.
 *
 * A Venus E in UPS mode feeds its backup output only without the grid, but a load there (an inverter air conditioner)
 * pauses on its own — «0 W» does not prove the light is back. Light lost: immediately (backup ≥ threshold).
 * Light back: (a) ongrid < −50 W (the battery charges from the grid) or (b) < threshold for ≥ 5 min with no failed poll.
 * Overload trip: last backup ≥ 500 W (or ≥ 300 W and +150 W since the previous reading), then a poll without an
 * answer, then 0 W — reported once; after it only grid charging confirms the light.
 * [step] with `offgridW == null` = the battery did not answer ES.GetStatus.
 *
 * Bypass (UPS pass-through): some firmwares report the backup-port load even while the grid feeds it. (A) ongrid
 * < −50 W wins over a backup draw → light ON. (B) during a draw, expected energy E = ∫backup W dt vs the observed
 * drop D of bat_wh (~5 Wh steps): E ≥ 30 Wh and D < 0.25·E → grid-fed (`bypass_no_discharge`, back-dated). A or B
 * learns `bypassLoadSeen` (persisted per device by the caller). Learned — or forced by [GridBypass.mode] "yes" — a
 * new draw is only a *pending loss* (state kept) until the battery visibly discharges (D ≥ 10 Wh and D ≥ 0.4·E),
 * then OFF back-dated to the window start. The window restarts after each decision, after 120 Wh without one, when
 * bat_wh rises above its start (a top-up ended) or is missing, the grid port exports (ongrid > +50 W) or no answered draw came for 30 min; it survives failed
 * polls, 15-min background polls and (light ON) load pauses ≤ 10 min — E is integrated over the gaps. Mode "no" =
 * legacy rules.
 *
 * Capacity resolution (gridstate «Capacity resolution», keep in sync): the tracker learns the bat_wh resolution
 * ([GridTracker.whRes] ≈ GCD of the observed steps, [mergeResolution]). ≥ 20 Wh = whole SOC steps (rated/100 = 51.2 Wh,
 * ~15 min at 200 W): «no discharge» then needs E ≥ 2 steps (30 Wh is less than one step — a real outage looked like
 * bypass between two steps and flipped the light back ON; field report after 1.4.21), a loss needs a drop of 2 steps
 * (one = the 100→99 % top-up dip or self-consumption) and D ≥ 0.4·E, an inconclusive window restarts after 4 steps; a
 * quantized loss is back-dated to where the backup energy since then ≈ D ([lossStart]).
 */
data class GridTracker(
    val state: String? = null,
    val offSince: Double? = null,
    val onSince: Double? = null,
    val zeroSince: Double? = null,
    val lastTs: Double? = null,
    val lastBackup: Double? = null,
    val prevBackup: Double? = null,
    val failedSinceBackup: Boolean = false,
    val tripped: Boolean = false,
    val tripW: Double? = null,
    val tripAt: Double? = null,
    val confirmedBy: String? = null,
    val lostBy: String? = null,
    val bypassLoadSeen: Boolean = false,
    val bypassActive: Boolean = false,
    val drawSince: Double? = null,
    val drawStartWh: Double? = null,
    val drawWh: Double = 0.0,
    /** Last poll integrated into the window and its backup W (0 during a pause). */
    val drawLastTs: Double? = null,
    val drawLastW: Double? = null,
    /** Light ON: first poll of the current load pause inside the window. */
    val drawPauseSince: Double? = null,
    /** (ts, E) of the window, oldest first (≤ [GridHysteresis.WINDOW_POINTS]) — quantized back-dating. */
    val drawPts: List<Pair<Double, Double>> = emptyList(),
    /** Last answered bat_wh (any poll) and the learned bat_wh resolution (Wh). */
    val whPrev: Double? = null,
    val whRes: Double? = null,
) {
    internal fun noWindow() = copy(drawSince = null, drawStartWh = null, drawWh = 0.0, bypassActive = false,
        drawLastTs = null, drawLastW = null, drawPauseSince = null, drawPts = emptyList())
    internal fun clearWindowKeepActive() = copy(drawSince = null, drawStartWh = null, drawWh = 0.0,
        drawLastTs = null, drawLastW = null, drawPauseSince = null, drawPts = emptyList())
}

data class GridSignal(
    val lost: Boolean = false,
    val returnedAt: Double? = null,
    val tripW: Double? = null,
    val pending: Boolean = false,
    val lostAt: Double? = null,
    val pendingLoss: Boolean = false,
)

data class GridSpan(val start: Double, val end: Double, val state: String)

/** One poll for the tracker: epoch seconds, backup-output and grid-port powers (null = no ES answer), bat_wh. */
data class GridPoint(val ts: Double, val offgridW: Double?, val ongridW: Double?, val batWh: Double? = null)

/** Bypass handling: [mode] auto / yes / no (setting), [seen] = the persisted learned flag of this device. */
data class GridBypass(val mode: String = AUTO, val seen: Boolean = false) {
    val normalized: String get() = normalize(mode)

    companion object {
        const val AUTO = "auto"
        const val YES = "yes"
        const val NO = "no"
        fun normalize(value: String?): String = when (value?.trim()?.lowercase()) {
            YES, "1", "true", "on" -> YES
            NO, "0", "false", "off" -> NO
            else -> AUTO
        }
    }
}

object GridHysteresis {
    const val RETURN_CONFIRM_SECONDS = 300.0
    const val GRID_CHARGE_W = -50.0
    const val TRIP_MIN_W = 500.0
    const val TRIP_RISE_MIN_W = 300.0
    const val TRIP_RISE_STEP_W = 150.0
    const val DEFAULT_CONFIRM_GAP_SECONDS = 120.0
    const val BYPASS_WINDOW_WH = 30.0
    const val BYPASS_MAX_DROP_RATIO = 0.25
    const val DISCHARGE_MIN_WH = 10.0
    const val DISCHARGE_MIN_RATIO = 0.4
    const val BYPASS_WINDOW_MAX_WH = 120.0
    const val WINDOW_MAX_GAP_SECONDS = 1800.0
    const val DRAW_PAUSE_MAX_SECONDS = 600.0
    const val GRID_EXPORT_W = 50.0
    const val QUANTIZED_MIN_WH = 20.0
    const val QUANTIZED_FLAT_STEPS = 2.0
    const val QUANTIZED_LOSS_STEPS = 2.0
    const val QUANTIZED_MAX_STEPS = 4.0
    const val RES_TOLERANCE_WH = 2.0
    const val WINDOW_POINTS = 64
    const val FALLING_WINDOW_SECONDS = 1800.0

    /**
     * bat_wh resolution after one more observed |Δ| (Wh): ≈ GCD with [tol] slack (102.4 + 153.6 → 51.2, 51 / 52 → 51,
     * ~5 Wh steps stay ~5); |Δ| ≤ 0.5 is ignored (gridstate.merge_resolution).
     */
    fun mergeResolution(res: Double?, delta: Double, tol: Double = RES_TOLERANCE_WH): Double? {
        if (!delta.isFinite() || delta <= 0.5) return res
        if (res == null) return delta
        var a = maxOf(res, delta)
        var b = minOf(res, delta)
        while (b > tol) {
            val r = a % b
            if (r <= tol || b - r <= tol) return b
            a = b
            b = r
        }
        return b
    }

    /** The SOC step (Wh) when bat_wh moves in whole SOC steps (learned resolution ≥ 20 Wh), else null. */
    fun quantumOf(t: GridTracker): Double? = t.whRes?.takeIf { it >= QUANTIZED_MIN_WH }

    /** Longest pause between two polls that still counts as consecutive: ≥ 120 s and 2.5 × the poll interval. */
    fun confirmGapSeconds(pollSeconds: Double): Double = maxOf(DEFAULT_CONFIRM_GAP_SECONDS, 2.5 * pollSeconds)

    fun step(
        previous: GridTracker?,
        ts: Double,
        offgridW: Double?,
        ongridW: Double?,
        thresholdW: Double = GridStateDetector.DEFAULT_THRESHOLD_W,
        confirmGap: Double = DEFAULT_CONFIRM_GAP_SECONDS,
        batWh: Double? = null,
        bypass: String = GridBypass.AUTO,
    ): Pair<GridTracker, GridSignal> {
        var t = previous ?: GridTracker()
        val offgrid = offgridW?.takeIf(Double::isFinite)
        val ongrid = ongridW?.takeIf(Double::isFinite)
        val wh = batWh?.takeIf(Double::isFinite)
        val mode = GridBypass.normalize(bypass)
        val whPrev = wh ?: t.whPrev
        if (wh != null && t.whPrev != null && kotlin.math.abs(wh - t.whPrev!!) > 0.5) {
            val res = mergeResolution(t.whRes, kotlin.math.abs(wh - t.whPrev!!))
            if (res != t.whRes) t = t.copy(whRes = res)
        }
        if (offgrid == null) { // failed poll: breaks a zero-load run; the energy window survives (gap-tolerant)
            return t.copy(zeroSince = null, failedSinceBackup = true, lastTs = ts, whPrev = whPrev) to GridSignal(pending = t.state == "off")
        }
        if (t.lastTs != null && ts - t.lastTs!! > confirmGap) t = t.copy(zeroSince = null)
        if (t.drawLastTs != null && ts - t.drawLastTs!! > WINDOW_MAX_GAP_SECONDS) t = t.noWindow()
        var signal: GridSignal
        val gridImport = ongrid != null && ongrid < GRID_CHARGE_W
        if (offgrid >= thresholdW && mode != GridBypass.NO) {
            val (nt, ns) = draw(t, ts, offgrid, ongrid, wh, gridImport, mode)
            t = nt
            signal = ns
        } else if (offgrid >= thresholdW) {
            val lost = t.state != "off"
            t = t.copy(state = "off", offSince = if (t.state == "off" && t.offSince != null) t.offSince else ts, onSince = null,
                zeroSince = null, tripped = false, tripW = null, tripAt = null, confirmedBy = null,
                lostBy = if (lost) "backup_draw" else t.lostBy)
            signal = GridSignal(lost = lost, lostAt = if (lost) ts else null)
        } else if (gridImport) {
            t = t.noWindow()
            val wasOff = t.state == "off"
            t = t.copy(state = "on", offSince = null, onSince = if (t.state != "on") ts else (t.onSince ?: ts), zeroSince = null,
                tripped = false, confirmedBy = if (wasOff) "grid_charging" else t.confirmedBy)
            signal = GridSignal(returnedAt = if (wasOff) ts else null)
        } else if (t.state == "on") {
            t = if (t.drawSince != null && t.drawLastTs != null) {
                val pause = t.drawPauseSince ?: ts
                if (ts - pause > DRAW_PAUSE_MAX_SECONDS || wh == null) t.noWindow().copy(zeroSince = null)
                else if (t.drawStartWh != null && wh > t.drawStartWh!! + 0.5) startWindow(t, ts, 0.0, wh).copy(zeroSince = null, drawPauseSince = pause)
                else integrate(t, ts, 0.0).copy(zeroSince = null, drawPauseSince = pause) // a load pause inside the window (a fridge cycles)
            } else t.noWindow().copy(zeroSince = null)
            signal = GridSignal()
        } else {
            t = t.noWindow()
            var tripNow: Double? = null
            val last = t.lastBackup
            val prev = t.prevBackup
            if (t.state == "off" && t.failedSinceBackup && !t.tripped && last != null &&
                (last >= TRIP_MIN_W || (last >= TRIP_RISE_MIN_W && prev != null && last - prev >= TRIP_RISE_STEP_W))
            ) {
                tripNow = last
                t = t.copy(tripped = true, tripW = last, tripAt = ts)
            }
            val zeroSince = t.zeroSince ?: ts
            if (!t.tripped && ts - zeroSince >= RETURN_CONFIRM_SECONDS) {
                val wasOff = t.state == "off"
                val back = if (wasOff) zeroSince else ts
                t = t.copy(state = "on", offSince = null, onSince = back, zeroSince = null, confirmedBy = if (wasOff) "idle_5min" else null)
                signal = GridSignal(returnedAt = if (wasOff) back else null, tripW = tripNow)
            } else {
                t = t.copy(zeroSince = zeroSince)
                signal = GridSignal(tripW = tripNow, pending = t.state == "off")
            }
        }
        t = t.copy(lastTs = ts, prevBackup = t.lastBackup, lastBackup = offgrid, failedSinceBackup = false, whPrev = whPrev)
        return t to signal
    }

    /** (E for «no discharge», minimum drop for a loss, E after which an inconclusive window restarts) — gridstate._limits. */
    private fun limits(t: GridTracker): Triple<Double, Double, Double> {
        val q = quantumOf(t) ?: return Triple(BYPASS_WINDOW_WH, DISCHARGE_MIN_WH, BYPASS_WINDOW_MAX_WH)
        return Triple(maxOf(BYPASS_WINDOW_WH, QUANTIZED_FLAT_STEPS * q), maxOf(DISCHARGE_MIN_WH, (QUANTIZED_LOSS_STEPS - 0.2) * q),
            maxOf(BYPASS_WINDOW_MAX_WH, QUANTIZED_MAX_STEPS * q))
    }

    private fun startWindow(t: GridTracker, ts: Double, w: Double, wh: Double) = t.copy(drawSince = ts, drawStartWh = wh, drawWh = 0.0,
        drawLastTs = ts, drawLastW = w, drawPauseSince = null, drawPts = listOf(ts to 0.0))

    /** Adds the energy since the last window poll (trapezoid over any gap ≤ [WINDOW_MAX_GAP_SECONDS]). */
    private fun integrate(t: GridTracker, ts: Double, w: Double): GridTracker {
        val energy = t.drawWh + ((t.drawLastW ?: 0.0) + w) / 2.0 * maxOf(0.0, ts - t.drawLastTs!!) / 3600.0
        return t.copy(drawWh = energy, drawLastTs = ts, drawLastW = w, drawPts = (t.drawPts + (ts to energy)).takeLast(WINDOW_POINTS))
    }

    /** Back-dating of a learned-bypass loss: the window start (fine), or — quantized — the earliest window poll after
     *  which the backup output delivered ≤ D Wh, never before the window start (gridstate._loss_start). */
    private fun lossStart(t: GridTracker, drop: Double, since: Double): Double {
        val q = quantumOf(t) ?: return since
        val budget = drop
        for ((ts, energy) in t.drawPts) if (t.drawWh - energy <= budget) return maxOf(since, ts)
        return since
    }

    /** The backup output draws and bypass handling is on (auto / yes): rules A and B, learned mode (gridstate._draw). */
    private fun draw(start: GridTracker, ts: Double, offgrid: Double, ongrid: Double?, wh: Double?, gridImport: Boolean, mode: String): Pair<GridTracker, GridSignal> {
        var t = start
        val export = ongrid != null && ongrid > GRID_EXPORT_W
        t = when {
            wh == null || export -> t.clearWindowKeepActive()
            t.drawSince == null || t.drawStartWh == null || t.drawLastTs == null -> startWindow(t, ts, offgrid, wh)
            wh > t.drawStartWh!! + 0.5 -> startWindow(t, ts, offgrid, wh) // bat_wh rose (a top-up ended): judge from the new level
            else -> integrate(t, ts, offgrid).copy(drawPauseSince = null)
        }
        val window = t.drawSince != null && t.drawStartWh != null
        val expected = if (window) t.drawWh else 0.0
        val drop = if (window) t.drawStartWh!! - wh!! else 0.0
        val (flatWh, lossWh, maxWh) = limits(t)
        fun GridTracker.restart() = if (wh != null && !export) startWindow(this, ts, offgrid, wh) else this
        val learned = t.bypassLoadSeen || mode == GridBypass.YES
        val since = if (window) t.drawSince!! else ts
        if (gridImport || (window && expected >= flatWh && drop < BYPASS_MAX_DROP_RATIO * expected)) {
            val basis = if (gridImport) "grid_charging" else "bypass_no_discharge"
            val wasOff = t.state == "off"
            val back = if (gridImport) ts else since
            t = t.copy(state = "on", offSince = null, onSince = if (t.state == "on" && t.onSince != null) t.onSince else back,
                zeroSince = null, tripped = false, tripW = null, tripAt = null,
                confirmedBy = if (t.state != "on") basis else t.confirmedBy,
                bypassLoadSeen = mode == GridBypass.AUTO || t.bypassLoadSeen, bypassActive = true).restart()
            return t to GridSignal(returnedAt = if (wasOff) back else null)
        }
        if (window && drop >= lossWh && drop >= DISCHARGE_MIN_RATIO * expected) {
            val lost = t.state != "off"
            val at = if (learned) lossStart(t, drop, since) else ts
            t = t.copy(state = "off", offSince = if (!lost && t.offSince != null) t.offSince else at, onSince = null,
                zeroSince = null, tripped = false, tripW = null, tripAt = null, confirmedBy = null,
                lostBy = if (lost) (if (learned) "battery_discharge" else "backup_draw") else t.lostBy,
                bypassActive = false).restart()
            return t to GridSignal(lost = lost, lostAt = if (lost) at else null)
        }
        if (window && expected >= maxWh) t = t.restart()
        if (learned && t.state != "off" && !t.bypassActive) return t.copy(zeroSince = null) to GridSignal(pendingLoss = true)
        if (learned && t.bypassActive) return t.copy(zeroSince = null) to GridSignal()
        val lost = t.state != "off"
        t = t.copy(state = "off", offSince = if (!lost && t.offSince != null) t.offSince else ts, onSince = null,
            zeroSince = null, tripped = false, tripW = null, tripAt = null, confirmedBy = null,
            lostBy = if (lost) "backup_draw" else t.lostBy, bypassActive = false)
        return t to GridSignal(lost = lost, lostAt = if (lost) ts else null)
    }

    private fun seed(bypass: GridBypass): GridTracker? =
        if (bypass.seen && bypass.normalized != GridBypass.NO) GridTracker(bypassLoadSeen = true) else null

    /** Replays [points] (any order) and returns the final tracker plus the signal of the last point. */
    fun replay(
        points: List<GridPoint>,
        thresholdW: Double = GridStateDetector.DEFAULT_THRESHOLD_W,
        confirmGap: Double = DEFAULT_CONFIRM_GAP_SECONDS,
        bypass: GridBypass = GridBypass(),
    ): Pair<GridTracker, GridSignal> {
        var tracker: GridTracker? = seed(bypass)
        var signal = GridSignal()
        points.sortedBy { it.ts }.forEach { p ->
            val (t, s) = step(tracker, p.ts, p.offgridW, p.ongridW, thresholdW, confirmGap, p.batWh, bypass.normalized)
            tracker = t
            signal = s
        }
        return (tracker ?: GridTracker()) to signal
    }

    /**
     * (ts, state) per poll (sorted, ts ≤ [now]) after back-dating — the states [timeline] draws (gridstate.light_states):
     * a return confirmed by 5 min without load (or «no discharge» in bypass) is back-dated to the start of that run, a
     * battery-confirmed loss (learned bypass) to the start of its window.
     */
    fun lightStates(
        points: List<GridPoint>,
        thresholdW: Double = GridStateDetector.DEFAULT_THRESHOLD_W,
        confirmGap: Double = DEFAULT_CONFIRM_GAP_SECONDS,
        bypass: GridBypass = GridBypass(),
        now: Double = Double.POSITIVE_INFINITY,
    ): List<Pair<Double, String>> {
        val sorted = points.filter { it.ts <= now }.sortedBy { it.ts }
        val states = mutableListOf<Pair<Double, String>>()
        var tracker: GridTracker? = seed(bypass)
        sorted.forEach { p ->
            val (t, signal) = step(tracker, p.ts, p.offgridW, p.ongridW, thresholdW, confirmGap, p.batWh, bypass.normalized)
            tracker = t
            val backTo = signal.returnedAt ?: signal.lostAt?.takeIf { signal.lost }
            val backState = if (signal.returnedAt != null) "on" else "off"
            backTo?.let { back ->
                for (i in states.indices.reversed()) {
                    if (states[i].first < back) break
                    states[i] = states[i].first to backState
                }
            }
            states += p.ts to (t.state ?: "unknown")
        }
        return states
    }

    /**
     * Merged on/off/unknown spans over [start, now] — same rules as gridstate.timeline: a span takes the state after
     * its earlier poll, back-dated as in [lightStates] (pass [states] to reuse them); gaps longer than [maxGap], time
     * before the first poll and an unconfirmed state are unknown; a stale last poll is not extended.
     */
    fun timeline(
        points: List<GridPoint>,
        start: Double,
        now: Double,
        thresholdW: Double = GridStateDetector.DEFAULT_THRESHOLD_W,
        confirmGap: Double = DEFAULT_CONFIRM_GAP_SECONDS,
        maxGap: Double = 300.0,
        bypass: GridBypass = GridBypass(),
        states: List<Pair<Double, String>>? = null,
    ): List<GridSpan> {
        val all = states?.filter { it.first <= now } ?: lightStates(points, thresholdW, confirmGap, bypass, now)
        val merged = mutableListOf<DoubleArray>()
        val mergedStates = mutableListOf<String>()
        fun push(a: Double, b: Double, state: String) {
            if (b <= a) return
            if (merged.isNotEmpty() && mergedStates.last() == state && kotlin.math.abs(merged.last()[1] - a) < 1e-6) merged.last()[1] = b
            else { merged += doubleArrayOf(a, b); mergedStates += state }
        }
        var cursor = start
        all.forEachIndexed { i, (t0, state) ->
            val t1 = if (i + 1 < all.size) all[i + 1].first else now
            if (t1 - t0 > maxGap) return@forEachIndexed
            val a = maxOf(t0, start)
            val b = minOf(t1, now)
            if (b <= a) return@forEachIndexed
            if (a > cursor) push(cursor, a, "unknown")
            push(a, b, state)
            cursor = b
        }
        if (now > cursor) push(cursor, now, "unknown")
        return merged.indices.map { GridSpan(merged[it][0], merged[it][1], mergedStates[it]) }
    }

    // ---- Backup draw that is grid pass-through, not battery output (battery flow + day statistics) ----

    /**
     * The backup output draws while the light tracker says ON → the draw is UPS pass-through from the grid
     * (gridstate.light_passthrough, keep in sync). Same decision as the light shown: with bypass handling on (auto /
     * yes) a draw keeps the light ON only when the tracker attributes it to the grid — confirmed (bypassActive) or,
     * once learned / forced, as a pending loss until the battery visibly discharges (then OFF = battery output).
     * Mode "no": a draw always means OFF. 1.4.19 field report (Venus E 3.0, SOC 100 %, backup 1.59 kW, ongrid 0):
     * «Світло є» + «Розряджається 1,6 кВт», because bypassActive is cleared by every poll gap > confirmGap (15-min
     * background polls) and is false for the first ≥ 30 Wh of each window. [discharging]: the bat_capacity trend says the
     * battery is falling — then it pays for the draw, never pass-through (field report: «Світло є» + «З мережі 204 Вт»
     * during a real outage).
     */
    fun lightPassthrough(state: String?, offgridW: Double?, thresholdW: Double = GridStateDetector.DEFAULT_THRESHOLD_W,
                         bypass: String = GridBypass.AUTO, discharging: Boolean = false): Boolean =
        state == "on" && offgridW != null && offgridW.isFinite() && offgridW >= thresholdW && !discharging &&
            GridBypass.normalize(bypass) != GridBypass.NO

    /** Learned bat_wh resolution of [points] (sorted by ts) — [mergeResolution] over consecutive steps. */
    fun capacityResolution(points: List<GridPoint>): Double? {
        var res: Double? = null
        var prev: Double? = null
        points.forEach { p ->
            val wh = p.batWh?.takeIf(Double::isFinite) ?: return@forEach
            if (prev != null && kotlin.math.abs(wh - prev!!) > 0.5) res = mergeResolution(res, kotlin.math.abs(wh - prev!!))
            prev = wh
        }
        return res
    }

    /**
     * Per point ([points] sorted by ts): true = bat_wh fell by ≥ 2 SOC steps within the previous 30 min (whole-step units
     * only) — the battery pays for the backup draw, so it is not pass-through (gridstate.capacity_falling_marks).
     */
    fun capacityFallingMarks(points: List<GridPoint>): BooleanArray {
        val out = BooleanArray(points.size)
        val res = capacityResolution(points)
        if (res == null || res < QUANTIZED_MIN_WH) return out
        val need = (QUANTIZED_LOSS_STEPS - 0.2) * res
        val window = ArrayDeque<Pair<Double, Double>>()
        points.forEachIndexed { i, p ->
            val wh = p.batWh?.takeIf(Double::isFinite) ?: return@forEachIndexed
            while (window.isNotEmpty() && p.ts - window.first().first > FALLING_WINDOW_SECONDS) window.removeFirst()
            while (window.isNotEmpty() && window.last().second <= wh) window.removeLast()
            window.addLast(p.ts to wh)
            out[i] = window.first().second - wh >= need
        }
        return out
    }

    const val CAPACITY_FLAT_QUANTA = 2.0
    const val CAPACITY_FLAT_MIN_W = 50.0
    const val CAPACITY_FLAT_MAX_GAP_SECONDS = 1200.0
    const val CAPACITY_FLAT_EXPORT_W = 10.0

    /** Wh of one SOC step: rated/100, else the median bat_wh / soc of rows with soc ≥ 20 %, else null (gridstate.soc_quantum). */
    fun socQuantum(ratedWh: Double?, rows: List<Pair<Int?, Double?>> = emptyList()): Double? {
        if (ratedWh != null && ratedWh.isFinite() && ratedWh > 0) return ratedWh / 100.0
        val ratios = rows.mapNotNull { (soc, wh) -> if (soc != null && soc >= 20 && wh != null && wh.isFinite() && wh > 0) wh / soc else null }.sorted()
        if (ratios.isEmpty()) return null
        val mid = ratios.size / 2
        return if (ratios.size % 2 == 1) ratios[mid] else (ratios[mid - 1] + ratios[mid]) / 2.0
    }

    /**
     * Per point ([points] sorted by ts): true = the backup draw is pass-through because the battery did not pay for it
     * (gridstate.capacity_flat_marks, keep in sync). Over the shortest run of consecutive polls ending at the point where
     * every poll draws ≥ 50 W (bat_wh known, ongrid ≤ 10 W, gaps ≤ 20 min) and E = ∫backup W dt reaches 2 SOC steps,
     * a real discharge would have lowered bat_wh by ≥ one step; bat_wh flat or rising (end ≥ start − ½ step) → grid.
     * Too short a run → false.
     */
    fun capacityFlatMarks(points: List<GridPoint>, quantum: Double?): BooleanArray {
        val out = BooleanArray(points.size)
        if (quantum == null || !quantum.isFinite() || quantum <= 0) return out
        val need = CAPACITY_FLAT_QUANTA * quantum
        val cum = DoubleArray(points.size)
        var run = -1
        var start = -1
        var prevTs = 0.0
        var prevOff = 0.0
        points.forEachIndexed { i, p ->
            val off = p.offgridW?.takeIf(Double::isFinite)
            val on = p.ongridW?.takeIf(Double::isFinite)
            val wh = p.batWh?.takeIf(Double::isFinite)
            if (off == null || off < CAPACITY_FLAT_MIN_W || wh == null || (on != null && on > CAPACITY_FLAT_EXPORT_W)) {
                run = -1; start = -1
                return@forEachIndexed
            }
            val dt = p.ts - prevTs
            if (run < 0 || dt <= 0 || dt > CAPACITY_FLAT_MAX_GAP_SECONDS) {
                run = i; start = -1; cum[i] = 0.0
            } else {
                cum[i] = cum[i - 1] + (prevOff + off) / 2.0 * dt / 3600.0
            }
            prevTs = p.ts; prevOff = off
            if (start < 0 && cum[i] - cum[run] >= need) start = run
            if (start >= 0) {
                while (start + 1 < i && cum[i] - cum[start + 1] >= need) start++
                out[i] = wh >= points[start].batWh!! - 0.5 * quantum
            }
        }
        return out
    }

    /** [capacityFlatMarks] for the newest point (live poll; [points] = recent polls incl. the current one). */
    fun capacityFlatNow(points: List<GridPoint>, quantum: Double?): Boolean {
        val sorted = points.sortedBy { it.ts }
        return sorted.isNotEmpty() && capacityFlatMarks(sorted, quantum).last()
    }

    /**
     * Timestamps of stored polls whose backup draw was grid pass-through (gridstate.passthrough_marks): [lightPassthrough]
     * on the back-dated light state (a loss later confirmed by battery discharge is not pass-through; nor a row whose
     * capacity was falling, [capacityFallingMarks]) or
     * [capacityFlatMarks] with [quantum] (one SOC step, Wh).
     */
    fun passthroughMarks(
        points: List<GridPoint>,
        quantum: Double?,
        thresholdW: Double = GridStateDetector.DEFAULT_THRESHOLD_W,
        confirmGap: Double = DEFAULT_CONFIRM_GAP_SECONDS,
        bypass: GridBypass = GridBypass(),
        states: List<Pair<Double, String>>? = null,
    ): Set<Double> {
        val sorted = points.sortedBy { it.ts }
        val stateAt = (states ?: lightStates(sorted, thresholdW, confirmGap, bypass)).toMap()
        val flat = capacityFlatMarks(sorted, quantum)
        val falling = capacityFallingMarks(sorted)
        return sorted.indices.filter { i ->
            flat[i] || lightPassthrough(stateAt[sorted[i].ts], sorted[i].offgridW, thresholdW, bypass.normalized, falling[i])
        }.map { sorted[it].ts }.toSet()
    }
}

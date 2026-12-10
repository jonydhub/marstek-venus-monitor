package com.doloh.marstekwidget.data

import android.content.Context
import com.doloh.marstekwidget.direct.BatteryFlowCalculator
import com.doloh.marstekwidget.direct.CapacitySample
import com.doloh.marstekwidget.direct.DeviceInfo
import com.doloh.marstekwidget.direct.DirectStatusComposer
import com.doloh.marstekwidget.direct.GridBypass
import com.doloh.marstekwidget.direct.GridDrawCalculator
import com.doloh.marstekwidget.direct.GridHysteresis
import com.doloh.marstekwidget.direct.GridPoint
import com.doloh.marstekwidget.direct.LoadStatsAccumulator
import com.doloh.marstekwidget.direct.HistoryMath
import com.doloh.marstekwidget.direct.HistorySample
import com.doloh.marstekwidget.direct.MarstekRpc
import com.doloh.marstekwidget.direct.MarstekUdpClient
import com.doloh.marstekwidget.direct.MissTolerance
import com.doloh.marstekwidget.direct.PollConfig
import com.doloh.marstekwidget.direct.UdpTransport
import com.doloh.marstekwidget.direct.RpcResult
import com.doloh.marstekwidget.outage.KYIV
import com.doloh.marstekwidget.outage.OutageStatusBuilder
import com.doloh.marstekwidget.settings.AppSettings
import com.doloh.marstekwidget.settings.SettingsStore
import com.doloh.marstekwidget.domain.BatteryDirection
import com.doloh.marstekwidget.domain.GridState
import com.doloh.marstekwidget.domain.JournalDetector
import com.doloh.marstekwidget.domain.JournalObservation
import com.doloh.marstekwidget.domain.LightSpan
import com.doloh.marstekwidget.domain.LightWeek
import com.doloh.marstekwidget.domain.WeekDay
import com.doloh.marstekwidget.domain.PowerFields
import com.doloh.marstekwidget.notify.AlertNotifier
import com.doloh.marstekwidget.widget.WidgetPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZonedDateTime

sealed interface DirectPoll {
    data class Ok(val root: JSONObject) : DirectPoll
    data class Failed(val message: String) : DirectPoll
}

/** 48 h of samples in a small CSV file (one line per ≥30 s). */
class HistoryStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, "history.csv")

    @Synchronized
    fun rows(now: Double): List<HistorySample> {
        if (!file.exists()) return emptyList()
        val all = file.readLines().mapNotNull(HistorySample::decode)
        val kept = HistoryMath.prune(all, now)
        if (all.size - kept.size > 200) file.writeText(kept.joinToString("\n", postfix = "\n") { it.encode() })
        return kept
    }

    @Synchronized
    fun append(sample: HistorySample) {
        file.appendText(sample.encode() + "\n")
    }
}

/**
 * Direct (LAN) mode: polls the battery's Open API with read-only Get methods and composes the same
 * status JSON the server produces. State (capacity samples, last slow-method answers) survives restarts.
 */
object DirectEngine {
    /** Every poll is stored (the light hysteresis replays them); only near-duplicates from a widget + app poll are skipped. */
    private const val HISTORY_EVERY_S = 10.0
    /** Polls looked at by the capacity-flat guard (2 SOC steps at ≥ 50 W take ≤ 2 h). */
    private const val CAPACITY_FLAT_KEEP_SECONDS = 7200.0
    private val lastAnswers = mutableMapOf<String, RpcResult.Ok>()
    private var lastFullAt = 0L
    private var lastHistoryTs = 0.0
    /** Last UDP send/answer of any poll: the next poll (new socket) still keeps the min gap after it. */
    private var lastExchangeAt = 0L

    private val CHART_KINDS = setOf("light_lost", "light_returned", "charging_started", "charged_full", "anomaly_overload_trip")

    /** Journal: feed one poll into the detector, persist new events, notify anomalies. Never breaks telemetry. */
    private fun journal(context: Context, obs: JournalObservation, nowMs: Long, poll: PollConfig) {
        runCatching {
            val store = JournalStore(context)
            val threshold = WidgetPreferences(context).anomalyThresholdWatts()
            val lostAfter = MissTolerance.journalLostAfter(poll.clamp().missesBeforeOffline, JournalDetector.CONNECTION_LOST_AFTER)
            val (events, memory) = JournalDetector.step(store.memory(), obs, nowMs, threshold, lostAfter)
            store.saveMemory(memory)
            store.append(events, nowMs)
            AlertNotifier.notifyJournal(context, events)
        }
    }

    private const val KEY_MISSES = "poll_misses"
    private const val KEY_FIRST_MISS_AT = "poll_first_miss_at"
    private const val KEY_LAST_GOOD = "last_good_root"
    private const val KEY_LAST_GOOD_AT = "last_good_at"
    private const val KEY_LAST_GOOD_DEVICE = "last_good_device"

    private fun deviceKey(settings: AppSettings) = "${settings.deviceHost}:${settings.devicePort}"

    /**
     * A poll without an answer. Within «Пропусків до «нема зв'язку»» the last good status (persisted, so a widget
     * run after process death has it too) is returned unchanged — its collected_at shows the real age — plus a
     * `stale` block; after that, or when it is too old, the poll fails.
     */
    private fun failed(context: Context, settings: AppSettings, message: String, nowMs: Long): DirectPoll {
        // A poll without an answer is kept as a bare marker: it breaks the light-return run (GridHysteresis).
        runCatching { HistoryStore(context).append(HistorySample(nowMs / 1000.0, null, null, null, null, null, null, null)) }
        val poll = settings.poll.clamp()
        journal(context, JournalObservation(ok = false), nowMs, poll)
        val prefs = prefs(context)
        val misses = prefs.getInt(KEY_MISSES, 0) + 1
        val firstMissAt = if (misses == 1) nowMs else prefs.getLong(KEY_FIRST_MISS_AT, nowMs)
        prefs.edit().putInt(KEY_MISSES, misses).putLong(KEY_FIRST_MISS_AT, firstMissAt).commit()
        val lastGoodAt = prefs.getLong(KEY_LAST_GOOD_AT, 0L).takeIf { prefs.getString(KEY_LAST_GOOD_DEVICE, null) == deviceKey(settings) }
        if (MissTolerance.useLastGood(misses, poll.missesBeforeOffline, lastGoodAt, nowMs, poll.backgroundMin)) {
            val root = runCatching { JSONObject(prefs.getString(KEY_LAST_GOOD, null)!!) }.getOrNull()
            if (root != null) {
                root.put("stale", JSONObject().put("misses", misses).put("since", Instant.ofEpochMilli(firstMissAt).toString()).put("error", message))
                return DirectPoll.Ok(root)
            }
        }
        return DirectPoll.Failed(message)
    }

    private fun rememberGood(context: Context, settings: AppSettings, root: JSONObject, nowMs: Long) {
        prefs(context).edit()
            .putInt(KEY_MISSES, 0)
            .remove(KEY_FIRST_MISS_AT)
            .putString(KEY_LAST_GOOD, root.toString())
            .putLong(KEY_LAST_GOOD_AT, nowMs)
            .putString(KEY_LAST_GOOD_DEVICE, deviceKey(settings))
            .commit()
    }

    @Synchronized
    fun poll(context: Context, settings: AppSettings, cachedOutage: CachedOutage?): DirectPoll {
        val host = settings.deviceHost ?: return DirectPoll.Failed("Не вказано IP батареї")
        val nowMs = System.currentTimeMillis()
        val full = nowMs - lastFullAt > settings.poll.clamp().fullEveryMs || lastAnswers.isEmpty()
        val methods = if (full) DirectStatusComposer.POLL_METHODS else DirectStatusComposer.FAST_METHODS
        val results = linkedMapOf<String, com.doloh.marstekwidget.direct.RpcResult>()
        try {
            DatagramUdpTransport(host, settings.devicePort).use { transport ->
                val client = newClient(transport, host, settings.poll)
                try {
                    for (method in methods) {
                        results[method] = client.query(method) // client paces ≥ min gap (VenusE drops bursts)
                        // No battery answer = failed poll anyway: don't load a station that is not answering.
                        if (method == "Bat.GetStatus" && results[method] !is RpcResult.Ok) break
                    }
                } finally {
                    lastExchangeAt = client.lastActivity
                }
            }
        } catch (e: Exception) {
            return failed(context, settings, "Мережа недоступна: ${e.javaClass.simpleName}", nowMs)
        }
        if (results["Bat.GetStatus"] !is RpcResult.Ok) {
            return failed(context, settings, "Батарея не відповідає ($host:${settings.devicePort})", nowMs)
        }
        if (full) lastFullAt = nowMs
        results.forEach { (m, r) -> if (r is RpcResult.Ok) lastAnswers[m] = r }
        DirectStatusComposer.POLL_METHODS.forEach { m -> if (results[m] !is RpcResult.Ok) lastAnswers[m]?.let { results[m] = it } }

        val bat = (results["Bat.GetStatus"] as RpcResult.Ok).data
        (results["ES.GetStatus"] as? RpcResult.Ok)?.let { results["ES.GetStatus"] = it.copy(data = PowerFields.normalize(it.data)) }
        val es = (results["ES.GetStatus"] as? RpcResult.Ok)?.data
        val capacity = bat.optDouble("bat_capacity", Double.NaN).takeIf(Double::isFinite)
        val rated = bat.optDouble("rated_capacity", Double.NaN).takeIf(Double::isFinite)
            ?: es?.optDouble("bat_cap", Double.NaN)?.takeIf(Double::isFinite)
        rated?.let { SettingsStore(context).rememberDetectedRated(it) }
        val ratedForEta = rated ?: settings.ratedCapacityWh

        val nowS = nowMs / 1000.0
        val samples = loadSamples(context).toMutableList()
        if (capacity != null) samples += CapacitySample(nowS, capacity)
        val trimmed = samples.filter { nowS - it.t <= BatteryFlowCalculator.TREND_WINDOW_SECONDS }.takeLast(120)
        saveSamples(context, trimmed)
        val offgrid = PowerFields.read(es, "offgrid_power")
        val ongrid = PowerFields.read(es, "ongrid_power")

        val history = HistoryStore(context)
        val before = runCatching { history.rows(nowS) }.getOrDefault(emptyList())
        // Light only from the backup output, through the hysteresis (GridHysteresis, same rules as the server):
        // lost at once, back only on grid charging or ≥ 5 min without load; no ES answer = unknown, never «off».
        // UPS bypass (some firmwares report the backup load while the grid feeds it): setting + learned flag per device.
        // Runs BEFORE the flow: a backup draw the bypass passes through from the grid is not battery output.
        val bypassMode = GridBypass.normalize(settings.bypassLoadMode)
        val bypass = GridBypass(bypassMode, bypassMode != GridBypass.NO && bypassSeen(context, host, settings.devicePort))
        val points = HistoryMath.gridPoints(before).let {
            if (it.lastOrNull()?.ts == nowS) it
            else it + GridPoint(nowS, if (es != null) offgrid else null, if (es != null) ongrid else null, capacity)
        }
        val (tracker, signal) = GridHysteresis.replay(points, settings.backupThresholdW, HistoryMath.CONFIRM_GAP_SECONDS, bypass)
        if (bypassMode == GridBypass.AUTO && tracker.bypassLoadSeen && !bypass.seen) rememberBypassSeen(context, host, settings.devicePort)
        // The light shown is ON while the backup output draws → that draw is grid pass-through (confirmed bypass or a
        // learned-bypass pending loss) — the same decision as the light, not only the tracker's bypassActive, which
        // every background poll gap resets (1.4.19 field report: «Світло є» + «Розряджається 1,6 кВт» at 100 %).
        val bypassNow = es != null && GridHysteresis.lightPassthrough(tracker.state, offgrid, settings.backupThresholdW, bypassMode)
        // Physical guard: bat_wh flat under a backup draw worth ≥ 2 SOC steps → the battery is not paying for it.
        val capacityFlat = es != null && runCatching {
            val recent = points.filter { nowS - it.ts <= CAPACITY_FLAT_KEEP_SECONDS }
            GridHysteresis.capacityFlatNow(recent, GridHysteresis.socQuantum(ratedForEta, before.takeLast(500).map { it.soc to it.batWh }))
        }.getOrDefault(false)
        val flow = BatteryFlowCalculator.calculate(trimmed, capacity, ratedForEta, ongridW = ongrid, offgridW = offgrid,
            bypassActive = bypassNow, capacityFlat = capacityFlat)

        val socValue = bat.optDouble("soc", Double.NaN).takeIf(Double::isFinite)
        val sample = HistorySample(nowS, socValue?.toInt(), capacity, flow.powerW.takeIf { flow.available }, flow.direction,
            if (es != null) offgrid else null, if (es != null) ongrid else null, bat.optDouble("bat_temp", Double.NaN).takeIf(Double::isFinite))
        var rows = before
        if (nowS - lastHistoryTs >= HISTORY_EVERY_S) {
            lastHistoryTs = nowS
            runCatching { history.append(sample) }
            rows = before + sample
            HistoryMath.drawIncrement(before.lastOrNull(), sample, settings.backupThresholdW)?.let { (wh, seconds) ->
                val today = java.time.LocalDate.now(KYIV)
                prefs(context).edit().putString("load_stats", LoadStatsAccumulator.add(prefs(context).getString("load_stats", null),
                    today.toString(), wh, seconds, LoadStatsAccumulator.windowStart(today))).apply()
            }
        }
        val measured = HistoryMath.measuredBackupLoad(rows, nowS, settings.backupThresholdW)
        val grid = if (es == null) "unknown" else tracker.state ?: "unknown"
        val smoothed = if (grid == "off") HistoryMath.smoothedBackupLoad(rows, nowS, tracker.offSince) else null
        fun iso(t: Double?) = t?.let { Instant.ofEpochMilli((it * 1000).toLong()).atZone(KYIV).toOffsetDateTime().withNano(0).toString() }
        val gridDetail = JSONObject()
            .put("basis", "backup_output_hysteresis")
            .put("pending_return", signal.pending)
            .put("outage_since", iso(tracker.offSince) ?: JSONObject.NULL)
            .put("zero_load_since", iso(tracker.zeroSince) ?: JSONObject.NULL)
            .put("light_since", iso(tracker.onSince) ?: JSONObject.NULL)
            .put("confirmed_by", tracker.confirmedBy ?: JSONObject.NULL)
            .put("lost_by", tracker.lostBy ?: JSONObject.NULL)
            .put("pending_outage", signal.pendingLoss)
            .put("bypass_mode", bypassMode)
            .put("bypass_load_seen", tracker.bypassLoadSeen)
            .put("bypass_now", tracker.bypassActive)
            .put("return_confirm_seconds", GridHysteresis.RETURN_CONFIRM_SECONDS.toInt())
            .put("overload_trip", if (tracker.tripped && tracker.tripW != null)
                JSONObject().put("last_w", Math.round(tracker.tripW!!)).put("at", iso(tracker.tripAt) ?: JSONObject.NULL) else JSONObject.NULL)
        val outage = OutageStatusBuilder.build(
            config = settings.outageConfig,
            schedule = cachedOutage?.schedule,
            error = cachedOutage?.error,
            now = ZonedDateTime.now(KYIV),
            gridState = grid,
            storedWh = capacity,
            flow = flow,
            expectedLoadW = settings.averageLoadW,
            measuredLoadW = measured,
            fetchedAt = cachedOutage?.fetchedAt,
            backupOutputW = offgrid,
            ratedWh = ratedForEta,
            socPercent = socValue,
            floorPct = settings.dischargeFloorPct,
            backupThresholdW = settings.backupThresholdW,
            smoothedLoadW = smoothed,
            gridDetail = gridDetail,
        )
        val mode = (results["ES.GetMode"] as? RpcResult.Ok)?.data?.optString("mode")?.takeIf(String::isNotBlank)
        journal(context, JournalObservation(
            ok = true,
            gridState = when (grid) { "on" -> GridState.ON; "off" -> GridState.OFF; else -> GridState.UNKNOWN },
            direction = BatteryDirection.fromApi(flow.direction),
            batteryWatts = flow.powerW.takeIf { flow.available },
            batteryMeasured = !flow.estimated,
            backupWatts = offgrid,
            soc = socValue?.toInt(),
            temperatureC = bat.optDouble("bat_temp", Double.NaN).takeIf(Double::isFinite),
            returnedAtMillis = signal.returnedAt?.let { (it * 1000).toLong() },
            returnBasis = tracker.confirmedBy.takeIf { signal.returnedAt != null },
            overloadTripW = signal.tripW,
            mode = mode,
        ), nowMs, settings.poll)
        val chart = runCatching {
            JournalStore(context).events(200).filter { it.kind in CHART_KINDS && it.tsMillis >= nowMs - 24 * 3600_000L }
                .sortedBy { it.tsMillis }.map { it.tsMillis to it.kind }
        }.getOrDefault(emptyList())
        val insights = HistoryMath.insights(rows, nowS, offgrid, bat.optDouble("bat_temp", Double.NaN).takeIf(Double::isFinite),
            settings.backupThresholdW, chart,
            loadStats = LoadStatsAccumulator.stats(prefs(context).getString("load_stats", null),
                LoadStatsAccumulator.windowStart(java.time.LocalDate.now(KYIV))),
            bypass = GridBypass(bypassMode, bypassMode != GridBypass.NO && (bypass.seen || tracker.bypassLoadSeen)),
            ratedWh = ratedForEta)
        val root = DirectStatusComposer.compose(
            results, flow, outage, insights, Instant.ofEpochMilli(nowMs).toString(), settings.deviceModel,
            fallbackRatedWh = settings.ratedCapacityWh,
            gridDraw = if (es != null) GridDrawCalculator.compute(ongrid, offgrid, grid, bypassNow || capacityFlat, flow.method, flow.direction) else null,
        )
        runCatching { rememberGood(context, settings, root, nowMs) }
        return DirectPoll.Ok(root)
    }

    private fun newClient(transport: UdpTransport, host: String, poll: PollConfig): MarstekUdpClient {
        val p = poll.clamp()
        return MarstekUdpClient(transport, host, timeoutMs = p.timeoutMs, attempts = p.attempts,
            retryDelayMs = p.retryDelayMs.toLong(), minGapMs = p.minGapMs.toLong(), // retries: new id, ≥ 1 s pause
            lastActivityAt = lastExchangeAt)
    }

    /** «Перевірити з'єднання»: model via discovery + battery status. Blocking. */
    fun probe(host: String, port: Int, poll: PollConfig = PollConfig.DEFAULT): Pair<DeviceInfo?, RpcResult> =
        DatagramUdpTransport(host, port).use { transport ->
            val client = newClient(transport, host, poll)
            val device = (client.query(MarstekRpc.DISCOVERY_METHOD) as? RpcResult.Ok)?.let { DeviceInfo.fromGetDevice(it, host, port) }
            device to client.query("Bat.GetStatus")
        }

    private fun loadSamples(context: Context): List<CapacitySample> = runCatching {
        val arr = JSONArray(prefs(context).getString("samples", "[]"))
        (0 until arr.length()).map { arr.getJSONArray(it).let { p -> CapacitySample(p.getDouble(0), p.getDouble(1)) } }
    }.getOrDefault(emptyList())

    private fun saveSamples(context: Context, samples: List<CapacitySample>) {
        val arr = JSONArray()
        samples.forEach { arr.put(JSONArray().put(it.t).put(it.wh)) }
        prefs(context).edit().putString("samples", arr.toString()).apply()
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("marstek_direct", Context.MODE_PRIVATE)

    private fun bypassKey(host: String, port: Int) = "bypass_load_seen.$host:$port"

    /** Learned per device: this station reports backup-output load while the grid is present (UPS bypass). */
    /** «Світло за 7 днів» in direct mode: the phone's own history (48 h) split into Kyiv days (newest first). */
    fun lightWeek(context: Context, settings: AppSettings, nowMillis: Long = System.currentTimeMillis()): List<WeekDay> {
        val nowS = nowMillis / 1000.0
        val rows = HistoryStore(context).rows(nowS)
        val host = settings.deviceHost.orEmpty()
        val bypassMode = GridBypass.normalize(settings.bypassLoadMode)
        val bypass = GridBypass(bypassMode, bypassMode != GridBypass.NO && bypassSeen(context, host, settings.devicePort))
        val first = java.time.LocalDate.now(KYIV).minusDays((LightWeek.DAYS - 1).toLong()).atStartOfDay(KYIV).toEpochSecond().toDouble()
        val spans = HistoryMath.gridTimeline(rows, first, nowS, settings.backupThresholdW, HistoryMath.CONFIRM_GAP_SECONDS, bypass)
            .map { LightSpan((it.start * 1000).toLong(), (it.end * 1000).toLong(), it.state) }
        return LightWeek.fromTimeline(spans, nowMillis)
    }

    fun bypassSeen(context: Context, host: String, port: Int): Boolean = prefs(context).getBoolean(bypassKey(host, port), false)

    /** «Статистика» in direct mode: the phone's own 48 h history → today and yesterday. */
    fun stats(context: Context, settings: AppSettings, nowMillis: Long = System.currentTimeMillis()): com.doloh.marstekwidget.domain.StatsReport {
        val nowS = nowMillis / 1000.0
        val rows = HistoryStore(context).rows(nowS)
        val bypassMode = GridBypass.normalize(settings.bypassLoadMode)
        val bypass = GridBypass(bypassMode, bypassMode != GridBypass.NO && bypassSeen(context, settings.deviceHost.orEmpty(), settings.devicePort))
        return HistoryMath.stats(rows, nowS, DIRECT_STATS_DAYS, settings.backupThresholdW, HistoryMath.CONFIRM_GAP_SECONDS, bypass)
    }

    const val DIRECT_STATS_DAYS = 2

    private fun rememberBypassSeen(context: Context, host: String, port: Int) {
        prefs(context).edit().putBoolean(bypassKey(host, port), true).apply()
    }
}

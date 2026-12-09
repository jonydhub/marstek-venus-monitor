package com.doloh.marstekwidget.debug

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.doloh.marstekwidget.domain.AlertEvaluator
import com.doloh.marstekwidget.domain.AlertMemory
import com.doloh.marstekwidget.domain.AlertSettings
import com.doloh.marstekwidget.domain.BatteryDirection
import com.doloh.marstekwidget.domain.BatterySnapshotParser
import com.doloh.marstekwidget.domain.GridState
import com.doloh.marstekwidget.notify.AlertNotifier
import com.doloh.marstekwidget.ui.MainActivity
import com.doloh.marstekwidget.widget.WidgetDisplayOptions
import com.doloh.marstekwidget.widget.WidgetFetchState
import com.doloh.marstekwidget.widget.WidgetPreferences
import com.doloh.marstekwidget.widget.WidgetRenderInput
import com.doloh.marstekwidget.widget.WidgetRenderer
import com.doloh.marstekwidget.widget.WidgetShapeSelector
import com.doloh.marstekwidget.widget.WidgetVariant
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * adb shell am start -n com.doloh.marstekwidget/.debug.WidgetPreviewActivity --es state outage|charging|idle|soon [--es page 1|2|tablet] [--ez main true] [--ez notify true]
 * `notify`: saves the fixture and runs the real alert engine + notifier once (for outage it first seeds «grid was on»).
 * `--es showcase outage|charging [--ez main true]`: clean marketing render (no debug labels), fixed clock 18:30 Kyiv.
 * `--es showcase live`: the same clean 4×1 / 2×2 / 4×2 stack fed by the last real stored snapshot.
 * `--es showcase outage|charging|idle --es sizes 2x2|2x2pair|2x2small|4x2|4x4|4x1`: Samsung-sized widgets; `--es page samsung` for the labelled set.
 * `--ez unpublished true`: today's schedule not published (idle-full case «Графік: немає»).
 * `--ez journal true`: the journal screen with a demo journal.
 * `--es sched none|one_window|two_windows_now_inside|edge_00_24`: schedule rows (main-screen + «Графік відключень»
 *   sizes) and the 4×2 / 4×4 / 2×2 widgets for fixed windows at a fixed clock 10:42 Kyiv (time-label layout check).
 * `--es showcase ups_trip [--ez main true] [--es sizes 4x2|4x4]`: assets/fixtures/ups_trip_status.json — the REAL fw148 UPS
 *   evening (inverter AC, compressor pauses, overload trip at 22:08, Manual afterwards) replayed through the 1.3.7 server;
 *   widgets are drawn at its own clock (22:13 Kyiv); for `main` set the device clock to 2026-11-11 22:13 Kyiv first.
 * `--es light off_return|off_noschedule|on_next|on_none|nolink|nodata --es lpage strips|blocks`: the standalone «Світло»
 *   widget at 4×1 / 2×1 (strips) or 2×2 / 4×2 (blocks) cell sizes, FIXTURE at a fixed clock 20:15 Kyiv;
 *   `--ez clean true` draws one unlabelled 2×2 card (picker preview image); `--ez save true` stores that FIXTURE
 *   (real clock) as the cached snapshot and redraws the placed launcher widgets.
 * `--ez pin_schedules true`: asks the launcher to pin the «Графіки відключень» widget (emulator check).
 * `--ez schedules true`: the «Графіки відключень» widget (own + «Інші графіки») from the real cache at 4×2 / 4×3 / 3×1 / 4×1.
 * FIXTURE data, except `--es state live` which renders the app's last stored real snapshot.
 */
class WidgetPreviewActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("onboarding", false)) {
            // README/manual screenshot of the first-run welcome screen without wiping the saved setup.
            startActivity(Intent(this, com.doloh.marstekwidget.ui.SettingsActivity::class.java)
                .putExtra(com.doloh.marstekwidget.ui.SettingsActivity.EXTRA_ONBOARDING, true))
            finish()
            return
        }
        if (intent.getBooleanExtra("schedule", false)) {
            startActivity(Intent(this, com.doloh.marstekwidget.ui.ScheduleActivity::class.java).putExtra("showcase", true))
            finish()
            return
        }
        if (intent.getBooleanExtra("settings_notifications", false)) {
            startActivity(Intent(this, com.doloh.marstekwidget.ui.SettingsActivity::class.java)
                .putExtra(com.doloh.marstekwidget.ui.SettingsActivity.EXTRA_OPEN_NOTIFICATIONS, true))
            finish()
            return
        }
        if (intent.getBooleanExtra("journal_live", false)) {
            // Real journal of the configured connection (server /api/events or the phone's own), not the demo list.
            startActivity(Intent(this, com.doloh.marstekwidget.ui.JournalActivity::class.java))
            finish()
            return
        }
        if (intent.getBooleanExtra("journal", false)) {
            startActivity(Intent(this, com.doloh.marstekwidget.ui.JournalActivity::class.java).putExtra("showcase", true))
            finish()
            return
        }
        intent.getStringExtra("light")?.let { case ->
            lightPreview(case, intent.getStringExtra("lpage") ?: "blocks", intent.getBooleanExtra("clean", false))
            return
        }
        if (intent.getBooleanExtra("crash", false)) throw IllegalStateException("debug crash for «Збої»")
        if (intent.getBooleanExtra("pin_schedules", false)) {
            // emulator check without dragging from the picker: the launcher asks «Add to home screen?»
            val manager = android.appwidget.AppWidgetManager.getInstance(this)
            val ok = manager.isRequestPinAppWidgetSupported && manager.requestPinAppWidget(
                android.content.ComponentName(this, com.doloh.marstekwidget.widget.MarstekSchedulesWidgetProvider::class.java), null, null)
            android.util.Log.i("WidgetPreview", "pin_schedules requested: $ok")
            finish()
            return
        }
        if (intent.getBooleanExtra("schedules", false)) {
            schedulesPreview()
            return
        }
        intent.getStringExtra("sched")?.let { case ->
            scheduleLabels(case)
            return
        }
        intent.getStringExtra("showcase")?.let { kind ->
            showcase(kind, intent.getBooleanExtra("main", false))
            return
        }
        val state = intent.getStringExtra("state") ?: "outage"
        // `live`: the last snapshot actually fetched by the app (direct or server mode), not a fixture.
        val snapshot = if (state == "live") WidgetPreferences(this).snapshot() ?: run { finish(); return }
            else BatterySnapshotParser.parse(fixture(state))
        if (state != "live" && intent.getBooleanExtra("notify", false)) {
            val preferences = WidgetPreferences(this)
            if (state == "outage") {
                preferences.saveAlertMemory(AlertMemory(gridState = GridState.ON, direction = BatteryDirection.IDLE, soc = snapshot.socPercent, hadFreshData = true))
            }
            preferences.saveSnapshot(snapshot)
            val result = AlertNotifier.process(this, snapshot)
            android.util.Log.i("MarstekAlerts", "FIXTURE notify: ${result.notifications.map { it.id }} active=${result.active.map { it.id }}")
            WidgetRenderer.updateAll(this)
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        if (state != "live" && intent.getBooleanExtra("main", false)) {
            WidgetPreferences(this).saveSnapshot(snapshot)
            WidgetRenderer.updateAll(this)
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        val alert = AlertEvaluator.top(AlertEvaluator.evaluate(null, snapshot, System.currentTimeMillis(), AlertSettings()).active)
        val input = WidgetRenderInput(snapshot, WidgetFetchState.OK, WidgetDisplayOptions(), System.currentTimeMillis(), alert = alert)
        val page = intent.getStringExtra("page") ?: "1"
        val sizes = if (page == "samsung") {
            // Samsung One UI (4×5 grid, ~412 dp wide screen) cell sizes: 4×1, 2×2, 4×2, 4×4.
            listOf("4x1" to (350 to 84), "2x2" to (170 to 200), "4x2" to (350 to 200), "4x4" to (350 to 420))
        } else if (page == "1") {
            listOf("4x1 min" to (340 to 44), "4x1" to (340 to 72), "2x1" to (160 to 72), "2x2" to (160 to 160), "4x2" to (340 to 160))
        } else if (page == "tablet") {
            // Tablet launcher cells (Pixel Tablet-like): 6×1, 5×2, 3×3, 6×3 and 6×4.
            listOf("6x1" to (640 to 90), "5x2" to (560 to 210), "3x3" to (330 to 330), "6x3" to (680 to 330), "6x4" to (700 to 470))
        } else if (page == "min") {
            // narrowest cells of the 4×4 block and the tablet block (WidgetShape LARGE / XLARGE minimums)
            listOf("4x4 min" to (250 to 290), "6x4 min" to (400 to 400))
        } else {
            listOf("4x3" to (340 to 250), "4x4" to (340 to 340))
        }
        val density = resources.displayMetrics.density
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(40, 56, 70))
            setPadding((12 * density).toInt(), (34 * density).toInt(), (12 * density).toInt(), (12 * density).toInt())
        }
        column.addView(TextView(this).apply {
            text = if (state == "live") "LIVE snapshot · page $page" else "FIXTURE · $state · page $page"
            setTextColor(Color.WHITE)
            textSize = 11f
        })
        sizes.forEach { (name, size) ->
            val (w, h) = size
            val shape = WidgetShapeSelector.select(w.toFloat(), h.toFloat())
            column.addView(TextView(this).apply {
                text = "$name · ${w}x${h}dp → $shape"
                setTextColor(Color.rgb(200, 210, 220))
                textSize = 10f
                setPadding(0, (8 * density).toInt(), 0, (3 * density).toInt())
            })
            val frame = FrameLayout(this)
            val views = WidgetRenderer.build(this, shape, WidgetVariant.MEDIUM, input, 0, w.toFloat() to h.toFloat())
            frame.addView(views.apply(this, frame), ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            column.addView(frame, LinearLayout.LayoutParams((w * density).toInt(), (h * density).toInt()))
        }
        setContentView(ScrollView(this).apply { addView(column) })
    }

    private fun fixture(state: String): JSONObject {
        val kyiv = ZoneId.of("Europe/Kyiv")
        val now = ZonedDateTime.now(kyiv)
        val iso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        fun at(hours: Long) = now.plusHours(hours).withMinute(0).withSecond(0).withNano(0).format(iso)
        val soc = when (state) { "charging" -> 46; "idle" -> 100; "soon" -> 18; else -> 64 }
        val temp = if (state == "soon") 46.5 else 23.5
        val history = JSONArray().apply {
            for (i in 0..95) {
                val t = now.minusMinutes(15L * (95 - i))
                val v = when (state) {
                    "charging" -> (100 - i).coerceAtLeast(46).let { if (i > 54) 46 + (i - 54) / 8 else it }
                    "idle" -> if (i < 40) 60 + i else 100
                    else -> if (i < 80) 95 else 95 - (i - 80) * 2
                }
                put(JSONObject().put("t", t.format(iso)).put("soc", v.coerceIn(0, 100)))
            }
        }
        val outage = when (state) {
            "outage" -> JSONObject("""{"available":true,"group":"1.1","grid_state":"off",
                "current_outage":{"kind":"schedule","start":"${at(-1)}","end":"${at(3)}","duration_seconds":14400,"remaining_seconds":10800},
                "next_outage":null,"schedule_published":true,
                "autonomy":{"load_w":430.0,"load_basis":"measured_discharge","stored_wh":3277,"runtime_seconds":27400,"outage_seconds":10800,"covers_next_outage":true}}""")
            "soon" -> JSONObject("""{"available":true,"group":"1.1","grid_state":"on","current_outage":null,
                "next_outage":{"kind":"schedule","start":"${now.plusMinutes(45).withSecond(0).withNano(0).format(iso)}","end":"${now.plusMinutes(285).withSecond(0).withNano(0).format(iso)}","duration_seconds":14400},
                "schedule_published":true,
                "autonomy":{"load_w":310.0,"load_basis":"measured_average_24h","stored_wh":${soc * 51.2},"runtime_seconds":${(soc * 51.2 / 310.0 * 3600).toLong()},"outage_seconds":14400,"covers_next_outage":false}}""")
            else -> JSONObject("""{"available":true,"group":"1.1","grid_state":"on","current_outage":null,
                "next_outage":{"kind":"schedule","start":"${at(2)}","end":"${at(6)}","duration_seconds":14400},
                "schedule_published":true,
                "autonomy":{"load_w":310.0,"load_basis":"measured_average_24h","stored_wh":${soc * 51.2},"runtime_seconds":${(soc * 51.2 / 310.0 * 3600).toLong()},"outage_seconds":14400,"covers_next_outage":true}}""")
        }
        val flow = when (state) {
            "charging" -> """{"available":true,"power_w":820.0,"direction":"charging","charge_eta_seconds":11700,"discharge_eta_seconds":null}"""
            "idle" -> """{"available":true,"power_w":0.0,"direction":"idle","charge_eta_seconds":null,"discharge_eta_seconds":null}"""
            else -> """{"available":true,"power_w":-445.0,"direction":"discharging","charge_eta_seconds":null,"discharge_eta_seconds":26500}"""
        }
        val offgrid = if (state == "outage") 438.0 else 0.0
        return JSONObject("""{
            "collected_at":"${now.toInstant()}",
            "methods":{
              "Bat.GetStatus":{"data":{"soc":$soc,"bat_capacity":${soc * 51.2},"rated_capacity":5120,"bat_temp":$temp}},
              "ES.GetStatus":{"data":{"ongrid_power":${if (state == "charging") -840 else 0},"offgrid_power":$offgrid,"total_grid_input_energy":412340,"total_grid_output_energy":380120,"total_load_energy":96210}},
              "ES.GetMode":{"data":{"mode":"Manual","ct_state":0}}
            },
            "battery_flow":$flow
        }""").put("power_outage", outage).put("insights", JSONObject()
            .put("backup_output_w", offgrid)
            .put("backup_avg_w_24h", 312.4)
            .put("backup_avg_coverage_hours", 23.6)
            .put("backup_energy_today_wh", 2140.5)
            .put("temperature_c", temp)
            .put("soc_history", history)).let { enrich(it, state, now) }
    }

    /** v1.2 blocks: today's durations, outage periods, chart events, schedule windows, reserve floor (FIXTURE). */
    private fun enrich(root: JSONObject, kind: String, now: ZonedDateTime): JSONObject {
        val iso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val midnight = now.toLocalDate().atStartOfDay(now.zone)
        val outage = kind == "outage"
        val insights = root.getJSONObject("insights")
        insights.put("today", JSONObject().put("charge_seconds", if (kind == "charging") 2 * 3600 + 10 * 60 else 3840)
            .put("discharge_seconds", if (outage) 35_820 else 1500).put("outage_seconds", if (outage) 36_180 else 0))
        insights.put("outage_periods", JSONArray().apply {
            put(JSONObject().put("start", now.minusHours(19).format(iso)).put("end", now.minusHours(15).format(iso)))
            if (outage) put(JSONObject().put("start", now.minusHours(5).format(iso)).put("end", now.format(iso)))
        })
        insights.put("chart_events", JSONArray().apply {
            put(JSONObject().put("t", now.minusHours(19).format(iso)).put("kind", "light_lost"))
            put(JSONObject().put("t", now.minusHours(15).format(iso)).put("kind", "light_returned"))
            put(JSONObject().put("t", now.minusHours(15).plusMinutes(5).format(iso)).put("kind", "charging_started"))
            put(JSONObject().put("t", now.minusHours(12).format(iso)).put("kind", "charged_full"))
            if (outage) put(JSONObject().put("t", now.minusHours(5).format(iso)).put("kind", "light_lost"))
        })
        val po = root.getJSONObject("power_outage")
        po.put("schedule_dates", JSONArray().put(now.toLocalDate().toString()).apply { if (kind != "scheduled_on") put(now.toLocalDate().plusDays(1).toString()) })
        po.put("source_name", "Львівобленерго").put("source", "loe").put("region", "lviv")
            .put("schedule_updated_at", now.minusHours(9).withMinute(12).format(iso)).put("fetched_at", now.minusMinutes(4).format(iso))
        if (!po.has("windows")) po.put("windows", JSONArray().apply {
            put(JSONObject().put("start", midnight.plusHours(4).format(iso)).put("end", midnight.plusHours(8).format(iso)).put("kind", "off"))
            listOfNotNull(po.optJSONObject("current_outage"), po.optJSONObject("next_outage")).forEach { w ->
                put(JSONObject().put("start", w.getString("start")).put("end", w.getString("end")).put("kind", "off"))
            }
            put(JSONObject().put("start", midnight.plusDays(1).plusHours(9).format(iso)).put("end", midnight.plusDays(1).plusHours(13).format(iso)).put("kind", "off"))
            put(JSONObject().put("start", midnight.plusDays(1).plusHours(17).format(iso)).put("end", midnight.plusDays(1).plusHours(19).format(iso)).put("kind", "maybe"))
        })
        val autonomy = po.getJSONObject("autonomy")
        val stored = root.getJSONObject("methods").getJSONObject("Bat.GetStatus").getJSONObject("data").getDouble("bat_capacity")
        val usable = (stored - 563.2).coerceAtLeast(0.0)
        autonomy.put("floor_pct", 11).put("floor_wh", 563).put("usable_wh", Math.round(usable)).put("stored_wh", Math.round(stored))
        if (autonomy.has("load_w") && !autonomy.isNull("load_w")) autonomy.put("runtime_seconds", Math.round(usable / autonomy.getDouble("load_w") * 3600))
        return root
    }

    private fun showcase(kind: String, main: Boolean) {
        // Render every clock (incl. "оновлено HH:mm") in Kyiv time inside this debug process only.
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/Kyiv"))
        val kyiv = ZoneId.of("Europe/Kyiv")
        val realNow = ZonedDateTime.now(kyiv)
        val live = kind == "live"
        val upsTrip = kind == "ups_trip"
        val upsRoot = if (upsTrip) JSONObject(assets.open("fixtures/ups_trip_status.json").bufferedReader().readText()).getJSONObject("status") else null
        val now = when {
            upsTrip && !main -> java.time.OffsetDateTime.parse(upsRoot!!.getString("collected_at")).atZoneSameInstant(kyiv)
            main || live -> realNow
            else -> realNow.withHour(18).withMinute(30).withSecond(0).withNano(0)
        }
        // `live`: clean render (no labels) of the last snapshot the app actually fetched — README screenshots.
        val snapshot = if (live) WidgetPreferences(this).snapshot() ?: run { finish(); return }
            else if (upsRoot != null) BatterySnapshotParser.parse(upsRoot)
            else if (kind == "nolink") BatterySnapshotParser.parse(showcaseFixture("outage", now))
                .copy(collectedAt = now.minusMinutes(12).toInstant().toString())
            else BatterySnapshotParser.parse(showcaseFixture(kind, now).also { root ->
                if (intent.getBooleanExtra("unpublished", false)) root.getJSONObject("power_outage").apply {
                    put("schedule_published", false); put("next_outage", JSONObject.NULL); put("windows", JSONArray()); put("schedule_dates", JSONArray())
                }
            })
        if (live && main) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        if (main) {
            WidgetPreferences(this).saveSnapshot(snapshot)
            // «nolink»: last data 12 min old and the latest poll failed → «Немає зв'язку з батареєю».
            if (kind == "nolink") WidgetPreferences(this).setError("Батарея не відповідає")
            val events = if (upsTrip) JSONObject(assets.open("fixtures/ups_trip_status.json").bufferedReader().readText())
                .getJSONObject("events").getJSONArray("events").toString() else null
            startActivity(Intent(this, MainActivity::class.java).putExtra("showcase", true).putExtra("showcase_events", events))
            finish()
            return
        }
        val nowMillis = now.toInstant().toEpochMilli()
        val alert = AlertEvaluator.top(AlertEvaluator.evaluate(null, snapshot, nowMillis, AlertSettings()).active)
        val input = WidgetRenderInput(snapshot, WidgetFetchState.OK, WidgetDisplayOptions(), nowMillis, now = now, alert = alert)
        val density = resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(24, 44, 62), Color.rgb(12, 24, 36)),
            )
            setPadding(px(24), px(72), px(24), px(40))
        }
        val showcaseSizes = when (intent.getStringExtra("sizes")) {
            "2x2" -> listOf(170 to 200)
            // Both real One UI portrait 2×2 cells (default grid and a taller one) for the fit check.
            "2x2pair" -> listOf(170 to 200, 180 to 230)
            "2x2small" -> listOf(160 to 160, 120 to 120)
            "4x2" -> listOf(350 to 200)
            "4x4" -> listOf(350 to 420)
            "4x1" -> listOf(350 to 84)
            // 4×1 strip at Samsung height and the narrow 2×1 strip.
            "flat" -> listOf(350 to 84, 350 to 56, 170 to 84)
            // Samsung One UI portrait cells: 4×1, 2×2, 4×2.
            else -> listOf(350 to 84, 170 to 200, 350 to 200)
        }
        showcaseSizes.forEachIndexed { index, (w, h) ->
            val shape = WidgetShapeSelector.select(w.toFloat(), h.toFloat())
            val frame = FrameLayout(this)
            val views = WidgetRenderer.build(this, shape, WidgetVariant.MEDIUM, input, 0, w.toFloat() to h.toFloat())
            frame.addView(views.apply(this, frame), ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            column.addView(frame, LinearLayout.LayoutParams(px(w), px(h)).apply { if (index > 0) topMargin = px(36) })
        }
        setContentView(column)
    }

    /** Realistic showcase numbers (requested for a public post); still a fixture, not live telemetry. */
    private fun showcaseFixture(kind: String, now: ZonedDateTime): JSONObject =
        if (kind == "outage1330") outage1330Fixture(now) else baseShowcaseFixture(kind, now)

    /** FIXTURE modelled on a real ATS outage: 98 %, 5030 Wh, backup load +1330 W, floor 11 % → 3 год 22 хв. */
    private fun outage1330Fixture(now: ZonedDateTime): JSONObject = baseShowcaseFixture("outage", now).apply {
        getJSONObject("methods").getJSONObject("Bat.GetStatus").getJSONObject("data").put("soc", 98).put("bat_capacity", 5030.0)
        getJSONObject("methods").getJSONObject("ES.GetStatus").getJSONObject("data").put("offgrid_power", 1330)
        put("battery_flow", JSONObject("""{"available":true,"power_w":-1330.0,"direction":"discharging","estimated":false,"charge_eta_seconds":null,"discharge_eta_seconds":12091}"""))
        getJSONObject("insights").put("backup_output_w", 1330.0)
            .put("today", JSONObject().put("charge_seconds", 3600).put("discharge_seconds", 7200).put("outage_seconds", 60))
        getJSONObject("power_outage").getJSONObject("autonomy").put("load_w", 1330.0).put("stored_wh", 5030)
            .put("usable_wh", 4467).put("runtime_seconds", 12091).put("load_basis", "measured_backup_output")
    }

    private fun baseShowcaseFixture(kind: String, now: ZonedDateTime): JSONObject {
        val iso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        fun today(hour: Int) = now.withHour(hour).withMinute(0).withSecond(0).withNano(0).format(iso)
        // Outage windows relative to `now` (main showcase runs on the real clock): started 5 h ago, back in ~3 h.
        val hourStart = now.withMinute(0).withSecond(0).withNano(0)
        val outageStart = hourStart.minusHours(5).format(iso)
        val outageEnd = hourStart.plusHours(3).format(iso)
        val outage = kind == "outage"
        val full = kind == "idle" || kind == "scheduled_on"
        val soc = if (outage) 63 else if (full) 100 else 72
        val stored = soc * 51.2
        val temp = if (outage) 24.0 else 27.0
        val history = JSONArray().apply {
            for (i in 0..95) {
                val v = when {
                    outage -> when { i < 20 -> 100; i < 36 -> 100 - (i - 20); i < 44 -> 84 + (i - 36) * 2; i < 76 -> 100; else -> 100 - (i - 76) * 2 }
                    full -> when { i < 20 -> 100; i < 36 -> 100 - (i - 20); i < 44 -> 84 + (i - 36) * 2; else -> 100 }
                    else -> if (i < 60) 40 else 40 + (i - 60)
                }
                put(JSONObject().put("t", now.minusMinutes(15L * (95 - i)).format(iso)).put("soc", v.coerceIn(0, 100)))
            }
        }
        val load = 121.0
        val runtime = (stored / load * 3600).toLong()
        val scheduledOn = kind == "scheduled_on"
        val powerOutage = if (scheduledOn) JSONObject("""{"available":true,"group":"1.1","grid_state":"on",
            "current_outage":{"kind":"schedule","start":"${hourStart.minusHours(1).format(iso)}","end":"${hourStart.plusHours(5).format(iso)}","duration_seconds":21600},
            "next_outage":{"kind":"schedule","start":"${hourStart.plusHours(7).format(iso)}","end":"${hourStart.plusHours(13).format(iso)}","duration_seconds":21600},
            "maybe_outages":[{"kind":"maybe","start":"${hourStart.plusHours(13).format(iso)}","end":"${hourStart.plusHours(14).format(iso)}"}],
            "schedule_published":true,
            "windows":[{"start":"${hourStart.minusHours(1).format(iso)}","end":"${hourStart.plusHours(5).format(iso)}","kind":"off"},
                       {"start":"${hourStart.plusHours(7).format(iso)}","end":"${hourStart.plusHours(13).format(iso)}","kind":"off"},
                       {"start":"${hourStart.plusHours(13).format(iso)}","end":"${hourStart.plusHours(14).format(iso)}","kind":"maybe"}],
            "autonomy":{"load_w":52.0,"load_basis":"measured_average_24h","stored_wh":$stored,"runtime_seconds":${(stored / 52.0 * 3600).toLong()},"outage_seconds":21600,"covers_next_outage":true}}""")
        else if (outage) JSONObject("""{"available":true,"group":"1.1","grid_state":"off",
            "current_outage":{"kind":"schedule","start":"$outageStart","end":"$outageEnd","duration_seconds":28800},
            "next_outage":null,"schedule_published":true,
            "autonomy":{"load_w":$load,"load_basis":"measured_backup_output","stored_wh":$stored,"runtime_seconds":$runtime,"outage_seconds":9000,"covers_next_outage":true}}""")
        else JSONObject("""{"available":true,"group":"1.1","grid_state":"on","current_outage":null,
            "next_outage":{"kind":"schedule","start":"${hourStart.plusHours(2).format(iso)}","end":"${hourStart.plusHours(6).format(iso)}","duration_seconds":14400},
            "schedule_published":true,
            "autonomy":{"load_w":52.0,"load_basis":"measured_average_24h","stored_wh":$stored,"runtime_seconds":${(stored / 52.0 * 3600).toLong()},"outage_seconds":14400,"covers_next_outage":true}}""")
        val chargeEta = ((5120.0 - stored) / 1200.0 * 3600).toLong()
        val flow = if (outage) """{"available":true,"power_w":-130.0,"direction":"discharging","charge_eta_seconds":null,"discharge_eta_seconds":$runtime}"""
        else if (full) """{"available":true,"power_w":0.0,"direction":"idle","charge_eta_seconds":null,"discharge_eta_seconds":null}"""
        else """{"available":true,"power_w":1200.0,"direction":"charging","charge_eta_seconds":$chargeEta,"discharge_eta_seconds":null}"""
        val offgrid = if (outage) load else 0.0
        return JSONObject("""{
            "collected_at":"${now.toInstant()}",
            "methods":{
              "Bat.GetStatus":{"data":{"soc":$soc,"bat_capacity":$stored,"rated_capacity":5120,"bat_temp":$temp}},
              "ES.GetStatus":{"data":{"ongrid_power":${if (outage || full) 0 else -1220},"offgrid_power":$offgrid,"total_grid_input_energy":412340,"total_grid_output_energy":380120,"total_load_energy":96210}},
              "ES.GetMode":{"data":{"mode":"Manual","ct_state":0}}
            },
            "battery_flow":$flow
        }""").put("power_outage", powerOutage).put("insights", JSONObject()
            .put("backup_output_w", offgrid)
            .put("backup_avg_w_24h", 52.0)
            .put("backup_energy_today_wh", 410.0)
            .put("temperature_c", temp)
            .put("soc_history", history)).let { enrich(it, kind, now) }
    }

    /** FIXTURE: schedule time-label cases at 10:42 Kyiv (see the class comment). */
    private fun scheduleLabels(case: String) {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/Kyiv"))
        val kyiv = ZoneId.of("Europe/Kyiv")
        val now = ZonedDateTime.now(kyiv).withHour(10).withMinute(42).withSecond(0).withNano(0)
        val iso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val midnight = now.toLocalDate().atStartOfDay(kyiv)
        fun w(day: Long, from: Double, to: Double, kind: String = "off") = JSONObject()
            .put("start", midnight.plusDays(day).plusMinutes((from * 60).toLong()).format(iso))
            .put("end", midnight.plusDays(day).plusMinutes((to * 60).toLong()).format(iso)).put("kind", kind)
        val windows = when (case) {
            "one_window" -> listOf(w(0, 13.0, 17.0), w(1, 7.0, 13.0))
            "two_windows_now_inside" -> listOf(w(0, 7.0, 13.0), w(0, 17.0, 21.0), w(0, 21.0, 22.0, "maybe"),
                w(1, 9.0, 13.0), w(1, 16.0, 17.5, "maybe"))
            "edge_00_24" -> listOf(w(0, 0.0, 4.0), w(0, 20.0, 24.0), w(1, 0.0, 24.0))
            else -> emptyList()
        }
        val root = showcaseFixture("idle", now)
        root.getJSONObject("power_outage").apply {
            put("windows", JSONArray(windows)); put("current_outage", JSONObject.NULL); put("next_outage", JSONObject.NULL)
            put("maybe_outages", JSONArray()); put("schedule_published", true)
            put("schedule_dates", JSONArray().put(now.toLocalDate().toString()).put(now.toLocalDate().plusDays(1).toString()))
        }
        val snapshot = BatterySnapshotParser.parse(root)
        val nowMillis = now.toInstant().toEpochMilli()
        val days = com.doloh.marstekwidget.domain.ScheduleDays.days(snapshot.powerOutage, nowMillis)
        val density = resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(12, 24, 36))
            setPadding(px(16), px(36), px(16), px(16))
        }
        fun caption(text: String) = column.addView(TextView(this).apply {
            this.text = text; setTextColor(Color.rgb(160, 173, 184)); textSize = 10f; setPadding(0, px(10), 0, px(4))
        })
        caption("FIXTURE · $case · 10:42 · головний екран (черга 1.1)")
        column.addView(com.doloh.marstekwidget.ui.ScheduleDaysView(this).apply { setDays(days) })
        caption("«Графік відключень»")
        column.addView(com.doloh.marstekwidget.ui.ScheduleDaysView(this, barHeightDp = 44).apply { setDays(days) })
        val alert = AlertEvaluator.top(AlertEvaluator.evaluate(null, snapshot, nowMillis, AlertSettings()).active)
        val input = WidgetRenderInput(snapshot, WidgetFetchState.OK, WidgetDisplayOptions(), nowMillis, now = now, alert = alert)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("4×2" to (350 to 200), "2×2" to (170 to 200)).forEach { (name, size) ->
            val (wd, ht) = size
            val shape = WidgetShapeSelector.select(wd.toFloat(), ht.toFloat())
            val frame = FrameLayout(this)
            frame.addView(WidgetRenderer.build(this, shape, WidgetVariant.MEDIUM, input, 0, wd.toFloat() to ht.toFloat()).apply(this, frame),
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            if (name == "4×2") { caption("віджет 4×2 · 2×2"); column.addView(frame, LinearLayout.LayoutParams(px(wd), px(ht))) }
            else row.addView(frame, LinearLayout.LayoutParams(px(wd), px(ht)))
        }
        column.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(8) })
        caption("віджет 4×4")
        val big = FrameLayout(this)
        big.addView(WidgetRenderer.build(this, WidgetShapeSelector.select(350f, 420f), WidgetVariant.MEDIUM, input, 0, 350f to 420f).apply(this, big),
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        column.addView(big, LinearLayout.LayoutParams(px(350), px(420)))
        setContentView(ScrollView(this).apply { addView(column) })
    }

    /**
     * FIXTURE snapshot for the «Світло» widget states, relative to [now] (at 20:15: off since 18:00, back 21:00, next
     * window 22:00–24:00); synthetic queue/source, no real installation data.
     */
    private fun lightFixture(case: String, now: ZonedDateTime): JSONObject {
        val iso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        val base = now.withSecond(0).withNano(0)
        fun at(minutes: Long) = base.plusMinutes(minutes).format(iso)
        val off = case.startsWith("off") || case == "nolink"
        val current = when (case) {
            "off_return", "nolink" -> """{"kind":"schedule","start":"${at(-135)}","end":"${at(45)}","duration_seconds":10800}"""
            else -> "null"
        }
        val next = when (case) {
            "on_next" -> """{"kind":"schedule","start":"${at(105)}","end":"${at(225)}","duration_seconds":7200}"""
            else -> "null"
        }
        val scheduled = case != "off_noschedule"
        val windows = JSONArray().apply {
            if (case == "off_return" || case == "nolink") put(JSONObject().put("start", at(-135)).put("end", at(45)).put("kind", "off"))
            if (case == "on_next") put(JSONObject().put("start", at(105)).put("end", at(225)).put("kind", "off"))
        }
        val gridDetail = JSONObject().put("basis", "backup_output_hysteresis").put("pending_return", false)
            .put("outage_since", if (off) at(-135) else JSONObject.NULL)
            .put("light_since", if (!off) at(-790) else JSONObject.NULL)
        val outage = JSONObject("""{"available":true,"group":${if (scheduled) "\"1.1\"" else "null"},"grid_state":"${if (off) "off" else "on"}",
            "source_name":${if (scheduled) "\"Львівобленерго\"" else "null"},"schedule_enabled":$scheduled,
            "current_outage":$current,"next_outage":$next,"schedule_published":$scheduled,
            "schedule_dates":${if (scheduled) "[\"${now.toLocalDate()}\"]" else "[]"},
            "autonomy":{"load_w":${if (off) 121.0 else 52.0},"load_basis":"measured_backup_avg_10min","stored_wh":4100,"usable_wh":3537,
              "floor_pct":11,"runtime_seconds":${if (off) 105_230 else 244_870},"covers_next_outage":true}}""")
            .put("windows", windows).put("grid_detail", gridDetail)
        val offgrid = if (off) 121.0 else 0.0
        return JSONObject("""{"collected_at":"${now.minusMinutes(if (case == "nolink") 14 else 2).toInstant()}",
            "methods":{"Bat.GetStatus":{"data":{"soc":80,"bat_capacity":4100,"rated_capacity":5120,"bat_temp":24.0}},
              "ES.GetStatus":{"data":{"ongrid_power":0,"offgrid_power":$offgrid}}},
            "battery_flow":{"available":true,"power_w":${if (off) -130.0 else 0.0},"direction":"${if (off) "discharging" else "idle"}"}}""")
            .put("power_outage", outage)
    }

    /** `--ez schedules true`: the «Графіки відключень» widget from the REAL cache (snapshot + «Інші графіки») at several cell sizes. */
    private fun schedulesPreview() {
        val density = resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()
        val rows = com.doloh.marstekwidget.widget.ScheduleListWidgetRenderer.rows(WidgetPreferences(this).snapshot()?.powerOutage,
            com.doloh.marstekwidget.data.ExtraScheduleRepository(this).cachedAll(), System.currentTimeMillis())
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(12, 24, 36))
            setPadding(px(16), px(40), px(16), px(16))
        }
        listOf("4×2 · 340×160" to (340 to 160), "4×2 Samsung · 350×200" to (350 to 200), "4×3 · 340×250" to (340 to 250),
            "3×1 · 250×60" to (250 to 60), "4×1 · 340×84" to (340 to 84)).forEach { (name, size) ->
            val (w, h) = size
            column.addView(TextView(this).apply { text = "$name dp"; setTextColor(Color.rgb(160, 173, 184)); textSize = 10f; setPadding(0, px(10), 0, px(4)) })
            column.addView(FrameLayout(this).apply {
                addView(com.doloh.marstekwidget.widget.ScheduleListWidgetRenderer.build(this@WidgetPreviewActivity, rows, 0, w.toFloat() to h.toFloat()).apply(context, this),
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }, LinearLayout.LayoutParams(px(w), px(h)))
        }
        setContentView(ScrollView(this).apply { addView(column) })
    }

    private fun lightPreview(case: String, page: String, clean: Boolean) {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/Kyiv"))
        val kyiv = ZoneId.of("Europe/Kyiv")
        if (intent.getBooleanExtra("save", false)) {
            // Launcher check: store the FIXTURE (real clock) as the cached snapshot and redraw every placed widget.
            val preferences = WidgetPreferences(this)
            preferences.saveSnapshot(BatterySnapshotParser.parse(lightFixture(case, ZonedDateTime.now(kyiv))))
            if (case == "nolink") preferences.setError("FIXTURE: батарея не відповідає")
            WidgetRenderer.updateAll(this)
            finish()
            return
        }
        val now = ZonedDateTime.now(kyiv).withHour(20).withMinute(15).withSecond(0).withNano(0)
        val snapshot = if (case == "nodata") null else BatterySnapshotParser.parse(lightFixture(case, now))
        val state = when (case) { "nolink" -> WidgetFetchState.ERROR; "nodata" -> WidgetFetchState.NEVER; else -> WidgetFetchState.OK }
        val input = WidgetRenderInput(snapshot, state, WidgetDisplayOptions(), now.minusMinutes(2).toInstant().toEpochMilli(), now = now)
        val density = resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(12, 24, 36))
            setPadding(px(16), px(40), px(16), px(16))
        }
        fun card(w: Int, h: Int): FrameLayout = FrameLayout(this).apply {
            addView(com.doloh.marstekwidget.widget.LightWidgetRenderer.build(this@WidgetPreviewActivity, input, 0, w.toFloat() to h.toFloat()).apply(context, this),
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        if (clean) {
            column.gravity = android.view.Gravity.CENTER_HORIZONTAL
            column.addView(card(180, 180), LinearLayout.LayoutParams(px(180), px(180)).apply { topMargin = px(60) })
            setContentView(column)
            return
        }
        fun caption(text: String) = column.addView(TextView(this).apply {
            this.text = text; setTextColor(Color.rgb(160, 173, 184)); textSize = 10f; setPadding(0, px(10), 0, px(4))
        })
        caption("FIXTURE · Світло · $case · 20:15 Kyiv · $page")
        if (page == "strips") {
            listOf("4×1 min" to (340 to 44), "4×1 Samsung" to (350 to 84), "4×1 Pixel" to (374 to 104), "2×1" to (160 to 72), "2×1 min" to (110 to 44)).forEach { (name, size) ->
                val (w, h) = size
                caption("$name · ${w}×${h} dp → ${com.doloh.marstekwidget.widget.LightWidgetShapeSelector.select(w.toFloat(), h.toFloat())}")
                column.addView(card(w, h), LinearLayout.LayoutParams(px(w), px(h)))
            }
        } else {
            caption("2×2 · 160×160 dp | 2×2 Samsung · 170×200 dp")
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(card(160, 160), LinearLayout.LayoutParams(px(160), px(160)))
            row.addView(card(170, 200), LinearLayout.LayoutParams(px(170), px(200)).apply { marginStart = px(12) })
            column.addView(row)
            listOf("4×2 · 340×160 dp" to (340 to 160), "4×2 Samsung · 350×200 dp" to (350 to 200)).forEach { (name, size) ->
                caption(name)
                column.addView(card(size.first, size.second), LinearLayout.LayoutParams(px(size.first), px(size.second)))
            }
        }
        setContentView(ScrollView(this).apply { addView(column) })
    }
}

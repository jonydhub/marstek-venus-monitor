package com.doloh.marstekwidget.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.doloh.marstekwidget.R
import com.doloh.marstekwidget.data.DirectEngine
import com.doloh.marstekwidget.data.ExtraScheduleRepository
import com.doloh.marstekwidget.domain.ExtraSchedules
import com.doloh.marstekwidget.widget.ScheduleListWidgetRenderer
import com.doloh.marstekwidget.data.MarstekApiClient
import com.doloh.marstekwidget.data.TelemetryRepository
import com.doloh.marstekwidget.domain.ActualDays
import com.doloh.marstekwidget.domain.LightKind
import com.doloh.marstekwidget.domain.LightStatusResolver
import com.doloh.marstekwidget.domain.LightWeek
import com.doloh.marstekwidget.domain.WeekDay
import com.doloh.marstekwidget.domain.WeekOutageLabels
import com.doloh.marstekwidget.domain.OutageSourceLinks
import com.doloh.marstekwidget.domain.PowerOutageFormatter
import com.doloh.marstekwidget.domain.ScheduleDays
import com.doloh.marstekwidget.outage.OutageRegions
import com.doloh.marstekwidget.settings.ConnectionMode
import com.doloh.marstekwidget.settings.SettingsStore
import com.doloh.marstekwidget.widget.WidgetFetchState
import com.doloh.marstekwidget.widget.WidgetPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** «Графік відключень»: region, queue, source, today + tomorrow with hour scale, windows, refresh, official site. */
class ScheduleActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var ui: Ui
    private lateinit var content: LinearLayout
    private lateinit var refreshButton: TextView
    private var refreshing = false

    private val showcase: Boolean
        get() = intent.getBooleanExtra("showcase", false) &&
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        val page = ui.page()
        page.addView(ui.topBar("Графік відключень"), ui.matchWrap())
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(content, ui.matchWrap())
        val scroll = ui.scrollCentered(page, fillViewport = true)
        SystemBarsInsetHelper.apply(scroll, 0, 0, 0, 0)
        setContentView(scroll)
        render()
        refreshExtras(force = false)
    }

    private var extrasHost: LinearLayout? = null

    /** «Інші графіки»: per schedule a card with name, place and state, then today + tomorrow like the own schedule. */
    private fun addExtraSchedules() {
        val host = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        extrasHost = host
        content.addView(host, ui.matchWrap())
        fillExtras(host)
    }

    private fun fillExtras(host: LinearLayout) {
        host.removeAllViews()
        val now = System.currentTimeMillis()
        ExtraScheduleRepository(this).cachedAll().forEach { (entry, data) ->
            val row = ExtraSchedules.row(entry, data, now)
            val card = ui.card()
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
            head.addView(ui.label(row.name, 15f, Ui.TEXT, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            head.addView(ui.label(row.status, 12f, ExtraSchedulesView.stateColor(row.state), true),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ui.dp(8) })
            card.addView(head)
            card.addView(ui.label(row.sub, 11f, Ui.DIM))
            row.days?.let { days ->
                card.addView(ScheduleDaysView(this, barHeightDp = 44).apply { setDays(days) }, ui.matchWrap(8))
            }
            host.addView(card, ui.matchWrap(8))
        }
    }

    /** Due (or, from «Оновити графік», all) «Інші графіки» in the background; redraws only their cards. */
    private fun refreshExtras(force: Boolean) {
        if (showcase) return
        scope.launch {
            val changed = withContext(Dispatchers.IO) { runCatching { ExtraScheduleRepository(this@ScheduleActivity).refreshIfDue(force) }.getOrDefault(false) }
            if (changed) {
                extrasHost?.let(::fillExtras)
                ScheduleListWidgetRenderer.updateAll(this@ScheduleActivity)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render() {
        content.removeAllViews()
        val preferences = WidgetPreferences(this)
        val snapshot = preferences.snapshot()
        val info = snapshot?.powerOutage
        val settings = SettingsStore(this).load()
        val now = ZonedDateTime.now(KYIV)

        val head = ui.card()
        val actual = ActualDays.day(snapshot?.insights?.lightTimeline, now.toInstant().toEpochMilli(), snapshot?.insights?.todayOutages,
            snapshot?.insights?.todayOutageEnergyWh)
        if (info == null || !info.scheduleEnabled) {
            head.addView(ui.label("Графік не налаштовано", 15f, Ui.TEXT, true))
            head.addView(ui.hint("Оберіть область і чергу в Налаштуваннях → «Графік відключень». Світло є чи ні застосунок все одно визначає за резервним виходом батареї."))
            head.addView(ui.button("Відкрити налаштування") { startActivity(Intent(this, SettingsActivity::class.java)) }, ui.matchWrap(8))
            content.addView(head, ui.matchWrap(8))
            if (actual != null) {
                val card = ui.card()
                card.addView(ScheduleDaysView(this, barHeightDp = 44).apply { setDays(emptyList(), actual) })
                card.addView(legend(), ui.matchWrap(10))
                content.addView(card, ui.matchWrap(8))
            }
            addExtraSchedules()
            addWeekAndStats(settings)
            return
        }
        val region = OutageRegions.byId(settings.outageRegionId ?: info.regionId)?.name
        head.addView(ui.label(listOfNotNull(region, info.group?.let { "черга $it" }).joinToString(" · ").ifEmpty { "Черга —" }, 16f, Ui.TEXT, true))
        // one muted line: «Львівобленерго · оновлено 12:34 · перевірено 17:50»
        listOfNotNull(
            info.source,
            info.scheduleUpdatedAt?.let { "оновлено ${stamp(it)}" },
            info.fetchedAt?.let { "перевірено ${stamp(it)}" },
        ).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { head.addView(ui.label(it, 11f, Ui.DIM)) }
        val light = LightStatusResolver.resolve(snapshot, preferences.state() == WidgetFetchState.ERROR, now)
        val dayRows = ScheduleDays.days(info, now.toInstant().toEpochMilli())
        // «не опубліковано» / «без відключень» is stated by the «Сьогодні» row below — not repeated here.
        val detail = PowerOutageFormatter.detailBesideHeadline(info, now, light.gridState)
            .takeUnless { it in setOf("Графік не опубліковано", "За графіком без відключень", dayRows[0].windowsText) }
        head.addView(ui.label(listOfNotNull(light.headline, detail).joinToString(" · "), 13f, when (light.kind) {
            LightKind.ON -> Ui.GOOD
            LightKind.OFF -> Ui.AMBER
            else -> Ui.MUTED
        }, true).apply { setPadding(0, ui.dp(8), 0, 0) })
        content.addView(head, ui.matchWrap(8))

        if (info.emergency || info.scheduleUnavailable || info.sourceError != null) {
            val notice = ui.card().apply { background = ui.rounded(android.graphics.Color.rgb(48, 38, 18), ui.dp(18), android.graphics.Color.rgb(120, 92, 32)) }
            notice.addView(ui.label(when {
                info.emergency -> "Аварійні відключення: графік зараз не діє, світло можуть вимкнути будь-коли."
                info.scheduleUnavailable -> PowerOutageFormatter.SCHEDULE_UNAVAILABLE
                else -> "Джерело графіка зараз не відповідає — показано останні збережені дані."
            }, 12f, Ui.AMBER, true))
            content.addView(notice, ui.matchWrap(8))
        }

        val days = ui.card()
        days.addView(ui.title("Сьогодні і завтра", R.drawable.ic_ui_schedule))
        days.addView(ScheduleDaysView(this, barHeightDp = 44).apply { setDays(dayRows, actual, ActualDays.scheduleNowText(info, now)) })
        days.addView(legend(), ui.matchWrap(10))
        content.addView(days, ui.matchWrap(8))
        addExtraSchedules()
        addWeekAndStats(settings)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        refreshButton = ui.button("Оновити графік", filled = true) { refresh() }
        actions.addView(refreshButton, LinearLayout.LayoutParams(0, ui.dp(44), 1f))
        OutageSourceLinks.url(info.sourceId, info.source)?.let { url ->
            actions.addView(ui.button("Сайт джерела") { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } },
                LinearLayout.LayoutParams(0, ui.dp(44), 1f).apply { marginStart = ui.dp(8) })
        }
        content.addView(actions, ui.matchWrap(10))
        content.addView(ui.hint("Графік — лише прогноз джерела. Світло є чи нема застосунок визначає за резервним виходом батареї."), ui.matchWrap(6))
    }

    /**
     * «Світло за 7 днів»: measured light per day (schedules exist only for today/tomorrow). Server mode reads
     * GET /api/light-week (8 days of samples on the server); direct mode — the phone's own 48 h history.
     */
    private fun weekCard(): LinearLayout {
        val card = ui.card()
        card.addView(ui.title("Світло за 7 днів", R.drawable.ic_ui_chart))
        val summary = ui.label("Завантажую…", 12f, Ui.MUTED, true)
        card.addView(summary)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(rows, ui.matchWrap(4))
        val settings = SettingsStore(this).load()
        val direct = settings.mode != ConnectionMode.SERVER
        if (direct) card.addView(ui.hint("Напряму телефон зберігає виміри лише 48 год — повний тиждень видно в режимі сервера."), ui.matchWrap(6))
        if (showcase) { summary.text = "Демо-режим"; return card }
        scope.launch {
            val now = System.currentTimeMillis()
            // the battery used per outage comes from «Статистика» (no energy row when it is unavailable)
            val statsJob = async {
                if (direct) runCatching { withContext(Dispatchers.IO) { DirectEngine.stats(this@ScheduleActivity, settings, now) } }.getOrNull()?.outages
                else (MarstekApiClient(this@ScheduleActivity, settings, SettingsStore(this@ScheduleActivity).token()).fetchStats()
                    as? MarstekApiClient.StatsFetch.Ok)?.report?.outages
            }
            val days: List<WeekDay>? = if (direct) {
                runCatching { withContext(Dispatchers.IO) { DirectEngine.lightWeek(this@ScheduleActivity, settings, now) } }.getOrNull()
                    ?.filter { it.isToday || it.offSeconds + it.onSeconds > 0 }
            } else when (val r = MarstekApiClient(this@ScheduleActivity, settings, SettingsStore(this@ScheduleActivity).token()).fetchLightWeek()) {
                is MarstekApiClient.LightWeekFetch.Ok -> r.days
                MarstekApiClient.LightWeekFetch.NotSupported -> { summary.text = "Оновіть сервер до 1.3.9, щоб бачити тиждень"; return@launch }
                is MarstekApiClient.LightWeekFetch.Failed -> { summary.text = "Не вдалося завантажити (${r.message})"; return@launch }
            }
            if (days.isNullOrEmpty()) { summary.text = "Ще немає вимірів"; return@launch }
            val statsOutages = statsJob.await().orEmpty()
            summary.text = LightWeek.summary(days) ?: "Ще немає вимірів"
            summary.setTextColor(if (days.any { it.offSeconds >= 60 }) ChartColors.ACTUAL_OFF else Ui.MUTED)
            val today = java.time.LocalDate.now(KYIV)
            val density = resources.displayMetrics.density
            rows.removeAllViews()
            days.forEachIndexed { i, day ->
                val head = LinearLayout(this@ScheduleActivity).apply { orientation = LinearLayout.HORIZONTAL }
                head.addView(ui.label(LightWeek.title(day, today), 12f, Ui.TEXT, true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                head.addView(ui.label(LightWeek.totalsText(day), 11f, if (day.offSeconds >= 60) ChartColors.ACTUAL_OFF else Ui.MUTED).apply {
                    gravity = android.view.Gravity.END
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ui.dp(8) })
                rows.addView(head, ui.matchWrap(if (i == 0) 6 else 10))
                val last = i == days.lastIndex
                val tickZone = if (last) kotlin.math.ceil(density * (6f + 10f + 2f)).toInt() else 0
                // outage times above the bar (coral, like «Фактично»), battery used under it
                val outages = WeekOutageLabels.weekDayOutages(day, statsOutages, now)
                val bar = LightWeek.bar(day, now).copy(outageLabels = outages.map { it.segment })
                val view = ActualDayView(this@ScheduleActivity, labels = last, timeLabels = outages.isNotEmpty()).apply {
                    setDay(bar)
                    contentDescription = "${LightWeek.title(day, today)}: ${LightWeek.totalsText(day)}"
                }
                val zone = kotlin.math.ceil(ActualBarPainter.topZone(bar, view.timeLabelPx(), density)).toInt()
                rows.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(16) + tickZone + zone).apply { topMargin = ui.dp(3) })
                if (outages.isNotEmpty()) {
                    // one muted line for outages missing their time label above or their energy label below
                    val missingLine = ui.label("", 10.5f, Ui.MUTED).apply { visibility = View.GONE }
                    val energy = WeekEnergyRowView(this@ScheduleActivity).apply {
                        setOutages(outages)
                        onMissing = { missing ->
                            val text = WeekOutageLabels.weekMissingLine(missing)
                            missingLine.text = text.orEmpty()
                            missingLine.visibility = if (text == null) View.GONE else View.VISIBLE
                        }
                    }
                    rows.addView(energy, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, energy.rowHeightPx()).apply { topMargin = ui.dp(1) })
                    rows.addView(missingLine, ui.matchWrap(1))
                }
            }
        }
        return card
    }

    /** «Світло за 7 днів» + «Статистика», unless Settings → «Тиждень і статистика» is off (default in direct mode). */
    private fun addWeekAndStats(settings: com.doloh.marstekwidget.settings.AppSettings) {
        if (!settings.weekStatsEnabled) return
        content.addView(weekCard(), ui.matchWrap(8))
        content.addView(statsButton(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(44)).apply { topMargin = ui.dp(8) })
    }

    private fun statsButton() = ui.button("Статистика і звіт") { startActivity(Intent(this, StatsActivity::class.java)) }

    private fun legend() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(swatch(Ui.AMBER)); addView(ui.label("відключення", 10f, Ui.MUTED).apply { setPadding(ui.dp(4), 0, ui.dp(12), 0) })
        addView(swatch(android.graphics.Color.argb(150, 245, 183, 46))); addView(ui.label("можливе", 10f, Ui.MUTED).apply { setPadding(ui.dp(4), 0, ui.dp(12), 0) })
        addView(swatch(android.graphics.Color.WHITE)); addView(ui.label("зараз", 10f, Ui.MUTED).apply { setPadding(ui.dp(4), 0, 0, 0) })
    }.let { schedule ->
        // second line: the «Фактично» row colours
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(schedule)
            addView(LinearLayout(this@ScheduleActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, ui.dp(6), 0, 0)
                addView(swatch(ChartColors.ACTUAL_ON)); addView(ui.label("світло було", 10f, Ui.MUTED).apply { setPadding(ui.dp(4), 0, ui.dp(12), 0) })
                addView(swatch(ChartColors.ACTUAL_OFF)); addView(ui.label("не було", 10f, Ui.MUTED).apply { setPadding(ui.dp(4), 0, ui.dp(12), 0) })
                addView(swatch(ChartColors.ACTUAL_NO_DATA, ChartColors.LABEL)); addView(ui.label("немає даних", 10f, Ui.MUTED).apply { setPadding(ui.dp(4), 0, ui.dp(12), 0) })
                addView(swatch(ChartColors.ACTUAL_FUTURE)); addView(ui.label("ще буде", 10f, Ui.MUTED).apply { setPadding(ui.dp(4), 0, 0, 0) })
            })
        }
    }

    private fun swatch(color: Int, stroke: Int = color) = View(this).apply {
        background = ui.rounded(color, ui.dp(2), stroke)
        layoutParams = LinearLayout.LayoutParams(ui.dp(12), ui.dp(8)).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
    }

    private fun refresh() {
        if (refreshing || showcase) return
        refreshing = true
        refreshButton.alpha = 0.5f
        refreshButton.text = "Оновлюю…"
        refreshExtras(force = true)
        scope.launch {
            // own schedule too: the telemetry refresh below fetches it now instead of after the 10-min pause
            withContext(Dispatchers.IO) { runCatching { com.doloh.marstekwidget.data.OutageRepository(this@ScheduleActivity).expire() } }
            try { TelemetryRepository.refreshAndStore(this@ScheduleActivity) } finally {
                refreshing = false
                render()
            }
        }
    }

    /** «12:34» today, «12:34, 25.11» otherwise. */
    private fun stamp(value: String): String = runCatching {
        val t = OffsetDateTime.parse(value).atZoneSameInstant(KYIV)
        t.format(DateTimeFormatter.ofPattern(if (t.toLocalDate() == java.time.LocalDate.now(KYIV)) "HH:mm" else "HH:mm, dd.MM"))
    }.getOrDefault(value)

    private companion object {
        val KYIV: ZoneId = ZoneId.of("Europe/Kyiv")
    }
}

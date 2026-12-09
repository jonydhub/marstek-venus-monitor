package com.doloh.marstekwidget.domain

/**
 * «З мережі 2,1 кВт» — battery charge + the backup load the UPS bypass passes through (status grid_draw).
 * Hero and widget show it only with a pass-through part: charge alone already is the big battery power.
 * Same rules as web app.js gridDrawText (keep in sync).
 */
object GridDrawText {
    private const val NBSP = "\u00A0"

    /** The total when it adds something beyond the battery power: live link, light on, pass-through > 0. */
    fun shownWatts(snapshot: BatterySnapshot?, linkLost: Boolean = false): Double? {
        snapshot ?: return null
        if (linkLost || snapshot.batteryLinkLost) return null
        val through = snapshot.gridDrawPassthroughWatts?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        return snapshot.gridDrawWatts?.takeIf { it.isFinite() && it >= through }
    }

    /** Hero line under the battery state. */
    fun hero(snapshot: BatterySnapshot?, linkLost: Boolean = false): String? =
        shownWatts(snapshot, linkLost)?.let { "З мережі ${WidgetSummaryResolver.formatKw(it)}" }

    /** «Батарея і потоки» tile: any light-on total (charge only / 0 Вт too); null = no light or no data. */
    fun tile(snapshot: BatterySnapshot?, linkLost: Boolean = false): String? {
        snapshot ?: return null
        if (linkLost || snapshot.batteryLinkLost) return null
        return snapshot.gridDrawWatts?.takeIf { it.isFinite() }?.let(WidgetSummaryResolver::formatWatts)
    }

    data class FlowRow(val grid: String, val backup: String, val total: String)

    /**
     * The widget's bottom row with the third value: grid at the start, total centred in the rest, backup at the end
     * (both sides wrap their text). Fits when the three widths + 2 gaps ≤ [availablePx]; otherwise the labels drop
     * their «:» and units step by step («Мережа −498 · Разом 2067 · Резерв +1569»); null = even that does not fit,
     * the total stays hidden so the grid and backup values are never cut.
     */
    fun flowRow(gridW: Double?, backupW: Double?, totalW: Double, availablePx: Float, gapPx: Float, measure: (String) -> Float): FlowRow? {
        val grid = BatteryDisplayFormatter.formatSignedWatts(gridW)
        val backup = BatteryDisplayFormatter.formatSignedWatts(backupW)
        val total = WidgetSummaryResolver.formatWatts(totalW)
        val g = grid.removeSuffix("${NBSP}Вт")
        val b = backup.removeSuffix("${NBSP}Вт")
        return listOf(
            FlowRow("Мережа: $grid", "Резерв: $backup", "Разом: $total"),
            FlowRow("Мережа $g", "Резерв $b", "Разом $total"),
            FlowRow("Мережа $g", "Резерв $b", "Разом ${total.removeSuffix("${NBSP}Вт")}"),
        ).firstOrNull { fits(it, availablePx, gapPx, measure) }
    }

    fun fits(row: FlowRow, availablePx: Float, gapPx: Float, measure: (String) -> Float): Boolean =
        measure(row.grid) + measure(row.backup) + measure(row.total) + 2f * gapPx <= availablePx
}

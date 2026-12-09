package com.doloh.marstekwidget.domain

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hero / tile / widget texts for grid_draw — same hero cases as server WebGridDrawTextTests (app.js gridDrawText). */
class GridDrawTextTest {
    private fun snap(w: Double?, through: Double?, lost: Boolean = false) = BatterySnapshot(
        socPercent = 87, batteryCapacityWh = 4470.0, ratedCapacityWh = 5120.0, temperatureCelsius = 20.0,
        batteryPowerWatts = 498.0, direction = BatteryDirection.CHARGING, etaSeconds = null, collectedAt = null,
        batteryLinkLost = lost, gridDrawWatts = w, gridDrawPassthroughWatts = through)

    private fun String.plain() = replace("\u00A0", " ")

    @Test fun heroKw() = assertEquals("З мережі 2,1 кВт", GridDrawText.hero(snap(2067.0, 1569.0))!!.plain())
    @Test fun heroWatts() = assertEquals("З мережі 600 Вт", GridDrawText.hero(snap(600.0, 600.0))!!.plain())

    @Test fun heroHiddenWithoutPassthroughOrLight() {
        assertNull(GridDrawText.hero(snap(500.0, 0.0)))   // charge only = the big battery number
        assertNull(GridDrawText.hero(snap(0.0, 0.0)))
        assertNull(GridDrawText.hero(snap(null, null)))   // light off / unknown
        assertNull(GridDrawText.hero(snap(2067.0, 1569.0), linkLost = true))
        assertNull(GridDrawText.hero(snap(2067.0, 1569.0, lost = true)))
    }

    @Test fun tileShowsAnyLightOnTotal() {
        assertEquals("2067 Вт", GridDrawText.tile(snap(2067.0, 1569.0))!!.plain())
        assertEquals("500 Вт", GridDrawText.tile(snap(500.0, 0.0))!!.plain())
        assertNull(GridDrawText.tile(snap(null, null)))
    }

    @Test fun parsedFromStatusJson() {
        val root = JSONObject("""{"methods":{"Bat.GetStatus":{"ok":true,"data":{"soc":87}}},
            "grid_draw_w":2067,"grid_draw":{"w":2067,"charge_w":498,"passthrough_w":1569}}""")
        val s = BatterySnapshotParser.parse(root)
        assertEquals(2067.0, s.gridDrawWatts!!, 0.0)
        assertEquals(1569.0, s.gridDrawPassthroughWatts!!, 0.0)
        val none = BatterySnapshotParser.parse(JSONObject("""{"methods":{"Bat.GetStatus":{"ok":true,"data":{"soc":87}}},"grid_draw":null}"""))
        assertNull(none.gridDrawWatts)
    }

    // 6 px per char, 4 px gaps: full 45 chars → 278 px, short 36 → 224 px, shortest 33 → 206 px
    private val measure = { s: String -> s.length * 6f }
    private fun row(px: Float) = GridDrawText.flowRow(-498.0, 1569.0, 2067.0, px, 4f, measure)
        ?.let { it.copy(grid = it.grid.plain(), backup = it.backup.plain(), total = it.total.plain()) }

    @Test fun widgetRowFullLabelsWhenRoomy() =
        assertEquals(GridDrawText.FlowRow("Мережа: −498 Вт", "Резерв: +1569 Вт", "Разом: 2067 Вт"), row(300f))

    @Test fun widgetRowShortLabelsWhenNarrow() {
        assertEquals(GridDrawText.FlowRow("Мережа −498", "Резерв +1569", "Разом 2067 Вт"), row(250f))
        assertEquals(GridDrawText.FlowRow("Мережа −498", "Резерв +1569", "Разом 2067"), row(210f))
        assertTrue(GridDrawText.fits(row(210f)!!, 210f, 4f, measure))
        assertFalse(GridDrawText.fits(row(250f)!!, 210f, 4f, measure))
    }

    @Test fun widgetRowHiddenWhenNothingFits() = assertNull(row(200f))
}

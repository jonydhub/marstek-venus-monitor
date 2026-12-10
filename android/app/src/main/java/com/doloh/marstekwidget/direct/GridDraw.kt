package com.doloh.marstekwidget.direct

import org.json.JSONObject

/** Total power the station takes from the grid now: battery charge + the backup load passed through the UPS bypass. */
data class GridDraw(val watts: Long, val chargeW: Long, val passthroughW: Long) {
    fun toJson(): JSONObject = JSONObject().put("w", watts).put("charge_w", chargeW).put("passthrough_w", passthroughW)
}

/**
 * Port of server history.grid_draw (keep in sync, same cases as test_grid_draw.py). Only while the light is on
 * ([light] == "on" from the light tracker); off / unknown → null. charge = grid → battery (−ongrid, ≥ 10 W);
 * pass-through = the backup draw (offgrid ≥ 10 W) when [BatteryFlowCalculator.measuredAc] leaves it out of the battery
 * flow (grid charging below −50 W or [bypassActive] = the tracker's bypass_now) or [flowMethod] says so; otherwise
 * the battery inverter feeds the backup port → 0. ongrid > 0 adds nothing.
 * Venus E 3.0: −498 / +1569 → 2067 W (Marstek app: Grid 498 W, Backup 1.57 kW). [flowDirection] «discharging» (the battery
 * supplies the load) → null: the grid can't be feeding it (field report: «З мережі 204 Вт» during a real outage).
 */
object GridDrawCalculator {
    fun compute(ongridW: Double?, offgridW: Double?, light: String?, bypassActive: Boolean = false, flowMethod: String? = null,
                flowDirection: String? = null): GridDraw? {
        if (light != "on" || flowDirection == "discharging") return null
        val ongrid = ongridW?.takeIf { it.isFinite() }
        val offgrid = offgridW?.takeIf { it.isFinite() }
        val charge = if (ongrid != null && -ongrid >= BatteryFlowCalculator.MEASURED_MIN_W) -ongrid else 0.0
        val passthrough = flowMethod == "measured_ac_power_bypass" ||
            BatteryFlowCalculator.measuredAc(ongridW, offgridW, bypassActive).second
        val through = if (passthrough && offgrid != null && offgrid >= BatteryFlowCalculator.MEASURED_MIN_W) offgrid else 0.0
        return GridDraw(Math.round(charge + through), Math.round(charge), Math.round(through))
    }
}

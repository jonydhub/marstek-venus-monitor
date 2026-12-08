package com.doloh.marstekwidget.direct

/**
 * «Пропусків до «нема зв'язку»»: one lost UDP answer must not turn the app/widget into «нема зв'язку».
 * Up to [PollConfig.missesBeforeOffline] failed polls in a row return the last good status (its own collected_at,
 * so the UI shows its real age); the next miss — or a last answer that is too old — is a failure.
 */
object MissTolerance {
    const val MIN_MAX_AGE_MS = 10 * 60_000L

    /** How old the last good status may be to stand in for a missed poll: max(10 min, 3 × background interval). */
    fun maxAgeMs(backgroundMin: Int): Long = maxOf(MIN_MAX_AGE_MS, 3L * backgroundMin * 60_000L)

    /**
     * [misses] = failed polls in a row INCLUDING this one. True → show the last good status (stale), false → failed.
     */
    fun useLastGood(misses: Int, limit: Int, lastGoodAtMs: Long?, nowMs: Long, backgroundMin: Int): Boolean {
        if (limit <= 0 || misses > limit || lastGoodAtMs == null || lastGoodAtMs <= 0L) return false
        val age = nowMs - lastGoodAtMs
        return age in 0..maxAgeMs(backgroundMin)
    }

    /** Journal «Немає зв'язку з батареєю» only once the UI shows it: never for misses within the tolerance. */
    fun journalLostAfter(limit: Int, base: Int): Int = maxOf(base, limit + 1)
}

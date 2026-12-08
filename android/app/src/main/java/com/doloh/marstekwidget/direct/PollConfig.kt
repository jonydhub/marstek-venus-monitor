package com.doloh.marstekwidget.direct

/**
 * Direct-mode polling parameters (Settings «Опитування станції»).
 * Defaults wait longer for one answer instead of re-asking: duplicate request copies reboot some Venus E firmwares.
 */
data class PollConfig(
    val foregroundS: Int = 15,
    val backgroundMin: Int = 15,
    val timeoutMs: Int = 4000,
    /** Extra tries after the first one gets no answer (each as a new request id, after [retryPauseMs]). */
    val retries: Int = 0,
    val retryDelayMs: Int = 0,
    val minGapMs: Int = 1000,
    val fullEveryS: Int = 60,
    /** Failed polls in a row that still show the last answer (marked stale); 0 = «нема зв'язку» at the first miss. */
    val missesBeforeOffline: Int = 3,
) {
    val attempts: Int get() = retries + 1
    val foregroundMs: Long get() = foregroundS * 1000L
    val fullEveryMs: Long get() = fullEveryS * 1000L
    /** Never re-send at once: at least 1 s (and the min gap) between a timeout and the retry. */
    val retryPauseMs: Long get() = maxOf(retryDelayMs.toLong(), minGapMs.toLong(), MIN_RETRY_PAUSE_MS)

    fun clamp() = PollConfig(
        foregroundS = foregroundS.coerceIn(FOREGROUND_S),
        backgroundMin = backgroundMin.coerceIn(BACKGROUND_MIN),
        timeoutMs = timeoutMs.coerceIn(TIMEOUT_MS),
        retries = retries.coerceIn(RETRIES),
        retryDelayMs = retryDelayMs.coerceIn(RETRY_DELAY_MS),
        minGapMs = minGapMs.coerceIn(MIN_GAP_MS),
        fullEveryS = fullEveryS.coerceIn(FULL_EVERY_S),
        missesBeforeOffline = missesBeforeOffline.coerceIn(MISSES),
    )

    companion object {
        val DEFAULT = PollConfig()
        val FOREGROUND_S = 5..300
        val BACKGROUND_MIN = 15..360 // WorkManager's periodic minimum is 15 min
        val TIMEOUT_MS = 500..10_000
        val RETRIES = 0..5
        val RETRY_DELAY_MS = 0..10_000
        val MIN_GAP_MS = 0..10_000
        val FULL_EVERY_S = 15..3600
        val MISSES = 0..10
        const val MIN_RETRY_PAUSE_MS = 1000L

        /** prefs `poll.schema`: 2 = defaults timeout 4000 ms / 0 retries (before: 1500 ms / 2 retries). */
        const val SCHEMA = 2
        const val LEGACY_TIMEOUT_MS = 1500
        const val LEGACY_RETRIES = 2

        /**
         * One-time move off the old defaults. Settings saved before schema 2 stored every poll.* key, so the
         * untouched old pair (1500 ms, 2 retries) becomes the new defaults; any value the user changed is kept.
         */
        fun migrate(storedSchema: Int, stored: PollConfig): PollConfig =
            if (storedSchema < SCHEMA && stored.timeoutMs == LEGACY_TIMEOUT_MS && stored.retries == LEGACY_RETRIES)
                stored.copy(timeoutMs = DEFAULT.timeoutMs, retries = DEFAULT.retries)
            else stored
    }
}

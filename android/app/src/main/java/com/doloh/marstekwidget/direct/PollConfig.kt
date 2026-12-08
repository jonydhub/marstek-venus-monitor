package com.doloh.marstekwidget.direct

/** Direct-mode polling parameters (Settings «Опитування станції»). Defaults = the behaviour before they were tunable. */
data class PollConfig(
    val foregroundS: Int = 15,
    val backgroundMin: Int = 15,
    val timeoutMs: Int = 1500,
    /** Extra tries after the first one gets no answer. */
    val retries: Int = 2,
    val retryDelayMs: Int = 0,
    val minGapMs: Int = 1000,
    val fullEveryS: Int = 60,
) {
    val attempts: Int get() = retries + 1
    val foregroundMs: Long get() = foregroundS * 1000L
    val fullEveryMs: Long get() = fullEveryS * 1000L

    fun clamp() = PollConfig(
        foregroundS = foregroundS.coerceIn(FOREGROUND_S),
        backgroundMin = backgroundMin.coerceIn(BACKGROUND_MIN),
        timeoutMs = timeoutMs.coerceIn(TIMEOUT_MS),
        retries = retries.coerceIn(RETRIES),
        retryDelayMs = retryDelayMs.coerceIn(RETRY_DELAY_MS),
        minGapMs = minGapMs.coerceIn(MIN_GAP_MS),
        fullEveryS = fullEveryS.coerceIn(FULL_EVERY_S),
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
    }
}

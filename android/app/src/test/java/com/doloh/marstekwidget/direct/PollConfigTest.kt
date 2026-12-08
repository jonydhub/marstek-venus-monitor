package com.doloh.marstekwidget.direct

import org.junit.Assert.assertEquals
import org.junit.Test

class PollConfigTest {
    @Test
    fun defaultsWaitLongerAndNeverDuplicate() {
        val d = PollConfig.DEFAULT
        assertEquals(15_000L, d.foregroundMs)
        assertEquals(15, d.backgroundMin)
        assertEquals(4000, d.timeoutMs)
        assertEquals(0, d.retries)
        assertEquals(1, d.attempts)
        assertEquals(0, d.retryDelayMs)
        assertEquals(1000, d.minGapMs)
        assertEquals(60_000L, d.fullEveryMs)
        assertEquals(3, d.missesBeforeOffline)
        assertEquals(d, d.clamp())
    }

    @Test
    fun clampsBelowRange() {
        val c = PollConfig(-1, 0, 0, -3, -1, -1, 0, -5).clamp()
        assertEquals(PollConfig(5, 15, 500, 0, 0, 0, 15, 0), c)
    }

    @Test
    fun clampsAboveRange() {
        val c = PollConfig(9999, 9999, 99_999, 99, 99_999, 99_999, 99_999, 99).clamp()
        assertEquals(PollConfig(300, 360, 10_000, 5, 10_000, 10_000, 3600, 10), c)
    }

    @Test
    fun valuesInsideRangeAreKept() {
        val c = PollConfig(30, 60, 2000, 1, 250, 1500, 120, 0)
        assertEquals(c, c.clamp())
        assertEquals(2, c.attempts)
    }

    @Test
    fun retryPauseIsAtLeastOneSecondAndTheMinGap() {
        assertEquals(1000L, PollConfig(retryDelayMs = 0, minGapMs = 0).retryPauseMs)
        assertEquals(3000L, PollConfig(retryDelayMs = 0, minGapMs = 3000).retryPauseMs)
        assertEquals(5000L, PollConfig(retryDelayMs = 5000, minGapMs = 3000).retryPauseMs)
    }

    @Test
    fun untouchedOldDefaultsMigrateToTheNewOnes() {
        val old = PollConfig(timeoutMs = 1500, retries = 2, foregroundS = 60, minGapMs = 3000)
        assertEquals(old.copy(timeoutMs = 4000, retries = 0), PollConfig.migrate(0, old))
    }

    @Test
    fun valuesTheUserChangedSurviveMigration() {
        val zeroRetries = PollConfig(timeoutMs = 1500, retries = 0)
        assertEquals(zeroRetries, PollConfig.migrate(0, zeroRetries))
        val longer = PollConfig(timeoutMs = 2500, retries = 2)
        assertEquals(longer, PollConfig.migrate(0, longer))
    }

    @Test
    fun migrationRunsOnlyBeforeSchema2() {
        val chosen = PollConfig(timeoutMs = 1500, retries = 2)
        assertEquals(chosen, PollConfig.migrate(PollConfig.SCHEMA, chosen))
    }
}

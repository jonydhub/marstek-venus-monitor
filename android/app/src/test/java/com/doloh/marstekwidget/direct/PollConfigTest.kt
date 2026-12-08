package com.doloh.marstekwidget.direct

import org.junit.Assert.assertEquals
import org.junit.Test

class PollConfigTest {
    @Test
    fun defaultsEqualThePreviousHardcodedBehaviour() {
        val d = PollConfig.DEFAULT
        assertEquals(15_000L, d.foregroundMs)
        assertEquals(15, d.backgroundMin)
        assertEquals(1500, d.timeoutMs)
        assertEquals(3, d.attempts)
        assertEquals(0, d.retryDelayMs)
        assertEquals(1000, d.minGapMs)
        assertEquals(60_000L, d.fullEveryMs)
        assertEquals(d, d.clamp())
    }

    @Test
    fun clampsBelowRange() {
        val c = PollConfig(-1, 0, 0, -3, -1, -1, 0).clamp()
        assertEquals(PollConfig(5, 15, 500, 0, 0, 0, 15), c)
    }

    @Test
    fun clampsAboveRange() {
        val c = PollConfig(9999, 9999, 99_999, 99, 99_999, 99_999, 99_999).clamp()
        assertEquals(PollConfig(300, 360, 10_000, 5, 10_000, 10_000, 3600), c)
    }

    @Test
    fun valuesInsideRangeAreKept() {
        val c = PollConfig(30, 60, 2000, 1, 250, 1500, 120)
        assertEquals(c, c.clamp())
        assertEquals(2, c.attempts)
    }
}

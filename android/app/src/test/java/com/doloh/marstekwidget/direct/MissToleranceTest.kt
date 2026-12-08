package com.doloh.marstekwidget.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MissToleranceTest {
    private val now = 10_000_000_000L
    private val minute = 60_000L

    private fun use(misses: Int, limit: Int = 3, lastGoodAgo: Long? = minute, backgroundMin: Int = 15) =
        MissTolerance.useLastGood(misses, limit, lastGoodAgo?.let { now - it }, now, backgroundMin)

    @Test
    fun missesUpToTheLimitShowTheLastGoodStatus() {
        assertTrue(use(1))
        assertTrue(use(2))
        assertTrue(use(3))
    }

    @Test
    fun oneMoreThanTheLimitFails() {
        assertFalse(use(4))
    }

    @Test
    fun zeroLimitIsTheOldBehaviour() {
        assertFalse(use(1, limit = 0))
    }

    @Test
    fun withoutALastGoodStatusItFails() {
        assertFalse(use(1, lastGoodAgo = null))
    }

    @Test
    fun tooOldLastGoodFails() {
        // 3 × 15 min background = 45 min window.
        assertTrue(use(1, lastGoodAgo = 45 * minute))
        assertFalse(use(1, lastGoodAgo = 45 * minute + 1))
        // Short background still allows 10 min.
        assertEquals(10 * minute, MissTolerance.maxAgeMs(1))
        assertEquals(3 * 60 * minute, MissTolerance.maxAgeMs(60))
    }

    @Test
    fun successResetsTheCount() {
        // DirectEngine stores misses = 0 on success; the next miss is the first again.
        var misses = 0
        repeat(3) { misses++; assertTrue(use(misses)) }
        misses = 0 // success
        misses++
        assertTrue(use(misses))
    }

    @Test
    fun journalLosesTheLinkOnlyPastTheTolerance() {
        assertEquals(3, MissTolerance.journalLostAfter(0, 3))
        assertEquals(4, MissTolerance.journalLostAfter(3, 3))
        assertEquals(11, MissTolerance.journalLostAfter(10, 3))
    }
}

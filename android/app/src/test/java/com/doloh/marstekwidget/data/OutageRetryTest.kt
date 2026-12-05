package com.doloh.marstekwidget.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** A failed source is retried after 1 min, a working one every 10 min (own schedule and «Інші графіки» alike). */
class OutageRetryTest {
    @Test fun retryIntervals() {
        assertEquals(60_000L, OutageRepository.intervalAfter(lastFailed = true))
        assertEquals(600_000L, OutageRepository.intervalAfter(lastFailed = false))
    }
}

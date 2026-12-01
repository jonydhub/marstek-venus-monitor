package com.doloh.marstekwidget.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CrashReportTest {
    private fun ms(h: Int, m: Int, s: Int = 0) =
        ZonedDateTime.of(2026, 12, 1, h, m, s, 0, ZoneId.of("Europe/Kyiv")).toInstant().toEpochMilli()

    private val trace = """
        Thread: main
        java.lang.IllegalStateException: View not attached
        	at com.doloh.marstekwidget.ui.MainActivity.render(MainActivity.kt:703)
        	at android.os.Handler.dispatchMessage(Handler.java:99)
    """.trimIndent()

    @Test fun emptyIsNoCrashes() = assertEquals("Збоїв не зафіксовано", CrashReport.summary(emptyList()))

    @Test fun ownAndSystemRecordOfSameCrashMergeKeepingTrace() {
        val own = ExitEntry(ms(20, 15, 3), "Падіння", "версія 1.4.11", trace)
        val sys = ExitEntry(ms(20, 15, 40), "Падіння", "crash", null)
        val anr = ExitEntry(ms(9, 2), "Не відповідає (ANR)", "Input dispatching timed out", "\"main\" prio=5 tid=1 Native")
        val merged = CrashReport.merge(listOf(sys, anr, own))
        assertEquals(listOf(own, anr), merged)
        assertEquals("Збоїв: 2 · останній 01.12 20:15 — падіння", CrashReport.summary(merged))
    }

    @Test fun lineShowsFirstCauseFromTraceElseDescription() {
        assertEquals("01.12 20:15 · Падіння · IllegalStateException: View not attached",
            CrashReport.line(ExitEntry(ms(20, 15), "Падіння", "версія 1.4.11", trace)))
        assertEquals("01.12 09:02 · Не відповідає (ANR) · Input dispatching timed out",
            CrashReport.line(ExitEntry(ms(9, 2), "Не відповідає (ANR)", "Input dispatching timed out", null)))
        val caused = "Thread: worker\njava.lang.RuntimeException: wrap\n\tat a.b(C.kt:1)\nCaused by: java.io.IOException: boom"
        assertEquals("IOException: boom", CrashReport.firstCause(ExitEntry(0, "Падіння", null, caused)))
    }

    @Test fun reportHasHeaderEntriesAndCapsTrace() {
        val long = (1..100).joinToString("\n") { "\tat x.Y.f$it(Y.kt:$it)" }
        val text = CrashReport.report("1.4.12", "samsung SM-S948B · Android 16",
            listOf(ExitEntry(ms(20, 15), "Падіння", "версія 1.4.11", "java.lang.Error: x\n$long")))
        assertTrue(text.startsWith("Marstek Energy 1.4.12 · samsung SM-S948B · Android 16\nЗбоїв: 1"))
        assertTrue(text.contains("— 01.12 20:15 · Падіння · Error: x"))
        assertEquals(CrashReport.MAX_TRACE_LINES, text.lines().count { it.startsWith("\tat ") || it.startsWith("java.lang.Error") })
    }
}

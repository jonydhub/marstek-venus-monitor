package com.doloh.marstekwidget.diag

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.doloh.marstekwidget.BuildConfig
import java.io.File

/**
 * Crash diagnostics without any network or third-party SDK:
 * - [install] records uncaught exceptions (stack trace) to files/crashes/ (last [KEEP]) and then lets Android
 *   handle the crash as before;
 * - [entries] adds Android's own exit history (11+): ANR with the main-thread stack, native crashes, init failures —
 *   the cases Samsung «Обслуговування пристрою» reports as «працює зі збоями».
 * Nothing leaves the phone unless the user copies or shares the report.
 */
object CrashLog {
    private const val DIR = "crashes"
    private const val KEEP = 10
    private const val SEP = "\n---trace---\n"

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { write(app, thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun write(context: Context, thread: Thread, error: Throwable) {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val now = System.currentTimeMillis()
        val trace = "Thread: ${thread.name}\n" + error.stackTraceToString()
        File(dir, "$now.txt").writeText("${BuildConfig.VERSION_NAME}$SEP$trace")
        dir.listFiles()?.sortedByDescending { it.name }?.drop(KEEP)?.forEach { it.delete() }
    }

    private fun own(context: Context): List<ExitEntry> =
        File(context.filesDir, DIR).listFiles()?.mapNotNull { f ->
            val time = f.nameWithoutExtension.toLongOrNull() ?: return@mapNotNull null
            val text = runCatching { f.readText() }.getOrNull() ?: return@mapNotNull null
            val version = text.substringBefore(SEP)
            ExitEntry(time, "Падіння", "версія $version", text.substringAfter(SEP, ""))
        }.orEmpty()

    private fun system(context: Context): List<ExitEntry> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val infos = runCatching { am.getHistoricalProcessExitReasons(context.packageName, 0, 30) }.getOrNull() ?: return emptyList()
        return infos.mapNotNull { info ->
            val kind = when (info.reason) {
                ApplicationExitInfo.REASON_CRASH -> "Падіння"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "Падіння (native)"
                ApplicationExitInfo.REASON_ANR -> "Не відповідає (ANR)"
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Помилка запуску"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Надмірне споживання"
                else -> null
            } ?: return@mapNotNull null
            // ANR: the system keeps the threads dump — the «main» thread section is what matters
            val trace = if (info.reason == ApplicationExitInfo.REASON_ANR) {
                runCatching { info.traceInputStream?.bufferedReader()?.use { mainThread(it.readText()) } }.getOrNull()
            } else null
            ExitEntry(info.timestamp, kind, info.description, trace)
        }
    }

    /** «"main" prio=5 tid=1 …» block of an ANR dump (up to the next blank line). */
    fun mainThread(dump: String): String? {
        val start = dump.indexOf("\"main\"").takeIf { it >= 0 } ?: return dump.lineSequence().take(CrashReport.MAX_TRACE_LINES).joinToString("\n")
        val end = dump.indexOf("\n\n", start).takeIf { it > 0 } ?: dump.length
        return dump.substring(start, end)
    }

    fun entries(context: Context): List<ExitEntry> = CrashReport.merge(own(context) + system(context))

    fun report(context: Context): String =
        CrashReport.report(BuildConfig.VERSION_NAME, "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}", entries(context))
}

package com.doloh.marstekwidget.diag

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One abnormal end of the app process: our own crash record or Android's exit history (ANR, native crash…). */
data class ExitEntry(
    val timeMs: Long,
    /** «Падіння», «Не відповідає (ANR)», «Падіння (native)», «Нестача пам'яті», «Помилка запуску», «Надмірне споживання» (low-memory kills are the system's, not ours — not listed). */
    val kind: String,
    val description: String?,
    val trace: String?,
)

/**
 * «Збої» text for «Про застосунок» and the report Ivan copies to us. Pure (unit-tested): the Android side only
 * collects [ExitEntry]s. Newest first, one line per entry for the screen; the report adds the traces.
 */
object CrashReport {
    const val MAX_TRACE_LINES = 40
    private val clock = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of("Europe/Kyiv"))

    /** Own records and Android's history describe the same crash: keep one per minute+kind, preferring a trace. */
    fun merge(entries: List<ExitEntry>): List<ExitEntry> =
        entries.sortedByDescending { it.timeMs }
            .groupBy { (it.timeMs / 60_000) to it.kind.substringBefore(" (") }
            .map { (_, same) -> same.maxBy { if (it.trace.isNullOrBlank()) 0 else 1 } }
            .sortedByDescending { it.timeMs }

    fun summary(entries: List<ExitEntry>): String =
        if (entries.isEmpty()) "Збоїв не зафіксовано"
        else "Збоїв: ${entries.size} · останній ${clock.format(Instant.ofEpochMilli(entries.first().timeMs))} — ${entries.first().kind.lowercase()}"

    fun line(entry: ExitEntry): String =
        "${clock.format(Instant.ofEpochMilli(entry.timeMs))} · ${entry.kind}" +
            (firstCause(entry)?.let { " · $it" } ?: "")

    /** Root cause «IllegalStateException: …» (last «Caused by:» or the first exception line), else the description. */
    fun firstCause(entry: ExitEntry): String? {
        val lines = entry.trace?.lines()?.map { it.trim() }.orEmpty()
        val root = lines.lastOrNull { it.startsWith("Caused by: ") }?.removePrefix("Caused by: ")
            ?: lines.firstOrNull { it.isNotEmpty() && !it.startsWith("at ") && !it.startsWith("---") && !it.startsWith("Thread:") && !it.startsWith("\"") }
        val fromTrace = root?.let { s -> s.removePrefix("java.lang.").removePrefix("java.io.").removePrefix("kotlin.") }
        return (fromTrace ?: entry.description)?.take(120)?.takeIf { it.isNotBlank() }
    }

    fun report(version: String, device: String, entries: List<ExitEntry>): String = buildString {
        append("Marstek Energy $version · $device\n")
        append(summary(entries)).append('\n')
        entries.forEach { e ->
            append("\n— ").append(line(e)).append('\n')
            e.description?.takeIf { it.isNotBlank() }?.let { append(it).append('\n') }
            e.trace?.lineSequence()?.take(MAX_TRACE_LINES)?.forEach { append(it).append('\n') }
        }
    }.trimEnd()
}

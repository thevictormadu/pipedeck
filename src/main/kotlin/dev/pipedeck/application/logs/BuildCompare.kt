package dev.pipedeck.application.logs

import dev.pipedeck.domain.model.BuildCommit
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.BuildSummary
import dev.pipedeck.domain.ports.CiProvider
import dev.pipedeck.domain.ports.LogEvent
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Comparing two finished builds of a job (decision 104): each side is a short summary (status, timing, commits)
 * followed by its log with values that differ on every run (clock times, durations, long hex ids) masked, so the
 * diff shows what changed rather than when.
 */
object BuildCompare {
    const val MAX_LINES = 50_000
    private const val MAX_CHARS = 32 * 1024 * 1024
    val FETCH_TIMEOUT: Duration = Duration.ofMinutes(2)

    private val ISO = Regex("""\b\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2}(?:[.,]\d+)?(?:Z|[+-]\d{2}:?\d{2})?""")
    private val CLOCK = Regex("""\b\d{1,2}:\d{2}:\d{2}(?:[.,]\d+)?\b""")
    private val DURATION = Regex("""\b\d+(?:\.\d+)?(?:ns|µs|us|ms|s|m|h)(?:\d+(?:\.\d+)?(?:ms|s|m))*\b""")
    private val HEX = Regex("""\b[0-9a-f]{32,}\b""")

    /** [line] with run-specific values masked: `‹time›`, `‹duration›`, `‹id›`. */
    fun normalize(line: String): String = line
        .replace(ISO, "‹time›").replace(CLOCK, "‹time›")
        .replace(HEX, "‹id›")
        .replace(DURATION, "‹duration›")

    /** The build a failure is most usefully compared with: the last success before it, else the build before it. */
    fun baseline(target: BuildSummary, history: List<BuildSummary>): BuildSummary? {
        val older = history.filter { it.key != target.key && it.status.isCompleted && before(it, target) }
            .sortedByDescending { it.key.number.toDoubleOrNull() ?: 0.0 }
        return if (target.status != BuildStatus.SUCCEEDED) older.firstOrNull { it.status == BuildStatus.SUCCEEDED } ?: older.firstOrNull()
        else older.firstOrNull()
    }

    /** Other finished builds of the job to choose from, newest first. */
    fun choices(target: BuildSummary, history: List<BuildSummary>): List<BuildSummary> =
        history.filter { it.key != target.key && it.status.isCompleted }.sortedByDescending { it.key.number.toDoubleOrNull() ?: 0.0 }

    private fun before(a: BuildSummary, b: BuildSummary): Boolean {
        val x = a.key.number.toDoubleOrNull(); val y = b.key.number.toDoubleOrNull()
        return if (x != null && y != null) x < y else (a.startedAt ?: Instant.MIN) < (b.startedAt ?: Instant.MAX)
    }

    /** "#12 succeeded" for diff side titles. */
    fun label(b: BuildSummary): String = "${b.key.title} ${b.status.label.lowercase()}"

    /** The text of one side: summary lines, a blank line, then the (masked) log. */
    fun document(b: BuildSummary, commits: List<BuildCommit>?, log: List<String>, truncated: Boolean, mask: Boolean, zone: ZoneId = ZoneId.systemDefault()): String = buildString {
        val clock = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(zone)
        append("# ").append(label(b)).append('\n')
        b.startedAt?.let { append("# started ").append(clock.format(it)).append('\n') }
        b.duration(b.finishedAt ?: Instant.now())?.let { append("# took ").append(format(it)).append('\n') }
        when {
            commits == null -> append("# commits: not available (turn on build commits in settings)\n")
            commits.isEmpty() -> append("# commits: none\n")
            else -> commits.forEach { c ->
                append("# ").append(c.input).append(": ").append(c.sha.take(12))
                c.label?.let { append(' ').append(it) }
                c.message?.lineSequence()?.firstOrNull()?.let { append("  ").append(it.take(100)) }
                append('\n')
            }
        }
        if (mask) append("# times, durations and long hex ids below are masked\n")
        if (truncated) append("# only the first $MAX_LINES lines are compared\n")
        append('\n')
        log.forEach { append(if (mask) normalize(it) else it).append('\n') }
    }

    private fun format(d: Duration): String {
        val s = d.seconds
        return if (s >= 3600) "%dh %02dm".format(s / 3600, s % 3600 / 60) else if (s >= 60) "%dm %02ds".format(s / 60, s % 60) else "${s}s"
    }

    data class Log(val lines: List<String>, val truncated: Boolean, val problem: String?)

    /** Reads a finished build's whole log as plain lines (ANSI removed), within [FETCH_TIMEOUT]. */
    suspend fun fetch(provider: CiProvider, b: BuildSummary): Log {
        val raw = StringBuilder()
        var problem: String? = null
        var truncated = false
        val done = withTimeoutOrNull(FETCH_TIMEOUT.toMillis()) {
            try {
                provider.logs(b.key).events.collect { e ->
                    when (e) {
                        is LogEvent.Chunk -> if (raw.length < MAX_CHARS) raw.append(e.text) else truncated = true
                        LogEvent.Completed -> {}
                        is LogEvent.Disconnected -> problem = e.reason
                        is LogEvent.Unavailable -> problem = e.reason
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                problem = "The log could not be read (${e.javaClass.simpleName})."
            }
            true
        }
        if (done == null) problem = "Reading the log took longer than ${FETCH_TIMEOUT.toMinutes()} minutes."
        val lines = split(Ansi.parse(raw.toString()).text)
        return Log(lines.take(MAX_LINES), truncated || lines.size > MAX_LINES, problem)
    }

    internal fun split(text: String): List<String> {
        val out = text.split(Regex("\r\n|\n|\r"))
        return if (out.lastOrNull() == "") out.dropLast(1) else out
    }
}

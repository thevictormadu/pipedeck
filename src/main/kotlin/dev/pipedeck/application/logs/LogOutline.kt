package dev.pipedeck.application.logs

/**
 * Steps of a `fly watch` log, built line by line (decision 101). Fly prints no step names, only bold markers:
 * `initializing`, `selected worker: W`, `initializing check: R`, `running CMD`, and the build result. A step starts at
 * `initializing` or `selected worker` once the current step has output; it is named after its `running` line, or else
 * its first line of output. Each step lists its first error-looking line ([LogSearch.ERROR_LINE]) and counts the rest.
 * Line numbers are absolute (counting lines dropped from memory), so they also address the full log on disk.
 */
class LogOutline(private val maxEntries: Int = MAX_ENTRIES) {
    enum class Kind { STEP, ERROR, RESULT }

    data class Entry(
        val line: Long,
        val kind: Kind,
        val text: String,
        /** Steps: error-looking lines in the step. */
        val errors: Int = 0,
        /** Steps: the worker it ran on, when fly said. */
        val worker: String? = null,
        /** Results: whether the build did not succeed. */
        val problem: Boolean = false,
    )

    private val entries = ArrayList<Entry>()
    private var step = -1
    private var stepHasOutput = false
    private var stepNamed = false
    private var stepErrorListed = false

    val size: Int get() = entries.size

    fun entries(): List<Entry> = entries.toList()

    fun reset() {
        entries.clear(); step = -1; stepHasOutput = false; stepNamed = false; stepErrorListed = false
    }

    /** [n] is the line's number in the whole log (0-based). */
    fun add(line: String, spans: List<StyleSpan>, n: Long) {
        val start = TIMESTAMP.find(line)?.takeIf { it.range.first == 0 }?.let { it.range.last + 1 } ?: 0
        val body = line.substring(start).trim()
        if (body.isEmpty()) return
        val at = line.indexOf(body.first(), start)
        val marker = spans.any { it.style.bold && it.start <= at && it.end > at }
        when {
            marker && (body == "initializing" || body.startsWith("selected worker:")) -> {
                val worker = body.substringAfter("selected worker:", "").trim().ifEmpty { null }
                if (step < 0 || stepHasOutput) startStep(n, null, worker)
                else if (worker != null) entries[step] = entries[step].copy(worker = worker)
            }
            marker && body.startsWith("initializing check:") -> {
                startStep(n, "check " + body.substringAfter("initializing check:").trim(), null)
                stepNamed = true
            }
            marker && body.startsWith("running ") -> {
                if (step < 0) startStep(n, null, null)
                entries[step] = entries[step].copy(text = shorten(body))
                stepNamed = true; stepHasOutput = true
            }
            marker && body in RESULTS -> add(Entry(n, Kind.RESULT, body, problem = body != "succeeded"))
            else -> {
                if (step >= 0) {
                    if (!stepNamed && !stepHasOutput) entries[step] = entries[step].copy(text = shorten(body))
                    stepHasOutput = true
                }
                if (LogSearch.ERROR_LINE.containsMatchIn(body)) {
                    if (step >= 0) entries[step] = entries[step].copy(errors = entries[step].errors + 1)
                    if (step < 0 || !stepErrorListed) { add(Entry(n, Kind.ERROR, shorten(body))); stepErrorListed = true }
                }
            }
        }
    }

    private fun startStep(line: Long, name: String?, worker: String?) {
        if (entries.size >= maxEntries) return
        entries += Entry(line, Kind.STEP, name ?: "step", worker = worker)
        step = entries.lastIndex
        stepHasOutput = false; stepNamed = false; stepErrorListed = false
    }

    private fun add(e: Entry) { if (entries.size < maxEntries) entries += e }

    private fun shorten(s: String) = if (s.length <= MAX_TEXT) s else s.take(MAX_TEXT - 1) + "…"

    companion object {
        const val MAX_ENTRIES = 2_000
        const val MAX_TEXT = 100
        private val TIMESTAMP = Regex("""^\d\d:\d\d:\d\d\s+""")
        private val RESULTS = setOf("succeeded", "failed", "errored", "aborted")
    }
}

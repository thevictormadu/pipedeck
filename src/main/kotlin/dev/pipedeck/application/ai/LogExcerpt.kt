package dev.pipedeck.application.ai

/**
 * The part of a log that is sent (decision 76): windows around error-looking lines plus the last lines, merged, with
 * omission markers, within a byte budget. The tail is always kept; older error windows are dropped first.
 */
object LogExcerpt {
    const val WINDOW = 20
    const val TAIL = 300
    const val MAX_BYTES = 60_000
    const val MAX_LINE = 2_000

    data class Excerpt(val text: String, val sentLines: Int, val totalLines: Int) {
        val bytes: Int get() = text.toByteArray(Charsets.UTF_8).size
        val complete: Boolean get() = sentLines == totalLines
    }

    fun build(lines: List<String>, errorLines: List<Int>, window: Int = WINDOW, tail: Int = TAIL, maxBytes: Int = MAX_BYTES): Excerpt {
        val n = lines.size
        if (n == 0) return Excerpt("", 0, 0)
        val shown = lines.map { if (it.length > MAX_LINE) it.take(MAX_LINE) + " … [line truncated]" else it }
        val cost = IntArray(n) { shown[it].toByteArray(Charsets.UTF_8).size + 1 }
        val keep = BooleanArray(n)
        var used = 0
        fun take(i: Int): Boolean {
            if (keep[i]) return true
            if (used + cost[i] > maxBytes) return false
            keep[i] = true; used += cost[i]; return true
        }
        // Tail first, newest line first, so the end of the log always survives the budget.
        for (i in n - 1 downTo maxOf(0, n - tail)) if (!take(i)) break
        // Then error windows, newest first.
        for (e in errorLines.filter { it in 0 until n }.distinct().sortedDescending()) {
            val range = maxOf(0, e - window)..minOf(n - 1, e + window)
            if (range.count { !keep[it] }.let { missing -> missing == 0 }) continue
            val needed = range.filter { !keep[it] }.sumOf { cost[it] }
            if (used + needed > maxBytes) {
                // Not enough room for the window: keep at least the error line itself.
                take(e); continue
            }
            range.forEach { take(it) }
        }
        val out = StringBuilder()
        var skipped = 0
        var sent = 0
        for (i in 0 until n) {
            if (keep[i]) {
                if (skipped > 0) { out.append("… ").append(skipped).append(" lines omitted …\n"); skipped = 0 }
                out.append(shown[i]).append('\n'); sent++
            } else skipped++
        }
        if (skipped > 0) out.append("… ").append(skipped).append(" lines omitted …\n")
        return Excerpt(out.toString(), sent, n)
    }
}

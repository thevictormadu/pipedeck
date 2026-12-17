package dev.pipedeck.application.logs

import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

data class SearchResult(
    val matches: List<IntRange>,
    /** More matches exist than were collected, or the time budget ran out. */
    val truncated: Boolean = false,
    val error: String? = null,
)

/** Search with hard limits so hostile logs or patterns cannot hang the IDE. */
object LogSearch {
    const val MAX_QUERY_LENGTH = 200
    const val MAX_MATCHES = 2_000
    const val DEFAULT_BUDGET_MS = 250L

    val ERROR_LINE: Regex = Regex("""(?i)\b(error|exception|fatal|panic|failed|failure|refused)\b""")

    fun find(
        text: CharSequence,
        query: String,
        caseSensitive: Boolean,
        regex: Boolean,
        budgetMs: Long = DEFAULT_BUDGET_MS,
    ): SearchResult {
        if (query.isEmpty()) return SearchResult(emptyList())
        if (query.length > MAX_QUERY_LENGTH) return SearchResult(emptyList(), error = "Query too long")
        val flags = if (caseSensitive) 0 else Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
        val pattern = try {
            if (regex) Pattern.compile(query, flags) else Pattern.compile(Pattern.quote(query), flags)
        } catch (e: PatternSyntaxException) {
            return SearchResult(emptyList(), error = "Invalid regular expression")
        }
        val matches = ArrayList<IntRange>()
        val deadline = System.nanoTime() + budgetMs * 1_000_000
        return try {
            val m = pattern.matcher(DeadlineCharSequence(text, deadline))
            var truncated = false
            while (m.find()) {
                if (m.end() > m.start()) matches += m.start() until m.end()
                if (matches.size >= MAX_MATCHES) {
                    truncated = true; break
                }
            }
            SearchResult(matches, truncated)
        } catch (e: SearchTimeout) {
            SearchResult(matches, truncated = true, error = "Search stopped: too slow")
        }
    }

    /** Zero-based indices of lines that look like errors, based on obvious text only. */
    fun errorLines(lines: List<String>): List<Int> = lines.indices.filter { ERROR_LINE.containsMatchIn(lines[it]) }

    private class SearchTimeout : RuntimeException(null, null, false, false)

    private class DeadlineCharSequence(private val inner: CharSequence, private val deadline: Long) : CharSequence {
        private var counter = 0
        override val length: Int get() = inner.length
        override fun get(index: Int): Char {
            if ((++counter and 0x3FFF) == 0 && System.nanoTime() > deadline) throw SearchTimeout()
            return inner[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            DeadlineCharSequence(inner.subSequence(startIndex, endIndex), deadline)

        override fun toString(): String = inner.toString()
    }
}

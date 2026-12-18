package dev.pipedeck.application.logs

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Bounded, thread-safe log store. Text is untrusted: escape sequences and control characters are stripped (never
 * interpreted); ANSI colour codes are kept only as display [StyleSpan]s beside the plain text. Over-long lines are cut
 * and the oldest lines are evicted when a cap is reached.
 */
class LogBuffer(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxLineLength: Int = MAX_LINE_LENGTH,
) {
    /** [styles] has one entry per [added] line (empty when the line is plain). */
    data class Drain(
        val added: List<String>, val droppedFromHead: Int, val epoch: Int, val styles: List<List<StyleSpan>> = emptyList(),
        /** Line number of `added[0]` counted from the start of the log (since the last clear), dropped lines included. */
        val firstLine: Long = 0,
    ) {
        fun stylesOf(index: Int): List<StyleSpan> = styles.getOrNull(index).orEmpty()
    }

    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private val lineStyles = ArrayDeque<List<StyleSpan>>()
    private var style = AnsiStyle.PLAIN
    private var pendingStyles = ArrayList<List<StyleSpan>>()
    private var pending = StringBuilder()
    private var bytes = 0L
    private var pendingAdded = ArrayList<String>()
    private var pendingDropped = 0
    private var epoch = 0
    private var linesSinceClear = 0L

    var totalDropped = 0L
        private set
    val truncated: Boolean get() = synchronized(lock) { totalDropped > 0 || anyLineCut }
    private var anyLineCut = false

    val lineCount: Int get() = synchronized(lock) { lines.size }

    private var spill: LogSpill? = null

    /** Keep the whole log in [s] once lines start being dropped (decision 101). Call before any text arrives. */
    fun spillTo(s: LogSpill) = synchronized(lock) { spill = s }

    /** The whole log on disk, when lines were dropped from memory and the copy could be written. */
    fun fullLog(): LogSpill.Info? = synchronized(lock) { spill?.info() }

    val spillFailure: String? get() = synchronized(lock) { spill?.failure }

    /** Deletes the on-disk copy for good (the log tab closed). */
    fun discardSpill() = synchronized(lock) { spill?.close() }

    fun append(chunk: String) {
        synchronized(lock) {
            pending.append(chunk)
            var start = 0
            val s = pending
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\r' && i == s.length - 1) break
                if (c == '\n' || c == '\r') {
                    addLine(s.substring(start, i))
                    if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') i++
                    start = i + 1
                }
                i++
            }
            // A chunk-final '\r' stays pending: it may be the first half of '\r\n'.
            pending = StringBuilder(s.substring(start))
        }
    }

    /** Completes a trailing partial line, e.g. when the stream ends. */
    fun flush() {
        synchronized(lock) {
            if (pending.isNotEmpty()) addLine(pending.toString().trimEnd('\r'))
            pending = StringBuilder()
        }
    }

    fun clear() {
        synchronized(lock) {
            spill?.reset()
            lines.clear(); lineStyles.clear(); style = AnsiStyle.PLAIN
            pending = StringBuilder(); bytes = 0; pendingAdded = ArrayList(); pendingStyles = ArrayList(); pendingDropped = 0; epoch++; linesSinceClear = 0
        }
    }

    /** Returns changes since the previous drain; [Drain.epoch] changes when the buffer was cleared. */
    fun drain(): Drain = synchronized(lock) {
        val d = Drain(pendingAdded, pendingDropped, epoch, pendingStyles, linesSinceClear - pendingAdded.size)
        pendingAdded = ArrayList(); pendingStyles = ArrayList(); pendingDropped = 0
        d
    }

    /** All retained lines as one drain, discarding pending changes; lets a new viewer start from the full buffer. */
    fun resync(): Drain = synchronized(lock) {
        pendingAdded = ArrayList(); pendingStyles = ArrayList(); pendingDropped = 0
        Drain(lines.toList(), 0, epoch, lineStyles.toList(), linesSinceClear - lines.size)
    }

    fun snapshot(): List<String> = synchronized(lock) { lines.toList() }

    private fun addLine(raw: String) {
        val parsed = Ansi.parse(raw, style)
        style = parsed.endStyle
        var line = parsed.text
        var spans = parsed.spans
        if (line.length > maxLineLength) {
            line = line.substring(0, maxLineLength) + TRUNCATION_MARK
            spans = spans.filter { it.start < maxLineLength }.map { if (it.end > maxLineLength) it.copy(end = maxLineLength) else it }
            anyLineCut = true
        }
        lines.addLast(line)
        lineStyles.addLast(spans)
        linesSinceClear++
        pendingAdded.add(line)
        pendingStyles.add(spans)
        bytes += utf8Length(line) + 1
        spill?.takeIf { it.active }?.write(line)
        while (lines.size > maxLines || (bytes > maxBytes && lines.size > 1)) {
            // First drop: the retained lines (the whole log so far) start the disk copy.
            spill?.let { if (!it.active && it.path == null) it.begin(lines) }
            val removed = lines.removeFirst()
            lineStyles.removeFirst()
            bytes -= utf8Length(removed) + 1
            totalDropped++
            pendingDropped++
        }
    }

    companion object {
        const val DEFAULT_MAX_LINES = 10_000
        const val DEFAULT_MAX_BYTES = 5L * 1024 * 1024
        const val MAX_LINE_LENGTH = 8_192
        const val TRUNCATION_MARK = " … [line truncated]"

        fun sanitize(s: String): String = Ansi.parse(s).text

        private fun utf8Length(s: String): Int {
            var n = 0
            var i = 0
            while (i < s.length) {
                val c = s[i]
                n += when {
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    Character.isHighSurrogate(c) -> { i++; 4 }
                    else -> 3
                }
                i++
            }
            return n
        }
    }
}

/** Decodes a byte stream to text without corrupting multi-byte characters split across chunks. */
class Utf8ChunkDecoder {
    private val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var carry = ByteArray(0)

    fun decode(chunk: ByteArray, endOfInput: Boolean = false): String {
        val input = ByteBuffer.wrap(carry + chunk)
        val out = CharBuffer.allocate(input.remaining() + 1)
        decoder.decode(input, out, endOfInput)
        carry = ByteArray(input.remaining()).also { input.get(it) }
        out.flip()
        return out.toString()
    }
}

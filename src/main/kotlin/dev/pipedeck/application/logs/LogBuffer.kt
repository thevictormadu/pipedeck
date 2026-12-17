package dev.pipedeck.application.logs

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Bounded, thread-safe log store. Text is untrusted: ANSI/OSC escape sequences and control characters are stripped
 * (never interpreted), over-long lines are cut and the oldest lines are evicted when a cap is reached.
 */
class LogBuffer(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxLineLength: Int = MAX_LINE_LENGTH,
) {
    data class Drain(val added: List<String>, val droppedFromHead: Int, val epoch: Int)

    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private var pending = StringBuilder()
    private var bytes = 0L
    private var pendingAdded = ArrayList<String>()
    private var pendingDropped = 0
    private var epoch = 0

    var totalDropped = 0L
        private set
    val truncated: Boolean get() = synchronized(lock) { totalDropped > 0 || anyLineCut }
    private var anyLineCut = false

    val lineCount: Int get() = synchronized(lock) { lines.size }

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
            lines.clear(); pending = StringBuilder(); bytes = 0; pendingAdded = ArrayList(); pendingDropped = 0; epoch++
        }
    }

    /** Returns changes since the previous drain; [Drain.epoch] changes when the buffer was cleared. */
    fun drain(): Drain = synchronized(lock) {
        val d = Drain(pendingAdded, pendingDropped, epoch)
        pendingAdded = ArrayList(); pendingDropped = 0
        d
    }

    /** All retained lines as one drain, discarding pending changes; lets a new viewer start from the full buffer. */
    fun resync(): Drain = synchronized(lock) {
        pendingAdded = ArrayList(); pendingDropped = 0
        Drain(lines.toList(), 0, epoch)
    }

    fun snapshot(): List<String> = synchronized(lock) { lines.toList() }

    private fun addLine(raw: String) {
        var line = sanitize(raw)
        if (line.length > maxLineLength) {
            line = line.substring(0, maxLineLength) + TRUNCATION_MARK
            anyLineCut = true
        }
        lines.addLast(line)
        pendingAdded.add(line)
        bytes += utf8Length(line) + 1
        while (lines.size > maxLines || (bytes > maxBytes && lines.size > 1)) {
            val removed = lines.removeFirst()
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

        private val CSI = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")
        private val OSC = Regex("\u001B\\][^\u0007\u001B]*(\u0007|\u001B\\\\)?")
        private val OTHER_ESC = Regex("\u001B[@-Z\\\\-_]")
        private val CONTROL = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]")

        fun sanitize(s: String): String {
            if (s.none { it.code < 0x20 || it.code == 0x7F }) return s
            return s.replace(OSC, "").replace(CSI, "").replace(OTHER_ESC, "").replace(CONTROL, "")
        }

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

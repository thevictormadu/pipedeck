package dev.pipedeck.application.logs

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

/**
 * Display-only formatting of structured log lines. A line counts as JSON when, after an optional short prefix without
 * braces (such as a kubectl `--timestamps` time), it is a complete JSON object or array. Nothing is ever re-ordered or
 * dropped: a line that does not parse is shown exactly as received.
 */
object LogFormat {
    enum class Kind(val label: String) { JSON("JSON"), PLAIN("plain text") }

    private const val MAX_PREFIX = 48
    private const val MAX_LINE = 256 * 1024
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create()

    /** JSON when at least a third of the non-blank sampled lines are JSON (structured logs often mix in plain lines). */
    fun detect(lines: List<String>, sample: Int = 200): Kind {
        val nonBlank = lines.asSequence().filter { it.isNotBlank() }.take(sample).toList()
        if (nonBlank.isEmpty()) return Kind.PLAIN
        val json = nonBlank.count { parse(it) != null }
        return if (json > 0 && json * 3 >= nonBlank.size) Kind.JSON else Kind.PLAIN
    }

    /** The line as one or more display lines: pretty-printed JSON keeps its prefix on the first line. */
    fun pretty(line: String): List<String> {
        val (prefix, element) = parse(line) ?: return listOf(line)
        val out = gson.toJson(element).lines()
        return if (prefix.isEmpty()) out else listOf(prefix + out.first()) + out.drop(1)
    }

    enum class TokenKind { KEY, STRING, NUMBER, KEYWORD }

    /** A token range in the text passed to [tokens]. */
    data class Token(val start: Int, val end: Int, val kind: TokenKind)

    /**
     * Tokens of pretty-printed JSON for colouring: a string followed by `:` is a key. Scans the text as JSON only, so
     * pass just the JSON part (not a timestamp prefix or plain lines).
     */
    fun tokens(json: String): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        while (i < json.length) {
            val c = json[i]
            when {
                c == '"' -> {
                    var j = i + 1
                    while (j < json.length && json[j] != '"' && json[j] != '\n') j += if (json[j] == '\\') 2 else 1
                    val end = minOf(j + 1, json.length)
                    var k = end
                    while (k < json.length && json[k] == ' ') k++
                    out += Token(i, end, if (k < json.length && json[k] == ':') TokenKind.KEY else TokenKind.STRING)
                    i = end
                }
                c == '-' || c.isDigit() -> {
                    var j = i + 1
                    while (j < json.length && (json[j].isDigit() || json[j] in ".eE+-")) j++
                    out += Token(i, j, TokenKind.NUMBER); i = j
                }
                json.startsWith("true", i) || json.startsWith("null", i) -> { out += Token(i, i + 4, TokenKind.KEYWORD); i += 4 }
                json.startsWith("false", i) -> { out += Token(i, i + 5, TokenKind.KEYWORD); i += 5 }
                else -> i++
            }
        }
        return out
    }

    private fun parse(line: String): Pair<String, com.google.gson.JsonElement>? {
        if (line.length > MAX_LINE) return null
        val end = line.trimEnd()
        // kubectl --prefix ("[pod/NAME/CONTAINER] ") comes before any timestamp; it is part of the prefix, not JSON.
        val skip = if (end.startsWith("[pod/")) end.indexOf("] ").let { if (it < 0) return null else it + 2 } else 0
        val start = end.indexOfFirst(skip) { it == '{' || it == '[' }
        if (start < 0 || start - skip > MAX_PREFIX) return null
        val last = end.last()
        if (!(end[start] == '{' && last == '}') && !(end[start] == '[' && last == ']')) return null
        val text = end.substring(start)
        // JsonParser is lenient ("[INFO]" would parse); a default JsonReader is strict, so validate with it first.
        return runCatching {
            JsonReader(StringReader(text)).use { r -> r.skipValue(); if (r.peek() != JsonToken.END_DOCUMENT) return null }
            val element = JsonParser.parseString(text)
            if (!element.isJsonObject && !element.isJsonArray) null else line.substring(0, start) to element
        }.getOrNull()
    }
}

private inline fun String.indexOfFirst(from: Int, predicate: (Char) -> Boolean): Int {
    for (i in from until length) if (predicate(this[i])) return i
    return -1
}

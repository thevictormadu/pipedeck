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

    private fun parse(line: String): Pair<String, com.google.gson.JsonElement>? {
        if (line.length > MAX_LINE) return null
        val end = line.trimEnd()
        val start = end.indexOfFirst { it == '{' || it == '[' }
        if (start < 0 || start > MAX_PREFIX) return null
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

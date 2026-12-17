package dev.pipedeck.application.correlation

import java.io.File

/** A source location mentioned in a log line: [start]..[end] is the text to link, [line] is 1-based. */
data class SourceRef(val start: Int, val end: Int, val path: String, val line: Int)

/**
 * Finds source locations in untrusted log text and maps them to local files only when exactly one existing file under
 * the project's roots matches (decision 54). Never follows URLs; bare file names (no folder) are not linked.
 */
object SourceLinks {
    private const val PATH = """(?:[A-Za-z]:)?[\w.@+\-/\\]*[/\\][\w.@+\-]+\.[A-Za-z0-9]{1,8}"""
    private val PATTERNS = listOf(
        // .NET: "at Ns.Type.Method() in /src/App/File.cs:line 42"
        Regex("""\bin ($PATH):line (\d+)"""),
        // Python: File "/app/pkg/mod.py", line 12
        Regex("""File "($PATH)", line (\d+)"""),
        // Compilers, Go, Node, test runners: path/File.ext:12 or :12:5, (12,5) for MSBuild
        Regex("""(?<![\w:/])(?:file://)?($PATH)(?::(\d+)(?::\d+)?|\((\d+),\d+\))"""),
    )
    const val MAX_LINE_LENGTH = 2_000
    /** Each candidate is a suffix of at least this many path parts, so "Program.cs" alone is never guessed. */
    const val MIN_PARTS = 2

    fun find(text: String): List<SourceRef> {
        if (text.length > MAX_LINE_LENGTH) return emptyList()
        val out = mutableListOf<SourceRef>()
        for (re in PATTERNS) for (m in re.findAll(text)) {
            val g = m.groups[1] ?: continue
            if (out.any { g.range.first <= it.end && it.start <= g.range.last }) continue
            val tokenStart = text.lastIndexOfAny(charArrayOf(' ', '\t', '"', '\'', '(', '<', '['), g.range.first - 1) + 1
            val prefix = text.substring(tokenStart, g.range.first)
            if ("://" in prefix && !prefix.endsWith("file://")) continue
            val line = (2 until m.groups.size).firstNotNullOfOrNull { m.groups[it]?.value?.toIntOrNull() } ?: continue
            if (line < 1) continue
            out += SourceRef(g.range.first, m.range.last + 1, g.value, line)
        }
        return out.sortedBy { it.start }
    }

    /**
     * Maps a build path (often a container path such as /tmp/build/1a2b/repo/src/App/File.cs) to one local file: the
     * longest path suffix that exists under some root, if exactly one root has it. Absolute paths that already exist
     * inside a root are used as is.
     */
    fun resolve(path: String, roots: List<File>, exists: (File) -> Boolean = File::isFile): File? {
        val norm = path.replace('\\', '/')
        val parts = norm.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.size < MIN_PARTS || parts.any { it == ".." }) return null
        val distinctRoots = roots.map { it.absoluteFile }.distinct()
        File(norm).takeIf { it.isAbsolute }?.let { abs ->
            if (distinctRoots.any { abs.path.startsWith(it.path + File.separator) } && exists(abs)) return abs
        }
        for (n in parts.size downTo MIN_PARTS) {
            val rel = parts.takeLast(n).joinToString(File.separator)
            val hits = distinctRoots.map { File(it, rel) }.filter(exists).distinct()
            if (hits.size == 1) return hits[0]
            if (hits.size > 1) return null
        }
        return null
    }
}

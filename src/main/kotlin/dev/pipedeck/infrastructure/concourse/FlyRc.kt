package dev.pipedeck.infrastructure.concourse

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** One `fly login` target from ~/.flyrc. [toString] never includes the token. */
class FlyRcTarget(val name: String, val api: String, val team: String, val tokenType: String?, internal val token: String?,
                  val insecure: Boolean, val caCert: String?) {
    override fun toString() = "FlyRcTarget($name, $api, $team, token=${if (token.isNullOrEmpty()) "none" else "***"})"
}

/**
 * Minimal reader for the ~/.flyrc that Fly writes (YAML: `targets:` → name → `api`, `team`, `insecure`, `ca_cert`,
 * `token: {type, value}`). Only that shape is read; anything else is ignored. Pure; the file is read by [load].
 */
object FlyRc {
    fun path(): Path = Paths.get(System.getProperty("user.home"), ".flyrc")

    fun load(path: Path = path()): Map<String, FlyRcTarget> =
        if (Files.isRegularFile(path) && Files.size(path) < 1_000_000) parse(Files.readString(path)) else emptyMap()

    fun parse(text: String): Map<String, FlyRcTarget> {
        val lines = text.replace("\r\n", "\n").split('\n')
        val out = LinkedHashMap<String, FlyRcTarget>()
        var i = 0
        var inTargets = false
        var targetIndent = -1
        var name: String? = null
        var fields = HashMap<String, String>()
        fun flush() {
            val n = name ?: return
            val api = fields["api"]
            if (!api.isNullOrBlank()) out[n] = FlyRcTarget(n, api, fields["team"].orEmpty(), fields["token.type"], fields["token.value"],
                fields["insecure"] == "true", fields["ca_cert"])
            name = null; fields = HashMap()
        }
        var section: String? = null
        var sectionIndent = -1
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) { i++; continue }
            val indent = line.length - line.trimStart().length
            val m = KEY.matchEntire(trimmed)
            if (indent == 0) {
                flush()
                inTargets = m?.groupValues?.get(1) == "targets"
                targetIndent = -1
                i++; continue
            }
            if (!inTargets || m == null) { i++; continue }
            val key = unquote(m.groupValues[1])
            val rest = m.groupValues[2].trim()
            if (targetIndent < 0 || indent <= targetIndent) {
                flush()
                targetIndent = indent; name = key; section = null
                i++; continue
            }
            if (section != null && indent <= sectionIndent) section = null
            if (rest.isEmpty()) {
                section = key; sectionIndent = indent
                i++; continue
            }
            val full = if (section != null) "$section.$key" else key
            if (rest == "|" || rest == "|-" || rest == "|+" || rest == ">" || rest == ">-") {
                val block = StringBuilder()
                var j = i + 1
                var blockIndent = -1
                while (j < lines.size) {
                    val l = lines[j]
                    if (l.isBlank()) { block.append('\n'); j++; continue }
                    val ind = l.length - l.trimStart().length
                    if (ind <= indent) break
                    if (blockIndent < 0) blockIndent = ind
                    block.append(l.drop(minOf(blockIndent, ind))).append('\n')
                    j++
                }
                fields[full] = if (rest.endsWith("-")) block.toString().trimEnd('\n') else block.toString().trimEnd('\n') + "\n"
                i = j; continue
            }
            fields[full] = unquote(rest)
            i++
        }
        flush()
        return out
    }

    private val KEY = Regex("""("[^"]*"|'[^']*'|[^:#\s][^:]*?):(?:\s+(.*))?$""")

    private fun unquote(s: String): String {
        val t = s.trim()
        return when {
            t.length >= 2 && t.startsWith("\"") && t.endsWith("\"") -> t.substring(1, t.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            t.length >= 2 && t.startsWith("'") && t.endsWith("'") -> t.substring(1, t.length - 1).replace("''", "'")
            else -> t.substringBefore(" #").trim()
        }
    }
}

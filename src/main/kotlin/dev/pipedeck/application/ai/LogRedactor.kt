package dev.pipedeck.application.ai

/**
 * Masks values that look like credentials before log text leaves the IDE (decision 76). Best effort: it removes the
 * obvious shapes, so the consent dialog still shows the user exactly what will be sent.
 */
object LogRedactor {
    const val MASK = "«masked»"

    data class Result(val text: String, val masked: Int)

    private val RULES: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        // PEM blocks (multi-line).
        Regex("-----BEGIN [A-Z0-9 ]*(PRIVATE KEY|CERTIFICATE|PGP PRIVATE KEY BLOCK)-----[\\s\\S]*?-----END [A-Z0-9 ]*-----") to { _ -> MASK },
        // Authorization headers.
        Regex("(?i)\\b(authorization|proxy-authorization)(\\s*[:=]\\s*)(bearer|basic|token)?\\s*[^\\s\"',;]+") to
            { m -> m.groupValues[1] + m.groupValues[2] + (m.groupValues[3].takeIf { it.isNotEmpty() }?.let { "$it " } ?: "") + MASK },
        Regex("(?i)\\b(bearer)\\s+[A-Za-z0-9._~+/=-]{8,}") to { m -> m.groupValues[1] + " " + MASK },
        // key=value / key: value / "key": "value" for secret-ish keys.
        Regex("(?i)(\"?[A-Za-z0-9_.-]*(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|client[_-]?secret|credentials?)\"?\\s*[:=]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;&]+)") to
            { m -> m.groupValues[1] + MASK },
        // URL user info: scheme://user:pass@host
        Regex("(?i)\\b([a-z][a-z0-9+.-]*://)[^/\\s:@]+:[^/\\s]+@") to { m -> m.groupValues[1] + MASK + "@" },
        // Well-known token shapes.
        Regex("\\b(AKIA|ASIA)[A-Z0-9]{16}\\b") to { _ -> MASK },
        Regex("\\bgh[pousr]_[A-Za-z0-9]{30,}\\b") to { _ -> MASK },
        Regex("\\bgithub_pat_[A-Za-z0-9_]{30,}\\b") to { _ -> MASK },
        Regex("\\bxox[abprs]-[A-Za-z0-9-]{10,}\\b") to { _ -> MASK },
        Regex("\\bsk-[A-Za-z0-9_-]{20,}\\b") to { _ -> MASK },
        Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\b") to { _ -> MASK },
        // Long opaque blobs (base64 / hex), which are rarely useful for a summary.
        Regex("\\b[A-Za-z0-9+/]{40,}={0,2}") to { m -> if (blob(m.value)) MASK else m.value },
        Regex("\\b[a-fA-F0-9]{48,}\\b") to { _ -> MASK },
    )

    /** Mixed-case-and-digit runs look like keys; paths (short segments) and Git SHAs (lower-case hex) do not. */
    private fun blob(s: String): Boolean =
        s.any { it.isDigit() } && s.any { it.isUpperCase() } && s.any { it.isLowerCase() } && s.split('/').maxOf { it.length } >= 24

    fun redact(text: String): Result {
        var out = text
        var count = 0
        for ((re, replace) in RULES) {
            out = re.replace(out) { m -> replace(m).also { if (it != m.value) count++ } }
        }
        return Result(out, count)
    }
}

package dev.pipedeck.application.ai

/**
 * Minimal Markdown → HTML for AI answers (decision 76). AI output derives from untrusted logs, so every character is
 * escaped and nothing is rendered that Swing could fetch or follow: no raw HTML, no images, links shown as text.
 * Supports headings, paragraphs, bullet/numbered lists, fenced code, inline code, bold and italic.
 */
object AiMarkdown {
    fun toHtml(markdown: String): String {
        val out = StringBuilder()
        val para = ArrayList<String>()
        var list: String? = null
        var fence = false
        val code = StringBuilder()

        fun flushPara() {
            if (para.isNotEmpty()) { out.append("<p>").append(para.joinToString(" ") { inline(it) }).append("</p>"); para.clear() }
        }
        fun closeList() { list?.let { out.append("</").append(it).append(">") }; list = null }

        for (raw in markdown.replace("\r\n", "\n").split('\n')) {
            val line = raw.trimEnd()
            if (fence) {
                if (line.trimStart().startsWith("```")) { out.append(codeBlock(code.toString().trimEnd('\n'))); code.clear(); fence = false }
                else code.append(raw).append('\n')
                continue
            }
            val t = line.trimStart()
            when {
                t.startsWith("```") -> { flushPara(); closeList(); fence = true }
                t.isEmpty() -> { flushPara(); closeList() }
                HEADING.matches(t) -> {
                    flushPara(); closeList()
                    val m = HEADING.find(t)!!
                    val level = (m.groupValues[1].length + 1).coerceIn(3, 5)
                    out.append("<h$level>").append(inline(m.groupValues[2])).append("</h$level>")
                }
                RULE.matches(t) -> { flushPara(); closeList(); out.append("<hr>") }
                BULLET.matches(t) || NUMBER.matches(t) -> {
                    flushPara()
                    val kind = if (BULLET.matches(t)) "ul" else "ol"
                    if (list != kind) { closeList(); out.append("<").append(kind).append(">"); list = kind }
                    val text = (BULLET.find(t) ?: NUMBER.find(t))!!.groupValues[1]
                    out.append("<li>").append(inline(text)).append("</li>")
                }
                list != null && raw.startsWith("  ") -> {
                    // Continuation of the previous list item.
                    val i = out.lastIndexOf("</li>")
                    if (i >= 0) out.insert(i, " " + inline(t))
                }
                else -> { closeList(); para += t }
            }
        }
        if (fence) out.append(codeBlock(code.toString().trimEnd('\n')))
        flushPara(); closeList()
        return out.toString()
    }

    /**
     * A fenced block that wraps: Swing never wraps `<pre>`, so lines become `<br>`-separated text in a monospaced div,
     * with runs of spaces kept as non-breaking spaces so indentation survives.
     */
    fun codeBlock(text: String): String =
        "<div class=\"code\">" + text.split('\n').joinToString("<br>") { line ->
            escape(line).replace(SPACE_RUN) { "&nbsp;".repeat(it.value.length - 1) + " " }.replace(LEADING) { "&nbsp;" }
        } + "</div>"

    fun escape(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;"); '"' -> append("&quot;"); '\'' -> append("&#39;")
            else -> append(c)
        }
    }

    /** Inline spans; code spans are cut out first so their content is never formatted. */
    fun inline(s: String): String {
        val parts = s.split('`')
        return buildString {
            parts.forEachIndexed { i, p ->
                // An odd count of backticks leaves the last part unpaired: show it as text.
                if (i % 2 == 1 && i < parts.size - (if (parts.size % 2 == 0) 1 else 0)) append("<code>").append(escape(p)).append("</code>")
                else append(format(escape(if (i % 2 == 1) "`$p" else p)))
            }
        }
    }

    private val SPACE_RUN = Regex(" {2,}")
    private val LEADING = Regex("^ ")

    private fun format(escaped: String): String = escaped
        .replace(LINK) { it.groupValues[1] }
        .replace(BOLD) { "<b>" + (it.groupValues[1].ifEmpty { it.groupValues[2] }) + "</b>" }
        .replace(ITALIC) { it.groupValues[1] + "<i>" + (it.groupValues[2].ifEmpty { it.groupValues[3] }) + "</i>" }

    private val HEADING = Regex("^(#{1,6})\\s+(.*)$")
    private val RULE = Regex("^([-*_])\\s*(\\1\\s*){2,}$")
    private val BULLET = Regex("^[-*+]\\s+(.*)$")
    private val NUMBER = Regex("^\\d{1,3}[.)]\\s+(.*)$")
    private val LINK = Regex("!?\\[([^\\]]*)]\\([^)]*\\)")
    private val BOLD = Regex("\\*\\*(.+?)\\*\\*|__(.+?)__")
    private val ITALIC = Regex("(^|[^*\\w])(?:\\*([^*\\s][^*]*?)\\*|_([^_\\s][^_]*?)_)(?![\\w*])")
}

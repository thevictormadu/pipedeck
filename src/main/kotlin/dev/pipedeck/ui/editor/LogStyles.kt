package dev.pipedeck.ui.editor

import com.intellij.execution.process.ConsoleHighlighter
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.EffectType
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.ui.ColorUtil
import dev.pipedeck.application.logs.AnsiStyle
import dev.pipedeck.application.logs.StyleSpan
import java.awt.Color
import java.awt.Font

/**
 * Paints a log's own ANSI colours (display only). The 16 basic colours come from the IDE's console colour scheme, so
 * they suit the theme; extended colours are shown as given. Highlighters are kept in document order so the ones of
 * lines dropped from the head can be removed cheaply.
 */
internal class LogStyles(private val editor: EditorEx) {
    private val marks = ArrayDeque<RangeHighlighter>()

    fun add(lineStart: Int, spans: List<StyleSpan>) {
        for (sp in spans) {
            if (marks.size >= MAX_STYLE_MARKS) return
            val start = lineStart + sp.start
            val end = lineStart + sp.end
            val basic = sp.style.fg.takeIf { sp.style == AnsiStyle(fg = it) && it in BASIC.indices }
            marks.addLast(
                if (basic != null) editor.markupModel.addRangeHighlighter(BASIC[basic], start, end, LAYER, HighlighterTargetArea.EXACT_RANGE)
                else editor.markupModel.addRangeHighlighter(start, end, LAYER, attributes(sp.style), HighlighterTargetArea.EXACT_RANGE),
            )
        }
    }

    /** Greys a leading `HH:MM:SS` time (from `fly watch --timestamps`) like line numbers. */
    fun timestamp(lineStart: Int, line: String) {
        if (marks.size >= MAX_STYLE_MARKS || !TIMESTAMP.matchesAt(line, 0)) return
        val attrs = TextAttributes().apply { foregroundColor = editor.colorsScheme.getColor(EditorColors.LINE_NUMBERS_COLOR) }
        marks.addLast(editor.markupModel.addRangeHighlighter(lineStart, lineStart + 8, LAYER, attrs, HighlighterTargetArea.EXACT_RANGE))
    }

    /** Drops highlighters of deleted head lines (they collapse to empty ranges). */
    fun afterHeadDropped() {
        while (marks.isNotEmpty()) {
            val h = marks.first()
            if (h.isValid && h.startOffset != h.endOffset) return
            marks.removeFirst()
            if (h.isValid) editor.markupModel.removeHighlighter(h)
        }
    }

    fun clear() {
        marks.forEach { if (it.isValid) editor.markupModel.removeHighlighter(it) }
        marks.clear()
    }

    private fun attributes(style: AnsiStyle): TextAttributes {
        val scheme = editor.colorsScheme
        val a = TextAttributes()
        var fg = color(style.fg)
        if (style.dim) fg = ColorUtil.mix(fg ?: scheme.defaultForeground, scheme.defaultBackground, 0.4)
        a.foregroundColor = fg
        a.backgroundColor = color(style.bg)
        a.fontType = (if (style.bold) Font.BOLD else 0) or (if (style.italic) Font.ITALIC else 0)
        if (style.underline) { a.effectType = EffectType.LINE_UNDERSCORE; a.effectColor = fg ?: scheme.defaultForeground }
        return a
    }

    private fun color(c: Int): Color? = when {
        c == AnsiStyle.NONE -> null
        AnsiStyle.isRgb(c) -> Color(AnsiStyle.rgbValue(c))
        c in BASIC.indices -> editor.colorsScheme.getAttributes(BASIC[c])?.foregroundColor
        else -> Color(AnsiStyle.xtermRgb(c))
    }

    companion object {
        const val MAX_STYLE_MARKS = 40_000
        private const val LAYER = HighlighterLayer.SYNTAX
        private val TIMESTAMP = Regex("""\d\d:\d\d:\d\d(?=\s|$)""")
        private val BASIC: List<TextAttributesKey> = listOf(
            ConsoleHighlighter.BLACK, ConsoleHighlighter.RED, ConsoleHighlighter.GREEN, ConsoleHighlighter.YELLOW,
            ConsoleHighlighter.BLUE, ConsoleHighlighter.MAGENTA, ConsoleHighlighter.CYAN, ConsoleHighlighter.GRAY,
            ConsoleHighlighter.DARKGRAY, ConsoleHighlighter.RED_BRIGHT, ConsoleHighlighter.GREEN_BRIGHT, ConsoleHighlighter.YELLOW_BRIGHT,
            ConsoleHighlighter.BLUE_BRIGHT, ConsoleHighlighter.MAGENTA_BRIGHT, ConsoleHighlighter.CYAN_BRIGHT, ConsoleHighlighter.WHITE,
        )
    }
}

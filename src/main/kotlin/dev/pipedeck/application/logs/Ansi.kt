package dev.pipedeck.application.logs

/**
 * Display style from ANSI SGR codes. Colours are an xterm palette index (0–255), [rgb] values, or [NONE] for the
 * default colour.
 */
data class AnsiStyle(
    val fg: Int = NONE,
    val bg: Int = NONE,
    val bold: Boolean = false,
    val dim: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
) {
    val isPlain: Boolean get() = this == PLAIN

    companion object {
        const val NONE = -1
        private const val RGB_FLAG = 0x1000000
        val PLAIN = AnsiStyle()

        fun rgb(r: Int, g: Int, b: Int): Int = RGB_FLAG or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
        fun isRgb(color: Int): Boolean = color >= RGB_FLAG
        fun rgbValue(color: Int): Int = color and 0xFFFFFF

        /** RGB of xterm palette entries 16–255 (6×6×6 cube, then greys); 0–15 come from the IDE colour scheme. */
        fun xtermRgb(index: Int): Int {
            if (index >= 232) { val v = 8 + (index - 232) * 10; return (v shl 16) or (v shl 8) or v }
            val i = index - 16
            fun level(n: Int) = if (n == 0) 0 else 55 + n * 40
            return (level(i / 36) shl 16) or (level(i / 6 % 6) shl 8) or level(i % 6)
        }
    }
}

/** A styled range of one sanitized line. */
data class StyleSpan(val start: Int, val end: Int, val style: AnsiStyle)

/**
 * Turns untrusted log text into plain text plus style spans. Only SGR (`ESC[…m`) codes are read, and only for
 * colour, bold, dim, italic and underline; every other escape sequence and control character is removed, never
 * interpreted. Tabs are kept.
 */
object Ansi {
    data class Parsed(val text: String, val spans: List<StyleSpan>, val endStyle: AnsiStyle)

    private const val ESC = '\u001B'
    private const val BEL = '\u0007'

    fun parse(raw: String, start: AnsiStyle = AnsiStyle.PLAIN): Parsed {
        if (raw.none { it.code < 0x20 || it.code == 0x7F }) {
            return Parsed(raw, if (start.isPlain || raw.isEmpty()) emptyList() else listOf(StyleSpan(0, raw.length, start)), start)
        }
        val out = StringBuilder(raw.length)
        val spans = ArrayList<StyleSpan>()
        var style = start
        var spanStart = 0
        fun switchTo(next: AnsiStyle) {
            if (next == style) return
            if (!style.isPlain && out.length > spanStart) spans += StyleSpan(spanStart, out.length, style)
            style = next
            spanStart = out.length
        }
        var i = 0
        val n = raw.length
        while (i < n) {
            val c = raw[i]
            if (c == ESC) {
                val next = if (i + 1 < n) raw[i + 1] else '\u0000'
                when {
                    next == '[' -> {
                        var j = i + 2
                        while (j < n && raw[j] in '0'..'?') j++
                        val params = raw.substring(i + 2, j)
                        while (j < n && raw[j] in ' '..'/') j++
                        if (j < n && raw[j] in '@'..'~') {
                            if (raw[j] == 'm') switchTo(sgr(style, params))
                            i = j + 1
                        } else {
                            i++
                        }
                    }
                    next == ']' -> {
                        var j = i + 2
                        while (j < n && raw[j] != BEL && raw[j] != ESC) j++
                        if (j < n && raw[j] == BEL) j++
                        else if (j + 1 < n && raw[j] == ESC && raw[j + 1] == '\\') j += 2
                        i = j
                    }
                    next in '@'..'Z' || next in '\\'..'_' -> i += 2
                    else -> i++
                }
                continue
            }
            if ((c.code < 0x20 && c != '\t' && c != '\n' && c != '\r') || c.code == 0x7F) { i++; continue }
            out.append(c)
            i++
        }
        if (!style.isPlain && out.length > spanStart) spans += StyleSpan(spanStart, out.length, style)
        return Parsed(out.toString(), spans, style)
    }

    /** Applies one SGR parameter list; unknown codes are ignored. */
    internal fun sgr(current: AnsiStyle, params: String): AnsiStyle {
        if (params.any { it !in '0'..'9' && it != ';' && it != ':' }) return current
        val codes = if (params.isEmpty()) listOf(0) else params.split(';', ':').map { it.toIntOrNull() ?: 0 }
        var s = current
        var k = 0
        while (k < codes.size) {
            when (val code = codes[k]) {
                0 -> s = AnsiStyle.PLAIN
                1 -> s = s.copy(bold = true)
                2 -> s = s.copy(dim = true)
                3 -> s = s.copy(italic = true)
                4 -> s = s.copy(underline = true)
                22 -> s = s.copy(bold = false, dim = false)
                23 -> s = s.copy(italic = false)
                24 -> s = s.copy(underline = false)
                in 30..37 -> s = s.copy(fg = code - 30)
                39 -> s = s.copy(fg = AnsiStyle.NONE)
                in 40..47 -> s = s.copy(bg = code - 40)
                49 -> s = s.copy(bg = AnsiStyle.NONE)
                in 90..97 -> s = s.copy(fg = code - 90 + 8)
                in 100..107 -> s = s.copy(bg = code - 100 + 8)
                38, 48 -> {
                    val color = when (codes.getOrNull(k + 1)) {
                        5 -> codes.getOrNull(k + 2)?.takeIf { it in 0..255 }.also { k += 2 }
                        2 -> if (k + 4 < codes.size) AnsiStyle.rgb(codes[k + 2], codes[k + 3], codes[k + 4]).also { k += 4 } else null.also { k = codes.size }
                        else -> null
                    }
                    if (color != null) s = if (code == 38) s.copy(fg = color) else s.copy(bg = color)
                }
            }
            k++
        }
        return s
    }
}

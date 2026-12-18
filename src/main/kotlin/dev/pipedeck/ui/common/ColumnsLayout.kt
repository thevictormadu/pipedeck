package dev.pipedeck.ui.common

import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.LayoutManager

/**
 * A small table layout: components are added row by row, [columns] per row. Every column is as wide as its widest
 * cell, except column [flexible], which takes what is left (up to its widest cell) and so shrinks first. Columns
 * listed in [right] are right-aligned. Columns stay packed to the left instead of spreading over a wide pane.
 * With [secondary] set, the flexible column shrinks only down to [flexibleMin]; then the secondary column shrinks too.
 */
class ColumnsLayout(
    private val columns: Int,
    private val flexible: Int = 0,
    private val right: Set<Int> = emptySet(),
    private val hgap: Int = 10,
    private val vgap: Int = 2,
    private val secondary: Int? = null,
    private val flexibleMin: Int = 40,
) : LayoutManager {
    override fun addLayoutComponent(name: String?, comp: Component) {}
    override fun removeLayoutComponent(comp: Component) {}

    private fun cells(parent: Container) = parent.components.toList().chunked(columns)

    private fun widths(parent: Container): IntArray {
        val w = IntArray(columns)
        for (row in cells(parent)) row.forEachIndexed { i, c -> if (c.isVisible) w[i] = maxOf(w[i], c.preferredSize.width) }
        return w
    }

    private fun height(row: List<Component>) = row.filter { it.isVisible }.maxOfOrNull { it.preferredSize.height } ?: 0

    override fun preferredLayoutSize(parent: Container): Dimension {
        val w = widths(parent)
        val rows = cells(parent)
        val i = parent.insets
        return Dimension(w.sum() + JBUI.scale(hgap) * (columns - 1) + i.left + i.right,
            rows.sumOf { height(it) } + JBUI.scale(vgap) * (rows.size - 1).coerceAtLeast(0) + i.top + i.bottom)
    }

    override fun minimumLayoutSize(parent: Container): Dimension {
        val p = preferredLayoutSize(parent)
        val flex = widths(parent)[flexible]
        return Dimension(p.width - flex + minOf(flex, JBUI.scale(60)), p.height)
    }

    override fun layoutContainer(parent: Container) {
        val i = parent.insets
        val w = widths(parent)
        val gap = JBUI.scale(hgap)
        val fixed = w.sum() - w[flexible] + gap * (columns - 1)
        val room = parent.width - i.left - i.right - fixed
        w[flexible] = room.coerceIn(JBUI.scale(if (secondary == null) 40 else flexibleMin).coerceAtMost(w[flexible]), w[flexible])
        if (secondary != null && room < w[flexible]) {
            w[secondary] = (w[secondary] - (w[flexible] - room)).coerceIn(JBUI.scale(40).coerceAtMost(w[secondary]), w[secondary])
        }
        var y = i.top
        for (row in cells(parent)) {
            val h = height(row)
            var x = i.left
            row.forEachIndexed { col, c ->
                val cw = if (col == flexible) w[col] else minOf(c.preferredSize.width, w[col])
                val cx = if (col in right) x + w[col] - cw else x
                val ch = c.preferredSize.height
                c.setBounds(cx, y + (h - ch) / 2, if (col == flexible) w[col] else cw, ch)
                x += w[col] + gap
            }
            y += h + JBUI.scale(vgap)
        }
    }
}

package dev.pipedeck.ui.details

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Graphics
import java.awt.LayoutManager
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Workload cards in as many columns (up to [MAX_COLUMNS]) as fit at [MIN_COLUMN] wide each; a card marked [wide]
 * (an expanded one) takes a whole row. Rows are as tall as their tallest card; thin lines separate rows and columns.
 */
internal class CardGrid : JPanel(null) {
    private var cells = emptyList<Rectangle>()
    private var rowTops = emptyList<Int>()

    init { isOpaque = false; layout = Layout() }

    fun add(c: JComponent, wide: Boolean) { c.putClientProperty(WIDE, wide); add(c) }

    /** Column count for [width]; never more than the cards that can share a row. */
    fun columns(width: Int): Int {
        val narrow = components.count { (it as? JComponent)?.getClientProperty(WIDE) != true }
        val fit = ((width + GAP) / (JBUI.scale(MIN_COLUMN) + GAP)).coerceIn(1, MAX_COLUMNS)
        return fit.coerceAtMost(narrow.coerceAtLeast(1))
    }

    /** Rows of components: each row is either one wide card or up to [cols] narrow ones. */
    private fun rows(cols: Int): List<List<Component>> {
        val out = mutableListOf<List<Component>>()
        var row = mutableListOf<Component>()
        for (c in components) {
            if ((c as? JComponent)?.getClientProperty(WIDE) == true) {
                if (row.isNotEmpty()) { out += row; row = mutableListOf() }
                out += listOf(c)
            } else {
                row += c
                if (row.size == cols) { out += row; row = mutableListOf() }
            }
        }
        if (row.isNotEmpty()) out += row
        return out
    }

    private inner class Layout : LayoutManager {
        override fun addLayoutComponent(name: String?, comp: Component) {}
        override fun removeLayoutComponent(comp: Component) {}
        override fun minimumLayoutSize(parent: Container) = Dimension(0, preferredLayoutSize(parent).height)

        override fun preferredLayoutSize(parent: Container): Dimension {
            val w = parent.width - parent.insets.left - parent.insets.right
            return Dimension(JBUI.scale(MIN_COLUMN), place(w, apply = false))
        }

        override fun layoutContainer(parent: Container) {
            place(parent.width - parent.insets.left - parent.insets.right, apply = true)
        }

        /** Lays the cards out at [width] (or just measures); returns the total height. */
        private fun place(width: Int, apply: Boolean): Int {
            val cols = if (width > 0) columns(width) else 1
            val gap = GAP
            val colWidth = if (width > 0) (width - gap * (cols - 1)) / cols else 0
            var y = insets.top
            val cellsOut = mutableListOf<Rectangle>()
            val tops = mutableListOf<Int>()
            for ((i, row) in rows(cols).withIndex()) {
                if (i > 0) y += ROW_GAP
                tops += y
                val wide = row.size == 1 && (row[0] as? JComponent)?.getClientProperty(WIDE) == true
                val h = row.maxOf { it.preferredSize.height }
                row.forEachIndexed { j, c ->
                    val r = if (wide) Rectangle(insets.left, y, width, h) else Rectangle(insets.left + j * (colWidth + gap), y, colWidth, h)
                    cellsOut += r
                    if (apply) c.bounds = r
                }
                y += h
            }
            if (apply) { cells = cellsOut; rowTops = tops }
            return y + insets.bottom
        }
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        g.color = JBColor.border()
        for (top in rowTops.drop(1)) {
            val line = top - ROW_GAP / 2
            g.drawLine(insets.left, line, width - insets.right, line)
        }
        // A vertical line in the gap left of each card that does not start a row.
        for (r in cells) if (r.x > insets.left) {
            val x = r.x - GAP / 2
            g.drawLine(x, r.y + JBUI.scale(6), x, r.y + r.height - JBUI.scale(4))
        }
    }

    companion object {
        const val MAX_COLUMNS = 3
        /** Wide enough for the header (pill, environment, name, age and five icons) on one line. */
        const val MIN_COLUMN = 440
        private const val WIDE = "pipedeck.cardGrid.wide"
        private val GAP get() = JBUI.scale(25)
        private val ROW_GAP get() = JBUI.scale(7)
    }
}

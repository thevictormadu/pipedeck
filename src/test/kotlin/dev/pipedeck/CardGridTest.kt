package dev.pipedeck

import dev.pipedeck.ui.details.CardGrid
import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.Dimension
import javax.swing.JPanel

/** Decision 93: collapsed cards share rows by width (at most three); an expanded card takes a whole row. */
class CardGridTest {
    private fun card(h: Int) = JPanel().apply { preferredSize = Dimension(100, h) }

    @Test fun columnsFollowWidthAndCardCount() {
        val grid = CardGrid().apply { repeat(5) { add(card(50), wide = false) } }
        assertEquals(1, grid.columns(500))
        assertEquals(2, grid.columns(1000))
        assertEquals(3, grid.columns(1400))
        assertEquals(3, grid.columns(3000))
        assertEquals(2, CardGrid().apply { repeat(2) { add(card(50), wide = false) } }.columns(3000))
    }

    @Test fun expandedCardTakesAWholeRow() {
        val a = card(40); val wide = card(100); val b = card(60); val c = card(20)
        val grid = CardGrid().apply { add(a, false); add(wide, true); add(b, false); add(c, false); setSize(1000, 0) }
        grid.doLayout()
        assertEquals(0, a.y); assertEquals(0, a.x)
        assertEquals(1000, wide.width)
        assertEquals(wide.y + 100 + 7, b.y)
        assertEquals(b.y, c.y)
        assertEquals("rows are as tall as their tallest card", 60, c.height)
        assertEquals(b.width, c.width)
    }
}

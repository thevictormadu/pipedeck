package dev.pipedeck

import dev.pipedeck.ui.common.ColumnsLayout
import dev.pipedeck.ui.common.MiddleText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

class ColumnsLayoutTest {
    @Test fun middleKeepsHeadAndTail() {
        val w: (String) -> Int = { it.length }
        assertEquals("short", MiddleText.middle("short", 10, w))
        val cut = MiddleText.middle("leas-ecp-api-69cd99f79f-985mm", 15, w)
        assertEquals(15, cut.length)
        assertTrue(cut, cut.startsWith("leas-ec") && cut.endsWith("f-985mm") && "…" in cut)
        assertEquals("…", MiddleText.middle("abc", 0, w))
    }

    private fun box(w: Int) = object : JComponent() { override fun getPreferredSize() = Dimension(w, 10) }

    @Test fun flexibleColumnShrinksFirstAndColumnsStayPacked() {
        val cells = listOf(box(200), box(30), box(50), box(150), box(40), box(60))
        val p = JPanel(ColumnsLayout(3, flexible = 0, right = setOf(1), hgap = 10, vgap = 0)).apply { cells.forEach { add(it) } }
        // Wide: packed at natural widths, not spread out.
        p.setSize(1000, 100); p.doLayout()
        assertEquals(200, cells[0].width)
        assertEquals("right-aligned in a 40 px column", 220, cells[1].x)
        assertEquals(260, cells[2].x)
        // Narrow: only the flexible column gives way; right-aligned column stays aligned.
        p.setSize(250, 100); p.doLayout()
        assertEquals(250 - 40 - 60 - 20, cells[0].width)
        assertEquals(cells[1].x + 30, cells[4].x + 40)
        assertEquals(cells[2].x, cells[5].x)
    }
}

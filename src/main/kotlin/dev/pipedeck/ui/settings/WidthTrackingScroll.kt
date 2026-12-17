package dev.pipedeck.ui.settings

import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable

/**
 * Settings tab content that is always laid out at the visible width, so word-wrapped comments wrap instead of
 * widening the page (a JBTabbedPane otherwise takes the one-line width of its longest text). Scrolls vertically.
 */
internal object WidthTrackingScroll {
    private const val PREFERRED_WIDTH = 560

    fun wrap(content: JComponent): JComponent {
        val view = object : JPanel(BorderLayout()), Scrollable {
            override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
            override fun getScrollableUnitIncrement(r: Rectangle, o: Int, d: Int) = JBUI.scale(16)
            override fun getScrollableBlockIncrement(r: Rectangle, o: Int, d: Int) = r.height
            override fun getScrollableTracksViewportWidth() = true
            override fun getScrollableTracksViewportHeight() = false
        }.apply { background = UIUtil.getPanelBackground(); add(content, BorderLayout.CENTER) }
        return object : JBScrollPane(view, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER) {
            override fun getPreferredSize(): Dimension = super.getPreferredSize().let { Dimension(JBUI.scale(PREFERRED_WIDTH), it.height) }
            override fun getMinimumSize(): Dimension = Dimension(JBUI.scale(PREFERRED_WIDTH) / 2, super.getMinimumSize().height)
        }.apply {
            // Same background as the page; the scroll pane's own (lighter) background showed as a grey frame.
            border = JBUI.Borders.empty(); viewportBorder = null
            background = UIUtil.getPanelBackground(); viewport.background = UIUtil.getPanelBackground()
        }
    }
}

package dev.pipedeck.ui.common

import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import javax.swing.text.View

/**
 * Read-only text that word-wraps to the width it is given and reports the matching height, so long notices
 * never clip or overlap in narrow tool windows. Not focusable; selection is not needed for these hints.
 */
class WrappingText(text: String, font: Font, color: Color) : JTextArea(text) {
    init {
        this.font = font
        foreground = color
        lineWrap = true
        wrapStyleWord = true
        isEditable = false
        isFocusable = false
        isOpaque = false
        border = JBUI.Borders.empty()
        margin = JBUI.emptyInsets()
        alignmentX = 0f
    }

    override fun getPreferredSize(): Dimension {
        val available = if (width > 0) width else parent?.let { it.width - it.insets.left - it.insets.right } ?: 0
        val single = getFontMetrics(font).let { fm -> text.lines().maxOfOrNull { fm.stringWidth(it) } ?: 0 } + insets.left + insets.right + 1
        if (available <= 0) return Dimension(single, super.getPreferredSize().height)
        val view = (ui as javax.swing.plaf.TextUI).getRootView(this)
        view.setSize((available - insets.left - insets.right).toFloat().coerceAtLeast(1f), Float.MAX_VALUE)
        val h = view.getPreferredSpan(View.Y_AXIS).toInt() + insets.top + insets.bottom
        return Dimension(minOf(single, available), h)
    }

    override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)

    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        val changed = width != this.width
        super.setBounds(x, y, width, height)
        // The wrapped height depends on the width just assigned; ask the parents to lay out once more.
        if (changed && width > 0 && preferredSize.height != height) SwingUtilities.invokeLater { revalidate(); repaint() }
    }

    companion object {
        /** [text] wrapped next to an optional top-aligned [icon]. */
        fun row(icon: Icon?, text: String, font: Font, color: Color): JComponent {
            val body = WrappingText(text, font, color)
            if (icon == null) return body
            return JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                isOpaque = false
                alignmentX = 0f
                add(JLabel(icon).apply { verticalAlignment = JLabel.TOP; border = JBUI.Borders.emptyTop(1) }, BorderLayout.WEST)
                add(body, BorderLayout.CENTER)
            }
        }
    }
}

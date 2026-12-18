package dev.pipedeck.ui.common

import com.intellij.ide.ui.UISettings
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JComponent

/**
 * One line of text that is shortened in the middle ("leas-ecp-api-6…f-985mm") when narrower than the text, so the
 * distinguishing tail of generated names (pod hashes, image tags) stays visible. The full text is the tooltip.
 */
class MiddleText(text: String, private val icon: Icon? = null, font: Font? = null, color: Color? = null) : JComponent() {
    var text: String = text
        set(v) { field = v; revalidate(); repaint() }

    init {
        font?.let { this.font = it }
        color?.let { foreground = it }
        isOpaque = false
        toolTipText = ""
    }

    private val gap get() = if (icon == null) 0 else JBUI.scale(4)
    private val iconWidth get() = (icon?.iconWidth ?: 0) + gap

    override fun getFont(): Font = super.getFont() ?: JBUI.Fonts.label()

    override fun getPreferredSize(): Dimension {
        if (isPreferredSizeSet) return super.getPreferredSize()
        val fm = getFontMetrics(font)
        val i = insets
        return Dimension(iconWidth + fm.stringWidth(text) + i.left + i.right, maxOf(fm.height, icon?.iconHeight ?: 0) + i.top + i.bottom)
    }

    override fun getMinimumSize(): Dimension {
        val fm = getFontMetrics(font)
        return Dimension(iconWidth + fm.stringWidth("…") * 4, preferredSize.height)
    }

    override fun getToolTipText(event: MouseEvent?): String? = super.getToolTipText(event)?.takeIf { it.isNotEmpty() }
        ?: text.takeIf { fitted(getFontMetrics(font), width - iconWidth - insets.left - insets.right) != text }

    override fun paintComponent(g: Graphics) {
        UISettings.setupAntialiasing(g)
        val i = insets
        val fm = g.getFontMetrics(font)
        val h = height - i.top - i.bottom
        var x = i.left
        icon?.let { it.paintIcon(this, g, x, i.top + (h - it.iconHeight) / 2); x += iconWidth }
        g.font = font
        g.color = if (isEnabled) foreground else com.intellij.util.ui.UIUtil.getLabelDisabledForeground()
        g.drawString(fitted(fm, width - x - i.right), x, i.top + (h - fm.height) / 2 + fm.ascent)
    }

    override fun getAccessibleContext(): javax.accessibility.AccessibleContext {
        if (accessibleContext == null) accessibleContext = object : AccessibleJComponent() {
            override fun getAccessibleRole() = javax.accessibility.AccessibleRole.LABEL
            override fun getAccessibleName(): String? = accessibleName ?: text
        }
        return accessibleContext
    }

    private fun fitted(fm: FontMetrics, available: Int): String = middle(text, available) { fm.stringWidth(it) }

    companion object {
        /** [text] shortened in the middle to fit [available] (as measured by [width]); keeps a little more of the tail. */
        fun middle(text: String, available: Int, width: (String) -> Int): String {
            if (width(text) <= available) return text
            var keep = text.length - 1
            while (keep > 0) {
                val tail = (keep + 1) / 2
                val head = keep - tail
                val s = text.take(head) + "…" + text.takeLast(tail)
                if (width(s) <= available) return s
                keep--
            }
            return "…"
        }
    }
}

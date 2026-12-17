package dev.pipedeck.ui.common

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ListSpeedSearch
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.components.JBList
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*

/** Rounded status pill: icon plus text on a tinted background. Never colour alone. */
data class Badge(val text: String, val icon: Icon, val tint: java.awt.Color)

private class BadgeComponent : JComponent() {
    var badge: Badge? = null
    var selected = false
    private val badgeFont get() = UIUtil.getLabelFont().deriveFont(UIUtil.getFontSize(UIUtil.FontSize.SMALL))

    /** Sizes the pill for its current text. Setting the size explicitly invalidates the cached layout of the reused renderer. */
    fun update(b: Badge?, isSelected: Boolean) {
        badge = b
        selected = isSelected
        val fm = getFontMetrics(badgeFont)
        preferredSize = if (b == null) java.awt.Dimension(0, 0) else java.awt.Dimension(
            JBUI.scale(6) + b.icon.iconWidth + JBUI.scale(4) + fm.stringWidth(b.text) + JBUI.scale(10),
            maxOf(b.icon.iconHeight, fm.height) + JBUI.scale(4),
        )
    }

    override fun paintComponent(g: java.awt.Graphics) {
        val b = badge ?: return
        val g2 = g.create() as java.awt.Graphics2D
        try {
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.color = java.awt.Color(b.tint.red, b.tint.green, b.tint.blue, if (selected) 70 else 45)
            val arc = height
            g2.fillRoundRect(0, 0, width, height, arc, arc)
            b.icon.paintIcon(this, g2, JBUI.scale(6), (height - b.icon.iconHeight) / 2)
            g2.font = badgeFont
            g2.color = foreground
            val fm = g2.fontMetrics
            g2.drawString(b.text, JBUI.scale(6) + b.icon.iconWidth + JBUI.scale(4), (height - fm.height) / 2 + fm.ascent)
        } finally { g2.dispose() }
    }
}

/**
 * Two-line row: [title, unread dot, time, pin] over [status badge, details]. Time and pin share the title line,
 * so they line up across rows; rows with and without unread activity start at the same x.
 */
class RowRenderer<T>(private val describe: (T) -> RowContent) : ListCellRenderer<T> {
    private val unreadAttrs = com.intellij.ui.SimpleTextAttributes(
        com.intellij.ui.SimpleTextAttributes.STYLE_BOLD,
        com.intellij.ui.JBColor.namedColor("Component.focusColor", com.intellij.ui.JBColor(0x3574F0, 0x548AF7)),
    )
    private val panel = JPanel(BorderLayout())
    private val line1 = SimpleColoredComponent()
    private val line2 = SimpleColoredComponent()
    private val badge = BadgeComponent()
    private val time = SimpleColoredComponent()
    private val trailing = JLabel()
    private val detailRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply { isOpaque = false }

    init {
        val titleRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply { isOpaque = false }
        titleRow.add(line1, BorderLayout.CENTER)
        val trailingBox = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, JBUI.scale(6), 0)).apply { isOpaque = false; add(time); add(trailing) }
        titleRow.add(trailingBox, BorderLayout.EAST)
        val badgeBox = JPanel(java.awt.GridBagLayout()).apply { isOpaque = false; add(badge) }
        detailRow.add(badgeBox, BorderLayout.WEST)
        detailRow.add(line2, BorderLayout.CENTER)
        val text = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
        titleRow.alignmentX = 0f; detailRow.alignmentX = 0f
        text.add(titleRow); text.add(Box.createVerticalStrut(JBUI.scale(4))); text.add(detailRow)
        for (c in listOf(line1, line2, time)) { c.isOpaque = false; c.ipad = JBUI.emptyInsets() }
        panel.add(text, BorderLayout.CENTER)
        panel.border = JBUI.Borders.empty(8, 12, 8, 6)
    }

    override fun getListCellRendererComponent(list: JList<out T>, value: T, index: Int, selected: Boolean, focused: Boolean): Component {
        val c = describe(value)
        trailing.icon = c.trailingIcon
        line1.clear(); line2.clear(); time.clear()
        line1.append(c.title, c.titleAttributes)
        if (c.unread) line1.append("  ●", unreadAttrs)
        c.titleExtra?.let { line1.append("  $it", com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        line2.append(c.detail, com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES)
        c.trailingText?.let { time.append(it, com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        badge.update(c.badge, selected)
        // The renderer is reused for every row; invalidate up the tree so the list re-lays it out per row.
        badge.invalidate()
        badge.foreground = if (selected) list.selectionForeground else UIUtil.getListForeground()
        badge.isVisible = c.badge != null
        panel.background = if (selected) list.selectionBackground else list.background
        line1.setForegroundOverride(selected, list)
        line2.setForegroundOverride(selected, list)
        time.setForegroundOverride(selected, list)
        panel.accessibleContext.accessibleName = c.accessibleName
        return panel
    }

    private fun SimpleColoredComponent.setForegroundOverride(selected: Boolean, list: JList<*>) {
        isIconOpaque = false
        if (selected) foreground = list.selectionForeground else foreground = UIUtil.getListForeground()
    }
}

data class RowContent(
    val badge: Badge?,
    val title: String,
    val titleAttributes: com.intellij.ui.SimpleTextAttributes = com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES,
    val titleExtra: String? = null,
    val detail: String,
    val accessibleName: String,
    val tooltip: String? = null,
    val trailingIcon: Icon? = null,
    val trailingTooltip: String? = null,
    val unread: Boolean = false,
    /** Right-aligned on the title line, e.g. relative time. */
    val trailingText: String? = null,
)

/**
 * A list where a single click (or Enter) opens the row and right-click shows a context menu.
 * [onOpen] is invoked even when the clicked row was already selected.
 */
class RowList<T>(
    val model: CollectionListModel<T>,
    private val describe: (T) -> RowContent,
    private val speedText: (T) -> String,
    private val onOpen: (T) -> Unit,
    private val menu: (T) -> DefaultActionGroup?,
    private val onTrailing: ((T) -> Unit)? = null,
) : JBList<T>(model) {
    init {
        cellRenderer = RowRenderer(describe)
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        ListSpeedSearch.installOn(this) { speedText(it as T) }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val i = locationToIndex(e.point)
                if (i < 0 || !getCellBounds(i, i).contains(e.point)) return
                if (e.button == MouseEvent.BUTTON1 && e.clickCount == 1) {
                    selectedIndex = i
                    val item = model.getElementAt(i)
                    if (onTrailing != null && describe(item).trailingIcon != null &&
                        inPinZone(i, e)) {
                        onTrailing.invoke(item); return
                    }
                    onOpen(model.getElementAt(i))
                }
            }

            override fun mousePressed(e: MouseEvent) = popup(e)
            override fun mouseReleased(e: MouseEvent) = popup(e)

            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val i = locationToIndex(e.point)
                if (i < 0 || !getCellBounds(i, i).contains(e.point)) return
                selectedIndex = i
                val group = menu(model.getElementAt(i)) ?: return
                ActionManager.getInstance().createActionPopupMenu(ActionPlaces.POPUP, group).component.show(this@RowList, e.x, e.y)
            }
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER && selectedIndex >= 0) {
                    onOpen(model.getElementAt(selectedIndex)); e.consume()
                } else if (e.keyCode == KeyEvent.VK_SPACE && selectedIndex >= 0 && onTrailing != null) {
                    onTrailing.invoke(model.getElementAt(selectedIndex)); e.consume()
                }
            }
        })
    }

    /** The pin sits at the right end of the title line. */
    private fun inPinZone(i: Int, e: MouseEvent): Boolean {
        val b = getCellBounds(i, i)
        return e.x >= b.maxX - JBUI.scale(TRAILING_WIDTH) && e.y <= b.y + JBUI.scale(PIN_ZONE_HEIGHT)
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val i = locationToIndex(event.point)
        if (i < 0 || !getCellBounds(i, i).contains(event.point)) return null
        val c = describe(model.getElementAt(i))
        if (c.trailingIcon != null && inPinZone(i, event)) return c.trailingTooltip
        return c.tooltip
    }

    /** Replaces content while keeping the selected element (by [keyOf]) selected. */
    fun replace(items: List<T>, keyOf: (T) -> Any) {
        val selected = selectedValue?.let(keyOf)
        model.replaceAll(items)
        if (selected != null) {
            val idx = items.indexOfFirst { keyOf(it) == selected }
            if (idx >= 0) selectedIndex = idx
        }
    }

    private companion object {
        const val TRAILING_WIDTH = 28
        const val PIN_ZONE_HEIGHT = 34
    }
}

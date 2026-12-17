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

/** Small filled circle marking unread rows (shape, not just colour, plus bold title and accessible text). */
private class DotIcon(private val color: java.awt.Color, private val d: Int) : Icon {
    override fun paintIcon(c: Component?, g: java.awt.Graphics, x: Int, y: Int) {
        val g2 = g.create() as java.awt.Graphics2D
        try {
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = color
            g2.fillOval(x, y, d, d)
        } finally { g2.dispose() }
    }
    override fun getIconWidth() = d
    override fun getIconHeight() = d
}

/** Status icon with a small unread dot at its top-left corner. */
private class BadgedIcon(private val base: Icon, private val dot: Icon) : Icon {
    override fun paintIcon(c: Component?, g: java.awt.Graphics, x: Int, y: Int) {
        base.paintIcon(c, g, x, y)
        val g2 = g.create()
        try { dot.paintIcon(c, g2, x - JBUI.scale(5), y - JBUI.scale(3)) } finally { g2.dispose() }
    }
    override fun getIconWidth() = base.iconWidth
    override fun getIconHeight() = base.iconHeight
}

/**
 * Two-line row. Left to right: status icon (with an unread dot badge), then [title, time and pin / detail].
 * The title line is a fixed height so icons, time and pin stay aligned across rows.
 */
class RowRenderer<T>(private val describe: (T) -> RowContent) : ListCellRenderer<T> {
    private val dotSize = JBUI.scale(8)
    private val dot = DotIcon(com.intellij.ui.JBColor.namedColor("Component.focusColor", com.intellij.ui.JBColor(0x3574F0, 0x548AF7)), dotSize)
    private val panel = JPanel(BorderLayout(JBUI.scale(8), 0))
    private val icon = JLabel()
    private val line1 = SimpleColoredComponent()
    private val line2 = SimpleColoredComponent()
    private val time = SimpleColoredComponent()
    private val trailing = JLabel()

    init {
        val left = JPanel(BorderLayout()).apply { isOpaque = false }
        val iconBox = JPanel(java.awt.GridBagLayout()).apply { isOpaque = false; add(icon) }
        left.add(iconBox, BorderLayout.CENTER)

        val titleRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply { isOpaque = false }
        titleRow.add(line1, BorderLayout.CENTER)
        val trailingBox = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, JBUI.scale(6), 0)).apply { isOpaque = false; add(time); add(trailing) }
        titleRow.add(trailingBox, BorderLayout.EAST)
        val text = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
        titleRow.alignmentX = 0f; line2.alignmentX = 0f
        text.add(titleRow); text.add(Box.createVerticalStrut(JBUI.scale(2))); text.add(line2)
        for (c in listOf(line1, line2, time)) { c.isOpaque = false; c.ipad = JBUI.emptyInsets() }

        panel.add(left, BorderLayout.WEST)
        panel.add(text, BorderLayout.CENTER)
        panel.border = JBUI.Borders.empty(8, 10, 8, 6)
    }

    override fun getListCellRendererComponent(list: JList<out T>, value: T, index: Int, selected: Boolean, focused: Boolean): Component {
        val c = describe(value)
        icon.icon = if (c.unread) BadgedIcon(c.icon, dot) else c.icon
        trailing.icon = c.trailingIcon
        line1.clear(); line2.clear(); time.clear()
        line1.append(c.title, c.titleAttributes)
        c.titleExtra?.let { line1.append("  $it", com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        c.detailLead?.let { line2.append(it, c.detailLeadAttributes); if (c.detail.isNotEmpty()) line2.append("  ·  ", com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        line2.append(c.detail, com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES)
        c.trailingText?.let { time.append(it, com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES) }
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
    val icon: Icon,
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
    /** Emphasised first segment of the detail line, e.g. the status word. */
    val detailLead: String? = null,
    val detailLeadAttributes: com.intellij.ui.SimpleTextAttributes = com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES,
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

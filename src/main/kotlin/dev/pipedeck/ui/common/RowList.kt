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

/** Two-line row: a status icon, a title line and a detail line. Status is always icon plus text. */
class RowRenderer<T>(private val describe: (T) -> RowContent) : ListCellRenderer<T> {
    private val panel = JPanel(BorderLayout(JBUI.scale(6), 0))
    private val icon = JLabel()
    private val line1 = SimpleColoredComponent()
    private val line2 = SimpleColoredComponent()
    private val trailing = JLabel()

    init {
        val text = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
        line1.isOpaque = false; line2.isOpaque = false
        text.add(line1); text.add(line2)
        icon.verticalAlignment = SwingConstants.TOP
        panel.add(icon, BorderLayout.WEST)
        panel.add(text, BorderLayout.CENTER)
        panel.add(trailing, BorderLayout.EAST)
        panel.border = JBUI.Borders.empty(3, 6)
    }

    override fun getListCellRendererComponent(list: JList<out T>, value: T, index: Int, selected: Boolean, focused: Boolean): Component {
        val c = describe(value)
        icon.icon = c.icon
        trailing.icon = c.trailingIcon
        line1.clear(); line2.clear()
        line1.append(c.title, c.titleAttributes)
        c.titleExtra?.let { line1.append("  $it", com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES) }
        line2.append(c.detail, com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES)
        panel.background = if (selected) list.selectionBackground else list.background
        line1.setForegroundOverride(selected, list)
        line2.setForegroundOverride(selected, list)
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
                        e.x >= getCellBounds(i, i).maxX - JBUI.scale(TRAILING_WIDTH)) {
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

    override fun getToolTipText(event: MouseEvent): String? {
        val i = locationToIndex(event.point)
        if (i < 0 || !getCellBounds(i, i).contains(event.point)) return null
        val c = describe(model.getElementAt(i))
        if (c.trailingIcon != null && event.x >= getCellBounds(i, i).maxX - JBUI.scale(TRAILING_WIDTH)) return c.trailingTooltip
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
    }
}

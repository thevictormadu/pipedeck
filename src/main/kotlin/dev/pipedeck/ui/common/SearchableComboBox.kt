package dev.pipedeck.ui.common

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.speedSearch.SpeedSearchUtil
import com.intellij.psi.codeStyle.MinusculeMatcher
import com.intellij.psi.codeStyle.NameUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import javax.swing.JList
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.ui.CollectionComboBoxModel
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.SwingUtilities
import javax.swing.plaf.basic.ComboPopup

/**
 * Editable combo box whose drop-down is a popup with a search field above the list, for long lists such as
 * kubeconfig contexts. Make it editable to also allow typing a value (set after construction; doing it in `init`
 * leaves the macOS combo UI without an editor component).
 *
 * The look and feel opens its own list straight from the arrow button's mouse listener (not through
 * [setPopupVisible]), so that listener is swapped for one that opens the searchable popup; the keyboard toggle
 * goes through [setPopupVisible].
 */
class SearchableComboBox(private val items: CollectionComboBoxModel<String>, private val title: String) : ComboBox<String>(items) {
    private var popup: JBPopup? = null
    private var closedAt = 0L

    /** Marker type so the listener is installed once per look-and-feel update. */
    private class OpenOnPress(val box: SearchableComboBox) : MouseAdapter() {
        override fun mousePressed(e: MouseEvent) {
            if (!SwingUtilities.isLeftMouseButton(e) || !box.isEnabled) return
            // A press that just closed the popup (click outside on the arrow) must not reopen it.
            if (box.popup == null && System.currentTimeMillis() - box.closedAt > 250) box.showSearchPopup()
        }
    }

    override fun updateUI() {
        super.updateUI()
        rewire()
    }

    override fun setEditable(editable: Boolean) {
        super.setEditable(editable)
        rewire()
    }

    private fun rewire() {
        val lafPopup = ui?.getAccessibleChild(this, 0) as? ComboPopup ?: return
        val targets = buildList<Component> {
            add(this@SearchableComboBox)
            addAll(components.filterIsInstance<JButton>())
        }
        for (c in targets) {
            c.removeMouseListener(lafPopup.mouseListener)
            c.removeMouseMotionListener(lafPopup.mouseMotionListener)
            c.mouseListeners.filterIsInstance<OpenOnPress>().forEach(c::removeMouseListener)
            c.addMouseListener(OpenOnPress(this))
        }
    }

    override fun setPopupVisible(visible: Boolean) {
        if (!visible) { popup?.cancel(); return }
        if (popup != null || !isShowing) return
        showSearchPopup()
    }

    override fun isPopupVisible(): Boolean = popup?.isVisible == true

    private fun showSearchPopup() {
        if (!isShowing) return
        val current = (editor.item as? String)?.trim().orEmpty()
        val all = items.items.toList()
        val listModel = javax.swing.DefaultListModel<String>().apply { addAll(all) }
        val search = SearchTextField(false).apply { textEditor.emptyText.text = "Search"; textEditor.accessibleContext.accessibleName = "Search $title" }
        val renderer = Row(current)
        val list = JBList(listModel).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = renderer
            visibleRowCount = 12
            isFocusable = false
            accessibleContext.accessibleName = title
        }
        list.setSelectedValue(current.takeIf { it in all } ?: all.firstOrNull(), true)

        fun choose() {
            list.selectedValue?.let { selectedItem = it }
            popup?.closeOk(null)
        }
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) {
                val q = search.text.trim()
                renderer.matcher = matcher(q)
                listModel.clear(); listModel.addAll(filter(all, q))
                list.setSelectedValue(current.takeIf { it in (0 until listModel.size).map(listModel::get) } ?: listModel.elements().toList().firstOrNull(), true)
                if (list.selectedIndex < 0 && listModel.size > 0) list.selectedIndex = 0
            }
        })
        search.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val n = listModel.size
                when (e.keyCode) {
                    KeyEvent.VK_DOWN -> if (n > 0) list.selectedIndex = (list.selectedIndex + 1).coerceAtMost(n - 1)
                    KeyEvent.VK_UP -> if (n > 0) list.selectedIndex = (list.selectedIndex - 1).coerceAtLeast(0)
                    KeyEvent.VK_PAGE_DOWN -> if (n > 0) list.selectedIndex = (list.selectedIndex + list.visibleRowCount).coerceAtMost(n - 1)
                    KeyEvent.VK_PAGE_UP -> if (n > 0) list.selectedIndex = (list.selectedIndex - list.visibleRowCount).coerceAtLeast(0)
                    KeyEvent.VK_ENTER -> choose()
                    else -> return
                }
                list.ensureIndexIsVisible(list.selectedIndex)
                e.consume()
            }
        })
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e) && list.locationToIndex(e.point).let { it >= 0 && list.getCellBounds(it, it).contains(e.point) }) choose()
            }
        })
        list.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) { list.locationToIndex(e.point).takeIf { it >= 0 }?.let { list.selectedIndex = it } }
        })

        val content = JPanel(BorderLayout()).apply {
            add(search.apply { border = JBUI.Borders.empty(6) }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(list, true), BorderLayout.CENTER)
        }
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(content, search.textEditor)
            .setRequestFocus(true)
            .setFocusable(true)
            .setCancelOnClickOutside(true)
            .setMinSize(Dimension(width, 0))
            .addListener(object : JBPopupListener {
                override fun onClosed(event: LightweightWindowEvent) { popup = null; closedAt = System.currentTimeMillis() }
            })
            .createPopup().also { it.showUnderneathOf(this) }
    }

    internal companion object {
        private fun matcher(query: String): MinusculeMatcher? =
            query.takeIf { it.isNotEmpty() }?.let { NameUtil.buildMatcher("*$it", NameUtil.MatchingCaseSensitivity.NONE) }

        /** Items matching [query] anywhere (case-insensitive, camel/word humps allowed), in their original order. */
        fun filter(items: List<String>, query: String): List<String> = matcher(query.trim())?.let { m -> items.filter(m::matches) } ?: items
    }

    /** Padded row with the matched search text highlighted and a check mark on the current value. */
    internal class Row(private val current: String) : ColoredListCellRenderer<String>() {
        var matcher: MinusculeMatcher? = null

        override fun customizeCellRenderer(list: JList<out String>, value: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
            ipad = JBUI.insets(2, 8, 2, 12)
            icon = if (value == current) AllIcons.Actions.Checked else EmptyIcon.ICON_16
            iconTextGap = JBUI.scale(6)
            val text = value.orEmpty()
            val m = matcher
            if (m == null) append(text)
            else SpeedSearchUtil.appendColoredFragmentForMatcher(text, this, SimpleTextAttributes.REGULAR_ATTRIBUTES, m, list.background, selected)
        }
    }

    /** For tests: whether the look-and-feel list can still be opened by the mouse. */
    internal fun lafListReachableByMouse(): Boolean {
        val lafPopup = ui?.getAccessibleChild(this, 0) as? ComboPopup ?: return false
        val targets = listOf<Component>(this) + (this as Container).components.filterIsInstance<JButton>()
        return targets.any { c -> c.mouseListeners.any { it === lafPopup.mouseListener } }
    }
}

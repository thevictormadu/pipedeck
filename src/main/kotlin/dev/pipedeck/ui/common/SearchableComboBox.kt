package dev.pipedeck.ui.common

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.speedSearch.SpeedSearchUtil
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import javax.swing.JList
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.ui.CollectionComboBoxModel
import com.intellij.ui.popup.AbstractPopup
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.SwingUtilities
import javax.swing.plaf.basic.ComboPopup

/**
 * Editable combo box whose drop-down is the platform chooser popup with type-to-filter (speed search, field always shown), for long
 * lists such as kubeconfig contexts. Make it editable to also allow typing a value (set after construction; doing it in `init`
 * leaves the macOS combo UI without an editor component).
 *
 * The look and feel opens its own list straight from the arrow button's mouse listener (not through
 * [setPopupVisible]), so that listener is swapped for one that opens the chooser popup; the keyboard toggle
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
        val current = (editor?.item as? String ?: selectedItem as? String)?.trim().orEmpty()
        val all = items.items.toList()
        popup = JBPopupFactory.getInstance().createPopupChooserBuilder(all)
            .setRenderer(Row(current))
            .setNamerForFiltering { it }
            .setSelectedValue(current.takeIf { it in all } ?: all.firstOrNull(), true)
            .setVisibleRowCount(12)
            .setAccessibleName(title)
            .setRequestFocus(true)
            .setMinSize(Dimension(width, 0))
            .setItemChosenCallback { selectedItem = it }
            .addListener(object : JBPopupListener {
                override fun onClosed(event: LightweightWindowEvent) { popup = null; closedAt = System.currentTimeMillis() }
            })
            .createPopup().also {
                // Keep the type-to-filter field visible from the start (must be set before showing).
                (it as? AbstractPopup)?.setSpeedSearchAlwaysShown()
                it.showUnderneathOf(this)
            }
    }

    /** Padded row with type-to-filter matches highlighted and a check mark on the current value. */
    internal class Row(private val current: String) : ColoredListCellRenderer<String>() {

        override fun customizeCellRenderer(list: JList<out String>, value: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
            ipad = JBUI.insets(2, 8, 2, 12)
            icon = if (value == current) AllIcons.Actions.Checked else EmptyIcon.ICON_16
            iconTextGap = JBUI.scale(6)
            append(value.orEmpty())
            SpeedSearchUtil.applySpeedSearchHighlighting(list, this, true, selected)
        }
    }

    /** For tests: whether the look-and-feel list can still be opened by the mouse. */
    internal fun lafListReachableByMouse(): Boolean {
        val lafPopup = ui?.getAccessibleChild(this, 0) as? ComboPopup ?: return false
        val targets = listOf<Component>(this) + (this as Container).components.filterIsInstance<JButton>()
        return targets.any { c -> c.mouseListeners.any { it === lafPopup.mouseListener } }
    }
}

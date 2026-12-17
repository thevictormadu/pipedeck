package dev.pipedeck.ui.common

import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.CollectionComboBoxModel
import java.awt.Dimension

/**
 * Editable combo box whose drop-down is a popup with a search field above the list, for long lists such as
 * kubeconfig contexts. Make it editable to also allow typing a value (set after construction; doing it in `init`
 * leaves the macOS combo UI without an editor component).
 */
class SearchableComboBox(private val items: CollectionComboBoxModel<String>, private val title: String) : ComboBox<String>(items) {
    private var popup: JBPopup? = null

    override fun setPopupVisible(visible: Boolean) {
        if (!visible) { popup?.cancel(); return }
        if (popup?.isVisible == true || !isShowing) return
        val current = (editor.item as? String)?.trim().orEmpty()
        val builder = JBPopupFactory.getInstance().createPopupChooserBuilder(items.items.toList())
            .setTitle(title)
            .setNamerForFiltering { it }
            .setFilterAlwaysVisible(true)
            .setVisibleRowCount(12)
            .setItemChosenCallback { selectedItem = it }
            .setMinSize(Dimension(width, 0))
            .setRequestFocus(true)
            .addListener(object : com.intellij.openapi.ui.popup.JBPopupListener {
                override fun onClosed(event: com.intellij.openapi.ui.popup.LightweightWindowEvent) { popup = null }
            })
        if (current in items.items) builder.setSelectedValue(current, true)
        popup = builder.createPopup().also { it.showUnderneathOf(this) }
    }

    override fun isPopupVisible(): Boolean = popup?.isVisible == true
}

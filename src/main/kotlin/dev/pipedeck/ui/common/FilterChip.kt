package dev.pipedeck.ui.common

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel

/**
 * Compact filter control. Unset: dimmed "Label ▾". Set: highlighted value with a ✕ that clears it.
 * Clicking the text (or Enter/Space/Down when focused) opens a list of options.
 */
class FilterChip<T>(
    val label: String,
    var options: List<T>,
    private val text: (T) -> String,
    private val defaultValue: T?,
    private val onChange: (T?) -> Unit,
    private val showDefaultText: Boolean = false,
) : JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)) {
    // Left edge of the first chip lines up with the search field; chips are spaced by the right border.
    private val main = JBLabel().apply { cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR); isFocusable = true }
    private val clear = JBLabel(AllIcons.Actions.Close).apply {
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR); border = JBUI.Borders.emptyLeft(4); toolTipText = "Clear $label filter"
        accessibleContext.accessibleName = "Clear $label filter"
    }
    private var value: T? = defaultValue

    init {
        isOpaque = false
        border = JBUI.Borders.emptyRight(10)
        add(main); add(clear)
        main.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = showPopup()
        })
        main.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode in listOf(KeyEvent.VK_ENTER, KeyEvent.VK_SPACE, KeyEvent.VK_DOWN)) { showPopup(); e.consume() }
            }
        })
        clear.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { set(defaultValue); onChange(defaultValue) }
        })
        render()
    }

    fun set(v: T?) {
        value = v
        render()
    }

    fun isSet() = value != null && value != defaultValue

    private fun render() {
        val v = value
        main.text = if (v != null && (isSet() || showDefaultText)) text(v) else label
        main.icon = if (isSet()) null else AllIcons.General.ArrowDown
        main.horizontalTextPosition = JBLabel.LEFT
        main.foreground = if (isSet()) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
        main.toolTipText = "$label: ${v?.let(text) ?: "any"}"
        main.accessibleContext.accessibleName = "$label filter, ${v?.let(text) ?: "not set"}"
        clear.isVisible = isSet()
        revalidate(); repaint()
    }

    /** Opens the options list under [anchor], e.g. the overflow chip when this chip is hidden. */
    fun showPopup(anchor: javax.swing.JComponent = main) {
        JBPopupFactory.getInstance().createPopupChooserBuilder(options)
            .setRenderer(com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it?.let(text) ?: "" })
            .setItemChosenCallback { set(it); onChange(it) }
            .setNamerForFiltering { text(it) }
            .setTitle(label)
            .createPopup()
            .showUnderneathOf(anchor)
    }
}

/** "More ▾" chip listing filters that did not fit; picking one opens that filter's options. */
class OverflowChip(private val hidden: () -> List<FilterChip<*>>) : JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)) {
    private val main = JBLabel("More", AllIcons.General.ArrowDown, JBLabel.LEFT).apply {
        horizontalTextPosition = JBLabel.LEFT
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR); isFocusable = true
        foreground = UIUtil.getContextHelpForeground()
        toolTipText = "More filters"
        accessibleContext.accessibleName = "More filters"
    }

    init {
        isOpaque = false
        border = JBUI.Borders.emptyRight(10)
        add(main)
        main.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = showPopup()
        })
        main.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode in listOf(KeyEvent.VK_ENTER, KeyEvent.VK_SPACE, KeyEvent.VK_DOWN)) { showPopup(); e.consume() }
            }
        })
    }

    private fun showPopup() {
        val chips = hidden()
        if (chips.isEmpty()) return
        JBPopupFactory.getInstance().createPopupChooserBuilder(chips)
            .setRenderer(com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it?.label ?: "" })
            .setItemChosenCallback { chip -> javax.swing.SwingUtilities.invokeLater { chip.showPopup(main) } }
            .setTitle("More Filters")
            .createPopup()
            .showUnderneathOf(main)
    }
}

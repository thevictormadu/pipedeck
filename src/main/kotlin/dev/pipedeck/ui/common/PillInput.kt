package dev.pipedeck.ui.common

import com.intellij.icons.AllIcons
import com.intellij.ui.JBColor
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel

/**
 * One value at a time: Enter (or comma/Tab) turns the typed text into a pill; invalid text stays in the field with a
 * message instead of being added. Pills are removed with their ✕ or Backspace on an empty field. A pasted list is split.
 */
class PillInput(
    private val placeholder: String,
    private val problem: (String) -> String?,
    private val onChange: () -> Unit = {},
) : JPanel(BorderLayout(0, JBUI.scale(4))) {
    private val pills = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply { isOpaque = false }
    val field = JBTextField().apply { emptyText.text = placeholder; columns = 28 }
    private val error = JBLabel().apply { foreground = JBColor.RED; font = smallFont(); isVisible = false }
    private val items = mutableListOf<String>()

    var values: List<String>
        get() = items.toList()
        set(v) { items.clear(); v.distinct().forEach { items += it }; rebuild() }

    init {
        isOpaque = false
        add(pills, BorderLayout.NORTH)
        add(field, BorderLayout.CENTER)
        add(error, BorderLayout.SOUTH)
        field.focusTraversalKeysEnabled = false
        field.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_ENTER -> { commit(); e.consume() }
                    KeyEvent.VK_TAB -> {
                        if (field.text.isNotBlank()) { commit(); e.consume() } else if (e.isShiftDown) field.transferFocusBackward() else field.transferFocus()
                    }
                    KeyEvent.VK_BACK_SPACE -> if (field.text.isEmpty() && items.isNotEmpty()) { remove(items.last()); e.consume() }
                }
            }
            override fun keyTyped(e: KeyEvent) { if (e.keyChar == ',' || e.keyChar == ';') { commit(); e.consume() } }
        })
        field.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) {
                if (field.text.any { it == '\n' || it == ',' || it == ' ' }) javax.swing.SwingUtilities.invokeLater { commit() } else showError(null)
            }
        })
        field.addFocusListener(object : FocusAdapter() { override fun focusLost(e: FocusEvent) { if (problem(field.text.trim()) == null) commit() } })
        rebuild()
    }

    /** Pills plus valid text still in the field, without changing the UI (safe for "is modified" checks). */
    fun valuesIncludingTyped(): List<String> =
        (items + field.text.split(',', ';', ' ', '\n', '\t').map { it.trim() }.filter { it.isNotEmpty() && problem(it) == null }).distinct()

    /** Adds every valid value typed so far; returns false (and explains why) when something could not be added. */
    fun commit(): Boolean {
        val parts = field.text.split(',', ';', ' ', '\n', '\t').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) { field.text = ""; showError(null); return true }
        val bad = mutableListOf<String>()
        var added = false
        parts.forEach { p ->
            when {
                p in items -> Unit
                problem(p) != null -> bad += p
                else -> { items += p; added = true }
            }
        }
        if (added) { rebuild(); onChange() }
        // Only the first rejected value stays editable (a separator left in the field would re-trigger commit).
        field.text = bad.firstOrNull().orEmpty()
        showError(bad.firstOrNull()?.let { "'$it': ${problem(it)}" + if (bad.size > 1) " (and ${bad.size - 1} more not added)" else "" })
        return bad.isEmpty()
    }

    private fun remove(v: String) { items.remove(v); rebuild(); onChange(); field.requestFocusInWindow() }

    private fun showError(text: String?) { error.text = text.orEmpty(); error.isVisible = text != null; revalidate() }

    private fun rebuild() {
        pills.removeAll()
        items.forEach { pills.add(pill(it)) }
        pills.isVisible = items.isNotEmpty()
        revalidate(); repaint()
    }

    private fun pill(v: String) = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
        background = JBColor.namedColor("Tag.background", JBColor(0xDFE1E5, 0x43454A))
        border = JBUI.Borders.compound(RoundedLineBorder(JBColor.border(), JBUI.scale(12)), JBUI.Borders.empty(1, 6, 1, 2))
        add(JBLabel(v).apply { foreground = UIUtil.getLabelForeground() })
        add(JBLabel(AllIcons.Actions.Close).apply {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR); toolTipText = "Remove $v"
            accessibleContext.accessibleName = "Remove $v"
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) = remove(v)
                override fun mouseEntered(e: MouseEvent) { icon = AllIcons.Actions.CloseHovered }
                override fun mouseExited(e: MouseEvent) { icon = AllIcons.Actions.Close }
            })
        })
    }
}

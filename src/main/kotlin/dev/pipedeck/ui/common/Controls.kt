package dev.pipedeck.ui.common

import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.Alarm
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import java.awt.FlowLayout
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/** Debounced search field (case-insensitive matching is done by the filters). */
class DebouncedSearchField(placeholder: String, private val onChange: (String) -> Unit) : SearchTextField(false) {
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD)

    init {
        textEditor.emptyText.text = placeholder
        textEditor.accessibleContext.accessibleName = placeholder
        addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                alarm.cancelAllRequests()
                alarm.addRequest({ onChange(text) }, 200)
            }
        })
    }

    fun setTextSilently(value: String) {
        if (text != value) text = value
    }

    fun dispose() = alarm.dispose()
}

/** Visible active-filter chips plus a reset link. Hidden when no filter is active. */
class ChipsPanel(private val onReset: () -> Unit) : JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))) {
    init {
        isOpaque = false
        isVisible = false
    }

    fun setChips(chips: List<Pair<String, () -> Unit>>) {
        removeAll()
        for ((text, remove) in chips) {
            val link = ActionLink("$text ✕") { remove() }
            link.toolTipText = "Remove filter: $text"
            link.accessibleContext.accessibleName = "Remove filter $text"
            add(link)
        }
        if (chips.isNotEmpty()) add(ActionLink("Reset all") { onReset() })
        isVisible = chips.isNotEmpty()
        revalidate(); repaint()
    }
}

fun toggle(text: String, description: String, selected: () -> Boolean, set: (Boolean) -> Unit): ToggleAction =
    object : DumbAwareToggleAction(text, description, null) {
        override fun isSelected(e: AnActionEvent) = selected()
        override fun setSelected(e: AnActionEvent, state: Boolean) = set(state)
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

fun action(
    text: String, description: String? = null, icon: javax.swing.Icon? = null,
    enabled: () -> Boolean = { true }, visible: () -> Boolean = { true }, run: () -> Unit,
): AnAction =
    object : DumbAwareAction(text, description, icon) {
        override fun actionPerformed(e: AnActionEvent) = run()
        override fun update(e: AnActionEvent) {
            e.presentation.isVisible = visible()
            e.presentation.isEnabled = enabled()
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

/** Opens [url] in the browser; hidden when there is no verified link. */
fun browserAction(text: String, description: String? = null, url: () -> String?): AnAction =
    action(text, description ?: "Open in the CI web UI", com.intellij.icons.AllIcons.General.Web, visible = { url() != null }) {
        url()?.let { com.intellij.ide.BrowserUtil.browse(it) }
    }

fun wrappedLabel(text: String): JBLabel = JBLabel(text).apply { setAllowAutoWrapping(true); setCopyable(true) }

/** The refresh icon turning while a refresh runs (12 frames, one turn per second). */
object RefreshIcons {
    val spinning: javax.swing.Icon by lazy {
        val base = com.intellij.icons.AllIcons.Actions.Refresh
        com.intellij.ui.AnimatedIcon(1000 / 12, *Array(12) { i -> rotated(base, i * 30.0) })
    }

    private fun rotated(icon: javax.swing.Icon, degrees: Double) = object : javax.swing.Icon {
        override fun getIconWidth() = icon.iconWidth
        override fun getIconHeight() = icon.iconHeight
        override fun paintIcon(c: java.awt.Component?, g: java.awt.Graphics, x: Int, y: Int) {
            val g2 = g.create() as java.awt.Graphics2D
            try {
                g2.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g2.rotate(Math.toRadians(degrees), x + icon.iconWidth / 2.0, y + icon.iconHeight / 2.0)
                icon.paintIcon(c, g2, x, y)
            } finally {
                g2.dispose()
            }
        }
    }
}

/** A Refresh toolbar action whose icon turns while [busy]. */
fun refreshAction(text: String, description: String?, busy: () -> Boolean, enabled: () -> Boolean = { true }, run: () -> Unit): AnAction =
    object : DumbAwareAction(text, description, com.intellij.icons.AllIcons.Actions.Refresh) {
        override fun actionPerformed(e: AnActionEvent) = run()
        override fun update(e: AnActionEvent) {
            val spinning = busy()
            e.presentation.icon = if (spinning) RefreshIcons.spinning else com.intellij.icons.AllIcons.Actions.Refresh
            e.presentation.disabledIcon = if (spinning) RefreshIcons.spinning else null
            e.presentation.isEnabled = enabled()
        }

        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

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

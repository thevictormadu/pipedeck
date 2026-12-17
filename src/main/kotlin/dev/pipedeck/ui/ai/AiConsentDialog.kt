package dev.pipedeck.ui.ai

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.ai.AiRequest
import dev.pipedeck.infrastructure.ai.AiConfig
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** Shows exactly what will be sent (masked) before the first AI request from a project (decision 76). */
class AiConsentDialog(project: Project, private val request: AiRequest, private val config: AiConfig, private val readOnly: Boolean = false) :
    DialogWrapper(project, true) {
    init {
        title = if (readOnly) "Text Sent to the AI Command" else "Send Log Excerpt to AI?"
        if (readOnly) setCancelButtonText("Close") else setOKButtonText("Send")
        init()
    }

    override fun createActions() = if (readOnly) arrayOf(cancelAction) else super.createActions()

    override fun createCenterPanel(): JComponent {
        val facts = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); border = JBUI.Borders.emptyBottom(8) }
        fun line(text: String, icon: javax.swing.Icon? = null, help: Boolean = false) =
            facts.add(JBLabel(text, icon, JBLabel.LEFT).apply { alignmentX = 0f; if (help) foreground = UIUtil.getContextHelpForeground() })
        if (!readOnly) line("PipeDeck will run your AI command once with this text on its standard input.")
        line("Command: ${config.preset.label} · model: ${config.modelLabel}")
        line("Size: ${AiSummaryPanel.kb(request.promptBytes)} · ${request.excerpt.sentLines} of ${request.excerpt.totalLines} lines" +
            " · ${request.maskedValues} value(s) masked")
        if (config.preset.toolsDisabled) line("Tools are switched off and it runs in an empty temporary folder.", help = true)
        else line("This command's tools cannot be switched off by PipeDeck: a log could ask it to act. You will be asked each time.", AllIcons.General.Warning)
        if (!readOnly) line("Masking is best effort: review the text. Nothing is stored by PipeDeck. Asked once per project.", help = true)
        val text = JBTextArea(request.prompt).apply {
            isEditable = false; lineWrap = false; caretPosition = 0
            font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, UIUtil.getLabelFont().size)
        }
        return JPanel(BorderLayout()).apply {
            add(facts, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(text).apply { preferredSize = Dimension(JBUI.scale(760), JBUI.scale(420)) }, BorderLayout.CENTER)
        }
    }

    companion object {
        fun showSent(project: Project, request: AiRequest, config: AiConfig) { AiConsentDialog(project, request, config, readOnly = true).show() }
    }
}

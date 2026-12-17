package dev.pipedeck.ui.ai

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.ai.AiMarkdown
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.infrastructure.ai.AiEvent
import dev.pipedeck.ui.common.RowColors
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.common.smallFont
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.Timer

/** Streams one AI answer into rendered (escaped) Markdown; Cancel kills the CLI. Nothing is stored. */
class AiSummaryPanel(private val project: Project, private val file: AiSummaryFile) : Disposable {
    private val service = PipeDeckService.getInstance(project)
    private val answer = StringBuilder()
    private var failure: AiEvent.Failed? = null
    private var job: Job? = null
    private var disposed = false
    private var startedAt = LocalTime.now()
    private val titleLabel = JBLabel("", AllIcons.Actions.AiIntentionBulb, JBLabel.LEFT).apply { font = font.deriveFont(Font.BOLD) }
    private val metaLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); font = smallFont() }
    private val statusLabel = JBLabel().apply { font = smallFont() }
    private val note = JBLabel("AI-generated from a masked excerpt; check it before acting on it.").apply {
        foreground = UIUtil.getContextHelpForeground(); font = smallFont()
    }
    private val pane = JEditorPane().apply {
        // Our own escaped HTML: no links, images or remote content (AiMarkdown).
        editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().build()
        isEditable = false
        border = JBUI.Borders.empty(8, 14)
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
    }
    private val repaintTimer = Timer(150) { render() }.apply { isRepeats = false }

    val component = JPanel(BorderLayout())
    val preferredFocus: JComponent get() = pane

    init {
        val group = DefaultActionGroup().apply {
            add(action("Stop", "Stop the AI command", AllIcons.Actions.Suspend, enabled = { running() }) { cancel() })
            add(action("Regenerate", "Ask again with the same excerpt", AllIcons.Actions.Refresh, enabled = { !running() }) { start() })
            add(action("Copy Summary", "Copy the answer as Markdown", AllIcons.Actions.Copy, enabled = { answer.isNotBlank() }) {
                CopyPasteManager.getInstance().setContents(StringSelection(answer.toString()))
            })
            add(action("Show Sent Text", "Exactly what was sent to the AI command (masked)", AllIcons.Actions.Preview) {
                AiConsentDialog.showSent(project, file.request, file.config)
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("PipeDeckAiSummary", group, true)
        toolbar.targetComponent = pane
        toolbar.component.isOpaque = false
        val info = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false
            for (c in listOf<JComponent>(titleLabel, metaLabel, statusLabel, note)) { c.alignmentX = 0f; add(c) }
        }
        val header = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(RowColors.separator), JBUI.Borders.empty(8, 12, 8, 6))
            add(info, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }
        component.add(header, BorderLayout.NORTH)
        component.add(ScrollPaneFactory.createScrollPane(pane, true), BorderLayout.CENTER)
        file.restart = { start() }
        start()
    }

    private fun running() = job?.isActive == true

    fun start() {
        if (disposed) return
        job?.cancel()
        answer.clear(); failure = null; startedAt = LocalTime.now()
        val request = file.request
        val config = file.config
        titleLabel.text = "AI summary · ${request.source.title}"
        val masked = if (request.maskedValues > 0) " · ${request.maskedValues} value(s) masked" else ""
        metaLabel.text = "${config.preset.label} · model: ${config.modelLabel} · sent ${kb(request.promptBytes)}" +
            " (${request.excerpt.sentLines} of ${request.excerpt.totalLines} lines)$masked"
        setStatus("Asking ${config.preset.label}…", AnimatedIcon.Default.INSTANCE)
        render()
        val myJob = service.scope.launch {
            AiSummaryOpener.cli.run(config, request.prompt).collect { e ->
                ApplicationManager.getApplication().invokeLater({ if (!disposed) onEvent(e) }, ModalityState.any())
            }
        }
        job = myJob
        myJob.invokeOnCompletion { cause ->
            if (cause is kotlinx.coroutines.CancellationException) ApplicationManager.getApplication().invokeLater({
                if (!disposed && job === myJob) { setStatus("Stopped.", AllIcons.General.Warning); render() }
            }, ModalityState.any())
        }
    }

    private fun cancel() { job?.cancel() }

    private fun onEvent(e: AiEvent) {
        when (e) {
            is AiEvent.Text -> { answer.append(e.text); if (!repaintTimer.isRunning) repaintTimer.start() }
            AiEvent.Done -> {
                setStatus("Answered at ${startedAt.format(TIME)} in ${java.time.Duration.between(startedAt, LocalTime.now()).seconds} s.", null)
                render()
            }
            is AiEvent.Failed -> { failure = e; setStatus("Failed.", AllIcons.General.Error); render() }
        }
    }

    private fun setStatus(text: String, icon: javax.swing.Icon?) { statusLabel.text = text; statusLabel.icon = icon }

    private fun render() {
        val body = StringBuilder()
        failure?.let { f ->
            body.append("<h4>The AI command failed</h4><pre><code>").append(AiMarkdown.escape(f.message)).append("</code></pre>")
            f.hint?.let { body.append("<p>").append(AiMarkdown.inline(it)).append("</p>") }
        }
        body.append(AiMarkdown.toHtml(answer.toString()))
        if (body.isEmpty() && running()) body.append("<p>Waiting for the answer…</p>")
        val font = UIUtil.getLabelFont()
        val codeBg = com.intellij.ui.ColorUtil.toHtmlColor(com.intellij.ui.JBColor(0xF2F3F5, 0x2B2D30))
        val mono = "font-family: '${com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme.editorFontName}', monospace;"
        pane.text = "<html><head><style>body { font-family: '${font.family}'; font-size: ${font.size}pt; } " +
            "pre { $mono background-color: $codeBg; padding: 6px; margin-top: 4px; margin-bottom: 6px; } code { $mono } " +
            "h3 { font-size: ${font.size + 3}pt; font-weight: bold; margin-top: 12px; margin-bottom: 4px; } " +
            "h4, h5 { font-size: ${font.size + 1}pt; font-weight: bold; margin-top: 10px; margin-bottom: 4px; } " +
            "p { margin-top: 4px; margin-bottom: 4px; } ul, ol { margin-top: 2px; margin-bottom: 4px; margin-left: 18px; } li { margin-top: 2px; }" +
            "</style></head><body>$body</body></html>"
    }

    override fun dispose() {
        disposed = true
        repaintTimer.stop()
        job?.cancel()
        file.restart = null
    }

    companion object {
        private val TIME = DateTimeFormatter.ofPattern("HH:mm")
        fun kb(bytes: Int) = if (bytes < 1024) "$bytes B" else String.format("%.1f KB", bytes / 1024.0)
    }
}

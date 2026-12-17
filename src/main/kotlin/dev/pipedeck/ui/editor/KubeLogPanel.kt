package dev.pipedeck.ui.editor

import com.intellij.execution.impl.ConsoleViewUtil
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.find.EditorSearchSession
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.EditorMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.logs.LogSearch
import dev.pipedeck.application.logs.LogSession
import dev.pipedeck.application.logs.LogState
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.ui.common.Badge
import dev.pipedeck.ui.common.BadgeComponent
import dev.pipedeck.ui.common.RowColors
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.common.WrappingText
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.common.smallFont
import dev.pipedeck.ui.common.toggle
import dev.pipedeck.ui.toolwindow.PipeDeckNavigator
import dev.pipedeck.domain.model.BuildStatus
import java.awt.BorderLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * One exact pod container log (PD-064). The header always names context, namespace, pod, container and whether this
 * is the current (live) or previous instance. When the stream ends it is not resumed or moved to another pod
 * automatically; Reconnect reloads the last lines of the same pod and container.
 */
class KubeLogPanel(
    private val project: Project,
    private val file: KubeLogFile,
    private val session: LogSession,
) : Disposable {
    private val document = EditorFactory.getInstance().createDocument("")
    private val editor: EditorEx = EditorFactory.getInstance().createViewer(document, project, EditorKind.CONSOLE) as EditorEx
    private val service = PipeDeckService.getInstance(project)
    private val key = file.key

    private var disposed = false
    private var follow = true
    private var programmatic = false
    private var newLines = 0
    private var epoch = -1
    private val errorHighlighters = ArrayList<RangeHighlighter>()
    /** Display-only JSON pretty-printing; [shownLines] is how many document lines each retained log line occupies. */
    private var formatJson = false
    private var jsonDetected = false
    private val shownLines = ArrayDeque<Int>()
    private val jsonHighlighters = ArrayList<RangeHighlighter>()

    private val badge = BadgeComponent()
    private val metaLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); font = smallFont() }
    private val messageHolder = JPanel(BorderLayout()).apply { isOpaque = false }
    private val replacedHolder = JPanel(BorderLayout()).apply { isOpaque = false }
    private val truncationLabel = JBLabel("Older lines were dropped to stay within the memory limit.").apply {
        foreground = UIUtil.getContextHelpForeground(); font = smallFont()
    }
    private val newLinesLink = ActionLink("") { jumpToEnd() }

    val component = JPanel(BorderLayout())
    val preferredFocus: JComponent get() = editor.contentComponent

    init {
        ConsoleViewUtil.setupConsoleEditor(editor, false, true)
        editor.settings.apply {
            isLineNumbersShown = true
            isFoldingOutlineShown = false
            isAdditionalPageAtBottom = false
            isCaretRowShown = false
            isUseSoftWraps = true
        }
        editor.isViewer = true
        (editor.markupModel as? EditorMarkupModel)?.isErrorStripeVisible = true
        editor.setBorder(JBUI.Borders.emptyTop(4))
        editor.setPlaceholder("Waiting for log output…")
        (ActionManager.getInstance().getAction("ConsoleEditorPopupMenu") as? ActionGroup)?.let { g ->
            editor.installPopupHandler(com.intellij.openapi.editor.impl.ContextMenuPopupHandler.Simple(g))
        }
        editor.scrollingModel.addVisibleAreaListener { e ->
            if (programmatic) return@addVisibleAreaListener
            val va = e.newRectangle
            val atBottom = va.y + va.height >= editor.contentComponent.height - JBUI.scale(4)
            if (atBottom != follow) { follow = atBottom; if (atBottom) clearNewLines() }
        }

        val find = action("Find in Log", "Search this log with the editor find bar", AllIcons.Actions.Find) { openFind() }
        find.registerCustomShortcutSet(ActionManager.getInstance().getAction(IdeActions.ACTION_FIND).shortcutSet, component)
        val group = DefaultActionGroup().apply {
            add(find)
            add(action("Previous Error Line", "Jump to the previous line that looks like an error", AllIcons.Actions.PreviousOccurence) { jumpError(false) })
            add(action("Next Error Line", "Jump to the next line that looks like an error", AllIcons.Actions.NextOccurence) { jumpError(true) })
            addSeparator()
            add(toggle("Follow Output", "Keep the view at the newest line (scrolling up pauses following)", { follow }) { setFollow(it) }
                .also { it.templatePresentation.icon = AllIcons.RunConfigurations.Scroll_down })
            add(toggle("Soft-wrap", "Wrap long lines", { editor.settings.isUseSoftWraps }) { editor.settings.isUseSoftWraps = it }
                .also { it.templatePresentation.icon = AllIcons.Actions.ToggleSoftWrap })
            add(object : com.intellij.openapi.project.DumbAwareToggleAction("Format JSON",
                "Pretty-print JSON log lines (display only; other lines are shown as received)", AllIcons.Actions.PrettyPrint) {
                override fun isSelected(e: com.intellij.openapi.actionSystem.AnActionEvent) = formatJson
                override fun setSelected(e: com.intellij.openapi.actionSystem.AnActionEvent, state: Boolean) { formatJson = state; rerender() }
                override fun update(e: com.intellij.openapi.actionSystem.AnActionEvent) {
                    super.update(e)
                    e.presentation.isEnabled = jsonDetected || formatJson
                    e.presentation.description = if (jsonDetected) "JSON lines detected: pretty-print them (display only)"
                        else "No JSON lines detected in this log"
                }
                override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
            })
            add(toggle("Show Timestamps", "Prefix lines with the time the container wrote them (reloads the last lines)", { file.timestamps }) {
                file.timestamps = it; session.reconnect()
            }.also { it.templatePresentation.icon = AllIcons.Vcs.History })
            addSeparator()
            add(action("Stop Stream", "Stops reading this log locally. The pod is not affected.", AllIcons.Actions.Suspend,
                enabled = { session.state.active }) { session.stop() })
            add(action("Reconnect", if (key.allPods) "Reload the last ${file.tail} lines of each current pod" else "Reload the last ${KubeLogFile.TAIL} lines of this same pod and container", AllIcons.Actions.Refresh,
                enabled = { !session.state.active }) { session.reconnect() })
            add(action("Clear Displayed Log", "Clears only what is shown here", AllIcons.Actions.GC) { session.clearDisplay() })
            add(action("Copy kubectl Command", "The equivalent read-only command, to run yourself", AllIcons.Actions.Copy) {
                CopyPasteManager.getInstance().setContents(StringSelection(command()))
            })
            addSeparator()
            add(dev.pipedeck.ui.ai.AiEntryPoints.toolbarAction("Ask your AI command to summarise the loaded log lines (masked excerpt)",
                hasText = { session.buffer.lineCount > 0 }) {
                dev.pipedeck.ui.ai.AiEntryPoints.summarisePodLog(project, file) { session.buffer.snapshot() }
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("PipeDeckPodLog", group, true)
        toolbar.targetComponent = editor.contentComponent
        toolbar.component.isOpaque = false
        toolbar.component.border = JBUI.Borders.empty()

        val title = JPanel(com.intellij.ui.components.panels.HorizontalLayout(0)).apply {
            isOpaque = false
            add(badge); add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(JBLabel(if (key.allPods) "${key.pod} · all pods" else key.pod).apply { font = font.deriveFont(Font.BOLD) })
            add(JBLabel(" › ").apply { foreground = UIUtil.getContextHelpForeground() })
            add(JBLabel(key.container).apply { font = font.deriveFont(Font.BOLD) })
            add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(JBLabel(when {
                key.allPods -> "lines prefixed by pod; pods present when the stream started"
                key.previous -> "previous container instance"
                else -> "current container instance"
            }).apply {
                foreground = UIUtil.getContextHelpForeground(); font = smallFont()
            })
            toolTipText = file.scopeText
        }
        val switches = JPanel(com.intellij.ui.components.panels.HorizontalLayout(0)).apply {
            isOpaque = false
            if (key.allPods) {
                add(ActionLink("Deployment events") {
                    KubeEditorOpener.openEvents(project, dev.pipedeck.application.workload.EventScope.Deployment(file.binding), file.pipeline)
                })
                return@apply
            }
            add(ActionLink(if (key.previous) "Open current log" else "Open previous log") { openSibling(key.container, !key.previous) })
            file.containers.filter { it != key.container }.forEach { c ->
                add(Box.createHorizontalStrut(JBUI.scale(12)))
                add(ActionLink("Container $c") { openSibling(c, key.previous) })
            }
            add(Box.createHorizontalStrut(JBUI.scale(12)))
            add(ActionLink("Pod events") {
                KubeEditorOpener.openEvents(project, dev.pipedeck.application.workload.EventScope.Pod(file.binding, key.pod, key.podUid), file.pipeline)
            })
        }
        val info = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false
            for (c in listOf<JComponent>(title, Box.createVerticalStrut(JBUI.scale(4)) as JComponent, metaLabel, switches, messageHolder, replacedHolder, truncationLabel)) {
                c.alignmentX = 0f; add(c)
            }
        }
        val header = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(RowColors.separator), JBUI.Borders.empty(8, 12, 8, 6))
            add(info, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }
        newLinesLink.border = JBUI.Borders.empty(4, 12)
        component.add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            for (c in listOf<JComponent>(header, newLinesLink)) { c.alignmentX = 0f; add(c) }
        }, BorderLayout.NORTH)
        component.add(editor.component, BorderLayout.CENTER)

        session.addListener(this) { onSessionChanged() }
        service.addListener(this) { updateReplaced() }
        onSessionChanged()
    }

    private fun command() = if (key.allPods)
        "kubectl --context ${key.context} -n ${key.namespace} logs --selector=${key.selector} -c ${key.container} --tail=${file.tail} --follow --prefix" +
            " --max-log-requests=${file.request().maxRequests}" + (if (file.timestamps) " --timestamps" else "")
    else "kubectl --context ${key.context} -n ${key.namespace} logs ${key.pod} -c ${key.container} --tail=${KubeLogFile.TAIL}" +
        (if (key.previous) " --previous" else " --follow") + (if (file.timestamps) " --timestamps" else "")

    private fun openSibling(container: String, previous: Boolean) =
        KubeEditorOpener.openLogs(project, file.binding, file.pipeline, key.pod, key.podUid, file.containers, container, previous)

    private fun openFind() {
        val s = EditorSearchSession.get(editor) ?: EditorSearchSession.start(editor, project)
        s.component.searchTextComponent.requestFocusInWindow()
    }

    /** State label for a pod log; "completed" means different things for a follow stream and a previous instance. */
    private fun stateBadge(): Badge = when (session.state) {
        LogState.CONNECTING -> Badge("Connecting", StatusUi.icon(BuildStatus.PENDING), RowColors.pending)
        LogState.LIVE -> Badge("Live", StatusUi.icon(BuildStatus.RUNNING), RowColors.running)
        LogState.REPLAYING -> Badge("Loading", StatusUi.icon(BuildStatus.PENDING), RowColors.pending)
        LogState.RECONNECTING -> Badge("Reconnecting", StatusUi.icon(BuildStatus.PENDING), RowColors.pending)
        LogState.COMPLETED -> if (key.previous) Badge("Previous", AllIcons.Vcs.History, RowColors.neutral)
            else Badge("Ended", StatusUi.icon(BuildStatus.ABORTED), RowColors.neutral)
        LogState.STOPPED -> Badge("Stopped", StatusUi.icon(BuildStatus.ABORTED), RowColors.neutral)
        LogState.DISCONNECTED -> Badge("Disconnected", AllIcons.General.Warning, RowColors.failure)
        LogState.UNAVAILABLE -> Badge("Unavailable", AllIcons.General.Warning, RowColors.failure)
    }

    private fun stateText(): String = when (session.state) {
        LogState.LIVE -> "following new lines"
        LogState.COMPLETED -> when {
            key.previous -> "log of the container instance before its last restart"
            key.allPods -> "stream ended (pods stopped or the connection closed); Reconnect reads the current pods"
            else -> "stream ended (container stopped or the connection closed)"
        }
        LogState.STOPPED -> "stopped locally; the pod is not affected"
        else -> session.state.label.lowercase()
    }

    private fun onSessionChanged() {
        if (editor.isDisposed) return
        applyDrain()
        badge.update(stateBadge(), false, false)
        badge.maximumSize = badge.preferredSize
        metaLabel.text = listOf(
            "${key.context} / ${key.namespace}",
            "${file.binding.environment} · ${file.binding.name}",
            (if (key.allPods) "last ${file.tail} lines per pod" else "last ${KubeLogFile.TAIL} lines") + if (!key.previous) ", then live" else "",
            stateText(),
            "${session.buffer.lineCount} lines",
        ).joinToString("  ·  ")
        metaLabel.toolTipText = file.scopeText
        messageHolder.removeAll()
        session.message?.let { m ->
            val failed = session.state == LogState.UNAVAILABLE || session.state == LogState.DISCONNECTED
            messageHolder.add(WrappingText.row(if (failed) AllIcons.General.Warning else AllIcons.General.Information, m, UIUtil.getLabelFont(),
                if (failed) UIUtil.getErrorForeground() else UIUtil.getLabelForeground()).apply { border = JBUI.Borders.emptyTop(4) })
        }
        truncationLabel.isVisible = session.buffer.truncated
        if (session.state == LogState.UNAVAILABLE) editor.setPlaceholder(session.message ?: "Log unavailable")
        else if (session.state == LogState.COMPLETED && document.textLength == 0) editor.setPlaceholder(if (key.allPods) "The pods wrote no output." else "The container wrote no output.")
        newLinesLink.isVisible = newLines > 0 && !follow
        newLinesLink.text = "↓ $newLines new lines. Jump to end and follow"
        updateReplaced()
    }

    /**
     * When the stream is not live and the Deployment's latest observation no longer contains this pod (by UID), say so
     * and offer a current pod explicitly; never switch on the user's behalf.
     */
    private fun updateReplaced() {
        if (disposed || key.allPods) return
        replacedHolder.removeAll()
        val snap = service.workloads.snapshot(file.binding.id)
        val pods = snap?.pods
        if (!session.state.active && pods != null && pods.none { it.uid == key.podUid }) {
            val current = pods.filter { it.current && !it.deleting }.maxByOrNull { it.created ?: java.time.Instant.MIN }
            val row = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.X_AXIS); isOpaque = false; border = JBUI.Borders.emptyTop(4)
                add(JBLabel("Pod ${key.pod} is no longer part of ${file.binding.name} (replaced or deleted).", AllIcons.General.Information, JBLabel.LEFT))
                current?.let { p ->
                    val c = p.app.map { it.name }.firstOrNull { it == key.container } ?: p.app.firstOrNull()?.name
                    if (c != null) {
                        add(Box.createHorizontalStrut(JBUI.scale(8)))
                        add(ActionLink("Open logs of ${p.name}") { KubeEditorOpener.openLogs(project, file.binding, file.pipeline, p, c, false) })
                    }
                }
                add(Box.createHorizontalGlue())
            }
            replacedHolder.add(row)
        }
        component.revalidate(); component.repaint()
    }

    private fun setFollow(on: Boolean) {
        follow = on
        if (on) jumpToEnd()
    }

    private fun jumpToEnd() {
        follow = true
        clearNewLines()
        scrollToEnd()
    }

    private fun scrollToEnd() {
        programmatic = true
        try {
            editor.scrollingModel.disableAnimation()
            editor.caretModel.moveToOffset(document.textLength)
            editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        } finally {
            editor.scrollingModel.enableAnimation()
            programmatic = false
        }
    }

    private fun clearNewLines() {
        newLines = 0
        newLinesLink.isVisible = false
    }

    private fun applyDrain() {
        val d = if (epoch == -1) session.buffer.resync() else session.buffer.drain()
        if (d.epoch != epoch) {
            epoch = d.epoch
            runWrite { document.setText("") }
            jsonHighlighters.forEach { if (it.isValid) editor.markupModel.removeHighlighter(it) }
            errorHighlighters.clear(); jsonHighlighters.clear(); shownLines.clear(); clearNewLines()
        }
        if (!jsonDetected && d.added.isNotEmpty() && dev.pipedeck.application.logs.LogFormat.detect(d.added) == dev.pipedeck.application.logs.LogFormat.Kind.JSON) {
            jsonDetected = true
        }
        if (d.added.isEmpty() && d.droppedFromHead == 0) return
        val start = document.textLength
        runWrite {
            if (d.added.isNotEmpty()) {
                val shown = d.added.map { if (formatJson) dev.pipedeck.application.logs.LogFormat.pretty(it).joinToString("\n") else it }
                document.insertString(document.textLength, shown.joinToString("\n", postfix = "\n"))
                var off = start
                for ((i, line) in d.added.withIndex()) {
                    val text = shown[i]
                    shownLines.addLast(if (text === line) 1 else text.count { it == '\n' } + 1)
                    if (text !== line && text != line) colourJson(off, text)
                    if (LogSearch.ERROR_LINE.containsMatchIn(line) && errorHighlighters.size < LogEditorPanel.MAX_ERROR_MARKS) {
                        errorHighlighters += editor.markupModel.addRangeHighlighter(
                            off, off + text.length, HighlighterLayer.SYNTAX + 1,
                            ConsoleViewContentType.ERROR_OUTPUT.attributes.clone().apply { errorStripeColor = RowColors.failure },
                            HighlighterTargetArea.EXACT_RANGE,
                        ).apply { errorStripeTooltip = "Looks like an error (text match only)"; isThinErrorStripeMark = true }
                    }
                    off += text.length + 1
                }
            }
            if (d.droppedFromHead > 0) {
                var docLines = 0
                repeat(minOf(d.droppedFromHead, shownLines.size)) { docLines += shownLines.removeFirst() }
                val n = minOf(docLines, document.lineCount)
                document.deleteString(0, if (n >= document.lineCount) document.textLength else document.getLineStartOffset(n))
                jsonHighlighters.removeAll { h ->
                    val gone = !h.isValid || h.startOffset == h.endOffset
                    if (gone && h.isValid) editor.markupModel.removeHighlighter(h)
                    gone
                }
            }
        }
        errorHighlighters.removeAll { !it.isValid }
        if (follow) scrollToEnd() else newLines += d.added.size
    }

    /** Colours keys, strings, numbers and literals of a pretty-printed line with the editor scheme's colours. */
    private fun colourJson(offset: Int, text: String) {
        val skip = if (text.startsWith("[pod/")) text.indexOf("] ").let { if (it < 0) return else it + 2 } else 0
        val start = (skip until text.length).firstOrNull { text[it] == '{' || text[it] == '[' } ?: return
        val scheme = editor.colorsScheme
        for (t in dev.pipedeck.application.logs.LogFormat.tokens(text.substring(start))) {
            if (jsonHighlighters.size >= MAX_JSON_MARKS) return
            val key = when (t.kind) {
                dev.pipedeck.application.logs.LogFormat.TokenKind.KEY -> com.intellij.openapi.editor.DefaultLanguageHighlighterColors.INSTANCE_FIELD
                dev.pipedeck.application.logs.LogFormat.TokenKind.STRING -> com.intellij.openapi.editor.DefaultLanguageHighlighterColors.STRING
                dev.pipedeck.application.logs.LogFormat.TokenKind.NUMBER -> com.intellij.openapi.editor.DefaultLanguageHighlighterColors.NUMBER
                dev.pipedeck.application.logs.LogFormat.TokenKind.KEYWORD -> com.intellij.openapi.editor.DefaultLanguageHighlighterColors.KEYWORD
            }
            jsonHighlighters += editor.markupModel.addRangeHighlighter(offset + start + t.start, offset + start + t.end,
                HighlighterLayer.SYNTAX, scheme.getAttributes(key), HighlighterTargetArea.EXACT_RANGE)
        }
    }

    /** Re-renders every retained line after formatting is toggled. */
    private fun rerender() {
        epoch = -1
        applyDrain()
    }

    private fun jumpError(forward: Boolean) {
        val errs = errorHighlighters.filter { it.isValid }.map { document.getLineNumber(it.startOffset) }.distinct().sorted()
        if (errs.isEmpty()) return
        val cur = document.getLineNumber(editor.caretModel.offset)
        val target = if (forward) errs.firstOrNull { it > cur } ?: errs.first() else errs.lastOrNull { it < cur } ?: errs.last()
        follow = false
        editor.caretModel.moveToOffset(document.getLineStartOffset(target))
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
    }

    private fun runWrite(block: () -> Unit) = com.intellij.openapi.command.CommandProcessor.getInstance()
        .runUndoTransparentAction { ApplicationManager.getApplication().runWriteAction(block) }

    override fun dispose() {
        disposed = true
        EditorFactory.getInstance().releaseEditor(editor)
    }

    private companion object {
        /** Bounds markup for very chatty JSON logs; lines beyond it are formatted but not coloured. */
        const val MAX_JSON_MARKS = 60_000
    }
}

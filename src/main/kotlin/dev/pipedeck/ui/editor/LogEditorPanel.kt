package dev.pipedeck.ui.editor

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.*
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import com.intellij.execution.ui.ConsoleViewContentType
import dev.pipedeck.application.logs.*
import dev.pipedeck.ui.common.DebouncedSearchField
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.common.toggle
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.nio.file.Files
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Purpose-built read-only log view backed by a platform viewer editor. Text is untrusted: the buffer strips escape
 * sequences, and nothing in the log is ever interpreted, linked or executed.
 */
class LogEditorPanel(
    private val project: Project,
    private val file: LogVirtualFile,
    private val session: LogSession,
) : Disposable {
    private val document = EditorFactory.getInstance().createDocument("")
    private val editor: EditorEx = EditorFactory.getInstance().createViewer(document, project, EditorKind.CONSOLE) as EditorEx

    private var follow = true
    private var programmatic = false
    private var newLines = 0
    private var epoch = -1
    private var query = ""
    private var caseSensitive = false
    private var regex = false
    private var matches: List<IntRange> = emptyList()
    private var searchHighlighters = ArrayList<RangeHighlighter>()
    private val errorHighlighters = ArrayList<RangeHighlighter>()

    private val statusLabel = JBLabel()
    private val messageLabel = JBLabel().apply { foreground = UIUtil.getErrorForeground() }
    private val truncationLabel = JBLabel("Older lines were dropped to stay within the memory limit.").apply { foreground = UIUtil.getContextHelpForeground() }
    private val newLinesLink = ActionLink("") { jumpToEnd() }
    private val matchLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val search = DebouncedSearchField("Search log (Enter: next)") { query = it; runSearch(moveCaret = false) }

    val component = JPanel(BorderLayout())
    val preferredFocus: JComponent get() = editor.contentComponent

    init {
        editor.settings.apply {
            isLineNumbersShown = false
            isFoldingOutlineShown = false
            isLineMarkerAreaShown = false
            isAdditionalPageAtBottom = false
            isCaretRowShown = false
            isUseSoftWraps = true
        }
        editor.isViewer = true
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

        val toolbarGroup = DefaultActionGroup().apply {
            add(toggle("Follow Output", "Keep the view at the newest line (scrolling up pauses following)", { follow }) { setFollow(it) }
                .also { it.templatePresentation.icon = AllIcons.RunConfigurations.Scroll_down })
            add(action("Stop Stream", "Stops observing this log locally. The build itself keeps running.", AllIcons.Actions.Suspend,
                enabled = { session.state.active }) { session.stop() })
            add(action("Reconnect", "Reload this log from the start", AllIcons.Actions.Refresh,
                enabled = { session.state == LogState.STOPPED || session.state == LogState.DISCONNECTED }) { session.reconnect() })
            add(action("Clear Displayed Log", "Clears only what is shown here; remote logs are unaffected", AllIcons.Actions.GC) { session.clearDisplay() })
            add(action("Save Displayed Log…", "Save the retained lines to a local file", AllIcons.Actions.MenuSaveall) { save() })
            add(toggle("Soft-wrap", "Wrap long lines", { editor.settings.isUseSoftWraps }) { editor.settings.isUseSoftWraps = it }
                .also { it.templatePresentation.icon = AllIcons.Actions.ToggleSoftWrap })
            add(action("Previous Error Line", "Jump to the previous line that looks like an error", AllIcons.Actions.PreviousOccurence) { jumpError(false) })
            add(action("Next Error Line", "Jump to the next line that looks like an error", AllIcons.Actions.NextOccurence) { jumpError(true) })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("PipeDeckLog", toolbarGroup, true)
        toolbar.targetComponent = editor.contentComponent

        val caseBox = JBCheckBox("Aa").apply { toolTipText = "Match case"; addActionListener { caseSensitive = isSelected; runSearch(false) } }
        val regexBox = JBCheckBox(".*").apply { toolTipText = "Regular expression (time-limited)"; addActionListener { regex = isSelected; runSearch(false) } }
        search.textEditor.addActionListener { step(true) }
        val searchRow = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))).apply {
            isOpaque = false
            add(search); add(caseBox); add(regexBox)
            add(ActionLink("Previous") { step(false) }); add(ActionLink("Next") { step(true) }); add(matchLabel)
        }

        val header = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(2, 8)
            val scopeLabel = JBLabel(file.scopeText).apply { toolTipText = file.scopeText }
            for (c in listOf<JComponent>(scopeLabel, statusLabel, messageLabel, truncationLabel, toolbar.component, searchRow, newLinesLink)) {
                c.alignmentX = 0f; add(c)
            }
        }
        component.add(header, BorderLayout.NORTH)
        component.add(editor.component, BorderLayout.CENTER)

        session.addListener(this) { onSessionChanged() }
        onSessionChanged()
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

    private fun onSessionChanged() {
        if (editor.isDisposed) return
        applyDrain()
        val s = session.state
        statusLabel.text = buildString {
            append(s.label)
            session.mode?.let { append(" · ${it.label}") }
            append(" · ${session.buffer.lineCount} lines")
        }
        statusLabel.icon = when (s) {
            LogState.DISCONNECTED, LogState.UNAVAILABLE -> AllIcons.General.Warning
            else -> null
        }
        messageLabel.text = session.message ?: ""
        messageLabel.isVisible = session.message != null
        truncationLabel.isVisible = session.buffer.truncated
        if (session.state == LogState.UNAVAILABLE) editor.setPlaceholder(session.message ?: "Log unavailable")
        else if (session.state == LogState.DISCONNECTED && document.textLength == 0) editor.setPlaceholder(session.message ?: "Disconnected")
        newLinesLink.isVisible = newLines > 0 && !follow
        newLinesLink.text = "↓ $newLines new lines. Jump to end and follow"
        component.revalidate()
    }

    private fun applyDrain() {
        // The first view starts from everything retained; drains may have been consumed by an earlier viewer.
        val d = if (epoch == -1) session.buffer.resync() else session.buffer.drain()
        if (d.epoch != epoch) {
            epoch = d.epoch
            runWrite { document.setText("") }
            errorHighlighters.clear(); clearSearchHighlights(); matches = emptyList(); clearNewLines()
        }
        if (d.added.isEmpty() && d.droppedFromHead == 0) return
        val startOffset = document.textLength
        runWrite {
            if (d.added.isNotEmpty()) {
                document.insertString(document.textLength, d.added.joinToString("\n", postfix = "\n"))
                var off = startOffset
                for (line in d.added) {
                    if (LogSearch.ERROR_LINE.containsMatchIn(line) && errorHighlighters.size < MAX_ERROR_MARKS) {
                        errorHighlighters += editor.markupModel.addRangeHighlighter(
                            off, off + line.length, HighlighterLayer.SYNTAX + 1,
                            ConsoleViewContentType.ERROR_OUTPUT.attributes, HighlighterTargetArea.EXACT_RANGE,
                        )
                    }
                    off += line.length + 1
                }
            }
            if (d.droppedFromHead > 0) {
                val n = minOf(d.droppedFromHead, document.lineCount)
                document.deleteString(0, if (n >= document.lineCount) document.textLength else document.getLineStartOffset(n))
            }
        }
        errorHighlighters.removeAll { !it.isValid }
        if (query.isNotEmpty()) runSearch(moveCaret = false)
        if (follow) scrollToEnd() else newLines += d.added.size
    }

    private fun runWrite(block: () -> Unit) = com.intellij.openapi.command.CommandProcessor.getInstance()
        .runUndoTransparentAction { ApplicationManager.getApplication().runWriteAction(block) }

    // ---- search --------------------------------------------------------------------------------------------

    private fun clearSearchHighlights() {
        searchHighlighters.forEach { editor.markupModel.removeHighlighter(it) }
        searchHighlighters = ArrayList()
    }

    private fun runSearch(moveCaret: Boolean) {
        clearSearchHighlights()
        val r = LogSearch.find(document.charsSequence, query, caseSensitive, regex)
        matches = r.matches
        val attrs: TextAttributes = editor.colorsScheme.getAttributes(EditorColors.TEXT_SEARCH_RESULT_ATTRIBUTES)
        for (m in matches) {
            searchHighlighters += editor.markupModel.addRangeHighlighter(
                m.first, m.last + 1, HighlighterLayer.SELECTION - 1, attrs, HighlighterTargetArea.EXACT_RANGE,
            )
        }
        matchLabel.text = when {
            query.isEmpty() -> ""
            r.error != null -> r.error
            matches.isEmpty() -> "No matches"
            r.truncated -> "${matches.size}+ matches (limited)"
            else -> "${matches.size} matches"
        }
        if (moveCaret && matches.isNotEmpty()) step(true)
    }

    private fun step(forward: Boolean) {
        if (matches.isEmpty()) return
        val caret = editor.caretModel.offset
        val target = if (forward) matches.firstOrNull { it.first >= maxOf(caret, editor.selectionModel.selectionEnd) } ?: matches.first()
        else matches.lastOrNull { it.last + 1 <= minOf(caret, editor.selectionModel.selectionStart.takeIf { s -> editor.selectionModel.hasSelection() } ?: caret) } ?: matches.last()
        follow = false
        editor.selectionModel.setSelection(target.first, target.last + 1)
        editor.caretModel.moveToOffset(target.last + 1)
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
    }

    private fun jumpError(forward: Boolean) {
        val lines = (0 until document.lineCount).map { document.getText(TextRange(document.getLineStartOffset(it), document.getLineEndOffset(it))) }
        val errs = LogSearch.errorLines(lines)
        if (errs.isEmpty()) {
            matchLabel.text = "No error-looking lines"; return
        }
        val cur = document.getLineNumber(editor.caretModel.offset)
        val target = if (forward) errs.firstOrNull { it > cur } ?: errs.first() else errs.lastOrNull { it < cur } ?: errs.last()
        follow = false
        editor.caretModel.moveToOffset(document.getLineStartOffset(target))
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
        matchLabel.text = "Line ${target + 1} looks like an error (text match only)"
    }

    private fun save() {
        val ok = Messages.showYesNoDialog(
            project, "Logs can contain sensitive data. Save the displayed lines to a local file?", "Save Log", null,
        )
        if (ok != Messages.YES) return
        val wrapper = FileChooserFactory.getInstance()
            .createSaveFileDialog(FileSaverDescriptor("Save Log", "Save displayed log lines", "log", "txt"), project)
            .save(null as VirtualFile?, file.title.replace(Regex("[^A-Za-z0-9._ #-]"), "_") + ".log") ?: return
        Files.writeString(wrapper.file.toPath(), session.buffer.snapshot().joinToString("\n", postfix = "\n"))
    }

    override fun dispose() {
        search.dispose()
        EditorFactory.getInstance().releaseEditor(editor)
    }

    companion object {
        const val MAX_ERROR_MARKS = 2_000
    }
}

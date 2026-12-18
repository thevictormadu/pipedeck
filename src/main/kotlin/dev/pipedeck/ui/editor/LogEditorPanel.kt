package dev.pipedeck.ui.editor

import com.intellij.execution.impl.ConsoleViewUtil
import com.intellij.find.EditorSearchSession
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.*
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import dev.pipedeck.application.correlation.SourceLinks
import dev.pipedeck.application.settings.AppSettings
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.EditorMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.LineMarkerRenderer
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.project.Project
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.logs.*
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.monitor.StepHint
import dev.pipedeck.domain.model.BuildProgress
import dev.pipedeck.domain.model.BuildSummary
import dev.pipedeck.domain.model.CiResult
import dev.pipedeck.ui.common.BadgeComponent
import dev.pipedeck.ui.common.RowColors
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.common.TagStrip
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.common.browserAction
import dev.pipedeck.ui.common.instanceChips
import dev.pipedeck.ui.common.smallFont
import dev.pipedeck.ui.common.statusBadge
import dev.pipedeck.ui.common.toggle
import dev.pipedeck.ui.toolwindow.PipeDeckNavigator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Font
import java.time.Instant
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Purpose-built read-only log view backed by a platform viewer editor. Text is untrusted: the buffer strips escape
 * sequences and nothing in the log is executed. The only links are source locations that map to exactly one existing
 * file in this project (optional setting, decision 54); URLs in the log are never linked.
 */
class LogEditorPanel(
    private val project: Project,
    private val file: LogVirtualFile,
    private val session: LogSession,
) : Disposable {
    private val document = EditorFactory.getInstance().createDocument("")
    private val editor: EditorEx = EditorFactory.getInstance().createViewer(document, project, EditorKind.CONSOLE) as EditorEx
    private val service = PipeDeckService.getInstance(project)
    private val build = file.key.build

    private var disposed = false
    private val styles = LogStyles(editor)
    private val tail = TailFollow(editor) { on ->
        if (on) clearNewLines() else onFollowStopped()
        if (::toolbar.isInitialized) toolbar.updateActionsAsync()
    }
    private lateinit var toolbar: com.intellij.openapi.actionSystem.ActionToolbar
    private var newLines = 0
    private var epoch = -1
    private val errorHighlighters = ArrayList<RangeHighlighter>()
    private val sourceLinks = ArrayList<Pair<RangeHighlighter, SourceTarget>>()
    private val resolved = HashMap<String, java.io.File?>()
    private val linkRoots: List<java.io.File> by lazy {
        (dev.pipedeck.infrastructure.vcs.ProjectBranches.states(project).map { java.io.File(it.rootPath) } +
            com.intellij.openapi.roots.ProjectRootManager.getInstance(project).contentRoots.mapNotNull { it.takeIf { f -> f.isInLocalFileSystem }?.path?.let { p -> java.io.File(p) } } +
            listOfNotNull(project.basePath?.let { java.io.File(it) })).distinct()
    }
    private data class SourceTarget(val file: java.io.File, val line: Int)
    private var summary: BuildSummary? = null
    private var fetchingSummary = false
    private var lastLookup = 0L

    private val badge = BadgeComponent()
    private val buildLabel = JBLabel(build.title).apply { font = font.deriveFont(Font.BOLD) }
    private val tags = TagStrip()
    private val metaLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); font = smallFont() }
    private val hintLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); font = smallFont() }
    private val messageLabel = JBLabel().apply { foreground = UIUtil.getErrorForeground() }
    /** Environment lock this running build holds or probably waits for (decision 102). */
    private val lockLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); font = smallFont(); icon = dev.pipedeck.ui.details.EnvLockUi.ICON; isVisible = false }
    private val truncationLabel = FullLog.Row(project, session.buffer) { file.title }
    private val outline = dev.pipedeck.application.logs.LogOutline()
    /** Line number in the whole log (dropped lines included) of the first line in the document. */
    private var firstLine = 0L
    private val bannerText = JBLabel(AllIcons.General.Error).apply { iconTextGap = JBUI.scale(6) }
    private val firstErrorLink = ActionLink("First error") { jumpToError(0) }
    private val nextErrorLink = ActionLink("Next error") { jumpError(true) }
    private val banner = JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
        background = JBUI.CurrentTheme.Banner.ERROR_BACKGROUND
        border = JBUI.Borders.compound(
            JBUI.Borders.customLineBottom(JBUI.CurrentTheme.Banner.ERROR_BORDER_COLOR), JBUI.Borders.empty(6, 12),
        )
        add(bannerText, BorderLayout.CENTER)
        add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS); isOpaque = false
            add(firstErrorLink); add(Box.createHorizontalStrut(JBUI.scale(12))); add(nextErrorLink)
        }, BorderLayout.EAST)
        bannerText.minimumSize = java.awt.Dimension(0, 0)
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
        editor.gutter.setLineNumberConverter(object : com.intellij.openapi.editor.LineNumberConverter.Increasing {
            override fun convert(editor: com.intellij.openapi.editor.Editor, lineNumber: Int): Int = (lineNumber + firstLine).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        })
        (editor.markupModel as? EditorMarkupModel)?.isErrorStripeVisible = true
        editor.setBorder(JBUI.Borders.emptyTop(4))
        editor.setPlaceholder("Waiting for log output…")
        (ActionManager.getInstance().getAction("ConsoleEditorPopupMenu") as? ActionGroup)?.let { g ->
            editor.installPopupHandler(com.intellij.openapi.editor.impl.ContextMenuPopupHandler.Simple(g))
        }
        editor.addEditorMouseListener(object : com.intellij.openapi.editor.event.EditorMouseListener {
            override fun mouseClicked(e: com.intellij.openapi.editor.event.EditorMouseEvent) {
                if (e.mouseEvent.button != java.awt.event.MouseEvent.BUTTON1 || e.mouseEvent.clickCount != 1 || !e.isOverText) return
                linkAt(e.offset)?.let { e.consume(); openSource(it) }
            }
        }, this)
        editor.addEditorMouseMotionListener(object : com.intellij.openapi.editor.event.EditorMouseMotionListener {
            override fun mouseMoved(e: com.intellij.openapi.editor.event.EditorMouseEvent) {
                val hand = e.isOverText && linkAt(e.offset) != null
                editor.setCustomCursor(this@LogEditorPanel, if (hand) java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR) else null)
            }
        }, this)
        action("Open Source Location", "Open the local file of the source location at the caret", null) {
            linkAt(editor.caretModel.offset)?.let(::openSource)
        }.registerCustomShortcutSet(ActionManager.getInstance().getAction(IdeActions.ACTION_EDIT_SOURCE).shortcutSet, editor.contentComponent)

        val find = action("Find in Log", "Search this log with the editor find bar", AllIcons.Actions.Find) { openFind() }
        find.registerCustomShortcutSet(ActionManager.getInstance().getAction(IdeActions.ACTION_FIND).shortcutSet, component)
        val outlineAction = action("Log Outline", "Steps, first errors and the result of this build; type to filter", AllIcons.Toolwindows.ToolWindowStructure) { showOutline() }
        outlineAction.registerCustomShortcutSet(ActionManager.getInstance().getAction(IdeActions.ACTION_FILE_STRUCTURE_POPUP).shortcutSet, component)
        val toolbarGroup = DefaultActionGroup().apply {
            add(outlineAction)
            add(find)
            add(action("Previous Error Line", "Jump to the previous line that looks like an error", AllIcons.Actions.PreviousOccurence) { jumpError(false) })
            add(action("Next Error Line", "Jump to the next line that looks like an error", AllIcons.Actions.NextOccurence) { jumpError(true) })
            addSeparator()
            add(toggle("Follow Output", "Keep the view at the newest line (scrolling up pauses following)", { tail.following }) { if (it) jumpToEnd() else tail.stop() }
                .also { it.templatePresentation.icon = AllIcons.RunConfigurations.Scroll_down })
            add(toggle("Soft-wrap", "Wrap long lines", { editor.settings.isUseSoftWraps }) { editor.settings.isUseSoftWraps = it }
                .also { it.templatePresentation.icon = AllIcons.Actions.ToggleSoftWrap })
            add(toggle("Show Timestamps", "Show the time of each line (reloads open build logs)", { AppSettings.getInstance().state.logTimestamps }) { on ->
                AppSettings.getInstance().state.logTimestamps = on
                dev.pipedeck.application.logs.LogSessionManager.getInstance(project).reconnectBuildLogs()
            }.also { it.templatePresentation.icon = AllIcons.Vcs.History })
            addSeparator()
            add(action("Stop Stream", "Stops observing this log locally. The build itself keeps running.", AllIcons.Actions.Suspend,
                enabled = { session.state.active }) { session.stop() })
            add(action("Reconnect", "Reload this log from the start (lost connections are retried automatically)", AllIcons.Actions.Refresh,
                enabled = { !session.state.active || session.state == LogState.RECONNECTING }) { session.reconnect() })
            add(action("Clear Displayed Log", "Clears only what is shown here; remote logs are unaffected", AllIcons.Actions.GC) { session.clearDisplay() })
            add(action("Save Log…", "Save the log to a local file (the full log when older lines were dropped from view)", AllIcons.Actions.MenuSaveall) {
                FullLog.save(project, file.title, session.buffer)
            })
            add(action("Compare with Another Build…", "Show this log next to another finished build of the job (times and durations masked)", AllIcons.Actions.Diff,
                enabled = { summary?.status?.isCompleted == true }) { summary?.let { BuildCompareOpener.chooseFromHistory(project, it) } })
            add(browserAction("Open Build in Browser") { service.webUrl(build) })
            addSeparator()
            add(dev.pipedeck.ui.ai.AiEntryPoints.toolbarAction("Ask your AI command to summarise this log (masked excerpt)",
                hasText = { session.buffer.lineCount > 0 }) {
                dev.pipedeck.ui.ai.AiEntryPoints.summariseBuildLog(project, build, summary?.status) { session.buffer.snapshot() }
            })
        }
        toolbar = ActionManager.getInstance().createActionToolbar("PipeDeckLog", toolbarGroup, true)
        toolbar.targetComponent = editor.contentComponent
        toolbar.component.isOpaque = false
        toolbar.component.border = JBUI.Borders.empty()

        val pipelineLink = ActionLink(build.job.pipeline.name) {
            if (build.checkedResource != null) PipeDeckNavigator.getInstance(project).openPipeline(build.job.pipeline, null, null)
            else PipeDeckNavigator.getInstance(project).openPipeline(build.job.pipeline, build.job.name, build.id)
        }.apply { toolTipText = "Open ${file.scopeText}" }
        tags.tags = instanceChips(build.job.pipeline.instanceVars)
        val titleRow = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS); isOpaque = false
            add(badge); add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(pipelineLink)
            add(JBLabel(" › ").apply { foreground = UIUtil.getContextHelpForeground() })
            add(buildLabel); add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(tags); add(Box.createHorizontalGlue())
            toolTipText = file.scopeText
        }
        val metaRow = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS); isOpaque = false
            add(metaLabel); add(Box.createHorizontalStrut(JBUI.scale(8))); add(hintLabel); add(Box.createHorizontalGlue())
        }
        val info = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false
            for (c in listOf<JComponent>(titleRow, Box.createVerticalStrut(JBUI.scale(4)) as JComponent, metaRow, lockLabel, messageLabel, truncationLabel)) {
                c.alignmentX = 0f; add(c)
            }
        }
        val headerBar = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(RowColors.separator), JBUI.Borders.empty(8, 12, 8, 6))
            add(info, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }
        val north = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            for (c in listOf<JComponent>(headerBar, banner, newLinesLink)) { c.alignmentX = 0f; add(c) }
        }
        banner.isVisible = false
        newLinesLink.border = JBUI.Borders.empty(4, 12)
        component.add(north, BorderLayout.NORTH)
        component.add(editor.component, BorderLayout.CENTER)

        session.addListener(this) { onSessionChanged() }
        service.addListener(this) { updateHeader() }
        onSessionChanged()
    }

    private fun openFind() {
        val s = EditorSearchSession.get(editor) ?: EditorSearchSession.start(editor, project)
        s.component.searchTextComponent.requestFocusInWindow()
    }

    // ---- header ------------------------------------------------------------------------------------------

    /**
     * The build's summary: the most advanced of the monitor snapshot (while it is a job's latest build) and the job
     * history (decision 98). While the log streams live, a pending copy is shown as running. An active copy that is
     * no longer in the snapshot, or whose log stream has completed, is looked up again (at most every 15 s).
     */
    private fun resolveSummary(): BuildSummary? {
        // A resource check is not a job build; its status is the last line of its log.
        if (build.checkedResource != null) return null
        val job = service.view(build.job.pipeline)?.snapshot?.jobs?.firstOrNull { it.key == build.job }
        val snap = listOfNotNull(job?.latest, job?.lastCompleted).firstOrNull { it.key.id == build.id }
        summary = BuildProgress.newer(summary, snap)
        val known = summary
        val stale = known == null || known.status.isActive && (snap == null || session.state == LogState.COMPLETED)
        val now = System.currentTimeMillis()
        if (stale && !fetchingSummary && now - lastLookup >= SUMMARY_RECHECK_MS) {
            fetchingSummary = true
            lastLookup = now
            service.scope.launch {
                val found = try {
                    when (val r = service.provider.builds(build.job, SUMMARY_LOOKUP_LIMIT)) {
                        is CiResult.Success -> r.data
                        is CiResult.Partial -> r.data
                        is CiResult.Failure -> r.lastKnown.orEmpty()
                    }.firstOrNull { it.key.id == build.id }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                withContext(Dispatchers.EDT) {
                    fetchingSummary = false
                    if (!disposed && found != null) { summary = BuildProgress.newer(summary, found); updateHeader() }
                }
            }
        }
        return known?.let { if (session.state == LogState.LIVE) BuildProgress.streaming(it) else it }
    }

    private fun updateHeader() {
        if (disposed) return
        val s = resolveSummary()
        val now = Instant.now()
        badge.isVisible = s != null
        s?.let { badge.update(statusBadge(it.status), false, false); badge.maximumSize = badge.preferredSize }
        metaLabel.text = listOfNotNull(
            s?.let { b ->
                b.duration(now)?.let { (if (b.status.isActive) "running " else "took ") + StatusUi.duration(it) }
            },
            s?.let { StatusUi.relative(it.changedAt, now) },
            session.state.label,
            "${session.buffer.lineCount} lines",
        ).joinToString("  ·  ")
        metaLabel.icon = when (session.state) {
            LogState.DISCONNECTED, LogState.UNAVAILABLE -> AllIcons.General.Warning
            else -> null
        }
        val lock = s?.let { service.requestLocks(it); service.lockNote(it) }
        lockLabel.text = lock?.let { dev.pipedeck.application.workload.EnvLocks.noteText(it.environment, it.lock, it.holder, it.holds, now) } ?: ""
        lockLabel.toolTipText = lock?.lock?.holder?.let { "Lease holder identity: $it" }
        lockLabel.isVisible = lock != null
        updateBanner(s)
        component.revalidate(); component.repaint()
    }

    private fun updateBanner(s: BuildSummary?) {
        val errors = errorHighlighters.size
        if (s == null || !s.status.isProblem) {
            banner.isVisible = false; return
        }
        val step = (service.stepHint(s) as? StepHint.Failed)?.stepName
        val text = buildString {
            append(s.status.label)
            step?.let { append(" at ").append(it) }
            if (errors > 0) {
                append("  ·  ").append(if (errors >= MAX_ERROR_MARKS) "$errors+" else "$errors")
                append(if (errors == 1) " error line" else " error lines")
            }
        }
        bannerText.text = text
        bannerText.toolTipText = "$text (lines matched by text, e.g. \"error\" or \"exception\")"
        firstErrorLink.isVisible = errors > 0
        nextErrorLink.isVisible = errors > 0
        banner.isVisible = true
    }

    private fun jumpToEnd() {
        clearNewLines()
        tail.start()
    }

    private fun onFollowStopped() {
        newLinesLink.isVisible = newLines > 0
    }

    private fun clearNewLines() {
        newLines = 0
        newLinesLink.isVisible = false
    }

    private fun onSessionChanged() {
        if (editor.isDisposed) return
        applyDrain()
        metaLabel.toolTipText = session.mode?.let { "${session.state.label} · ${it.label}" }
        messageLabel.text = session.message ?: ""
        messageLabel.isVisible = session.message != null
        truncationLabel.update()
        if (session.state == LogState.UNAVAILABLE) editor.setPlaceholder(session.message ?: "The log could not be read.")
        else if (session.state == LogState.DISCONNECTED && document.textLength == 0) editor.setPlaceholder(session.message ?: "Disconnected")
        newLinesLink.isVisible = newLines > 0 && !tail.following
        newLinesLink.text = "↓ $newLines new lines. Jump to end and follow"
        updateHeader()
    }

    private fun applyDrain() {
        // The first view starts from everything retained; drains may have been consumed by an earlier viewer.
        val d = if (epoch == -1) session.buffer.resync() else session.buffer.drain()
        if (d.epoch != epoch) {
            epoch = d.epoch
            runWrite { document.setText("") }
            styles.clear(); errorHighlighters.clear(); sourceLinks.clear(); clearNewLines()
            outline.reset()
        }
        if (d.added.isEmpty() && d.droppedFromHead == 0) return
        if (document.textLength == 0) firstLine = d.firstLine
        for ((i, line) in d.added.withIndex()) outline.add(line, d.stylesOf(i), d.firstLine + i)
        val startOffset = document.textLength
        runWrite {
            if (d.added.isNotEmpty()) {
                document.insertString(document.textLength, d.added.joinToString("\n", postfix = "\n"))
                var off = startOffset
                val timestamps = AppSettings.getInstance().state.logTimestamps
                for ((i, line) in d.added.withIndex()) {
                    if (timestamps) styles.timestamp(off, line)
                    styles.add(off, d.stylesOf(i))
                    if (LogSearch.ERROR_LINE.containsMatchIn(line) && errorHighlighters.size < MAX_ERROR_MARKS) {
                        errorHighlighters += editor.markupModel.addRangeHighlighter(
                            off, off + line.length, HighlighterLayer.SYNTAX + 1,
                            errorAttributes(), HighlighterTargetArea.EXACT_RANGE,
                        ).apply {
                            errorStripeTooltip = "Looks like an error (text match only)"
                            isThinErrorStripeMark = true
                            lineMarkerRenderer = ERROR_GUTTER
                        }
                    }
                    addSourceLinks(line, off)
                    off += line.length + 1
                }
            }
            if (d.droppedFromHead > 0) {
                val n = minOf(d.droppedFromHead, document.lineCount)
                document.deleteString(0, if (n >= document.lineCount) document.textLength else document.getLineStartOffset(n))
                firstLine += n
                styles.afterHeadDropped()
            }
        }
        errorHighlighters.removeAll { !it.isValid }
        sourceLinks.removeAll { !it.first.isValid }
        if (tail.following) tail.contentChanged() else newLines += d.added.size
    }

    // ---- source locations ------------------------------------------------------------------------------

    private fun addSourceLinks(line: String, lineStart: Int) {
        if (!AppSettings.getInstance().state.linkSourceLocations || sourceLinks.size >= MAX_SOURCE_LINKS) return
        for (ref in SourceLinks.find(line)) {
            val file = resolved.getOrPut(ref.path) {
                if (resolved.size >= MAX_RESOLVED_PATHS) null else SourceLinks.resolve(ref.path, linkRoots)
            } ?: continue
            val h = editor.markupModel.addRangeHighlighter(
                lineStart + ref.start, lineStart + ref.end, HighlighterLayer.HYPERLINK,
                EditorColorsManager.getInstance().globalScheme.getAttributes(CodeInsightColors.HYPERLINK_ATTRIBUTES),
                HighlighterTargetArea.EXACT_RANGE,
            )
            sourceLinks += h to SourceTarget(file, ref.line)
        }
    }

    private fun linkAt(offset: Int): SourceTarget? =
        sourceLinks.firstOrNull { (h, _) -> h.isValid && offset >= h.startOffset && offset < h.endOffset }?.second

    private fun openSource(t: SourceTarget) {
        val vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByIoFile(t.file) ?: return
        com.intellij.openapi.fileEditor.OpenFileDescriptor(project, vf, t.line - 1, 0).navigate(true)
    }

    private fun runWrite(block: () -> Unit) = com.intellij.openapi.command.CommandProcessor.getInstance()
        .runUndoTransparentAction { ApplicationManager.getApplication().runWriteAction(block) }

    /** Scrollbar mark only; the text keeps the log's own colours (a text match is only a guess). */
    private fun errorAttributes() = com.intellij.openapi.editor.markup.TextAttributes().apply { errorStripeColor = RowColors.failure }

    // ---- error navigation ------------------------------------------------------------------------------

    private fun errorLineNumbers(): List<Int> =
        errorHighlighters.filter { it.isValid }.map { document.getLineNumber(it.startOffset) }.distinct().sorted()

    private fun jumpToError(index: Int) {
        val errs = errorLineNumbers()
        if (errs.isEmpty()) return
        goToLine(errs[index.coerceIn(0, errs.lastIndex)], errs)
    }

    private fun jumpError(forward: Boolean) {
        val errs = errorLineNumbers()
        if (errs.isEmpty()) {
            hintLabel.text = "No error-looking lines"; return
        }
        val cur = document.getLineNumber(editor.caretModel.offset)
        val target = if (forward) errs.firstOrNull { it > cur } ?: errs.first() else errs.lastOrNull { it < cur } ?: errs.last()
        goToLine(target, errs)
    }

    private fun goToLine(line: Int, errs: List<Int>) =
        goToDocLine(line, "Error ${errs.indexOf(line) + 1} of ${errs.size} · line ${firstLine + line + 1}")

    private fun goToDocLine(line: Int, hint: String) {
        tail.stop()
        editor.caretModel.moveToOffset(document.getLineStartOffset(line.coerceIn(0, (document.lineCount - 1).coerceAtLeast(0))))
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
        hintLabel.text = hint
        editor.contentComponent.requestFocusInWindow()
    }

    // ---- outline -----------------------------------------------------------------------------------------

    /** Steps, first errors and the result, like File Structure (decision 101). Lines no longer shown open the full log. */
    private fun showOutline() {
        val entries = outline.entries()
        if (entries.isEmpty()) { hintLabel.text = "No steps yet"; return }
        val caretLine = firstLine + document.getLineNumber(editor.caretModel.offset)
        val current = entries.lastOrNull { it.line <= caretLine && !tail.following } ?: entries.last()
        com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().createPopupChooserBuilder(entries)
            .setTitle("Log Outline")
            .setRenderer(OutlineRenderer { it < firstLine })
            .setNamerForFiltering { it.text }
            .setSelectedValue(current, true)
            .setItemChosenCallback(::goToOutlineEntry)
            .setAdText("Grey entries are no longer shown here and open in the full log")
            .createPopup()
            .showInCenterOf(editor.component)
    }

    private fun goToOutlineEntry(e: dev.pipedeck.application.logs.LogOutline.Entry) {
        val doc = e.line - firstLine
        when {
            doc >= 0 -> goToDocLine(doc.toInt(), "${e.text} · line ${e.line + 1}")
            FullLog.open(project, session.buffer, e.line) -> {}
            else -> hintLabel.text = "Line ${e.line + 1} was dropped from memory"
        }
    }

    private class OutlineRenderer(private val gone: (Long) -> Boolean) :
        com.intellij.ui.ColoredListCellRenderer<dev.pipedeck.application.logs.LogOutline.Entry>() {
        override fun customizeCellRenderer(
            list: javax.swing.JList<out dev.pipedeck.application.logs.LogOutline.Entry>,
            e: dev.pipedeck.application.logs.LogOutline.Entry, index: Int, selected: Boolean, hasFocus: Boolean,
        ) {
            val grey = gone(e.line)
            val base = if (grey) com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES else com.intellij.ui.SimpleTextAttributes.REGULAR_ATTRIBUTES
            when (e.kind) {
                dev.pipedeck.application.logs.LogOutline.Kind.STEP -> {
                    icon = if (e.errors > 0) AllIcons.General.Warning else AllIcons.Nodes.Folder
                    append(e.text, if (grey) base else com.intellij.ui.SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    e.worker?.let { append("  on $it", com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                    if (e.errors > 0) append("  ${e.errors} error line" + (if (e.errors == 1) "" else "s"),
                        if (grey) base else com.intellij.ui.SimpleTextAttributes.ERROR_ATTRIBUTES)
                }
                dev.pipedeck.application.logs.LogOutline.Kind.ERROR -> {
                    ipad.left = JBUI.scale(20)
                    icon = AllIcons.General.Error
                    append(e.text, base)
                }
                dev.pipedeck.application.logs.LogOutline.Kind.RESULT -> {
                    icon = if (e.problem) AllIcons.RunConfigurations.TestFailed else AllIcons.RunConfigurations.TestPassed
                    append(e.text, if (grey) base else com.intellij.ui.SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                }
            }
            append("  :${e.line + 1}", com.intellij.ui.SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            if (e.kind != dev.pipedeck.application.logs.LogOutline.Kind.ERROR) ipad.left = JBUI.scale(2)
        }
    }

    override fun dispose() {
        disposed = true
        EditorFactory.getInstance().releaseEditor(editor)
    }

    companion object {
        const val MAX_ERROR_MARKS = 2_000
        const val MAX_SOURCE_LINKS = 2_000
        const val MAX_RESOLVED_PATHS = 300
        private const val SUMMARY_LOOKUP_LIMIT = 50
        private const val SUMMARY_RECHECK_MS = 15_000L
        private val ERROR_GUTTER = LineMarkerRenderer { _, g, r ->
            g.color = RowColors.failure
            g.fillRect(r.x, r.y, JBUI.scale(3), r.height)
        }
    }
}

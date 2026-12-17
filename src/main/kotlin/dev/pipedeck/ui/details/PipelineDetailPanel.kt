package dev.pipedeck.ui.details

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.*
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import com.intellij.util.ui.tree.TreeUtil
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.domain.model.*
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.toolwindow.PipeDeckNavigator
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.time.Instant
import javax.swing.*
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * Detail tab for one pipeline, hosted inside the PipeDeck tool window.
 * Selecting a build pins that exact build: later polls never replace it silently.
 */
class PipelineDetailPanel(
    private val project: Project,
    private val key: PipelineKey,
    initialJob: String?,
    initialBuildId: String?,
) : Disposable {
    private val service = PipeDeckService.getInstance(project)
    private val scope = CoroutineScope(SupervisorJob(service.scope.coroutineContext[Job]) + Dispatchers.Default)

    private var wantedJob: String? = initialJob
    private var wantedBuild: String? = initialBuildId
    private var selectedJob: JobKey? = null
    private var pinnedBuildId: String? = null
    private var history: List<BuildSummary> = emptyList()
    private var historyToken = 0
    private var stepsToken = 0
    private var syncing = false
    private var loadedStepsFor: String? = null

    val component = JPanel(BorderLayout())

    // header
    private val breadcrumb = JBLabel()
    private val statusLabel = JBLabel()
    private val freshness = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val pinLink = ActionLink("") { service.toggleFavourite(key) }
    private val subLink = ActionLink("") { service.toggleSubscribed(key) }

    // jobs
    private val jobRoot = DefaultMutableTreeNode()
    private val jobTree = Tree(DefaultTreeModel(jobRoot))

    // selected job
    private val jobTitle = JBLabel().apply { font = font.deriveFont(java.awt.Font.BOLD) }
    private val buildBox = ComboBox<BuildSummary>()
    private val buildInfo = JBLabel()
    private val newerLink = ActionLink("") { followLatest() }
    private val historyMessage = JBLabel()
    private val stepRoot = DefaultMutableTreeNode()
    private val stepTree = Tree(DefaultTreeModel(stepRoot))
    private val stepMessage = JBLabel().apply { border = JBUI.Borders.empty(8) }
    private val stepCards = JPanel(CardLayout())
    private val jumpLink = ActionLink("Jump to first failed step") { jumpToFailed() }
    private val logsLink = ActionLink("View logs") { viewLogs() }
    private val copyLink = ActionLink("Copy build ID") { copyBuildId() }
    private val capabilityNote = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val splitter = OnePixelSplitter(false, 0.38f)

    init {
        buildHeader()
        buildBody()
        service.addListener(this) { onServiceUpdate() }
        component.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                val narrow = component.width < JBUI.scale(520)
                if (splitter.orientation == narrow) return
                splitter.orientation = narrow
            }
        })
        onServiceUpdate()
    }

    private fun buildHeader() {
        val actions = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(2))).apply {
            isOpaque = false
            add(pinLink); add(subLink)
            add(ActionLink("Refresh") { service.refreshNow(); reloadHistory(keepSelection = true) })
            add(ActionLink("Copy pipeline name") { CopyPasteManager.getInstance().setContents(StringSelection(key.displayName)) })
            add(ActionLink("Close") { PipeDeckNavigator.getInstance(project).closePipeline(key) }.also {
                it.icon = com.intellij.icons.AllIcons.Actions.Close
                it.toolTipText = "Close this pipeline tab and return to the list"
            })
        }
        val header = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(4, 8)
            for (c in listOf<JComponent>(breadcrumb, statusLabel, freshness, actions)) {
                c.alignmentX = 0f; add(c)
            }
        }
        component.add(header, BorderLayout.NORTH)
    }

    private fun buildBody() {
        jobTree.isRootVisible = false
        jobTree.showsRootHandles = true
        jobTree.cellRenderer = JobRenderer()
        jobTree.accessibleContext.accessibleName = "Jobs"
        TreeUIHelper.getInstance().installTreeSpeedSearch(jobTree)
        jobTree.addTreeSelectionListener {
            if (syncing) return@addTreeSelectionListener
            val node = jobTree.lastSelectedPathComponent as? DefaultMutableTreeNode
            val job = node?.userObject as? JobSnapshot ?: return@addTreeSelectionListener
            if (job.key != selectedJob) {
                wantedJob = job.key.name; wantedBuild = null; pinnedBuildId = null
                selectJob(job)
            }
        }

        stepTree.isRootVisible = false
        stepTree.cellRenderer = StepRenderer()
        stepTree.accessibleContext.accessibleName = "Build steps"
        TreeUIHelper.getInstance().installTreeSpeedSearch(stepTree)
        stepCards.add(JBScrollPane(stepTree), "steps")
        stepCards.add(stepMessage, "message")

        buildBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { b -> b?.let { describeBuild(it) } }
        buildBox.accessibleContext.accessibleName = "Build history"
        buildBox.addActionListener {
            if (syncing) return@addActionListener
            val b = buildBox.selectedItem as? BuildSummary ?: return@addActionListener
            pinnedBuildId = b.key.id
            wantedBuild = b.key.id
            showBuild(b)
        }
        newerLink.isVisible = false
        val links = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(2))).apply {
            isOpaque = false
            add(jumpLink); add(logsLink); add(copyLink)
        }
        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(4, 8)
            for (c in listOf<JComponent>(jobTitle, buildBox, buildInfo, newerLink, historyMessage, links, capabilityNote)) {
                c.alignmentX = 0f; add(c)
            }
        }
        val right = JPanel(BorderLayout()).apply {
            add(top, BorderLayout.NORTH)
            add(stepCards, BorderLayout.CENTER)
        }
        splitter.firstComponent = JBScrollPane(jobTree)
        splitter.secondComponent = right
        component.add(splitter, BorderLayout.CENTER)
        setNoJobSelected()
    }

    // ---- state from the monitor --------------------------------------------------------------------------

    private fun onServiceUpdate() {
        val state = service.state
        val view = service.view(key)
        breadcrumb.text = "${key.team} › ${key.displayName}"
        val isFav = service.isFavourite(key)
        pinLink.text = if (isFav) "★ Pinned" else "☆ Pin"
        pinLink.toolTipText = if (isFav) "Remove from favourites" else "Add to favourites"
        subLink.text = if (service.isSubscribed(key)) "Subscribed" else "Subscribe"
        freshness.text = when {
            state.lastSuccess == null -> "Not refreshed yet"
            state.stale -> "STALE · last successful refresh ${StatusUi.clock(state.lastSuccess)}"
            else -> "Last refresh ${StatusUi.clock(state.lastSuccess)}"
        }
        if (view == null) {
            statusLabel.icon = StatusUi.icon(BuildStatus.UNKNOWN)
            statusLabel.text = if (state.lastSuccess == null) "Status unknown (not loaded)" else "This pipeline is no longer visible"
            return
        }
        val s = view.summary
        statusLabel.icon = StatusUi.icon(s.primary)
        statusLabel.text = buildString {
            append(s.primary.label)
            if (s.failureWhileRunning) append(" · previous failure")
            if (s.paused) append(" · paused")
            if (s.partial) append(" · partial data (${s.reason ?: "incomplete"})")
        }
        rebuildJobTree(view)
    }

    private fun rebuildJobTree(view: PipelineView) {
        val previous = selectedJob
        val groups = LinkedHashMap<String, MutableList<JobSnapshot>>()
        for (j in view.snapshot.jobs) {
            val names = j.groups.ifEmpty { listOf(UNGROUPED) }
            names.forEach { groups.getOrPut(it) { mutableListOf() } += j }
        }
        val ordered = groups.entries.sortedBy { if (it.key == UNGROUPED) 1 else 0 }
        syncing = true
        jobRoot.removeAllChildren()
        for ((g, jobs) in ordered) {
            val gn = DefaultMutableTreeNode(g)
            jobs.forEach { gn.add(DefaultMutableTreeNode(it)) }
            jobRoot.add(gn)
        }
        (jobTree.model as DefaultTreeModel).reload()
        for (i in 0 until jobRoot.childCount) jobTree.expandPath(TreePath(arrayOf(jobRoot, jobRoot.getChildAt(i))))
        syncing = false

        val target = wantedJob ?: previous?.name
        val node = findJobNode(target)
        if (node != null) {
            val job = node.userObject as JobSnapshot
            syncing = true
            jobTree.selectionPath = TreePath(node.path)
            syncing = false
            if (selectedJob == null || selectedJob != job.key) selectJob(job) else onJobRefreshed(job)
        } else if (selectedJob != null) {
            setNoJobSelected("The selected job is no longer present.")
        }
    }

    private fun findJobNode(name: String?): DefaultMutableTreeNode? {
        if (name == null) return null
        for (g in 0 until jobRoot.childCount) {
            val gn = jobRoot.getChildAt(g) as DefaultMutableTreeNode
            for (j in 0 until gn.childCount) {
                val n = gn.getChildAt(j) as DefaultMutableTreeNode
                if ((n.userObject as JobSnapshot).key.name == name) return n
            }
        }
        return null
    }

    /** Called by navigation (inbox click, notification): focus an exact job/build. */
    fun select(jobName: String?, buildId: String?) {
        if (jobName != null) {
            wantedJob = jobName; wantedBuild = buildId; pinnedBuildId = null
            val node = findJobNode(jobName) ?: return
            val job = node.userObject as JobSnapshot
            syncing = true; jobTree.selectionPath = TreePath(node.path); syncing = false
            selectJob(job)
        }
    }

    // ---- job & build selection ---------------------------------------------------------------------------

    private fun setNoJobSelected(msg: String = "Select a job to see its builds and steps.") {
        selectedJob = null
        jobTitle.text = ""
        buildBox.isVisible = false; buildInfo.text = ""; newerLink.isVisible = false
        historyMessage.text = msg
        jumpLink.isVisible = false; logsLink.isVisible = false; copyLink.isVisible = false
        capabilityNote.text = ""
        showStepMessage("")
    }

    private fun selectJob(job: JobSnapshot) {
        selectedJob = job.key
        jobTitle.text = "${job.key.name}"
        buildBox.isVisible = true
        history = emptyList()
        loadedStepsFor = null
        reloadHistory(keepSelection = false)
    }

    private fun onJobRefreshed(job: JobSnapshot) {
        jobTree.repaint()
        // Latest known build moved on: refresh history but keep the pinned build selected.
        val latest = job.latest
        if (latest != null && history.firstOrNull()?.key?.id != latest.key.id || history.firstOrNull()?.status != latest?.status) {
            reloadHistory(keepSelection = true)
        } else {
            history.firstOrNull { it.key.id == pinnedBuildId }?.takeIf { it.status.isActive }?.let { loadSteps(it) }
        }
    }

    private fun reloadHistory(keepSelection: Boolean) {
        val job = selectedJob ?: return
        val my = ++historyToken
        historyMessage.text = "Loading build history…"
        scope.launch {
            val result = try {
                service.provider.builds(job, HISTORY_LIMIT)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CiResult.Failure(FailureReason.UNKNOWN, "Build history could not be loaded.")
            }
            withContext(Dispatchers.EDT) {
                if (my != historyToken || job != selectedJob) return@withContext
                when (result) {
                    is CiResult.Success -> applyHistory(result.data, null, keepSelection)
                    is CiResult.Partial -> applyHistory(result.data, result.warnings.joinToString(" "), keepSelection)
                    is CiResult.Failure -> {
                        historyMessage.text = "Build history unavailable: ${result.reason.title}. ${result.message}"
                        if (history.isEmpty()) showStepMessage("Select a build to see its steps.")
                    }
                }
            }
        }
    }

    private fun applyHistory(builds: List<BuildSummary>, warning: String?, keepSelection: Boolean) {
        history = builds
        historyMessage.text = warning ?: if (builds.isEmpty()) "This job has no builds yet." else ""
        syncing = true
        buildBox.removeAllItems()
        builds.forEach { buildBox.addItem(it) }
        syncing = false
        jumpLink.isVisible = builds.isNotEmpty(); logsLink.isVisible = builds.isNotEmpty(); copyLink.isVisible = builds.isNotEmpty()
        if (builds.isEmpty()) {
            buildBox.isVisible = false; buildInfo.text = ""; newerLink.isVisible = false
            showStepMessage("No builds, so there are no steps to show.")
            return
        }
        buildBox.isVisible = true
        val wanted = (if (keepSelection) pinnedBuildId else null) ?: wantedBuild
        val chosen = builds.firstOrNull { it.key.id == wanted }
        if (wanted != null && chosen == null) historyMessage.text = "Requested build is not in the recent history; showing the latest build."
        val b = chosen ?: builds.first()
        pinnedBuildId = b.key.id
        syncing = true; buildBox.selectedItem = b; syncing = false
        showBuild(b)
    }

    private fun followLatest() {
        val latest = history.firstOrNull() ?: return
        pinnedBuildId = latest.key.id; wantedBuild = latest.key.id
        syncing = true; buildBox.selectedItem = latest; syncing = false
        showBuild(latest)
    }

    private fun showBuild(b: BuildSummary) {
        val now = Instant.now()
        val started = b.startedAt?.let { StatusUi.absolute(it) } ?: "start time unknown"
        val ended = b.finishedAt?.let { StatusUi.absolute(it) }
        buildInfo.icon = StatusUi.icon(b.status)
        buildInfo.text = "<html>${StringUtil.escapeXmlEntities("#${b.key.number} · ${b.status.label}")} · duration ${StatusUi.duration(b.duration(now))}" +
            "<br>${StringUtil.escapeXmlEntities(started)}${ended?.let { " → " + StringUtil.escapeXmlEntities(it) } ?: ""}</html>"
        val latest = history.firstOrNull()
        val newer = latest != null && latest.key.id != b.key.id && history.indexOf(b) > 0
        newerLink.isVisible = newer
        if (newer) newerLink.text = "Newer build #${latest!!.key.number} is available. Show it"
        capabilityNote.text = if (service.provider.capabilities.stepLogAttribution) "" else "Step-level logs are not available; View logs opens the full build log."
        loadSteps(b)
    }

    private fun loadSteps(b: BuildSummary) {
        val my = ++stepsToken
        val job = selectedJob ?: return
        if (loadedStepsFor != b.key.id) showStepMessage("Loading steps…")
        scope.launch {
            val r = try {
                service.provider.steps(b.key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                StepsResult.Unavailable("Steps could not be loaded.")
            }
            withContext(Dispatchers.EDT) {
                if (my != stepsToken || job != selectedJob || pinnedBuildId != b.key.id) return@withContext
                when (r) {
                    is StepsResult.Available -> showSteps(b, r.steps)
                    is StepsResult.Unsupported -> showStepMessage("Structured steps are not supported: ${r.reason}. Use View logs for the full build log.")
                    is StepsResult.Unavailable -> showStepMessage("Step details unavailable: ${r.reason}. Use View logs for the full build log.")
                }
            }
        }
    }

    private fun showStepMessage(text: String) {
        loadedStepsFor = null
        stepMessage.text = "<html>${StringUtil.escapeXmlEntities(text)}</html>"
        (stepCards.layout as CardLayout).show(stepCards, "message")
        jumpLink.isEnabled = false
    }

    private fun showSteps(b: BuildSummary, steps: List<StepSnapshot>) {
        val expanded = if (loadedStepsFor == b.key.id) expandedIds() else null
        stepRoot.removeAllChildren()
        fun add(parent: DefaultMutableTreeNode, s: StepSnapshot) {
            val n = DefaultMutableTreeNode(s)
            s.children.forEach { add(n, it) }
            parent.add(n)
        }
        steps.forEach { add(stepRoot, it) }
        (stepTree.model as DefaultTreeModel).reload()
        if (expanded == null) TreeUtil.expandAll(stepTree) else restoreExpanded(expanded)
        loadedStepsFor = b.key.id
        (stepCards.layout as CardLayout).show(stepCards, "steps")
        val failed = steps.firstNotNullOfOrNull { it.firstFailed() }
        jumpLink.isEnabled = failed != null
        jumpLink.toolTipText = if (failed != null) "Select ${failed.displayName}" else "No failed step in this build"
        if (failed != null && expanded == null) jumpToFailed()
    }

    private fun expandedIds(): Set<String> {
        val ids = HashSet<String>()
        for (i in 0 until stepTree.rowCount) {
            val p = stepTree.getPathForRow(i)
            if (stepTree.isExpanded(p)) ((p.lastPathComponent as DefaultMutableTreeNode).userObject as? StepSnapshot)?.let { ids += it.id }
        }
        return ids
    }

    private fun restoreExpanded(ids: Set<String>) {
        fun walk(n: DefaultMutableTreeNode) {
            for (i in 0 until n.childCount) {
                val c = n.getChildAt(i) as DefaultMutableTreeNode
                val s = c.userObject as? StepSnapshot
                if (s != null && s.id in ids) stepTree.expandPath(TreePath(c.path))
                walk(c)
            }
        }
        walk(stepRoot)
    }

    private fun jumpToFailed() {
        fun find(n: DefaultMutableTreeNode): DefaultMutableTreeNode? {
            for (i in 0 until n.childCount) {
                val c = n.getChildAt(i) as DefaultMutableTreeNode
                find(c)?.let { return it }
            }
            return if ((n.userObject as? StepSnapshot)?.status?.isProblem == true) n else null
        }
        val node = find(stepRoot) ?: return
        val path = TreePath(node.path)
        stepTree.selectionPath = path
        stepTree.scrollPathToVisible(path)
    }

    private fun currentBuild(): BuildSummary? = history.firstOrNull { it.key.id == pinnedBuildId }

    private fun viewLogs() {
        currentBuild()?.let { PipeDeckNavigator.getInstance(project).openLogs(it.key) }
    }

    private fun copyBuildId() {
        currentBuild()?.let { CopyPasteManager.getInstance().setContents(StringSelection(it.key.id)) }
    }

    private fun describeBuild(b: BuildSummary?): String {
        if (b == null) return ""
        val dur = StatusUi.duration(b.duration(Instant.now()))
        val at = b.startedAt?.let { StatusUi.clock(it) } ?: "time unknown"
        return "#${b.key.number} · ${b.status.label} · $at · $dur"
    }

    /** For tests and diagnostics. */
    fun selectedBuildId(): String? = pinnedBuildId

    override fun dispose() {
        scope.cancel()
    }

    private inner class JobRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            when (val o = (value as? DefaultMutableTreeNode)?.userObject) {
                is String -> append(o, SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
                is JobSnapshot -> {
                    val latest = o.latest
                    icon = StatusUi.icon(latest?.status ?: BuildStatus.UNKNOWN)
                    append(o.key.name)
                    val text = when {
                        latest == null -> "no builds"
                        latest.status.isActive && o.lastCompleted?.status?.isProblem == true ->
                            "#${latest.key.number} ${latest.status.label.lowercase()} · previous ${o.lastCompleted.status.label.lowercase()}"
                        else -> "#${latest.key.number} ${latest.status.label.lowercase()}"
                    }
                    append("  $text", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    toolTipText = "${o.key.name}: $text"
                }
            }
        }
    }

    private inner class StepRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            val s = (value as? DefaultMutableTreeNode)?.userObject as? StepSnapshot ?: return
            icon = StatusUi.icon(s.status)
            append(s.displayName, if (s.status.isProblem) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
            val kind = if (s.type == "in_parallel") "runs in parallel" else s.type
            append("  $kind · ${s.status.label}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            s.duration(Instant.now())?.let { append(" · ${StatusUi.duration(it)}", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
            s.attempt?.let { append(" · attempt $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
            toolTipText = "${s.displayName} (${s.type}): ${s.status.label}"
        }
    }

    companion object {
        const val HISTORY_LIMIT = 20
        const val UNGROUPED = "Ungrouped"
    }
}

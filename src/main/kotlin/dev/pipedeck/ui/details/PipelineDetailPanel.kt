package dev.pipedeck.ui.details

import dev.pipedeck.ui.ai.AiEntryPoints
import dev.pipedeck.ui.ai.AiSummaryOpener
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.ui.Splitter
import com.intellij.util.ui.JBFont
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.*
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.domain.model.*
import dev.pipedeck.domain.ports.BuildCommand
import dev.pipedeck.domain.ports.CiCommand
import dev.pipedeck.domain.ports.PipelineCommand
import dev.pipedeck.ui.common.*
import dev.pipedeck.ui.toolwindow.PipeDeckNavigator
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.time.Instant
import javax.swing.*

/**
 * Detail tab for one pipeline, hosted inside the PipeDeck tool window.
 * Two columns: jobs (or resources) and the selected job's recent builds, each build row carrying its own actions.
 * When the selected job is pending or cannot pick up new versions, the builds column says why (decision 84).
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
    /** Commits per build id (decision 86); a failure message is kept per build so the tooltip can say why. */
    private val commits = HashMap<String, List<BuildCommit>>()
    private val commitErrors = HashMap<String, String>()
    private var commitsToken = 0
    private var syncing = false
    private var stuckShown: List<StuckExplainer.Finding> = emptyList()
    private val running = HashSet<CiCommand>()

    val component = JPanel(BorderLayout())

    // header
    private val title = JBLabel().apply { font = JBFont.label().biggerOn(2f).asBold() }
    private val tagStrip = TagStrip()
    private val prLink = com.intellij.ui.components.ActionLink("") { service.pullRequest(key)?.url?.let { com.intellij.ide.BrowserUtil.browse(it) } }.apply {
        font = smallFont(); setExternalLinkIcon(); isVisible = false
    }
    private val subtitle = JBLabel().apply { font = smallFont(); foreground = UIUtil.getContextHelpForeground() }
    private val statusBadge = BadgeComponent()
    private val statusText = JBLabel()
    private lateinit var toolbar: com.intellij.openapi.actionSystem.ActionToolbar
    /** Last paused state the toolbar showed; toolbars only update on IDE activity, so a change is pushed to them. */
    private var toolbarPaused: Boolean? = null
    private val unpauseLink = com.intellij.ui.components.ActionLink("Unpause…") {
        if (service.view(key)?.snapshot?.paused == true) confirmAndRun(PipelineCommand.SetPipelinePaused(key, false))
    }
    private val pausedGap = Box.createRigidArea(java.awt.Dimension(0, JBUI.scale(8))).apply { isVisible = false } as JComponent
    private val pausedNotice = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
        isOpaque = true
        background = RowColors.pausedRow
        border = JBUI.Borders.empty(5, 6)
        add(JBLabel("This pipeline is paused. No new builds start until it is unpaused.", AllIcons.Actions.Pause, javax.swing.SwingConstants.LEFT))
        add(unpauseLink)
        isVisible = false
        accessibleContext.accessibleName = "Pipeline paused"
    }

    // jobs
    private data class JobRow(
        val job: JobSnapshot?, val group: String, val header: String? = null,
        val bracket: dev.pipedeck.ui.common.Bracket? = null,
        /** Same-stage jobs next to this one (they run in parallel) and the jobs this one follows. */
        val parallel: List<String> = emptyList(), val after: List<String> = emptyList(),
    ) {
        val id: String get() = header?.let { "h:$group" } ?: "$group|${job!!.key.name}"
    }
    private val jobsList = RowList(CollectionListModel<JobRow>(), ::describeJob, { it.job?.key?.name ?: "" }, { r -> r.job?.let { userSelectJob(it) } }, ::jobMenu,
        onAction = { r, id -> r.job?.let { if (id == ACTION_TRIGGER) confirmAndRun(BuildCommand.Trigger(it.key)) } })
        .apply { compact = true; accessibleContext.accessibleName = "Jobs" }

    // builds of the selected job
    private val jobTitle = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val historyMessage = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.empty(0, 12, 6, 12) }
    private val buildsList = RowList(CollectionListModel<BuildSummary>(), ::describeBuild, { "#${it.key.number}" }, { pickBuild(it) }, ::buildMenu,
        onTrailing = { openLogs(it) }, onAction = ::buildAction)
        .apply { accessibleContext.accessibleName = "Recent builds"; emptyText.empty("No builds") }
    private val stuckNotice = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        border = JBUI.Borders.empty(0, 12, 6, 12)
        isVisible = false
        accessibleContext.accessibleName = "Why this job is not progressing"
    }
    private val buildsPane = JPanel(BorderLayout()).apply {
        val heading = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(12, 12, 4, 12)
            add(JBLabel("RECENT BUILDS").apply { font = smallFont().deriveFont(java.awt.Font.BOLD); foreground = UIUtil.getContextHelpForeground() }, BorderLayout.WEST)
            add(jobTitle.apply { font = smallFont() }, BorderLayout.CENTER)
        }
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(heading, BorderLayout.NORTH); add(stuckNotice, BorderLayout.CENTER); add(historyMessage, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(JBScrollPane(buildsList).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
    }
    private val resources = ResourcesSection(project, key, scope, ::confirmAndRun) { updateStuck(); jobsList.repaint() }
    private val leftTabs = com.intellij.ui.components.JBTabbedPane().apply {
        tabComponentInsets = JBUI.emptyInsets()
        addTab("Jobs", JBScrollPane(jobsList).apply { border = JBUI.Borders.empty() })
        addTab("Resources", resources.component)
        addChangeListener { if (selectedIndex == 1) resources.load(maxAgeSeconds = 15) }
    }
    private val splitter = OnePixelSplitter(false, 0.45f)
    private var lastAutoProportion: Float? = null
    private val workloads = WorkloadSection(project, key) { service.view(key)?.jobNames.orEmpty() }
    private val ticker = Timer(5_000) { if (component.isShowing) { workloads.tick(); jobsList.repaint(); buildsList.repaint() } }

    init {
        buildHeader()
        buildBody()
        service.addListener(this) { onServiceUpdate() }
        component.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                val narrow = component.width < JBUI.scale(520)
                if (splitter.orientation != narrow) {
                    splitter.orientation = narrow
                    splitter.proportion = 0.45f
                    lastAutoProportion = null
                }
            }
        })
        splitter.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = fitSplitter()
        })
        onServiceUpdate()
        service.refreshPipeline(key)
        resources.load(force = true)
        ticker.start()
    }

    private fun buildHeader() {
        val group = DefaultActionGroup().apply {
            add(object : ToggleAction("Subscribe", "Notify me about failures of this pipeline", StatusUi.bell) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent) = service.isSubscribed(key)
                override fun setSelected(e: AnActionEvent, state: Boolean) = service.toggleSubscribed(key)
                override fun update(e: AnActionEvent) {
                    super.update(e)
                    val on = service.isSubscribed(key)
                    // Same outlined/filled bell as the list row.
                    e.presentation.icon = if (on) StatusUi.bellFilled else StatusUi.bell
                    e.presentation.text = if (on) "Unsubscribe" else "Subscribe"
                }
            })
            add(object : ToggleAction("Add Pipeline to Favourites", "Favourite this pipeline (all its instances)", AllIcons.Nodes.NotFavoriteOnHover) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent) = service.isFavourite(key)
                override fun setSelected(e: AnActionEvent, state: Boolean) = service.toggleFavourite(key)
                override fun update(e: AnActionEvent) {
                    super.update(e)
                    val on = service.isFavourite(key)
                    e.presentation.icon = if (on) AllIcons.Nodes.Favorite else AllIcons.Nodes.NotFavoriteOnHover
                    e.presentation.text = if (on) "Remove Pipeline from Favourites" else "Add Pipeline to Favourites"
                }
            })
            add(object : AnAction() {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    val paused = service.view(key)?.snapshot?.paused == true
                    e.presentation.isVisible = service.buildCommandsEnabled && service.view(key) != null
                    e.presentation.icon = if (paused) AllIcons.Actions.Resume else AllIcons.Actions.Pause
                    e.presentation.text = if (paused) "Unpause Pipeline…" else "Pause Pipeline…"
                    e.presentation.description = if (paused) "Let new builds of this pipeline start again" else "Stop new builds of this pipeline from starting"
                }
                override fun actionPerformed(e: AnActionEvent) {
                    val paused = service.view(key)?.snapshot?.paused ?: return
                    confirmAndRun(PipelineCommand.SetPipelinePaused(key, !paused))
                }
            })
            add(action("Refresh", "Refresh this pipeline now", AllIcons.Actions.Refresh) {
                service.refreshNow(); reloadHistory(keepSelection = true); resources.load(force = true)
            })
            add(browserAction("Open Pipeline in Browser") { service.webUrl(key) })
            add(browserAction("Open Pull Request", "Open the pull request this pipeline builds") { service.pullRequest(key)?.url })
            add(action("Copy Pipeline Name", null, AllIcons.Actions.Copy) { CopyPasteManager.getInstance().setContents(StringSelection(key.displayName)) })
        }
        toolbar = ActionManager.getInstance().createActionToolbar("PipeDeckDetail", group, true).apply {
            targetComponent = component
            component.isOpaque = false
            component.border = JBUI.Borders.empty()
        }
        val titleRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(title, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }
        val statusRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(statusBadge, BorderLayout.WEST); add(statusText, BorderLayout.CENTER)
        }
        val header = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 10, 6))
            for (c in listOf<JComponent>(titleRow, tagStrip, prLink, gap(4), subtitle, gap(8), statusRow, pausedGap, pausedNotice)) { c.alignmentX = 0f; add(c) }
        }
        component.add(header, BorderLayout.NORTH)
    }

    private fun buildBody() {
        buildsList.addListSelectionListener { e ->
            if (syncing || e.valueIsAdjusting) return@addListSelectionListener
            buildsList.selectedValue?.let { pickBuild(it) }
        }
        jobsList.addListSelectionListener { e ->
            if (syncing || e.valueIsAdjusting) return@addListSelectionListener
            jobsList.selectedValue?.job?.let { userSelectJob(it) }
        }

        splitter.firstComponent = leftTabs
        splitter.secondComponent = buildsPane
        // RUNTIME sits under the pipeline's jobs and builds; the split position is remembered.
        val vertical = OnePixelSplitter(true, "PipeDeck.detail.runtime", 0.62f).apply {
            firstComponent = splitter
            // The RUNTIME columns scroll on their own, so the section takes the pane's full height.
            val pane = JPanel(BorderLayout()).apply { add(workloads.component, BorderLayout.CENTER) }
            secondComponent = pane
            // Kubernetes off: the section hides itself and the jobs take the whole height.
            pane.isVisible = workloads.component.isVisible
            workloads.component.addComponentListener(object : ComponentAdapter() {
                override fun componentShown(e: ComponentEvent) { pane.isVisible = true; revalidate() }
                override fun componentHidden(e: ComponentEvent) { pane.isVisible = false; revalidate() }
            })
        }
        component.add(vertical, BorderLayout.CENTER)
        setNoJobSelected()
    }

    private fun gap(h: Int): JComponent = Box.createRigidArea(java.awt.Dimension(0, JBUI.scale(h))) as JComponent

    /** In the stacked (narrow) layout, size the jobs pane to its content so builds get the remaining space. */
    private fun fitSplitter() {
        if (!splitter.orientation) return
        // Once the user drags the divider, leave it where they put it.
        lastAutoProportion?.let { if (kotlin.math.abs(splitter.proportion - it) > 0.01f) return }
        val h = splitter.height
        val n = jobsList.model.size
        if (h <= 0 || n == 0) return
        val want = jobsList.getCellBounds(n - 1, n - 1).let { it.y + it.height } + JBUI.scale(6)
        val p = (want.toFloat() / h).coerceIn(0.15f, 0.5f)
        splitter.proportion = p
        lastAutoProportion = p
    }

    // ---- state from the monitor --------------------------------------------------------------------------

    private fun onServiceUpdate() {
        workloads.refresh()
        val state = service.state
        val view = service.view(key)
        title.text = key.name
        tagStrip.tags = instanceChips(key.instanceVars)
        tagStrip.isVisible = tagStrip.tags.isNotEmpty()
        val fresh = when {
            state.lastSuccess == null -> "not refreshed yet"
            state.restored && state.failure == null -> "last known ${StatusUi.clock(state.lastSuccess)}, refreshing…"
            state.stale -> "STALE: last successful refresh ${StatusUi.clock(state.lastSuccess)}"
            else -> "refreshed ${StatusUi.clock(state.lastSuccess)}"
        }
        updatePrLink()
        subtitle.text = "${key.team}  ·  $fresh"
        subtitle.icon = if (state.stale) AllIcons.General.Warning else null
        subtitle.toolTipText = "Team ${key.team}" + (state.lastSuccess?.let { ". Last successful refresh ${StatusUi.absolute(it)}" } ?: "")
        if (view == null) {
            statusBadge.update(statusBadge(BuildStatus.UNKNOWN), false, false)
            statusText.text = if (state.lastSuccess == null) "Status unknown (not loaded)" else "This pipeline is no longer visible"
            return
        }
        val s = view.summary
        tagStrip.tags = instanceChips(key.instanceVars) // "paused" is the notice below the status
        tagStrip.isVisible = tagStrip.tags.isNotEmpty()
        pausedNotice.isVisible = s.paused; pausedGap.isVisible = s.paused
        if (toolbarPaused != view.snapshot.paused) { toolbarPaused = view.snapshot.paused; toolbar.updateActionsAsync() }
        unpauseLink.isVisible = service.buildCommandsEnabled
        statusBadge.update(statusBadge(s.primary), false, false)
        statusText.text = summaryText(view)
        statusText.toolTipText = s.reason
        rebuildJobs(view)
        jobsList.repaint()
        updateStuck()
        if (component.isShowing) resources.load()
    }

    /** The PR title as a link under the tags (decision 106); hidden when the PR has neither a title nor an address. */
    private fun updatePrLink() {
        val pr = service.pullRequest(key)
        prLink.isVisible = pr != null && (pr.title != null || pr.url != null)
        if (pr == null || !prLink.isVisible) return
        prLink.text = pr.title?.let { StringUtil.shortenTextWithEllipsis(it, 90, 0) } ?: "Open ${pr.label}"
        prLink.isEnabled = pr.url != null
        prLink.toolTipText = "<html>" + StringUtil.escapeXmlEntities(listOfNotNull(
            pr.label + (pr.title?.let { ": $it" } ?: ""),
            pr.head?.let { "Branch $it" }, pr.author?.let { "By $it" }, pr.url,
            "Address guessed from the pr variable and the linked Git remote".takeIf { pr.guessed },
        ).joinToString("\n")).replace("\n", "<br>") + "</html>"
    }

    private fun summaryText(view: PipelineView): String {
        val s = view.summary
        val jobs = view.snapshot.jobs
        val failing = jobs.filter { it.lastCompleted?.status?.isProblem == true }
        val running = jobs.count { it.latest?.status?.isActive == true }
        val parts = buildList {
            when {
                failing.size == 1 -> add("${failing[0].key.name} failed")
                failing.isNotEmpty() -> add("${failing.size} of ${jobs.size} jobs failed")
                s.primary == BuildStatus.SUCCEEDED -> add(if (jobs.size == 1) "1 job" else "${jobs.size} jobs")
            }
            if (running > 0) add("$running running")
            if (s.partial) add("partial data")
            s.lastActivityAt?.let { add("updated ${StatusUi.relative(it)}") }
        }
        return parts.joinToString("  ·  ")
    }

    private fun rebuildJobs(view: PipelineView) {
        val previous = selectedJob
        val groups = LinkedHashMap<String, MutableList<JobSnapshot>>()
        for (j in view.snapshot.jobs) {
            val names = j.groups.ifEmpty { listOf(UNGROUPED) }
            names.forEach { groups.getOrPut(it) { mutableListOf() } += j }
        }
        val ordered = groups.entries.sortedBy { if (it.key == UNGROUPED) 1 else 0 }
        val stages = dev.pipedeck.domain.model.JobStages(view.snapshot.jobs)
        val rows = ArrayList<JobRow>()
        for ((g, unordered) in ordered) {
            val label = if (g == UNGROUPED && ordered.size == 1) "Jobs" else g
            rows += JobRow(null, g, "$label (${unordered.size})")
            val jobs = stages.order(unordered) { it.key.name }
            val marks = stages.marks(jobs) { it.key.name }
            jobs.forEachIndexed { i, j ->
                val name = j.key.name
                val parallel = if (marks[i] == null) emptyList()
                    else jobs.filter { it.key.name != name && stages.depth(it.key.name) == stages.depth(name) }.map { it.key.name }
                rows += JobRow(j, g, bracket = marks[i]?.let { dev.pipedeck.ui.common.Bracket.valueOf(it.name) },
                    parallel = parallel, after = stages.after(name))
            }
        }
        syncing = true
        jobsList.replace(rows) { it.id }
        syncing = false
        SwingUtilities.invokeLater { fitSplitter() }

        val target = wantedJob ?: previous?.name ?: defaultJob(view)?.key?.name
        val idx = jobIndex(target)
        if (idx >= 0) {
            val job = rows[idx].job!!
            syncing = true; jobsList.selectedIndex = idx; syncing = false
            if (selectedJob == null || selectedJob != job.key) selectJob(job) else onJobRefreshed(job)
        } else if (selectedJob != null) {
            setNoJobSelected("The selected job is no longer present.")
        }
    }

    /** Opening a pipeline lands on what needs attention: a failed job, else a running one, else the first. */
    private fun defaultJob(view: PipelineView): JobSnapshot? {
        val jobs = view.snapshot.jobs
        return jobs.firstOrNull { it.latest?.status?.isProblem == true }
            ?: jobs.firstOrNull { it.latest?.status?.isActive == true }
            ?: jobs.firstOrNull()
    }

    private fun jobIndex(name: String?): Int {
        if (name == null) return -1
        for (i in 0 until jobsList.model.size) if (jobsList.model.getElementAt(i).job?.key?.name == name) return i
        return -1
    }

    private fun userSelectJob(job: JobSnapshot) {
        if (job.key == selectedJob) return
        wantedJob = job.key.name; wantedBuild = null; pinnedBuildId = null
        selectJob(job)
    }

    private fun describeJob(r: JobRow): RowContent {
        r.header?.let { return RowContent(it, it, header = it) }
        val j = current(r.job!!)
        val latest = j.latest
        val status = latest?.status ?: BuildStatus.UNKNOWN
        val now = Instant.now()
        val prevFailed = latest?.status?.isActive == true && j.lastCompleted?.status?.isProblem == true
        val trailing = when {
            latest == null -> "no builds"
            // The builds column shows the number; the job row keeps just the time.
            latest.status.isActive -> StatusUi.duration(latest.duration(now))
            else -> StatusUi.relative(latest.changedAt, now)
        }
        val text = when {
            latest == null -> "no builds"
            prevFailed -> "#${latest.key.number} ${latest.status.label.lowercase()}, previous build ${j.lastCompleted!!.status.label.lowercase()}"
            else -> "#${latest.key.number} ${latest.status.label.lowercase()}"
        }
        val lock = latest?.let { service.lockNote(it) }
        val lockText = lock?.let { dev.pipedeck.application.workload.EnvLocks.noteText(it.environment, it.lock, it.holder, it.holds, now) }
        val stageText = listOfNotNull(
            r.parallel.takeIf { it.isNotEmpty() }?.let { "Runs in parallel with ${it.joinToString(", ")}" },
            r.after.takeIf { it.isNotEmpty() }?.let { "after ${it.joinToString(", ")}" },
        ).joinToString(" · ").ifEmpty { null }?.replaceFirstChar { it.uppercase() }
        return RowContent(
            title = j.key.name,
            accessibleName = "${j.key.name}, ${if (j.paused) "paused, " else ""}$text, ${latest?.let { StatusUi.relative(it.changedAt, now) } ?: ""}" +
                (lockText?.let { ", $it" } ?: "") + (stageText?.let { ", $it" } ?: ""),
            bold = status.isProblem,
            tags = listOfNotNull(Tag("paused", RowColors.paused).takeIf { j.paused }, Tag("prev. failed").takeIf { prevFailed },
                lock?.let { n -> Tag(if (n.holds) "holds lock" else "locked by " + (n.holder?.let { dev.pipedeck.application.workload.EnvLocks.holderLabel(it).substringBefore(" · ") } ?: "other"), RowColors.warning.takeUnless { n.holds }) }),
            badge = statusBadge(status),
            accent = if (status.isProblem) RowColors.failure else null,
            tint = if (j.paused) RowColors.pausedRow else null,
            tooltip = "<html><b>${StringUtil.escapeXmlEntities(j.key.name)}</b>: ${StringUtil.escapeXmlEntities(text)}" +
                (latest?.let { "<br>${StatusUi.absolute(it.changedAt)}" } ?: "") + (lockText?.let { "<br>${StringUtil.escapeXmlEntities(it)}" } ?: "") +
                (stageText?.let { "<br>${StringUtil.escapeXmlEntities(it)}" } ?: "") + "</html>",
            bracket = r.bracket,
            trailingText = trailing,
            actions = listOfNotNull(
                RowAction(ACTION_TRIGGER, AllIcons.Actions.Execute, "Trigger a new build of ${j.key.name}")
                    .takeIf { service.buildCommandsEnabled && !j.manualTriggerDisabled },
            ),
        )
    }

    private fun jobMenu(r: JobRow): DefaultActionGroup? {
        val j = r.job ?: return null
        return DefaultActionGroup().apply {
            j.latest?.let { b -> add(action("View Latest Logs", null, LOGS_ICON) { PipeDeckNavigator.getInstance(project).openLogs(b.key) }) }
            if (service.buildCommandsEnabled) {
                add(object : AnAction("Trigger New Build…", "Start a new build of ${j.key.name} with the latest inputs", AllIcons.Actions.Execute) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabled = !j.manualTriggerDisabled
                        if (j.manualTriggerDisabled) e.presentation.description = "This job disables manual triggers"
                    }
                    override fun actionPerformed(e: AnActionEvent) = confirmAndRun(BuildCommand.Trigger(j.key))
                })
                if (j.paused) add(action("Unpause Job…", "Let new builds of ${j.key.name} start again", AllIcons.Actions.Resume) {
                    confirmAndRun(PipelineCommand.SetJobPaused(j.key, false))
                }) else add(action("Pause Job…", "Stop new builds of ${j.key.name} from starting", AllIcons.Actions.Pause) {
                    confirmAndRun(PipelineCommand.SetJobPaused(j.key, true))
                })
                addSeparator()
            }
            add(browserAction("Open Job in Browser") { service.webUrl(j.key) })
            add(action("Copy Job Name", null, AllIcons.Actions.Copy) { CopyPasteManager.getInstance().setContents(StringSelection(j.key.name)) })
        }
    }

    /** Called by navigation (inbox click, notification): focus an exact job/build. */
    fun select(jobName: String?, buildId: String?) {
        if (jobName != null) {
            wantedJob = jobName; wantedBuild = buildId; pinnedBuildId = null
            val idx = jobIndex(jobName)
            if (idx < 0) return
            val job = jobsList.model.getElementAt(idx).job!!
            syncing = true; jobsList.selectedIndex = idx; syncing = false
            selectJob(job)
        }
    }

    // ---- job & build selection ---------------------------------------------------------------------------

    private fun setNoJobSelected(msg: String = "Select a job to see its builds.") {
        selectedJob = null
        jobTitle.text = ""
        buildsList.replace(emptyList()) { it.key.id }; buildsList.emptyText.empty("Select a job")
        historyMessage.text = msg; historyMessage.isVisible = true
    }

    private fun selectJob(job: JobSnapshot) {
        selectedJob = job.key
        jobTitle.text = job.key.name
        updateStuck()
        history = emptyList()
        syncing = true; buildsList.replace(emptyList()) { it.key.id }; syncing = false
        buildsList.emptyText.loading("builds")
        reloadHistory(keepSelection = false)
    }

    private fun onJobRefreshed(job: JobSnapshot) {
        // Latest known build moved on: refresh history but keep the pinned build selected.
        // The job's latest can lag the history (a pending build has no start time and is not the job's next build), so
        // compare against the same build in the history instead of its first row; otherwise every refresh reloads it.
        if (historyIsBehind(job.latest, history)) reloadHistory(keepSelection = true)
    }

    private fun reloadHistory(keepSelection: Boolean) {
        val job = selectedJob ?: return
        val my = ++historyToken
        if (history.isEmpty()) { buildsList.emptyText.loading("builds"); historyMessage.isVisible = false }
        scope.launch {
            val result = try {
                service.provider.builds(job, HISTORY_LIMIT)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CiResult.Failure(FailureReason.UNKNOWN, "")
            }
            withContext(Dispatchers.EDT) {
                if (my != historyToken || job != selectedJob) return@withContext
                when (result) {
                    is CiResult.Success -> applyHistory(result.data, null, keepSelection)
                    is CiResult.Partial -> applyHistory(result.data, result.warnings.joinToString(" "), keepSelection)
                    is CiResult.Failure -> {
                        historyMessage.text = "<html>${StringUtil.escapeXmlEntities(ListStates.failureMessage("builds", result.reason.title, result.message))}</html>"
                        buildsList.emptyText.failed("builds") { reloadHistory(keepSelection) }
                        historyMessage.isVisible = true
                    }
                }
            }
        }
    }

    private fun applyHistory(builds: List<BuildSummary>, warning: String?, keepSelection: Boolean) {
        history = builds
        jobsList.repaint(); updateStuck()
        loadCommits(builds)
        historyMessage.text = warning ?: ""
        historyMessage.isVisible = historyMessage.text.isNotEmpty()
        syncing = true
        buildsList.replace(builds) { it.key.id }
        syncing = false
        if (builds.isEmpty()) {
            buildsList.emptyText.empty("This job has no builds yet")
            return
        }
        val wanted = (if (keepSelection) pinnedBuildId else null) ?: wantedBuild
        val chosen = builds.firstOrNull { it.key.id == wanted }
        if (wanted != null && chosen == null) {
            historyMessage.text = "Requested build is not in the recent history."
            historyMessage.isVisible = true
        }
        val b = chosen ?: builds.first()
        pinnedBuildId = b.key.id
        // A background refresh keeps the user's scroll position.
        syncSelection(b, scroll = !keepSelection)
    }

    /** Commits of the listed builds, newest first, at most two requests at a time (the service limits that). */
    private fun loadCommits(builds: List<BuildSummary>) {
        if (!service.buildCommitsEnabled) { commits.clear(); commitErrors.clear(); return }
        val my = ++commitsToken
        val job = selectedJob?.let { k -> service.view(key)?.snapshot?.jobs?.firstOrNull { it.key == k } }
        val todo = builds.filter { b -> b.key.id !in commits || !b.status.isCompleted }
        if (todo.isEmpty()) return
        scope.launch {
            for (b in todo) {
                val r = try { service.buildCommits(b, job) } catch (e: CancellationException) { throw e } catch (e: Exception) { null } ?: return@launch
                withContext(Dispatchers.EDT) {
                    if (my != commitsToken) return@withContext
                    when (r) {
                        is CiResult.Success -> { commits[b.key.id] = r.data; commitErrors.remove(b.key.id) }
                        is CiResult.Partial -> { commits[b.key.id] = r.data; commitErrors.remove(b.key.id) }
                        is CiResult.Failure -> commitErrors[b.key.id] = "${r.reason.title}. ${r.message}" + (r.hint?.let { " Run: $it" } ?: "")
                    }
                    buildsList.repaint()
                }
                // An expired token or an unreachable server fails every build the same way: stop after the first.
                if (r is CiResult.Failure && r.reason != FailureReason.UNKNOWN) return@launch
                if (my != commitsToken) return@launch
            }
        }
    }

    internal fun commitsOf(buildId: String): List<BuildCommit>? = commits[buildId]
    internal fun buildIds(): List<String> = history.map { it.key.id }

    /** User chose a build in the list. */
    private fun pickBuild(b: BuildSummary) {
        pinnedBuildId = b.key.id
        wantedBuild = b.key.id
    }

    private fun syncSelection(b: BuildSummary, scroll: Boolean = true) {
        syncing = true
        buildsList.model.items.indexOfFirst { it.key.id == b.key.id }.takeIf { it >= 0 }?.let {
            if (buildsList.selectedIndex != it) buildsList.selectedIndex = it
            if (scroll) buildsList.ensureIndexIsVisible(it)
        }
        syncing = false
    }

    private fun openLogs(b: BuildSummary) = PipeDeckNavigator.getInstance(project).openLogs(b.key)

    private fun copyBuildId(b: BuildSummary) = CopyPasteManager.getInstance().setContents(StringSelection(b.key.id))

    private fun openInBrowser(b: BuildSummary) { service.webUrl(b.key)?.let { com.intellij.ide.BrowserUtil.browse(it) } }

    private fun buildAction(b: BuildSummary, id: String) {
        pickBuild(b)
        when (id) {
            ACTION_LOGS -> openLogs(b)
            ACTION_COPY -> copyBuildId(b)
            ACTION_WEB -> openInBrowser(b)
            ACTION_RERUN -> confirmAndRun(BuildCommand.Rerun(b.key))
            ACTION_ABORT -> confirmAndRun(BuildCommand.Abort(b.key))
            ACTION_AI -> AiEntryPoints.summariseFinishedBuild(project, b.key, b.status)
        }
    }

    // ---- why is it stuck (decision 84) ---------------------------------------------------------------------

    /** The selected job as of the freshest source: its history can be newer than the pipeline snapshot (decision 98). */
    private fun current(j: JobSnapshot): JobSnapshot = if (j.key == selectedJob) BuildProgress.reconcile(j, history) else j

    private fun updateStuck() {
        val view = service.view(key)
        val job = selectedJob?.let { k -> view?.snapshot?.jobs?.firstOrNull { it.key == k } }
        // A paused pipeline is already stated (with Unpause…) under the header; it still suppresses the "Pending" guess.
        val findings = if (view == null || job == null) emptyList()
        else StuckExplainer.explain(view.snapshot.paused, current(job), resources.resources).filter { it.kind != StuckExplainer.Kind.PIPELINE_PAUSED }
        if (findings == stuckShown) return
        stuckShown = findings
        stuckNotice.removeAll()
        for (f in findings) {
            val icon = when (f.level) {
                StuckExplainer.Level.BLOCKING -> AllIcons.General.BalloonWarning
                StuckExplainer.Level.WARNING -> AllIcons.General.BalloonWarning
                StuckExplainer.Level.INFO -> AllIcons.General.BalloonInformation
            }
            val row = JPanel(BorderLayout(JBUI.scale(6), 0)).apply { isOpaque = false; alignmentX = 0f; border = JBUI.Borders.emptyBottom(4) }
            row.add(JBLabel(icon).apply { verticalAlignment = SwingConstants.TOP }, BorderLayout.WEST)
            val text = dev.pipedeck.ui.common.WrappingText(f.text, smallFont(), UIUtil.getLabelForeground())
            val links = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, JBUI.scale(10), 0)).apply { isOpaque = false }
            stuckLinks(f, job!!).forEach { links.add(it) }
            row.add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(text, BorderLayout.NORTH)
                if (links.componentCount > 0) add(links.apply { border = JBUI.Borders.emptyLeft(-JBUI.scale(10)) }, BorderLayout.SOUTH)
            }, BorderLayout.CENTER)
            stuckNotice.add(row)
        }
        stuckNotice.isVisible = findings.isNotEmpty()
        stuckNotice.revalidate(); stuckNotice.repaint()
    }

    private fun stuckLinks(f: StuckExplainer.Finding, job: JobSnapshot): List<JComponent> = buildList {
        val r = f.resource?.let { n -> resources.resources?.firstOrNull { it.name == n } }
        if (r != null) {
            r.checkBuildKey?.takeIf { r.check?.status?.isProblem == true }?.let { k ->
                add(com.intellij.ui.components.ActionLink("View check log") { PipeDeckNavigator.getInstance(project).openLogs(k) })
            }
            add(com.intellij.ui.components.ActionLink("Show resource") { leftTabs.selectedIndex = 1; resources.select(r.name) })
        }
        if (!service.buildCommandsEnabled) return@buildList
        when {
            f.kind == StuckExplainer.Kind.JOB_PAUSED ->
                add(com.intellij.ui.components.ActionLink("Unpause job…") { confirmAndRun(PipelineCommand.SetJobPaused(job.key, false)) })
            r != null && r.check?.status?.isProblem == true ->
                add(com.intellij.ui.components.ActionLink("Check now…") { confirmAndRun(PipelineCommand.CheckResource(key, r.name)) })
        }
    }

    // ---- commands (decisions 74 and 83) --------------------------------------------------------------------

    /** Names the exact target, pipeline, job, build or resource; nothing runs unless the user confirms. */
    private fun confirmAndRun(command: CiCommand) {
        if (!service.buildCommandsEnabled || command in running) return
        val pipeline = key.displayName
        val paused = service.view(key)?.summary?.paused == true
        val (question, ok) = when (command) {
            is BuildCommand.Trigger -> "Start a new build of ${command.job.name} with the latest inputs?" to "Trigger Build"
            is BuildCommand.Rerun -> "Rerun #${command.build.number} of ${command.job.name} with the same inputs?\nConcourse numbers the new build #${command.build.number}.1 (or the next free rerun number)." to "Rerun Build"
            is BuildCommand.Abort -> "Abort #${command.build.number} of ${command.job.name}? Its running steps are stopped." to "Abort Build"
            is PipelineCommand.SetPipelinePaused -> if (command.paused)
                "Pause ${key.name}? Running builds continue, but no new builds start until it is unpaused." to "Pause Pipeline"
                else "Unpause ${key.name}? Waiting builds may start straight away." to "Unpause Pipeline"
            is PipelineCommand.SetJobPaused -> if (command.paused)
                "Pause ${command.job.name}? Running builds continue, but no new builds of it start until it is unpaused." to "Pause Job"
                else "Unpause ${command.job.name}? A waiting build may start straight away." to "Unpause Job"
            is PipelineCommand.CheckResource -> "Check ${command.resource} for new versions now?\nNew versions can trigger jobs that use it." to "Check Now"
            is PipelineCommand.Pin -> "Pin ${command.resource} to ${command.label}?\nJobs use only this version until it is unpinned; this can trigger builds." to "Pin Version"
            is PipelineCommand.Unpin -> "Unpin ${command.resource}?\nJobs go back to the newest versions; this can trigger builds." to "Unpin"
        }
        val details = buildString {
            append("\n\n").append(service.commandTarget).append(", team ").append(key.team)
            append("\nPipeline: ").append(pipeline)
            when (command) {
                is BuildCommand -> {
                    append("\nJob: ").append(command.job.name)
                    (command as? BuildCommand.Rerun)?.let { append("\nBuild: #").append(it.build.number) }
                    (command as? BuildCommand.Abort)?.let { append("\nBuild: #").append(it.build.number) }
                }
                is PipelineCommand.SetJobPaused -> append("\nJob: ").append(command.job.name)
                is PipelineCommand.CheckResource -> append("\nResource: ").append(command.resource)
                is PipelineCommand.Pin -> append("\nResource: ").append(command.resource).append("\nVersion: ").append(command.versionKey).append(": ").append(command.versionValue)
                is PipelineCommand.Unpin -> append("\nResource: ").append(command.resource)
                is PipelineCommand.SetPipelinePaused -> Unit
            }
            if (paused && (command is BuildCommand.Trigger || command is BuildCommand.Rerun)) append("\n\nThe pipeline is paused: the build stays pending until it is unpaused.")
        }
        val warn = command is BuildCommand.Abort || (command is PipelineCommand.SetPipelinePaused && command.paused) || (command is PipelineCommand.SetJobPaused && command.paused)
        val icon = if (warn) com.intellij.openapi.ui.Messages.getWarningIcon() else com.intellij.openapi.ui.Messages.getQuestionIcon()
        if (com.intellij.openapi.ui.Messages.showOkCancelDialog(project, question + details, command.title, ok, "Cancel", icon) !=
            com.intellij.openapi.ui.Messages.OK) return
        running += command
        buildsList.repaint(); jobsList.repaint()
        val subject = when (command) {
            is BuildCommand -> command.job.name
            is PipelineCommand.SetJobPaused -> command.job.name
            is PipelineCommand.CheckResource -> command.resource
            is PipelineCommand.Pin -> command.resource
            is PipelineCommand.Unpin -> command.resource
            is PipelineCommand.SetPipelinePaused -> key.name
        }
        scope.launch {
            val r = service.runCommand(command)
            withContext(Dispatchers.EDT) {
                running -= command
                val group = com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck")
                when (r) {
                    is CiResult.Success -> group.createNotification("$subject: ${StringUtil.escapeXmlEntities(r.data)}", com.intellij.notification.NotificationType.INFORMATION).notify(project)
                    is CiResult.Partial -> group.createNotification("$subject: ${StringUtil.escapeXmlEntities(r.data)}", com.intellij.notification.NotificationType.INFORMATION).notify(project)
                    is CiResult.Failure -> group.createNotification(
                        "${command.title} failed",
                        StringUtil.escapeXmlEntities("${r.reason.title}: ${r.message}"),
                        com.intellij.notification.NotificationType.WARNING,
                    ).notify(project)
                }
                if (command is BuildCommand && command.job == selectedJob) reloadHistory(keepSelection = true)
                if (command is PipelineCommand) resources.load(force = true)
                buildsList.repaint(); jobsList.repaint()
            }
        }
    }

    private fun buildMenu(b: BuildSummary): DefaultActionGroup = DefaultActionGroup().apply {
        add(action("View Logs", "Open the full log of #${b.key.number} in an editor tab", LOGS_ICON) { openLogs(b) })
        if (aiFor(b)) add(action("Summarise Failure with AI", "Open the log and ask your AI command what went wrong", AiEntryPoints.ICON) {
            AiEntryPoints.summariseFinishedBuild(project, b.key, b.status)
        })
        if (service.buildCommandsEnabled) {
            if (b.status.isActive) add(action("Abort Build…", "Abort #${b.key.number}", AllIcons.Actions.Suspend) { confirmAndRun(BuildCommand.Abort(b.key)) })
            else add(action("Rerun with Same Inputs…", "Start a new build with the inputs of #${b.key.number}", AllIcons.Actions.Restart) { confirmAndRun(BuildCommand.Rerun(b.key)) })
            addSeparator()
        }
        if (b.status.isCompleted) {
            val choices = dev.pipedeck.application.logs.BuildCompare.choices(b, history)
            dev.pipedeck.application.logs.BuildCompare.baseline(b, history)?.let { base ->
                val what = if (base.status == dev.pipedeck.domain.model.BuildStatus.SUCCEEDED && b.status != dev.pipedeck.domain.model.BuildStatus.SUCCEEDED) "Last Success" else "Previous Build"
                add(action("Compare with $what (#${base.key.number})", "Show the logs of #${base.key.number} and #${b.key.number} side by side, with times and durations masked", AllIcons.Actions.Diff) { dev.pipedeck.ui.editor.BuildCompareOpener.compare(project, base, b) })
            }
            if (choices.size > 1) add(action("Compare with…", "Pick another finished build of ${b.key.job.name} to compare with", AllIcons.Actions.Diff) { dev.pipedeck.ui.editor.BuildCompareOpener.choose(project, b, choices) })
            addSeparator()
        }
        add(action("Copy Build ID", null, AllIcons.Actions.Copy) { copyBuildId(b) })
        if (service.webUrl(b.key) != null) add(browserAction("Open Build in Browser") { service.webUrl(b.key) })
        commits[b.key.id]?.takeIf { it.isNotEmpty() }?.let { list ->
            addSeparator()
            for (c in list) {
                val suffix = if (list.size > 1) " (${c.resource})" else ""
                add(action("Copy Commit SHA$suffix", c.sha, AllIcons.Actions.Copy) { CopyPasteManager.getInstance().setContents(StringSelection(c.sha)) })
                c.url?.let { u -> add(browserAction("Open Commit in Browser$suffix", "Open ${c.short} on the Git host") { u }) }
                c.prUrl?.let { u -> add(browserAction("Open Pull Request$suffix", "Open the pull request this build used") { u }) }
            }
        }
    }

    private fun describeBuild(b: BuildSummary): RowContent {
        val now = Instant.now()
        val timing = listOfNotNull(
            b.startedAt?.let { StatusUi.clock(it) },
            b.duration(now)?.let { (if (b.status.isActive) "running " else "") + StatusUi.duration(it) },
        ).joinToString("  ·  ")
        val age = StatusUi.relative(b.changedAt, now)
        val n = b.key.number
        val commit = commits[b.key.id]?.firstOrNull()
        return RowContent(
            title = "#$n",
            accessibleName = "Build $n, ${b.status.label}, $timing, $age" + (commit?.let { ", commit ${it.short}" } ?: ""),
            bold = b.status.isProblem,
            badge = statusBadge(b.status),
            tags = listOfNotNull(commit?.let { Tag(it.short + (it.label?.let { l -> " $l" } ?: "")) }),
            detail = listOfNotNull(timing.takeIf { it.isNotEmpty() }, commit?.let(::commitLine)).joinToString("  ·  "),
            accent = if (b.status.isProblem) RowColors.failure else null,
            tooltip = "<html><b>#$n</b> ${b.status.label}<br>Started ${b.startedAt?.let { StatusUi.absolute(it) } ?: "unknown"}" +
                (b.finishedAt?.let { "<br>Finished ${StatusUi.absolute(it)}" } ?: "") +
                "<br>Build ID ${StringUtil.escapeXmlEntities(b.key.id)}" + commitTooltip(b) + "</html>",
            trailingText = age,
            // Optional actions first, so the ones every row has keep the same place.
            actions = listOfNotNull(
                if (aiFor(b)) RowAction(ACTION_AI, AiEntryPoints.ICON, "Summarise the failure of #$n with AI") else null,
                when {
                    !service.buildCommandsEnabled -> null
                    b.status.isActive -> RowAction(ACTION_ABORT, AllIcons.Actions.Suspend, "Abort #$n…")
                    else -> RowAction(ACTION_RERUN, AllIcons.Actions.Restart, "Rerun #$n with the same inputs…")
                },
                RowAction(ACTION_LOGS, LOGS_ICON, "View logs of #$n (Space)"),
                RowAction(ACTION_COPY, AllIcons.Actions.Copy, "Copy build ID"),
                service.webUrl(b.key)?.let { RowAction(ACTION_WEB, AllIcons.General.Web, "Open #$n in browser") },
            ),
        )
    }

    private fun commitLine(c: BuildCommit): String? =
        listOfNotNull(c.author, c.subject).joinToString(": ").takeIf { it.isNotEmpty() }

    private fun commitTooltip(b: BuildSummary): String {
        val esc = StringUtil::escapeXmlEntities
        commitErrors[b.key.id]?.let { return "<br><br>Commit unavailable: ${esc(it)}" }
        val list = commits[b.key.id] ?: return ""
        if (list.isEmpty()) return "<br><br>No Git input recorded for this build."
        return list.joinToString("") { c ->
            "<br><br><b>${esc(c.resource)}</b> <code>${esc(c.short)}</code>" + (c.label?.let { " ${esc(it)}" } ?: "") +
                (c.author?.let { "<br>${esc(it)}" + (c.date?.let { d -> ", ${StatusUi.absolute(d)}" } ?: "") } ?: "") +
                (c.subject?.let { "<br>${esc(it.take(200))}" } ?: "")
        }
    }

    /** Failed or errored finished builds, when the user turned AI summaries on. */
    private fun aiFor(b: BuildSummary) = b.status.isProblem && !b.status.isActive && AiSummaryOpener.enabled()

    /** For tests and diagnostics. */
    fun selectedBuildId(): String? = pinnedBuildId
    internal fun stuckFindings(): List<StuckExplainer.Finding> = stuckShown
    internal fun resourceNames(): List<String>? = resources.resources?.map { it.name }
    internal fun showResources() { leftTabs.selectedIndex = 1 }

    override fun dispose() {
        ticker.stop()
        scope.cancel()
    }

    companion object {
        const val HISTORY_LIMIT = 20
        const val UNGROUPED = "Ungrouped"
        private const val ACTION_LOGS = "logs"
        private const val ACTION_COPY = "copy"
        private const val ACTION_WEB = "web"
        private const val ACTION_RERUN = "rerun"
        private const val ACTION_ABORT = "abort"
        private const val ACTION_TRIGGER = "trigger"
        private const val ACTION_AI = "ai"
        /**
         * True when the job's latest build is newer than the history or changed status in it. Compares against the same
         * build, not the first row: Fly's job view can lag the history (a pending build is not the job's next build).
         */
        internal fun historyIsBehind(latest: BuildSummary?, history: List<BuildSummary>): Boolean {
            latest ?: return false
            val known = history.firstOrNull { it.key.id == latest.key.id }
            if (known != null) return known.status != latest.status
            val id = latest.key.id.toLongOrNull() ?: return history.isEmpty()
            return history.none { (it.key.id.toLongOrNull() ?: 0) >= id }
        }
        /** Notes-style icon used for every "view logs" action. */
        val LOGS_ICON: javax.swing.Icon get() = AllIcons.FileTypes.Text
    }
}

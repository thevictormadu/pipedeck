package dev.pipedeck.ui.details

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.ui.Splitter
import com.intellij.util.ui.JBFont
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.*
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.domain.model.*
import dev.pipedeck.ui.common.*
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
    private val title = JBLabel().apply { font = JBFont.label().biggerOn(2f).asBold() }
    private val tagStrip = TagStrip()
    private val subtitle = JBLabel().apply { font = smallFont(); foreground = UIUtil.getContextHelpForeground() }
    private val statusBadge = BadgeComponent()
    private val statusText = JBLabel()

    // jobs
    private data class JobRow(val job: JobSnapshot?, val group: String, val header: String? = null) {
        val id: String get() = header?.let { "h:$group" } ?: "$group|${job!!.key.name}"
    }
    private val jobsList = RowList(CollectionListModel<JobRow>(), ::describeJob, { it.job?.key?.name ?: "" }, { r -> r.job?.let { userSelectJob(it) } }, ::jobMenu)
        .apply { compact = true; accessibleContext.accessibleName = "Jobs" }

    // selected job
    private val jobTitle = JBLabel().apply { font = JBFont.label().asBold() }
    private val buildBox = ComboBox<BuildSummary>()
    private val buildTitleRow = JPanel(BorderLayout(JBUI.scale(8), 0))
    private val buildBoxHolder = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; border = JBUI.Borders.emptyTop(6) }
    private val buildBadge = BadgeComponent()
    private val buildMeta = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val newerBanner = InlineBanner("", EditorNotificationPanel.Status.Info).apply { isVisible = false; showCloseButton(false); addAction("Show it") { followLatest() } }
    private val historyMessage = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val stepList = StepList({ viewLogs() }, ::stepMenu)
    private val stepsHeader = JBLabel("STEPS").apply { font = smallFont().deriveFont(java.awt.Font.BOLD); foreground = UIUtil.getContextHelpForeground() }
    private val stepMessage = JBLabel().apply { border = JBUI.Borders.empty(8, 12); foreground = UIUtil.getContextHelpForeground() }
    private val stepCards = JPanel(CardLayout())
    private val logsButton = JButton("View Logs", AllIcons.Debugger.Console).apply { addActionListener { viewLogs() } }
    private val jumpLink = ActionLink("Jump to failed step") { jumpToFailed() }
    private val copyLink = InplaceButton(com.intellij.openapi.ui.popup.IconButton("Copy build ID", AllIcons.Actions.Copy)) { copyBuildId() }
    private val webLink = InplaceButton(com.intellij.openapi.ui.popup.IconButton("Open build in browser", AllIcons.General.Web)) {
        currentBuild()?.let { b -> service.webUrl(b.key)?.let { com.intellij.ide.BrowserUtil.browse(it) } }
    }
    private val capabilityNote = JBLabel().apply { font = smallFont(); foreground = UIUtil.getContextHelpForeground(); icon = AllIcons.General.Information }
    private val buildsList = RowList(CollectionListModel<BuildSummary>(), ::describeBuild, { "#${it.key.number}" }, { pickBuild(it) }, { null }, { openLogs(it) })
        .apply { accessibleContext.accessibleName = "Recent builds"; emptyText.text = "No builds" }
    private val buildsPane = JPanel(BorderLayout()).apply {
        add(JBLabel("RECENT BUILDS").apply {
            font = smallFont().deriveFont(java.awt.Font.BOLD); foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.empty(12, 12, 4, 12)
        }, BorderLayout.NORTH)
        add(JBScrollPane(buildsList).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
    }
    private val buildsSplitter = OnePixelSplitter(false, 0.4f)
    private lateinit var right: JPanel
    /** Wide layout: build history is a visible column instead of the dropdown. */
    private var wide = false
    private val splitter = OnePixelSplitter(false, 0.38f)
    private var lastAutoProportion: Float? = null
    private val workloads = WorkloadSection(project, key) { service.view(key)?.jobNames.orEmpty() }
    private val ticker = Timer(5_000) { if (component.isShowing) { workloads.tick(); stepList.repaint(); jobsList.repaint(); buildsList.repaint(); currentBuild()?.let { updateBuildMeta(it) } } }

    init {
        buildHeader()
        buildBody()
        service.addListener(this) { onServiceUpdate() }
        component.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                val narrow = component.width < JBUI.scale(520)
                if (splitter.orientation != narrow) {
                    splitter.orientation = narrow
                    layoutBuildTitle(narrow)
                    splitter.proportion = 0.38f
                    lastAutoProportion = null
                }
                setWide(component.width >= JBUI.scale(WIDE_WIDTH))
            }
        })
        splitter.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = fitSplitter()
        })
        onServiceUpdate()
        service.refreshPipeline(key)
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
            add(action("Refresh", "Refresh this pipeline now", AllIcons.Actions.Refresh) { service.refreshNow(); reloadHistory(keepSelection = true) })
            add(browserAction("Open Pipeline in Browser") { service.webUrl(key) })
            add(action("Copy Pipeline Name", null, AllIcons.Actions.Copy) { CopyPasteManager.getInstance().setContents(StringSelection(key.displayName)) })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("PipeDeckDetail", group, true).apply {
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
            for (c in listOf<JComponent>(titleRow, tagStrip, gap(4), subtitle, gap(8), statusRow)) { c.alignmentX = 0f; add(c) }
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

        stepCards.add(JBScrollPane(stepList).apply { border = JBUI.Borders.empty() }, "steps")
        stepCards.add(stepMessage, "message")

        buildBox.renderer = BuildRenderer()
        buildBox.isSwingPopup = false
        buildBox.accessibleContext.accessibleName = "Build history"
        buildBox.toolTipText = "Build history: pick a build to pin it"
        buildBox.addActionListener {
            if (syncing) return@addActionListener
            val b = buildBox.selectedItem as? BuildSummary ?: return@addActionListener
            pickBuild(b)
        }
        buildTitleRow.isOpaque = false
        buildTitleRow.add(jobTitle, BorderLayout.CENTER)
        layoutBuildTitle(narrow = false)
        val metaRow = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(buildBadge, BorderLayout.WEST); add(buildMeta, BorderLayout.CENTER)
        }
        val actions = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            alignmentX = java.awt.Component.LEFT_ALIGNMENT
            add(logsButton); add(Box.createHorizontalStrut(JBUI.scale(12))); add(jumpLink); add(Box.createHorizontalStrut(JBUI.scale(10))); add(copyLink); add(Box.createHorizontalStrut(JBUI.scale(6))); add(webLink)
        }
        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(10, 12, 6, 10)
            for (c in listOf<JComponent>(buildTitleRow, gap(6), metaRow, gap(8), newerBanner, historyMessage, actions, gap(4), capabilityNote, gap(12), stepsHeader)) {
                c.alignmentX = 0f; add(c)
            }
        }
        right = JPanel(BorderLayout()).apply {
            add(top, BorderLayout.NORTH)
            add(stepCards, BorderLayout.CENTER)
        }
        splitter.firstComponent = JBScrollPane(jobsList).apply { border = JBUI.Borders.empty() }
        splitter.secondComponent = right
        // RUNTIME sits under the pipeline's jobs and builds; the split position is remembered.
        val vertical = OnePixelSplitter(true, "PipeDeck.detail.runtime", 0.62f).apply {
            firstComponent = splitter
            val tracking = object : JPanel(BorderLayout()), javax.swing.Scrollable {
                override fun getPreferredScrollableViewportSize() = preferredSize
                override fun getScrollableUnitIncrement(r: java.awt.Rectangle, o: Int, d: Int) = JBUI.scale(16)
                override fun getScrollableBlockIncrement(r: java.awt.Rectangle, o: Int, d: Int) = r.height
                override fun getScrollableTracksViewportWidth() = true
                override fun getScrollableTracksViewportHeight() = false
            }.apply { add(workloads.component, BorderLayout.NORTH) }
            val pane = JBScrollPane(tracking).apply { border = JBUI.Borders.empty(); horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER }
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

    /** Wide: job name with the build picker on the right. Narrow: the picker moves under the name. */
    private fun layoutBuildTitle(narrow: Boolean) {
        buildTitleRow.remove(buildBox); buildTitleRow.remove(buildBoxHolder)
        if (narrow) {
            buildBoxHolder.add(buildBox)
            buildTitleRow.add(buildBoxHolder, BorderLayout.SOUTH)
        } else {
            buildTitleRow.add(buildBox, BorderLayout.EAST)
        }
        buildTitleRow.revalidate()
    }

    private fun setWide(w: Boolean) {
        if (w == wide) return
        wide = w
        if (w) {
            splitter.secondComponent = null
            buildsSplitter.firstComponent = buildsPane
            buildsSplitter.secondComponent = right
            splitter.secondComponent = buildsSplitter
            splitter.proportion = 0.3f
        } else {
            buildsSplitter.secondComponent = null
            splitter.secondComponent = right
            splitter.proportion = 0.38f
        }
        buildBox.isVisible = !w && history.isNotEmpty()
        jobsList.repaint()
        currentBuild()?.let { updateJobTitle(it) }
        component.revalidate(); component.repaint()
    }

    private fun updateJobTitle(b: BuildSummary?) {
        val job = selectedJob ?: return
        // With the history column the dropdown is hidden, so the title names the build.
        jobTitle.text = if (wide && b != null) "${job.name}  #${b.key.number}" else job.name
    }

    private fun gap(h: Int): JComponent = Box.createRigidArea(java.awt.Dimension(0, JBUI.scale(h))) as JComponent

    /** In the stacked (narrow) layout, size the jobs pane to its content so steps get the remaining space. */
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
        val fresh = when {
            state.lastSuccess == null -> "not refreshed yet"
            state.restored && state.failure == null -> "last known ${StatusUi.clock(state.lastSuccess)}, refreshing…"
            state.stale -> "STALE: last successful refresh ${StatusUi.clock(state.lastSuccess)}"
            else -> "refreshed ${StatusUi.clock(state.lastSuccess)}"
        }
        subtitle.text = "${key.team}  ·  $fresh"
        subtitle.icon = if (state.stale) AllIcons.General.Warning else null
        subtitle.toolTipText = "Team ${key.team}" + (state.lastSuccess?.let { ". Last successful refresh ${StatusUi.absolute(it)}" } ?: "")
        if (view == null) {
            statusBadge.update(statusBadge(BuildStatus.UNKNOWN), false, false)
            statusText.text = if (state.lastSuccess == null) "Status unknown (not loaded)" else "This pipeline is no longer visible"
            return
        }
        val s = view.summary
        statusBadge.update(statusBadge(s.primary), false, false)
        statusText.text = summaryText(view)
        statusText.toolTipText = s.reason
        rebuildJobs(view)
        jobsList.repaint()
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
                s.primary == BuildStatus.SUCCEEDED -> add(if (jobs.size == 1) "1 job succeeded" else "All ${jobs.size} jobs succeeded")
            }
            if (running > 0) add("$running running")
            if (s.paused) add("paused")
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
        val rows = ArrayList<JobRow>()
        for ((g, jobs) in ordered) {
            val label = if (g == UNGROUPED && ordered.size == 1) "Jobs" else g
            rows += JobRow(null, g, "$label (${jobs.size})")
            jobs.forEach { rows += JobRow(it, g) }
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
        val j = r.job!!
        val latest = j.latest
        val status = latest?.status ?: BuildStatus.UNKNOWN
        val now = Instant.now()
        val prevFailed = latest?.status?.isActive == true && j.lastCompleted?.status?.isProblem == true
        val trailing = when {
            latest == null -> "no builds"
            // With the history column visible the build number is already shown there.
            latest.status.isActive -> (if (wide) "" else "#${latest.key.number} · ") + StatusUi.duration(latest.duration(now))
            else -> (if (wide) "" else "#${latest.key.number} · ") + StatusUi.relative(latest.changedAt, now)
        }
        val text = when {
            latest == null -> "no builds"
            prevFailed -> "#${latest.key.number} ${latest.status.label.lowercase()}, previous build ${j.lastCompleted!!.status.label.lowercase()}"
            else -> "#${latest.key.number} ${latest.status.label.lowercase()}"
        }
        return RowContent(
            title = j.key.name,
            accessibleName = "${j.key.name}, $text, ${latest?.let { StatusUi.relative(it.changedAt, now) } ?: ""}",
            bold = status.isProblem,
            tags = if (prevFailed) listOf(Tag("prev. failed")) else emptyList(),
            badge = statusBadge(status),
            accent = if (status.isProblem) RowColors.failure else null,
            tooltip = "<html><b>${StringUtil.escapeXmlEntities(j.key.name)}</b>: ${StringUtil.escapeXmlEntities(text)}" +
                (latest?.let { "<br>${StatusUi.absolute(it.changedAt)}" } ?: "") + "</html>",
            trailingText = trailing,
        )
    }

    private fun jobMenu(r: JobRow): DefaultActionGroup? {
        val j = r.job ?: return null
        return DefaultActionGroup().apply {
            j.latest?.let { b -> add(action("View Latest Logs", null, AllIcons.Debugger.Console) { PipeDeckNavigator.getInstance(project).openLogs(b.key) }) }
            add(browserAction("Open Job in Browser") { service.webUrl(j.key) })
            add(action("Copy Job Name", null, AllIcons.Actions.Copy) { CopyPasteManager.getInstance().setContents(StringSelection(j.key.name)) })
        }
    }

    private fun stepMenu(s: StepSnapshot): DefaultActionGroup = DefaultActionGroup().apply {
        add(action("View Logs", "Opens the full build log", AllIcons.Debugger.Console) { viewLogs() })
        add(action("Copy Step Name", null, AllIcons.Actions.Copy) { CopyPasteManager.getInstance().setContents(StringSelection(s.displayName)) })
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
        jobTitle.text = ""; jobTitle.icon = null
        buildsList.replace(emptyList()) { it.key.id }; buildsList.emptyText.text = "Select a job"
        buildBox.isVisible = false; setBuildMetaVisible(false); newerBanner.isVisible = false
        historyMessage.text = msg; historyMessage.isVisible = true
        setActionsVisible(false)
        capabilityNote.isVisible = false
        showStepMessage("")
    }

    private fun selectJob(job: JobSnapshot) {
        selectedJob = job.key
        jobTitle.text = job.key.name
        buildBox.isVisible = !wide
        history = emptyList()
        syncing = true; buildsList.replace(emptyList()) { it.key.id }; syncing = false
        buildsList.emptyText.text = "Loading builds…"
        loadedStepsFor = null
        reloadHistory(keepSelection = false)
    }

    private fun setActionsVisible(v: Boolean) {
        logsButton.isVisible = v; copyLink.isVisible = v
        webLink.isVisible = v && service.webUrl(key) != null
        if (!v) jumpLink.isVisible = false
    }

    private fun setBuildMetaVisible(v: Boolean) {
        buildBadge.isVisible = v; buildMeta.isVisible = v
    }

    private fun onJobRefreshed(job: JobSnapshot) {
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
        historyMessage.text = "Loading build history…"; historyMessage.isVisible = true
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
                        buildsList.emptyText.text = "Build history unavailable"
                        historyMessage.isVisible = true
                        if (history.isEmpty()) showStepMessage(if (stepsSupported) "Select a build to see its steps." else "Select a build.")
                    }
                }
            }
        }
    }

    private fun applyHistory(builds: List<BuildSummary>, warning: String?, keepSelection: Boolean) {
        history = builds
        historyMessage.text = warning ?: if (builds.isEmpty()) "This job has no builds yet." else ""
        historyMessage.isVisible = historyMessage.text.isNotEmpty()
        syncing = true
        buildBox.removeAllItems()
        builds.forEach { buildBox.addItem(it) }
        buildsList.replace(builds) { it.key.id }
        syncing = false
        setActionsVisible(builds.isNotEmpty())
        if (builds.isEmpty()) {
            buildBox.isVisible = false; setBuildMetaVisible(false); newerBanner.isVisible = false
            buildsList.emptyText.text = "This job has no builds yet"
            showStepMessage(if (stepsSupported) "No builds, so there are no steps to show." else "No builds yet.")
            return
        }
        buildBox.isVisible = !wide
        val wanted = (if (keepSelection) pinnedBuildId else null) ?: wantedBuild
        val chosen = builds.firstOrNull { it.key.id == wanted }
        if (wanted != null && chosen == null) {
            historyMessage.text = "Requested build is not in the recent history; showing the latest build."
            historyMessage.isVisible = true
        }
        val b = chosen ?: builds.first()
        pinnedBuildId = b.key.id
        showBuild(b)
    }

    private fun followLatest() {
        val latest = history.firstOrNull() ?: return
        pinnedBuildId = latest.key.id; wantedBuild = latest.key.id
        showBuild(latest)
    }

    /** User chose a build in the dropdown or the history column. */
    private fun pickBuild(b: BuildSummary) {
        if (b.key.id == pinnedBuildId && loadedStepsFor == b.key.id) return
        pinnedBuildId = b.key.id
        wantedBuild = b.key.id
        showBuild(b)
    }

    private fun syncPickers(b: BuildSummary) {
        syncing = true
        buildBox.selectedItem = b
        buildsList.model.items.indexOfFirst { it.key.id == b.key.id }.takeIf { it >= 0 }?.let { buildsList.selectedIndex = it; buildsList.ensureIndexIsVisible(it) }
        syncing = false
    }

    private fun openLogs(b: BuildSummary) = PipeDeckNavigator.getInstance(project).openLogs(b.key)

    private fun describeBuild(b: BuildSummary): RowContent {
        val now = Instant.now()
        val timing = listOfNotNull(
            b.startedAt?.let { StatusUi.clock(it) },
            b.duration(now)?.let { (if (b.status.isActive) "running " else "") + StatusUi.duration(it) },
        ).joinToString("  ·  ")
        val age = StatusUi.relative(b.changedAt, now)
        return RowContent(
            title = "#${b.key.number}",
            accessibleName = "Build ${b.key.number}, ${b.status.label}, $timing, $age",
            bold = b.status.isProblem,
            badge = statusBadge(b.status),
            detail = timing,
            accent = if (b.status.isProblem) RowColors.failure else null,
            tooltip = "<html><b>#${b.key.number}</b> ${b.status.label}<br>Started ${b.startedAt?.let { StatusUi.absolute(it) } ?: "unknown"}" +
                (b.finishedAt?.let { "<br>Finished ${StatusUi.absolute(it)}" } ?: "") + "</html>",
            trailingText = age,
            trailingIcon = AllIcons.Debugger.Console,
            trailingAlwaysVisible = false,
            trailingTooltip = "Open the log of #${b.key.number}",
        )
    }

    private fun showBuild(b: BuildSummary) {
        syncPickers(b)
        updateJobTitle(b)
        setBuildMetaVisible(true)
        updateBuildMeta(b)
        val latest = history.firstOrNull()
        val newer = latest != null && latest.key.id != b.key.id && history.indexOf(b) > 0
        newerBanner.isVisible = newer
        if (newer) {
            newerBanner.setMessage("Newer build #${latest!!.key.number} (${latest.status.label.lowercase()}) is available.")
        }
        capabilityNote.isVisible = stepsSupported && !service.provider.capabilities.stepLogAttribution
        capabilityNote.text = "Full build log only, no per-step logs"
        capabilityNote.toolTipText = "This provider doesn't attribute log lines to steps, so View Logs opens the whole build log."
        logsButton.toolTipText = "Open the full log of #${b.key.number} in an editor tab"
        val end = b.finishedAt ?: if (b.status.isActive) Instant.now() else null
        stepList.span = if (b.startedAt != null && end != null) b.startedAt to end else null
        if (stepsSupported) loadSteps(b) else { stepsHeader.isVisible = false; stepCards.isVisible = false }
    }

    /** Fly reports no structured steps, so the STEPS section is hidden rather than shown empty. */
    private val stepsSupported get() = service.provider.capabilities.structuredSteps

    private fun updateBuildMeta(b: BuildSummary) {
        val now = Instant.now()
        buildBadge.update(statusBadge(b.status), false, false)
        buildMeta.text = buildList {
            b.duration(now)?.let { add(if (b.status.isActive) "running ${StatusUi.duration(it)}" else "took ${StatusUi.duration(it)}") }
            b.finishedAt?.let { add(StatusUi.relative(it, now)) }
        }.joinToString("  ·  ").ifEmpty { "time unknown" }
        buildMeta.toolTipText = "<html>Started ${b.startedAt?.let { StatusUi.absolute(it) } ?: "unknown"}" +
            (b.finishedAt?.let { "<br>Finished ${StatusUi.absolute(it)}" } ?: "") + "<br>Build ID ${StringUtil.escapeXmlEntities(b.key.id)}</html>"
        if (stepList.span != null && b.status.isActive && b.startedAt != null) stepList.span = b.startedAt to now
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
                    is StepsResult.Unsupported -> showStepMessage("${r.reason}. Use View Logs for the full build log.")
                    is StepsResult.Unavailable -> showStepMessage("Step details unavailable: ${r.reason}. Use View logs for the full build log.")
                }
            }
        }
    }

    private fun showStepMessage(text: String) {
        loadedStepsFor = null
        stepsHeader.isVisible = stepsSupported
        stepCards.isVisible = text.isNotEmpty() || stepsSupported
        stepMessage.text = "<html>${StringUtil.escapeXmlEntities(text)}</html>"
        (stepCards.layout as CardLayout).show(stepCards, "message")
        jumpLink.isVisible = false
    }

    private fun showSteps(b: BuildSummary, steps: List<StepSnapshot>) {
        val sameBuild = loadedStepsFor == b.key.id
        stepList.setSteps(steps, keepState = sameBuild)
        loadedStepsFor = b.key.id
        stepsHeader.text = "STEPS"
        (stepCards.layout as CardLayout).show(stepCards, "steps")
        val failed = steps.firstNotNullOfOrNull { it.firstFailed() }
        jumpLink.isVisible = failed != null
        jumpLink.toolTipText = failed?.let { "Select ${it.displayName}" }
        if (failed != null && !sameBuild) jumpToFailed()
    }

    private fun jumpToFailed() {
        if (stepList.selectFirstFailed()) stepList.requestFocusInWindow()
    }

    private fun currentBuild(): BuildSummary? = history.firstOrNull { it.key.id == pinnedBuildId }

    private fun viewLogs() {
        currentBuild()?.let { PipeDeckNavigator.getInstance(project).openLogs(it.key) }
    }

    private fun copyBuildId() {
        currentBuild()?.let { CopyPasteManager.getInstance().setContents(StringSelection(it.key.id)) }
    }

    /** For tests and diagnostics. */
    fun selectedBuildId(): String? = pinnedBuildId

    override fun dispose() {
        ticker.stop()
        scope.cancel()
    }

    /** Closed combo: "#142 · 08:45". Popup rows add status, duration and age. */
    private class BuildRenderer : ColoredListCellRenderer<BuildSummary>() {
        override fun customizeCellRenderer(list: JList<out BuildSummary>, value: BuildSummary?, index: Int, selected: Boolean, hasFocus: Boolean) {
            val b = value ?: return
            val now = Instant.now()
            // The collapsed combo sits next to the status badge, so the icon only appears in the popup.
            if (index >= 0) icon = StatusUi.icon(b.status)
            append("#${b.key.number}", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            if (index < 0) {
                b.startedAt?.let { append("  ${StatusUi.clock(it)}", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                return
            }
            append("  ${b.status.label}", if (b.status.isProblem) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
            val rest = listOfNotNull(
                b.startedAt?.let { StatusUi.clock(it) },
                b.duration(now)?.let { StatusUi.duration(it) },
                StatusUi.relative(b.changedAt, now),
            ).joinToString(" · ")
            append("   $rest", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }

    companion object {
        const val HISTORY_LIMIT = 20
        const val UNGROUPED = "Ungrouped"
        const val WIDE_WIDTH = 900
    }
}

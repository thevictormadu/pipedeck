package dev.pipedeck.ui.pipelines

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.CollectionListModel
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import dev.pipedeck.infrastructure.vcs.ProjectBranches
import dev.pipedeck.application.filter.*
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.application.monitor.StepHint
import dev.pipedeck.application.presentation.PipelinePresentation
import dev.pipedeck.application.presentation.AttentionGroup
import dev.pipedeck.application.presentation.RowGrouping
import java.time.Instant
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.ui.common.*
import dev.pipedeck.ui.toolwindow.PipeDeckNavigator
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JPanel

/**
 * The single home list. Sorted by "Recently updated" it doubles as the activity inbox: pipelines with unread
 * activity are bold, and opening one marks it read.
 */
class PipelinesPanel(private val project: Project) : Disposable {
    private val service = PipeDeckService.getInstance(project)
    private val nav = PipeDeckNavigator.getInstance(project)
    private var filter = PipelineFilter()
    private var unread: Set<String> = emptySet()

    /**
     * A visible pipeline, a favourite that is no longer visible, or a group header. [groupKey] is set for collapsible
     * pipeline-group headers and their members; [inGroup] rows show only their instance chips (the header names them).
     */
    private data class Row(
        val view: PipelineView?, val missingId: String?, val header: String? = null,
        val groupKey: String? = null, val inGroup: Boolean = false, val lastInGroup: Boolean = false,
        val count: Int = 0, val failing: Int = 0, val running: Int = 0,
        /** Set for rows of the "Related to your push" group: the build that may relate to the pushed commit. */
        val related: dev.pipedeck.application.correlation.RelatedBuild? = null,
    ) {
        val id: String get() = related?.let { "related:" + it.build.key.stableId } ?: view?.key?.stableId ?: missingId ?: "header:${groupKey ?: header}"
        val isHeader: Boolean get() = header != null
    }

    private var grouping = RowGrouping.PIPELINE
    /** View Options › Layout: Concourse-style cards instead of rows (decision 114). */
    private var cardsLayout = false
    private val projectSettings = dev.pipedeck.application.settings.ProjectSettings.getInstance(project)
    /** Saved instance-variable choices waiting for their facets to load (restored, or dropped if no longer offered). */
    private var pendingVarTokens: Map<String, String> = emptyMap()
    private var savedView: Map<String, String> = projectSettings.state.pipelinesView.toMap()

    /** Remembers sort, grouping and filter chips for the next start; search text is not kept. */
    private fun saveView() {
        val next = PipelineViewStore.write(filter, grouping.name, pendingVarTokens, if (cardsLayout) LAYOUT_CARDS else null)
        if (next == savedView) return
        savedView = next
        projectSettings.state.pipelinesView = next.toMutableMap()
        if (!com.intellij.openapi.application.ApplicationManager.getApplication().isUnitTestMode) {
            com.intellij.ide.SaveAndSyncHandler.getInstance().scheduleProjectSave(project)
        }
    }
    private var relatedRevisions: List<String> = emptyList()
    private val collapsed = dev.pipedeck.application.presentation.GroupFolds(
        dev.pipedeck.application.settings.ProjectSettings.getInstance(project).state.expandedGroups, RELATED_GROUP)

    private fun saveCollapsed() {
        dev.pipedeck.application.settings.ProjectSettings.getInstance(project).state.expandedGroups = collapsed.persisted()
    }

    /** Pipeline groups with a header (several instances, or instance variables), as in [refresh]. */
    private fun groupKeys(): Set<String> = service.state.pipelines.groupBy { PipelinePresentation.pipelineGroupKey(it) }
        .filter { (_, g) -> g.size > 1 || g.any { it.key.instanceVars.isNotEmpty() } }.keys

    /** Collapses every pipeline group; "Related to your push" stays open, it is what you most likely want to see. */
    fun collapseAll() { collapsed.collapseAll(); saveCollapsed(); refresh() }
    fun expandAll() { collapsed.expandAll(groupKeys()); saveCollapsed(); refresh() }
    private var knownProblems: Set<String>? = null
    private var facets: List<VarFacet> = emptyList()
    private val facetChips = mutableListOf<FilterChip<VarChoice>>()
    private val ticker = javax.swing.Timer(5_000) { if (list.isShowing) list.repaint(); if (cards.isShowing) cards.repaint() }

    private val list = RowList(
        CollectionListModel<Row>(), ::describe, { it.view?.key?.displayName ?: it.missingId ?: "" },
        { open(it) }, ::menu, { toggleBell(it) }, onStar = { togglePin(it) },
    )
    private val cards = PipelineCards<Row>(::card, ::cardHeader, { open(it) }, ::menu, { togglePin(it) }, { toggleBell(it) }, { toggleGroup(it) }, { service.toggleFavouriteGroup(it) })
    private val listScroll = JBScrollPane(list)
    private val cardsScroll = JBScrollPane(cards).apply { border = JBUI.Borders.empty() }
    private val center = JPanel(java.awt.CardLayout()).apply { add(listScroll, "list"); add(cardsScroll, "cards") }
    private val count = JBLabel().apply { foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground() }
    private val search = DebouncedSearchField("Search pipelines and jobs") { filter = filter.copy(search = it.trim()); refresh() }
    private val scopeChip = FilterChip("All", PipelineScope.values().toList(), { it.label }, PipelineScope.ALL, {
        // My branch and the author only narrow linked pipelines, so they are cleared with the project scope rather than left hidden.
        val scope = it ?: PipelineScope.ALL
        filter = filter.copy(scope = scope, branch = if (scope == PipelineScope.PROJECT) filter.branch else null,
            author = if (scope == PipelineScope.PROJECT) filter.author else null)
        branchChip.set(filter.branch); authorChip.set(filter.author)
        refresh()
    })
    private val branchChip = FilterChip<String>("My branch", emptyList(), { "Branch: $it" }, null, { filter = filter.copy(branch = it); refresh() })
    private var meLabel = "Me"
    private val authorChip = FilterChip<AuthorChoice>("Last commit by", emptyList(), { if (it is AuthorChoice.Is) it.author else meLabel }, null,
        { filter = filter.copy(author = it); refresh() })
    private val statusChip = FilterChip("Status", PipelineStatusChoice.values().toList(), { it.label }, null, { filter = filter.copy(statuses = it?.let(::setOf) ?: emptySet()); refresh() })
    private val teamChip = FilterChip<String>("Team", emptyList(), { it }, null, { filter = filter.copy(team = it); refresh() })
    private var multiTeam = false
    private val rangeChip = FilterChip("Updated", TimeRange.values().toList(), { it.label }, TimeRange.ANY, { filter = filter.copy(range = it ?: TimeRange.ANY); refresh() })
    // Wraps (and grows taller) when even the always-shown filters don't fit a narrow tool window.
    private val chips = JPanel(WrapLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false }
    private var hiddenChips: List<FilterChip<*>> = emptyList()
    private val moreChip = OverflowChip { hiddenChips }
    private val groupsShown get() = grouping == RowGrouping.PIPELINE && list.model.items.any { it.isHeader && it.groupKey != null }
    private val expandAllAction by lazy {
        action("Expand All Groups", "Show the pipelines of every group", AllIcons.Actions.Expandall,
            enabled = { groupsShown && list.model.items.any { it.isHeader && it.groupKey in collapsed } }) { expandAll() }
    }
    private val collapseAllAction by lazy {
        action("Collapse All Groups", "Show only group headers (Related to your push stays open)", AllIcons.Actions.Collapseall,
            enabled = { groupsShown && groupKeys().any { it !in collapsed } }) { collapseAll() }
    }

    init {
        expandAllAction.registerCustomShortcutSet(ActionManager.getInstance().getAction(IdeActions.ACTION_EXPAND_ALL).shortcutSet, list)
        collapseAllAction.registerCustomShortcutSet(ActionManager.getInstance().getAction(IdeActions.ACTION_COLLAPSE_ALL).shortcutSet, list)
    }

    private val viewToolbar = com.intellij.openapi.actionSystem.ActionManager.getInstance()
        .createActionToolbar("PipeDeckViewOptions", DefaultActionGroup(linkPipelinesAction(), viewOptions()), true).apply {
            component.isOpaque = false
            component.border = JBUI.Borders.empty()
            setMinimumButtonSize(JBUI.size(20, 20))
        }
    private val status = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
        isOpaque = false; add(count); add(viewToolbar.component)
    }
    private val chipRow = JPanel(BorderLayout()).apply {
        isOpaque = false
        add(chips, BorderLayout.CENTER); add(status, BorderLayout.EAST)
        addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) { layoutChips(); chips.revalidate() }
        })
    }
    private var shown: List<Row> = emptyList()
    private val discoveryHolder = JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.emptyTop(6) }
    private var discoverySig: String? = null
    private val commitHolder = JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.emptyTop(6); isVisible = false }
    private var commitSig: String? = null
    val component = JPanel(BorderLayout())

    init {
        if (savedView.isNotEmpty()) restoreView(PipelineViewStore.read(savedView))
        // Spec: focus on the current project by default once the user has linked pipelines to it.
        else if (service.attention.links.isNotEmpty()) { filter = filter.copy(scope = PipelineScope.PROJECT); scopeChip.set(PipelineScope.PROJECT) }
        ProjectBranches.subscribe(project, this) { refresh() }
        layoutChips()
        viewToolbar.targetComponent = component
        val searchRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(search, BorderLayout.CENTER)
        }
        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(6, 8, 6, 8)
            searchRow.alignmentX = 0f; chipRow.alignmentX = 0f; discoveryHolder.alignmentX = 0f; commitHolder.alignmentX = 0f
            add(searchRow); add(javax.swing.Box.createVerticalStrut(JBUI.scale(6))); add(chipRow); add(commitHolder); add(discoveryHolder)
        }
        component.add(top, BorderLayout.NORTH)
        component.add(center, BorderLayout.CENTER)
        service.addListener(this) { refresh() }
        refresh()
        ticker.start()
    }

    /** Shown in "This project" so linking more (or fewer) pipelines is always one click away. */
    private fun linkPipelinesAction() = object : com.intellij.openapi.project.DumbAwareAction(
        "Link Pipelines…", "Choose which pipelines belong to this project", AllIcons.General.Add,
    ) {
        override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
        override fun update(e: com.intellij.openapi.actionSystem.AnActionEvent) { e.presentation.isVisible = filter.scope == PipelineScope.PROJECT }
        override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) = openLinkDialog()
    }

    /** Sort and grouping are set-once view settings, so they live in one popup rather than as chips. */
    private fun viewOptions() = DefaultActionGroup("View Options", true).apply {
        templatePresentation.icon = AllIcons.Actions.GroupBy
        templatePresentation.description = "Sort and group pipelines"
        add(expandAllAction); add(collapseAllAction)
        add(com.intellij.openapi.actionSystem.Separator.create("Sort By"))
        PipelineSort.values().forEach { s ->
            add(toggle(s.label, "Sort by ${s.label.lowercase()}", { filter.sort == s }) { if (it) { filter = filter.copy(sort = s); refresh() } })
        }
        add(com.intellij.openapi.actionSystem.Separator.create("Group By"))
        RowGrouping.values().forEach { g ->
            add(toggle(g.label, "Group by ${g.label.lowercase()}", { grouping == g }) { if (it) { grouping = g; refresh() } })
        }
        add(com.intellij.openapi.actionSystem.Separator.create("Layout"))
        add(toggle("List", "Pipelines as rows", { !cardsLayout }) { if (it) setCards(false) })
        add(toggle("Cards", "Pipelines as Concourse-style cards with their job graph", { cardsLayout }) { if (it) setCards(true) })
    }

    private fun setCards(on: Boolean) {
        if (cardsLayout == on) return
        val focused = list.hasFocus() || cards.hasFocus()
        cardsLayout = on
        refresh()
        if (focused) (if (on) cards else list).requestFocusInWindow()
    }

    /**
     * One row of filters. Scope and status always show; the rest show while they fit, otherwise they move under
     * "More". A filter with a value is never hidden, so an active filter can always be seen and cleared.
     */
    private fun layoutChips() {
        val secondary: List<FilterChip<*>> = facetChips + rangeChip
        val width = chipRow.width - status.preferredSize.width
        val avail = if (width <= 0) Int.MAX_VALUE else width
        fun w(c: java.awt.Component) = c.preferredSize.width
        val primary = listOfNotNull(scopeChip, branchChip.takeIf { it.isVisible }, authorChip.takeIf { it.isVisible }, statusChip, teamChip.takeIf { multiTeam })
        var used = primary.sumOf { w(it) } + secondary.filter { it.isSet() }.sumOf { w(it) }
        val optional = secondary.filterNot { it.isSet() }
        val visible = secondary.filter { it.isSet() }.toMutableSet<FilterChip<*>>()
        if (used + optional.sumOf { w(it) } <= avail) visible += optional
        else for (c in optional) if (used + w(c) + w(moreChip) <= avail) { visible += c; used += w(c) }
        val hidden = secondary.filterNot { it in visible }
        val order = primary + secondary.filter { it in visible } + if (hidden.isEmpty()) emptyList() else listOf(moreChip)
        if (hidden == hiddenChips && chips.components.toList() == order) return
        hiddenChips = hidden
        chips.removeAll()
        order.forEach { chips.add(it) }
        chips.revalidate(); chips.repaint()
    }

    /** Rebuilds the instance-variable chips when the set of variables (or their values) changes. */
    private fun updateFacets(all: List<PipelineView>) {
        val next = InstanceFacets.compute(all)
        if (next == facets) return
        facets = next
        if (pendingVarTokens.isNotEmpty() && next.isNotEmpty()) {
            val restored = next.mapNotNull { f -> pendingVarTokens[f.key]?.let { t -> f.options.firstOrNull { PipelineViewStore.token(it) == t }?.let { f.key to it } } }
            filter = filter.copy(vars = filter.vars + restored)
            pendingVarTokens = emptyMap()
        }
        // Never keep a selection the user can no longer see or clear.
        val keys = next.map { it.key }.toSet()
        if (filter.vars.keys.any { it !in keys }) filter = filter.copy(vars = filter.vars.filterKeys { it in keys })
        facetChips.clear()
        next.forEach { f ->
            val label = if (PipelinePresentation.isPrKey(f.key)) "PR" else f.key.replaceFirstChar { it.uppercase() }
            facetChips += FilterChip(label, f.options, f::label, null, { c ->
                filter = filter.copy(vars = if (c == null) filter.vars - f.key else filter.vars + (f.key to c))
                refresh()
                layoutChips()
            }).apply { set(filter.vars[f.key]) }
        }
        layoutChips()
    }

    private fun restoreView(saved: PipelineViewStore.Saved) {
        filter = saved.filter
        grouping = RowGrouping.values().firstOrNull { it.name == saved.grouping } ?: RowGrouping.PIPELINE
        cardsLayout = saved.layout == LAYOUT_CARDS
        pendingVarTokens = saved.varTokens
        scopeChip.set(filter.scope); branchChip.set(filter.branch); authorChip.set(filter.author); statusChip.set(filter.statuses.firstOrNull())
        teamChip.set(filter.team); rangeChip.set(filter.range)
    }

    private fun reset() {
        pendingVarTokens = emptyMap()
        filter = PipelineFilter(sort = filter.sort)
        search.setTextSilently(""); scopeChip.set(PipelineScope.ALL); branchChip.set(null); authorChip.set(null); statusChip.set(null); teamChip.set(null); rangeChip.set(TimeRange.ANY)
        facetChips.forEach { it.set(null) }
        refresh()
    }

    /** Expands collapsed groups when one of their pipelines newly needs attention, so failures are never hidden. */
    private fun expandOnNewProblems(all: List<PipelineView>) {
        val now = all.filter { PipelinePresentation.attentionGroup(it.summary) == AttentionGroup.NEEDS_ATTENTION }
        val ids = now.map { it.key.stableId }.toSet()
        knownProblems?.let { before -> now.filter { it.key.stableId !in before }.forEach { collapsed.expand(PipelinePresentation.pipelineGroupKey(it)); saveCollapsed() } }
        knownProblems = ids
    }

    private fun toggleGroup(key: String) {
        collapsed.toggle(key)
        saveCollapsed()
        refresh()
    }

    /**
     * Offers the current branch of each VCS root. A selected branch follows checkouts when there is one root;
     * a selection that no longer exists is cleared, never kept hidden.
     */
    private fun updateBranch() {
        val options = ProjectBranches.current(project).mapNotNull { it.branch }.distinct()
        branchChip.options = options
        val chosen = filter.branch
        if (chosen != null && options.isNotEmpty() && chosen !in options) {
            filter = filter.copy(branch = options.singleOrNull())
            branchChip.set(filter.branch)
        }
        // A restored branch stays visible (and clearable) while VCS has not reported branches yet.
        branchChip.isVisible = filter.scope == PipelineScope.PROJECT && (options.isNotEmpty() || filter.branch != null)
    }

    /** Offers whoever made the last commit of a linked pull request, me first; shown once any author is known. */
    private fun updateAuthors(authors: dev.pipedeck.application.correlation.PrAuthors) {
        meLabel = authors.meLabel ?: "Me"
        authorChip.options = AuthorChoice.options(authors)
        authorChip.set(filter.author)
        // A chosen author stays visible (and clearable) when none of their pull requests is left.
        authorChip.isVisible = filter.scope == PipelineScope.PROJECT && (authors.byPipeline.isNotEmpty() || filter.author != null)
    }

    /** The Team filter and team labels only appear when more than one team is loaded. */
    private fun updateTeams(all: List<PipelineView>) {
        val teams = all.map { it.key.team }.distinct().sortedBy { it.lowercase() }
        multiTeam = teams.size > 1
        teamChip.options = teams
        if (filter.team != null && teams.isNotEmpty() && filter.team !in teams) { filter = filter.copy(team = null); teamChip.set(null) }
    }

    fun openLinkDialog() = LinkPipelinesDialog(project).show()

    /**
     * Follow-up of the latest push: waiting (Cancel), detected by Concourse (exact fact) with new builds only
     * "possibly related", or not detected in time (explicitly not a failure). Never says the commit built or failed.
     */
    private fun updateCommit() {
        val t = service.commits.tracks.lastOrNull()
        val sig = t?.let { "${it.id}|${it.phase}|${it.targets.joinToString { x -> "${x.state}${x.supersededAfter != null}${x.note}" }}" }
        if (sig == commitSig) return
        commitSig = sig
        commitHolder.removeAll()
        val banner = t?.let { buildCommitBanner(it) }
        banner?.let { it.showCloseButton(false); commitHolder.add(it, BorderLayout.CENTER) }
        commitHolder.isVisible = banner != null
        commitHolder.revalidate(); commitHolder.repaint()
    }

    private fun buildCommitBanner(t: dev.pipedeck.application.correlation.CommitTrack): com.intellij.ui.InlineBanner {
        val esc = { s: String -> StringUtil.escapeXmlEntities(s) }
        val detected = t.targets.filter { it.state == dev.pipedeck.application.correlation.TargetState.DETECTED }
        val waiting = t.targets.filter { it.state == dev.pipedeck.application.correlation.TargetState.WAITING }
        fun names(ts: List<dev.pipedeck.application.correlation.TrackTarget>) =
            ts.map { it.pipeline.displayName }.distinct().let { n -> if (n.size <= 3) n.joinToString(", ") else n.take(3).joinToString(", ") + " +${n.size - 3}" }
        val head = "Pushed ${t.short} to ${esc(t.upstream)}"
        val minutes = service.commits.timeout.toMinutes()
        val (text, status) = when (t.phase) {
            dev.pipedeck.application.correlation.TrackPhase.WAITING ->
                (if (detected.isEmpty()) "$head · waiting for Concourse to detect it in ${esc(names(waiting))} (up to $minutes min)"
                else "Concourse detected ${t.short} in ${esc(names(detected))} · still waiting for ${esc(names(waiting))}") to
                    com.intellij.ui.EditorNotificationPanel.Status.Info
            dev.pipedeck.application.correlation.TrackPhase.DETECTED -> {
                val already = detected.all { it.detectedAfter == null }
                (if (already) "Concourse already had ${t.short} in ${esc(names(detected))} when you pushed; PipeDeck cannot tell which builds used it"
                else "Concourse detected ${t.short} in ${esc(names(detected))}. New builds of these pipelines are possibly related and listed under “Related to your push” in This project (Fly does not report which commit a build used)") to
                    com.intellij.ui.EditorNotificationPanel.Status.Success
            }
            dev.pipedeck.application.correlation.TrackPhase.TIMED_OUT ->
                "Concourse has not detected ${t.short} in ${esc(names(waiting))} after $minutes min. This does not mean a build failed: the resource may check less often, ignore these paths, or be paused" to
                    com.intellij.ui.EditorNotificationPanel.Status.Warning
            dev.pipedeck.application.correlation.TrackPhase.CANCELLED -> "Stopped following ${t.short}" to com.intellij.ui.EditorNotificationPanel.Status.Info
            dev.pipedeck.application.correlation.TrackPhase.NOT_FOLLOWED -> {
                val other = t.targets.filter { it.state == dev.pipedeck.application.correlation.TargetState.OTHER_BRANCH }
                when {
                    other.isNotEmpty() -> "$head · the linked pipelines' Git resources ${esc(other.mapNotNull { it.note }.distinct().joinToString(", "))}, not ${esc(t.branch)}"
                    else -> "$head · choose the Git resource and Git root of ${esc(t.unbound.joinToString(", "))} in Link pipelines to follow it"
                } to com.intellij.ui.EditorNotificationPanel.Status.Info
            }
        }
        return com.intellij.ui.InlineBanner(text, status).apply {
            if (t.phase == dev.pipedeck.application.correlation.TrackPhase.WAITING) addAction("Cancel") { service.commits.cancel(t.id) }
            if (t.phase == dev.pipedeck.application.correlation.TrackPhase.NOT_FOLLOWED && t.unbound.isNotEmpty()) addAction("Link pipelines…") { openLinkDialog() }
            if (t.phase != dev.pipedeck.application.correlation.TrackPhase.WAITING) addAction("Dismiss") { service.commits.dismiss(t.id) }
            waiting.mapNotNull { it.note }.firstOrNull()?.let { toolTipText = it }
        }
    }

    /**
     * Banner for pipelines found to build this project's repository: progress (with Cancel), verified results
     * (Link / Review / Dismiss), or an offer to search every pipeline when the name check found nothing.
     * Shown in the "This project" view, and in any view while nothing is linked yet.
     */
    private fun updateDiscovery() {
        val d = service.discovery.state
        val found = service.discoverySuggestions()
        val relevant = filter.scope == PipelineScope.PROJECT || service.attention.links.isEmpty()
        val repo = d.repos.joinToString(", ") { it.display }
        val names = found.joinToString(", ") { it.name }
        val kind = when {
            !relevant || d.phase == dev.pipedeck.application.correlation.DiscoveryPhase.IDLE -> null
            d.phase == dev.pipedeck.application.correlation.DiscoveryPhase.SCANNING -> "scan"
            found.isNotEmpty() -> "found"
            d.phase == dev.pipedeck.application.correlation.DiscoveryPhase.CHECKING -> "check"
            filter.scope == PipelineScope.PROJECT && service.attention.links.isEmpty() -> if (d.fullScanDone) "none" else "offer"
            else -> null
        }
        val sig = "$kind|$repo|$names|${d.fullScanDone}|${if (kind == "scan") d.done / 10 else 0}|${d.phase}"
        if (sig == discoverySig) return
        discoverySig = sig
        discoveryHolder.removeAll()
        val esc = { s: String -> StringUtil.escapeXmlEntities(s) }
        val banner = when (kind) {
            "scan" -> com.intellij.ui.InlineBanner("Searching all pipelines for ${esc(repo)}… ${d.done} of ${d.total}" +
                (if (found.isNotEmpty()) " · found ${found.size}" else ""), com.intellij.ui.EditorNotificationPanel.Status.Info).apply {
                addAction("Cancel") { service.discovery.cancel() }
            }
            "check" -> com.intellij.ui.InlineBanner("Looking for pipelines that build ${esc(repo)}…", com.intellij.ui.EditorNotificationPanel.Status.Info).apply {
                addAction("Cancel") { service.discovery.cancel() }
            }
            "found" -> com.intellij.ui.InlineBanner(
                "Found ${found.size} pipeline${if (found.size == 1) "" else "s"} that fetch${if (found.size == 1) "es" else ""} ${esc(repo)}: ${esc(names)}",
                com.intellij.ui.EditorNotificationPanel.Status.Success,
            ).apply {
                addAction("Link") {
                    service.linkDiscovered(found)
                    filter = filter.copy(scope = PipelineScope.PROJECT); scopeChip.set(PipelineScope.PROJECT); refresh()
                }
                addAction("Review…") { LinkPipelinesDialog(project, found).show() }
                // A monorepo can feed pipelines whose names don't resemble the repository or its folders.
                if (!d.fullScanDone && d.phase != dev.pipedeck.application.correlation.DiscoveryPhase.CHECKING) addAction("Search for more…") { service.scanAllForProject() }
                addAction("Dismiss") { service.dismissDiscovered(found) }
            }
            "offer" -> com.intellij.ui.InlineBanner("No pipeline named like ${esc(repo)} fetches it.", com.intellij.ui.EditorNotificationPanel.Status.Info).apply {
                addAction("Search all pipelines…") { service.scanAllForProject() }
            }
            "none" -> com.intellij.ui.InlineBanner("No visible pipeline fetches ${esc(repo)}. Link pipelines manually if they use a mirror or another URL.",
                com.intellij.ui.EditorNotificationPanel.Status.Info)
            else -> null
        }
        banner?.let { it.showCloseButton(false); discoveryHolder.add(it, BorderLayout.CENTER) }
        discoveryHolder.isVisible = banner != null
        discoveryHolder.revalidate(); discoveryHolder.repaint()
    }

    fun markShownRead() = service.markPipelinesRead(shown.map { it.id }.toSet())

    val unreadShown: Int get() = shown.count { it.id in unread }

    private fun refresh() {
        val state = service.state
        val attention = service.attention
        unread = service.unreadPipelineIds()
        val now = java.time.Instant.now()
        list.compact = dev.pipedeck.application.settings.AppSettings.getInstance().state.compactList
        updateFacets(state.pipelines)
        updateBranch()
        updateAuthors(attention.prAuthors)
        updateTeams(state.pipelines)
        updateDiscovery()
        updateCommit()
        expandOnNewProblems(state.pipelines)
        saveView()
        val visible = state.pipelines
            .filter { filter.matches(it, attention, it.key.stableId in unread, now) }
            .sortedWith(filter.sort.comparator())
        val missing = if (filter.scope == PipelineScope.FAVOURITES && !filter.copy(scope = PipelineScope.ALL, sort = PipelineSort.RECENT).isNarrowing) {
            service.missingFavourites().map { Row(null, it) }
        } else emptyList()
        val rows = mutableListOf<Row>()
        relatedRevisions = emptyList()
        if (filter.scope == PipelineScope.PROJECT) {
            val byId = visible.associateBy { it.key.stableId }
            val related = service.relatedBuilds().filter { it.pipeline.stableId in byId }
            if (related.isNotEmpty()) {
                val revisions = related.map { it.track.short }.distinct()
                rows += Row(null, null, "Related to your push", RELATED_GROUP, count = related.size,
                    failing = related.count { it.build.status.isProblem }, running = related.count { it.build.status.isActive })
                if (RELATED_GROUP !in collapsed) related.forEachIndexed { i, rb ->
                    rows += Row(byId[rb.pipeline.stableId], null, groupKey = RELATED_GROUP, inGroup = true, lastInGroup = i == related.lastIndex, related = rb)
                }
                relatedRevisions = revisions
            }
        }
        if (grouping == RowGrouping.NONE) {
            visible.mapTo(rows) { Row(it, null) }
            rows += missing
        } else if (grouping == RowGrouping.PIPELINE) {
            PipelinePresentation.group(visible, grouping) { it }.forEach { g ->
                val key = g.key!!
                val single = g.items.size == 1 && g.items[0].key.instanceVars.isEmpty()
                if (single) { rows += Row(g.items[0], null); return@forEach }
                val failing = g.items.count { PipelinePresentation.attentionGroup(it.summary) == AttentionGroup.NEEDS_ATTENTION }
                val running = g.items.count { it.summary.primary.isActive }
                rows += Row(null, null, g.title, key, count = g.items.size, failing = failing, running = running)
                if (key !in collapsed) g.items.forEachIndexed { i, it ->
                    rows += Row(it, null, groupKey = key, inGroup = true, lastInGroup = i == g.items.lastIndex)
                }
            }
            if (missing.isNotEmpty()) { rows += Row(null, null, "Unavailable (${missing.size})"); rows += missing }
        } else {
            PipelinePresentation.group(visible, grouping) { it }.forEach { g ->
                rows += Row(null, null, "${g.title} (${g.items.size})")
                g.items.mapTo(rows) { Row(it, null) }
            }
            if (missing.isNotEmpty()) { rows += Row(null, null, "Unavailable (${missing.size})"); rows += missing }
        }
        shown = rows.filterNot { it.isHeader || it.related != null }
        val hidden = rows.filter { it.isHeader && it.groupKey in collapsed && it.groupKey != RELATED_GROUP }.sumOf { it.count }
        list.replace(rows) { it.id }
        updateCards(rows)

        val matching = shown.size + hidden
        count.text = (if (matching == state.pipelines.size) "$matching" else "$matching of ${state.pipelines.size}") +
            if (unread.isNotEmpty()) " · ${unread.size} unread" else ""
        count.toolTipText = listOfNotNull(
            "$matching of ${state.pipelines.size} pipelines match",
            if (hidden > 0) "$hidden in collapsed groups" else null,
            if (unread.isNotEmpty()) "${unread.size} unread" else null,
            "Sorted by ${filter.sort.label.lowercase()}, grouped by ${grouping.label.lowercase()}",
        ).joinToString(" · ")
        viewToolbar.updateActionsAsync()
        layoutChips()
        if (state.lastSuccess == null) {
            if (state.failure == null) list.emptyText.loading("pipelines") else list.emptyText.failed("pipelines") { refresh() }
            return
        }
        list.emptyText.text = when {
            filter.scope == PipelineScope.FAVOURITES && attention.favourites.isEmpty() -> "No favourites yet. Click the star on a pipeline group, or right-click a pipeline and choose Add Pipeline to Favourites"
            filter.scope == PipelineScope.SUBSCRIBED && attention.subscribed.isEmpty() -> "No subscriptions yet. Click the bell on a pipeline to be notified about it"
            filter.scope == PipelineScope.PROJECT && attention.links.isEmpty() -> "No pipelines are linked to this project yet"
            filter.branch != null && shown.isEmpty() && service.prBranches.resolving -> "Finding which branches the pull-request pipelines build…"
            filter.branch != null && shown.isEmpty() -> "No linked pipeline is known to build ${filter.branch}"
            filter.author != null && shown.isEmpty() && service.prBranches.resolving -> "Finding who made the last commit of each pull request…"
            state.pipelines.isEmpty() && state.warnings.isNotEmpty() -> "No pipelines loaded. See the message above."
            state.pipelines.isEmpty() -> "No pipelines are visible to the selected team(s) (this is a valid empty result)"
            else -> "No pipelines match the active filters"
        }
        if (filter.scope == PipelineScope.PROJECT && shown.isEmpty() && state.lastSuccess != null) {
            list.emptyText.appendLine("Link Pipelines…", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { openLinkDialog() }
        }
        if (state.pipelines.isNotEmpty() && shown.isEmpty() && filter.isNarrowing) {
            list.emptyText.appendLine("Reset Filters", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { reset() }
        }
    }

    private fun describe(r: Row): RowContent {
        r.header?.let { h ->
            if (r.groupKey == null) return RowContent(h, h, header = h)
            if (r.groupKey == RELATED_GROUP) return RowContent(
                h, "$h, ${r.count} builds", header = h, headerCollapsed = r.groupKey in collapsed,
                headerDetail = buildList { add(relatedRevisions.joinToString(", ")); add("${r.count}"); if (r.running > 0) add("${r.running} running") }.joinToString(" · "),
                headerAlert = if (r.failing > 0) "${r.failing} failing" else null,
            )
            val fav = r.groupKey in service.attention.favourites
            return RowContent(
                h, h, header = h, headerCollapsed = r.groupKey in collapsed,
                headerDetail = buildList { if (multiTeam) add(r.groupKey.split('|')[2]); add("${r.count}"); if (r.running > 0) add("${r.running} running") }.joinToString(" · "),
                headerAlert = if (r.failing > 0) "${r.failing} failing" else null,
                trailingIcon = if (fav) AllIcons.Nodes.Favorite else AllIcons.Nodes.NotFavoriteOnHover,
                trailingAlwaysVisible = fav,
                trailingTooltip = if (fav) "Favourite pipeline (all instances). Click or Space to remove" else "Add pipeline to Favourites (Space)",
            )
        }
        r.related?.let { return describeRelated(r, it) }
        val v = r.view
        if (v == null) {
            val name = r.missingId!!.split('|').drop(3).joinToString(" ")
            return RowContent(
                name, "$name, favourite no longer available",
                badge = Badge("Unavailable", AllIcons.General.Warning, RowColors.warning),
                detail = "No longer visible to you. Kept, not remapped.",
                tooltip = "This favourite is no longer visible to you. It is kept, not remapped.",
                trailingIcon = AllIcons.Nodes.Favorite, trailingTooltip = "Remove from favourites",
            )
        }
        val s = v.summary
        val p = v.snapshot
        val now = Instant.now()
        val jobs = PipelinePresentation.jobStates(p)

        // The badge shows the pipeline status, so the lead names the build that has it: the failure for a failed
        // pipeline, the running build for a running one (an earlier failure follows as "… failed").
        val lead: String? = PipelinePresentation.leadFailure(s, p)?.let { b ->
            b.key.title + when (val h = service.stepHint(b)) {
                is StepHint.Failed -> " · step: ${h.stepName}"
                else -> ""
            }
        }
        val earlier = PipelinePresentation.earlierFailure(s, p)
        val running = PipelinePresentation.runningBuild(p)?.let { b ->
            val more = PipelinePresentation.runningCount(p) - 1
            val verb = if (b.status == BuildStatus.PENDING) "pending" else "running ${StatusUi.duration(b.duration(now))}"
            "${b.key.title} · $verb" + if (more > 0) " · +$more more" else ""
        }
        val extras = buildList {
            if (lead != null && running != null) add(running)
            earlier?.let { add("${it.key.title} failed") }
            if (s.failureWhileRunning && lead == null && earlier == null) add("previous failure")
            if (jobs.isEmpty()) add(if (p.jobsComplete) "no jobs" else "loading jobs…")
            if (s.partial) add("partial data")
            else if (s.primary == BuildStatus.UNKNOWN) s.reason?.let { add(it) }
        }
        val detailLead = lead ?: running
        val detail = extras.joinToString("  ·  ")

        val fav = service.isFavourite(v.key)
        val subscribed = service.isSubscribed(v.key)
        val isUnread = v.key.stableId in unread
        val time = s.lastActivityAt?.let { StatusUi.relative(it, now) }
        // Grouped instances share the header's team; others name it when several teams are loaded.
        val tags = listOfNotNull(Tag("paused", RowColors.paused).takeIf { s.paused }) + (if (multiTeam && !r.inGroup) listOf(Tag(v.key.team)) else emptyList()) + instanceChips(v.key.instanceVars)
        val jobSummary = jobs.groupingBy { it.status?.label ?: "never run" }.eachCount()
            .entries.joinToString(", ") { "${it.value} ${it.key.lowercase()}" }
        fun esc(x: String) = StringUtil.escapeXmlEntities(x)
        val tooltip = buildString {
            append("<html><b>").append(esc(v.key.displayName)).append("</b>")
            service.pullRequest(v.key)?.let { pr -> append("<br>").append(esc(pr.label + (pr.title?.let { " · $it" } ?: ""))) }
            append("<br>Team: ").append(esc(v.key.team))
            s.lastActivityAt?.let { append("<br>Last activity: ").append(StatusUi.absolute(it)) }
            append("<br>Observed: ").append(StatusUi.absolute(s.observedAt))
            s.reason?.let { append("<br>").append(esc(it)) }
            if (jobs.isNotEmpty()) {
                append("<br><br>")
                jobs.forEach { j -> append(esc(j.name)).append(": ").append(j.status?.label ?: "never run").append("<br>") }
            }
            append("</html>")
        }
        return RowContent(
            title = if (r.inGroup && v.key.instanceVars.isNotEmpty()) "" else v.key.name,
            indent = if (r.inGroup) JBUI.scale(28) else 0,
            guide = if (!r.inGroup) null else if (r.lastInGroup) GroupGuide.LAST else GroupGuide.MIDDLE,
            accessibleName = listOfNotNull(
                if (isUnread) "Unread" else null,
                v.key.displayName, if (s.paused) "paused" else null, s.primary.label, detailLead, detail.ifEmpty { null },
                if (jobs.isNotEmpty()) "${jobs.size} jobs: $jobSummary" else null,
                time, if (fav) "favourite" else null, if (subscribed) "subscribed" else null,
            ).joinToString(", "),
            bold = isUnread, unread = isUnread, tags = tags,
            // Inside a group the header carries the star; a single pipeline has it after its name.
            starred = fav && !r.inGroup,
            starToggle = !r.inGroup && r.related == null,
            badge = statusBadge(s.primary),
            detailLead = detailLead, detail = detail,
            jobDots = jobs.map { it.status },
            accent = if (s.primary.isProblem) RowColors.failure else null,
            tint = if (s.paused) RowColors.pausedRow else null,
            tooltip = tooltip,
            trailingText = time,
            trailingIcon = if (subscribed) StatusUi.bellFilled else StatusUi.bell,
            trailingAlwaysVisible = subscribed,
            trailingTooltip = if (subscribed) "Subscribed: you are notified about this pipeline. Click or Space to unsubscribe"
                else "Subscribe to notifications (Space)",
        )
    }

    /** A build that may relate to the pushed commit; never claims more than the evidence shows (decision 53). */
    private fun describeRelated(r: Row, rb: dev.pipedeck.application.correlation.RelatedBuild): RowContent {
        val b = rb.build
        val now = Instant.now()
        val exact = rb.confidence == dev.pipedeck.application.correlation.Confidence.EXACT
        val label = if (exact) "built ${rb.track.short}" else "possibly related"
        val why = if (exact) "Concourse reports this build used commit ${rb.track.short}."
            else "Started after Concourse detected commit ${rb.track.short} on ${rb.track.branch} and before any newer version. " +
                "Fly does not report which commit a build used, so this is a candidate, not a confirmation."
        val time = (b.startedAt ?: b.changedAt).let { StatusUi.relative(it, now) }
        val verb = when {
            b.status == BuildStatus.PENDING -> "pending"
            b.status.isActive -> "running ${StatusUi.duration(b.duration(now))}"
            else -> b.duration(now)?.let { StatusUi.duration(it) }
        }
        return RowContent(
            title = rb.pipeline.name,
            accessibleName = listOfNotNull(rb.pipeline.displayName, b.key.title, b.status.label, label, time).joinToString(", "),
            indent = JBUI.scale(28),
            guide = if (r.lastInGroup) GroupGuide.LAST else GroupGuide.MIDDLE,
            tags = instanceChips(rb.pipeline.instanceVars) + Tag(label, if (exact) RowColors.success else null),
            badge = statusBadge(b.status),
            detailLead = b.key.title,
            detail = listOfNotNull(verb, if (relatedRevisions.size > 1) "after ${rb.track.short}" else null).joinToString("  ·  "),
            accent = if (b.status.isProblem) RowColors.failure else null,
            tooltip = "<html><b>${StringUtil.escapeXmlEntities(b.key.title)}</b> in ${StringUtil.escapeXmlEntities(rb.pipeline.displayName)}<br>" +
                StringUtil.escapeXmlEntities(why) + "</html>",
            trailingText = time,
        )
    }

    private fun open(r: Row) {
        if (r.isHeader) { r.groupKey?.let { toggleGroup(it) }; return }
        r.related?.let { nav.openPipeline(it.pipeline, it.build.key.job.name, it.build.key.id); return }
        r.view?.let { nav.openPipeline(it.key) }
    }

    /**
     * The row's trailing action: the bell on an instance, the star on a pipeline group header; a missing favourite has
     * no pipeline to subscribe to, so its trailing icon removes it.
     */
    private fun toggleBell(r: Row) {
        if (r.isHeader) { r.groupKey?.takeIf { grouping == RowGrouping.PIPELINE && it != RELATED_GROUP }?.let { service.toggleFavouriteGroup(it) }; return }
        if (r.related != null) return
        if (r.view != null) service.toggleSubscribed(r.view.key) else service.removeFavouriteById(r.missingId!!)
    }

    private fun togglePin(r: Row) {
        if (r.isHeader || r.related != null) return
        if (r.view != null) service.toggleFavourite(r.view.key) else service.removeFavouriteById(r.missingId!!)
    }

    private fun linkAction(groupKey: String) =
        if (service.isLinked(groupKey)) action("Unlink from This Project") { service.setLinked(groupKey, false) }
        else action("Link to This Project") { service.setLinked(groupKey, true) }

    private fun menu(r: Row): DefaultActionGroup? = if (r.isHeader) {
        r.groupKey?.takeIf { grouping == RowGrouping.PIPELINE && it != RELATED_GROUP }?.let { g ->
            DefaultActionGroup(
                action(if (g in service.attention.favourites) "Remove Pipeline from Favourites" else "Add Pipeline to Favourites") { service.toggleFavouriteGroup(g) },
                linkAction(g),
            )
        }
    } else DefaultActionGroup().apply {
        val v = r.view
        if (v == null) {
            add(action("Remove from Favourites") { togglePin(r) }); return@apply
        }
        add(action("Open Details") { open(r) })
        add(action(if (v.key.stableId in unread) "Mark as Read" else "Mark as Unread") {
            if (v.key.stableId in unread) service.markPipelinesRead(setOf(v.key.stableId)) else service.markPipelineUnread(v.key.stableId)
        })
        add(action(if (service.isFavourite(v.key)) "Remove Pipeline from Favourites" else "Add Pipeline to Favourites") { togglePin(r) })
        add(action(if (service.isSubscribed(v.key)) "Unsubscribe" else "Subscribe") { service.toggleSubscribed(v.key) })
        add(linkAction(PipelinePresentation.pipelineGroupKey(v)))
        add(browserAction("Open in Browser") { service.webUrl(v.key) })
        add(browserAction("Open Pull Request", "Open the pull request this pipeline builds") { service.pullRequest(v.key)?.url })
        add(action("Copy Pipeline Name") { CopyPasteManager.getInstance().setContents(StringSelection(v.key.displayName)) })
    }

    override fun dispose() {
        ticker.stop()
        search.dispose()
    }

    /** The rows as card sections: each header starts one; collapsed groups keep their title only. */
    private fun updateCards(rows: List<Row>) {
        val useCards = cardsLayout && shown.isNotEmpty()
        (center.layout as java.awt.CardLayout).show(center, if (useCards) "cards" else "list")
        if (!cardsLayout) return
        val sections = ArrayList<PipelineCards.Section<Row>>()
        var head: Row? = null
        var items = ArrayList<Row>()
        fun flush() {
            val h = head
            if (h == null && items.isEmpty()) return
            sections += if (h == null) PipelineCards.Section("top", null, items)
            else if (h.groupKey == null) PipelineCards.Section(h.id, h.header, items)
            else PipelineCards.Section(
                h.groupKey, h.header, items,
                detail = buildList { add("${h.count}"); if (h.running > 0) add("${h.running} running") }.joinToString(" · "),
                alert = if (h.failing > 0) "${h.failing} failing" else null,
                collapsed = h.groupKey in collapsed,
                starred = if (grouping == RowGrouping.PIPELINE && h.groupKey != RELATED_GROUP) h.groupKey in service.attention.favourites else null,
            )
            items = ArrayList()
        }
        for (r in rows) if (r.isHeader) { flush(); head = r } else items += r
        flush()
        cards.set(sections) { it.id }
    }

    private fun cardHeader(r: Row): PipelineCards.CardHeader {
        val v = r.view ?: return PipelineCards.CardHeader(
            r.missingId!!.split('|').drop(3).joinToString(" "), listOf("No longer visible to you"),
        )
        val vars = v.key.instanceVars.map { (k, x) -> "$k:" + ((x as? dev.pipedeck.domain.model.JsonScalar.Str)?.value ?: x.json) }
        val showTitle = !(r.inGroup && vars.isNotEmpty())
        return PipelineCards.CardHeader(
            title = if (showTitle) v.key.name else null,
            lines = (if (multiTeam && !r.inGroup) listOf(v.key.team) else emptyList()) + vars,
        )
    }

    private fun card(r: Row): PipelineCards.Card {
        val v = r.view ?: return PipelineCards.Card(
            cardHeader(r), RowColors.neutral, emptyList(),
            AllIcons.General.Warning, "unavailable", RowColors.warning, starred = true, subscribed = false, unread = false, starToggle = true,
            tooltip = "This favourite is no longer visible to you. It is kept, not remapped.", accessibleName = "Favourite no longer available",
        )
        val row = describe(r)
        val s = v.summary
        val stages = dev.pipedeck.domain.model.JobStages(v.snapshot.jobs)
        val byName = v.snapshot.jobs.associateBy { it.key.name }
        val columns = stages.columns().map { col ->
            col.mapNotNull { byName[it] }.map { j ->
                val st = j.latest?.takeIf { it.status.isActive }?.status ?: j.lastCompleted?.status
                PipelineCards.Cell(
                    when {
                        j.paused -> RowColors.paused
                        st == null -> com.intellij.ui.ColorUtil.mix(com.intellij.util.ui.UIUtil.getListBackground(), RowColors.neutral, 0.45)
                        else -> statusTint(st)
                    },
                    striped = st == BuildStatus.RUNNING,
                )
            }
        }
        val now = Instant.now()
        val time = s.lastActivityAt?.let { StatusUi.relative(it, now) }
        val (icon, text, color) = when {
            s.paused -> Triple(AllIcons.Actions.Pause, "paused", RowColors.paused)
            r.related != null -> Triple(StatusUi.icon(r.related.build.status), "${r.related.build.key.title} · ${r.related.build.status.label.lowercase()}", null)
            else -> Triple(StatusUi.icon(s.primary), listOfNotNull(s.primary.label.lowercase().takeIf { s.primary != BuildStatus.UNKNOWN } ?: "no status", time).joinToString(" · "),
                if (s.primary.isProblem) RowColors.failure else null)
        }
        return PipelineCards.Card(
            header = cardHeader(r),
            bar = if (s.paused) RowColors.paused else statusTint(s.primary),
            columns = columns, footerIcon = icon, footerText = text, footerColor = color,
            starred = service.isFavourite(v.key), starToggle = !r.inGroup && r.related == null, subscribed = service.isSubscribed(v.key), unread = row.unread,
            tooltip = row.tooltip, accessibleName = row.accessibleName,
            emptyText = if (v.snapshot.jobsComplete) "no jobs" else "loading jobs…",
        )
    }

    private companion object {
        const val LAYOUT_CARDS = "CARDS"
        const val RELATED_GROUP = "related-to-push"
    }
}

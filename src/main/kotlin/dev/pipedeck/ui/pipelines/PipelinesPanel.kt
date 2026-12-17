package dev.pipedeck.ui.pipelines

import com.intellij.icons.AllIcons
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
    ) {
        val id: String get() = view?.key?.stableId ?: missingId ?: "header:${groupKey ?: header}"
        val isHeader: Boolean get() = header != null
    }

    private var grouping = RowGrouping.PIPELINE
    private val collapsed = mutableSetOf<String>()
    private var knownProblems: Set<String>? = null
    private var facets: List<VarFacet> = emptyList()
    private val facetChips = mutableListOf<FilterChip<VarChoice>>()
    private val ticker = javax.swing.Timer(5_000) { if (list.isShowing) list.repaint() }

    private val list = RowList(
        CollectionListModel<Row>(), ::describe, { it.view?.key?.displayName ?: it.missingId ?: "" },
        { open(it) }, ::menu, { togglePin(it) },
    )
    private val count = JBLabel().apply { foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground() }
    private val markAll = com.intellij.ui.components.ActionLink("Mark all as read") { markShownRead() }.apply { isVisible = false; border = JBUI.Borders.emptyLeft(10) }
    private val search = DebouncedSearchField("Search pipelines and jobs") { filter = filter.copy(search = it.trim()); refresh() }
    private val scopeChip = FilterChip("All", PipelineScope.values().toList(), { it.label }, PipelineScope.ALL, { filter = filter.copy(scope = it ?: PipelineScope.ALL); refresh() })
    private val statusChip = FilterChip("Status", PipelineStatusChoice.values().toList(), { it.label }, null, { filter = filter.copy(statuses = it?.let(::setOf) ?: emptySet()); refresh() })
    private val rangeChip = FilterChip("Updated", TimeRange.values().toList(), { it.label }, TimeRange.ANY, { filter = filter.copy(range = it ?: TimeRange.ANY); refresh() })
    private val sortChip = FilterChip("Sort", PipelineSort.values().toList(), { it.label }, PipelineSort.RECENT, { filter = filter.copy(sort = it ?: PipelineSort.RECENT); refresh() }, showDefaultText = true)
    private val groupChip = FilterChip("Group", RowGrouping.values().toList(), { "Group: ${it.label}" }, RowGrouping.PIPELINE, { grouping = it ?: RowGrouping.PIPELINE; refresh() }, showDefaultText = true)
    private val chips = JPanel(WrapLayout(FlowLayout.LEFT, 0, JBUI.scale(2))).apply { isOpaque = false }
    private var shown: List<Row> = emptyList()
    val component = JPanel(BorderLayout())

    init {
        layoutChips()
        val countRow = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(count); add(markAll) }
        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(4, 8, 6, 8)
            search.alignmentX = 0f; chips.alignmentX = 0f; countRow.alignmentX = 0f
            add(search); add(chips); add(countRow)
        }
        component.add(top, BorderLayout.NORTH)
        component.add(JBScrollPane(list), BorderLayout.CENTER)
        service.addListener(this) { refresh() }
        refresh()
        ticker.start()
    }

    private fun layoutChips() {
        chips.removeAll()
        add(scopeChip); add(statusChip)
        facetChips.forEach { add(it) }
        add(rangeChip); add(sortChip); add(groupChip)
        chips.revalidate(); chips.repaint()
    }

    private fun add(c: java.awt.Component) { chips.add(c) }

    /** Rebuilds the instance-variable chips when the set of variables (or their values) changes. */
    private fun updateFacets(all: List<PipelineView>) {
        val next = InstanceFacets.compute(all)
        if (next == facets) return
        facets = next
        // Never keep a selection the user can no longer see or clear.
        val keys = next.map { it.key }.toSet()
        if (filter.vars.keys.any { it !in keys }) filter = filter.copy(vars = filter.vars.filterKeys { it in keys })
        facetChips.clear()
        next.forEach { f ->
            val label = if (PipelinePresentation.isPrKey(f.key)) "PR" else f.key.replaceFirstChar { it.uppercase() }
            facetChips += FilterChip(label, f.options, f::label, null, { c ->
                filter = filter.copy(vars = if (c == null) filter.vars - f.key else filter.vars + (f.key to c))
                refresh()
            }).apply { set(filter.vars[f.key]) }
        }
        layoutChips()
    }

    private fun reset() {
        filter = PipelineFilter(sort = filter.sort)
        search.setTextSilently(""); scopeChip.set(PipelineScope.ALL); statusChip.set(null); rangeChip.set(TimeRange.ANY)
        facetChips.forEach { it.set(null) }
        refresh()
    }

    /** Expands collapsed groups when one of their pipelines newly needs attention, so failures are never hidden. */
    private fun expandOnNewProblems(all: List<PipelineView>) {
        val now = all.filter { PipelinePresentation.attentionGroup(it.summary) == AttentionGroup.NEEDS_ATTENTION }
        val ids = now.map { it.key.stableId }.toSet()
        knownProblems?.let { before -> now.filter { it.key.stableId !in before }.forEach { collapsed -= PipelinePresentation.pipelineGroupKey(it) } }
        knownProblems = ids
    }

    private fun toggleGroup(key: String) {
        if (!collapsed.remove(key)) collapsed += key
        refresh()
    }

    private fun markShownRead() = service.markPipelinesRead(shown.map { it.id }.toSet())

    private fun refresh() {
        val state = service.state
        val attention = service.attention
        unread = service.unreadPipelineIds()
        val now = java.time.Instant.now()
        list.compact = dev.pipedeck.application.settings.AppSettings.getInstance().state.compactList
        updateFacets(state.pipelines)
        expandOnNewProblems(state.pipelines)
        val visible = state.pipelines
            .filter { filter.matches(it, attention, it.key.stableId in unread, now) }
            .sortedWith(filter.sort.comparator())
        val missing = if (filter.scope == PipelineScope.FAVOURITES && !filter.copy(scope = PipelineScope.ALL, sort = PipelineSort.RECENT).isNarrowing) {
            service.missingFavourites().map { Row(null, it) }
        } else emptyList()
        val rows = mutableListOf<Row>()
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
        shown = rows.filterNot { it.isHeader }
        val hidden = rows.filter { it.isHeader && it.groupKey in collapsed }.sumOf { it.count }
        list.replace(rows) { it.id }

        val unreadShown = shown.count { it.id in unread }
        markAll.isVisible = unreadShown > 0
        markAll.text = "Mark $unreadShown as read"
        count.text = "Showing ${shown.size} of ${state.pipelines.size}" + (if (hidden > 0) " · $hidden collapsed" else "") + if (unread.isNotEmpty()) " · ${unread.size} unread" else ""
        list.emptyText.text = when {
            state.lastSuccess == null && state.failure == null -> "Loading…"
            state.lastSuccess == null -> "No data: see the message above"
            filter.scope == PipelineScope.FAVOURITES && attention.favourites.isEmpty() -> "No favourites yet. Click the star on a pipeline to pin it"
            state.pipelines.isEmpty() -> "No pipelines are visible to this team (this is a valid empty result)"
            else -> "No pipelines match the active filters"
        }
        if (state.pipelines.isNotEmpty() && shown.isEmpty() && filter.isNarrowing) {
            list.emptyText.appendLine("Reset filters", SimpleTextAttributes.LINK_ATTRIBUTES) { reset() }
        }
    }

    private fun describe(r: Row): RowContent {
        r.header?.let { h ->
            if (r.groupKey == null) return RowContent(h, h, header = h)
            return RowContent(
                h, h, header = h, headerCollapsed = r.groupKey in collapsed,
                headerDetail = buildList { add("${r.count}"); if (r.running > 0) add("${r.running} running") }.joinToString(" · "),
                headerAlert = if (r.failing > 0) "${r.failing} failing" else null,
            )
        }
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

        val lead: String? = when {
            s.primary.isProblem || s.failureWhileRunning -> PipelinePresentation.latestFailure(p)?.let { b ->
                b.key.title + when (val h = service.stepHint(b)) {
                    is StepHint.Failed -> " · step: ${h.stepName}"
                    else -> ""
                }
            }
            else -> null
        }
        val running = PipelinePresentation.runningBuild(p)?.let { b ->
            val more = PipelinePresentation.runningCount(p) - 1
            val verb = if (b.status == BuildStatus.PENDING) "pending" else "running ${StatusUi.duration(b.duration(now))}"
            "${b.key.title} · $verb" + if (more > 0) " · +$more more" else ""
        }
        val extras = buildList {
            if (lead != null && running != null) add(running)
            if (s.failureWhileRunning && lead == null) add("previous failure")
            if (s.paused) add("paused")
            if (jobs.isEmpty()) add("no jobs")
            if (s.partial) add("partial data")
            else if (s.primary == BuildStatus.UNKNOWN) s.reason?.let { add(it) }
        }
        val detailLead = lead ?: running
        val detail = extras.joinToString("  ·  ")

        val fav = service.isFavourite(v.key)
        val isUnread = v.key.stableId in unread
        val time = s.lastActivityAt?.let { StatusUi.relative(it, now) }
        val tags = instanceChips(v.key.instanceVars)
        val jobSummary = jobs.groupingBy { it.status?.label ?: "never run" }.eachCount()
            .entries.joinToString(", ") { "${it.value} ${it.key.lowercase()}" }
        fun esc(x: String) = StringUtil.escapeXmlEntities(x)
        val tooltip = buildString {
            append("<html><b>").append(esc(v.key.displayName)).append("</b><br>Team: ").append(esc(v.key.team))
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
                v.key.displayName, s.primary.label, detailLead, detail.ifEmpty { null },
                if (jobs.isNotEmpty()) "${jobs.size} jobs: $jobSummary" else null,
                time, if (fav) "favourite" else null,
            ).joinToString(", "),
            bold = isUnread, unread = isUnread, tags = tags,
            badge = statusBadge(s.primary),
            detailLead = detailLead, detail = detail,
            jobDots = jobs.map { it.status },
            accent = if (s.primary.isProblem) RowColors.failure else null,
            tooltip = tooltip,
            trailingText = time,
            trailingIcon = if (fav) AllIcons.Nodes.Favorite else AllIcons.Nodes.NotFavoriteOnHover,
            trailingAlwaysVisible = fav,
            trailingTooltip = if (fav) "Unpin (Space)" else "Pin (Space)",
        )
    }

    private fun open(r: Row) {
        if (r.isHeader) { r.groupKey?.let { toggleGroup(it) }; return }
        r.view?.let { nav.openPipeline(it.key) }
    }

    private fun togglePin(r: Row) {
        if (r.isHeader) return
        if (r.view != null) service.toggleFavourite(r.view.key) else service.removeFavouriteById(r.missingId!!)
    }

    private fun menu(r: Row): DefaultActionGroup? = if (r.isHeader) null else DefaultActionGroup().apply {
        val v = r.view
        if (v == null) {
            add(action("Remove from Favourites") { togglePin(r) }); return@apply
        }
        add(action("Open Details") { open(r) })
        add(action(if (v.key.stableId in unread) "Mark as Read" else "Mark as Unread") {
            if (v.key.stableId in unread) service.markPipelinesRead(setOf(v.key.stableId)) else service.markPipelineUnread(v.key.stableId)
        })
        add(action(if (service.isFavourite(v.key)) "Remove from Favourites" else "Add to Favourites") { togglePin(r) })
        add(action(if (service.isSubscribed(v.key)) "Unsubscribe" else "Subscribe") { service.toggleSubscribed(v.key) })
        add(action("Copy Pipeline Name") { CopyPasteManager.getInstance().setContents(StringSelection(v.key.displayName)) })
    }

    override fun dispose() {
        ticker.stop()
        search.dispose()
    }
}

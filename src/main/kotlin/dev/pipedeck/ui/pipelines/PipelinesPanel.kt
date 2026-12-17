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
import dev.pipedeck.application.filter.PipelineFilter
import dev.pipedeck.application.filter.PipelineStatusChoice
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.ui.common.*
import dev.pipedeck.ui.toolwindow.PipeDeckNavigator
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JPanel

/** Directory of pipelines; also serves the Favourites view (a pre-filtered list that keeps vanished pins visible). */
class PipelinesPanel(private val project: Project, private val favouritesView: Boolean) : Disposable {
    private val service = PipeDeckService.getInstance(project)
    private val nav = PipeDeckNavigator.getInstance(project)
    private var filter = PipelineFilter(favouritesOnly = favouritesView)

    /** Either a visible pipeline or a favourite that is no longer visible. */
    private data class Row(val view: PipelineView?, val missingId: String?) {
        val id: String get() = view?.key?.stableId ?: missingId!!
    }

    private val list = RowList(
        CollectionListModel<Row>(), ::describe, { it.view?.key?.displayName ?: it.missingId.orEmpty() },
        { open(it) }, ::menu, { togglePin(it) },
    )
    private val count = JBLabel()
    private val search = DebouncedSearchField("Search pipelines and jobs") { filter = filter.copy(search = it.trim()); refresh() }
    private val chips = ChipsPanel { reset() }
    private val statusBox = ComboBox<PipelineStatusChoice?>(DefaultComboBoxModel<PipelineStatusChoice?>((listOf<PipelineStatusChoice?>(null) + PipelineStatusChoice.values().toList()).toTypedArray()))
    private val subs = JBCheckBox("Subscribed")
    private val favs = JBCheckBox("Favourites")
    private var syncing = false
    val component = JPanel(BorderLayout())

    init {
        statusBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it?.label ?: "Any status" }
        statusBox.accessibleContext.accessibleName = "Status filter"
        statusBox.addActionListener {
            if (!syncing) {
                val c = statusBox.selectedItem as PipelineStatusChoice?
                filter = filter.copy(statuses = if (c == null) emptySet() else setOf(c)); refresh()
            }
        }
        subs.addActionListener { if (!syncing) { filter = filter.copy(subscribedOnly = subs.isSelected); refresh() } }
        favs.addActionListener { if (!syncing) { filter = filter.copy(favouritesOnly = favs.isSelected); refresh() } }

        val controls = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))).apply {
            isOpaque = false
            add(statusBox); add(subs); if (!favouritesView) add(favs)
        }
        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(4, 6)
            search.alignmentX = 0f; controls.alignmentX = 0f; chips.alignmentX = 0f; count.alignmentX = 0f
            add(search); add(controls); add(chips); add(count)
        }
        component.add(top, BorderLayout.NORTH)
        component.add(JBScrollPane(list), BorderLayout.CENTER)
        service.addListener(this) { refresh() }
        refresh()
    }

    private fun base() = PipelineFilter(favouritesOnly = favouritesView)

    private fun reset() {
        filter = base(); search.setTextSilently(""); refresh()
    }

    private fun refresh() {
        val state = service.state
        val attention = service.attention
        val rows = state.pipelines
            .filter { filter.matches(it.key, it.jobNames, it.summary, attention) }
            .sortedBy { it.key.displayName.lowercase() }
            .map { Row(it, null) }
            .toMutableList()
        if (favouritesView && filter.search.isEmpty() && filter.statuses.isEmpty() && !filter.subscribedOnly) {
            service.missingFavourites().forEach { rows += Row(null, it) }
        }
        list.replace(rows) { it.id }

        syncing = true
        statusBox.selectedItem = filter.statuses.firstOrNull()
        subs.isSelected = filter.subscribedOnly
        favs.isSelected = filter.favouritesOnly
        syncing = false

        val chipList = ArrayList<Pair<String, () -> Unit>>()
        if (filter.search.isNotEmpty()) chipList += "Search: ${filter.search}" to { filter = filter.copy(search = ""); search.setTextSilently(""); refresh() }
        filter.statuses.forEach { s -> chipList += "Status: ${s.label}" to { filter = filter.copy(statuses = emptySet()); refresh() } }
        if (filter.subscribedOnly) chipList += "Subscribed" to { filter = filter.copy(subscribedOnly = false); refresh() }
        if (!favouritesView && filter.favouritesOnly) chipList += "Favourites" to { filter = filter.copy(favouritesOnly = false); refresh() }
        chips.setChips(chipList)

        val total = if (favouritesView) attention.favourites.size else state.pipelines.size
        count.text = "Showing ${rows.size} of $total"
        list.emptyText.text = when {
            state.lastSuccess == null && state.failure == null -> "Loading…"
            state.lastSuccess == null -> "No data: see the message above"
            favouritesView && attention.favourites.isEmpty() -> "No favourites yet. Click the star on a pipeline to pin it"
            state.pipelines.isEmpty() -> "No pipelines are visible to this team (this is a valid empty result)"
            else -> "No pipelines match the active filters"
        }
        if (state.pipelines.isNotEmpty() && rows.isEmpty() && chipList.isNotEmpty()) {
            list.emptyText.appendLine("Reset filters", SimpleTextAttributes.LINK_ATTRIBUTES) { reset() }
        }
    }

    private fun describe(r: Row): RowContent {
        val v = r.view
        if (v == null) {
            val name = r.missingId!!.split('|').drop(3).joinToString(" ")
            return RowContent(
                AllIcons.General.Warning, name, titleExtra = "unavailable",
                detail = "This favourite is no longer visible to you. It is kept, not remapped.",
                accessibleName = "$name, favourite no longer available",
                trailingIcon = AllIcons.Nodes.Favorite, trailingTooltip = "Remove from favourites",
            )
        }
        val s = v.summary
        val extras = buildList {
            add(s.primary.label)
            if (s.failureWhileRunning) add("previous failure")
            if (s.paused) add("paused")
            if (s.activeBuilds > 0) add("${s.activeBuilds} active")
            add("${v.snapshot.jobs.size} jobs")
            s.lastActivityAt?.let { add(StatusUi.relative(it)) }
            if (s.partial) add("partial: ${s.reason ?: "incomplete data"}")
            if (s.primary == BuildStatus.UNKNOWN && !s.partial) add(s.reason ?: "")
        }.filter { it.isNotEmpty() }
        val detail = extras.joinToString(" · ")
        val fav = service.isFavourite(v.key)
        return RowContent(
            StatusUi.icon(s.primary), v.key.displayName, detail = detail,
            accessibleName = "${v.key.displayName}, $detail" + if (fav) ", favourite" else "",
            tooltip = "<html>${StringUtil.escapeXmlEntities(v.key.team)} / ${StringUtil.escapeXmlEntities(v.key.displayName)}<br>Observed ${StatusUi.absolute(s.observedAt)}</html>",
            trailingIcon = if (fav) AllIcons.Nodes.Favorite else AllIcons.Nodes.NotFavoriteOnHover,
            trailingTooltip = if (fav) "Unpin (Space)" else "Pin (Space)",
        )
    }

    private fun open(r: Row) {
        r.view?.let { nav.openPipeline(it.key) }
    }

    private fun togglePin(r: Row) {
        if (r.view != null) service.toggleFavourite(r.view.key) else service.removeFavouriteById(r.missingId!!)
    }

    private fun menu(r: Row): DefaultActionGroup? = DefaultActionGroup().apply {
        val v = r.view
        if (v == null) {
            add(action("Remove from Favourites") { togglePin(r) }); return@apply
        }
        add(action("Open Details") { open(r) })
        add(action(if (service.isFavourite(v.key)) "Remove from Favourites" else "Add to Favourites") { togglePin(r) })
        add(action(if (service.isSubscribed(v.key)) "Unsubscribe" else "Subscribe") { service.toggleSubscribed(v.key) })
        add(action("Copy Pipeline Name") { CopyPasteManager.getInstance().setContents(StringSelection(v.key.displayName)) })
    }

    override fun dispose() = search.dispose()
}

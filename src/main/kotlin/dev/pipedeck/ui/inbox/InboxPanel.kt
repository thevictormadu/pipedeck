package dev.pipedeck.ui.inbox

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.CollectionListModel
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBPanel
import com.intellij.openapi.ui.ComboBox
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.pipedeck.application.filter.InboxFilter
import dev.pipedeck.application.filter.TimeRange
import dev.pipedeck.application.inbox.ActivityKind
import dev.pipedeck.application.inbox.InboxItem
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.monitor.StepHint
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.ui.common.*
import dev.pipedeck.ui.toolwindow.PipeDeckNavigator
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.time.Instant
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JPanel

class InboxPanel(private val project: Project) : Disposable {
    private val service = PipeDeckService.getInstance(project)
    private val nav = PipeDeckNavigator.getInstance(project)
    private var filter = InboxFilter()
    private var shown: List<InboxItem> = emptyList()

    private val list = RowList(
        CollectionListModel<InboxItem>(), ::describe, { it.pipeline.displayName + " " + it.jobName },
        { open(it) }, ::menu,
    )
    private val count = JBLabel()
    private val search = DebouncedSearchField("Search pipeline or job") { filter = filter.copy(search = it.trim()); refresh() }
    private val chips = ChipsPanel { reset() }
    private val unread = JBCheckBox("Unread")
    private val favs = JBCheckBox("Favourites")
    private val subs = JBCheckBox("Subscribed")
    private val statusBox = ComboBox(DefaultComboBoxModel(STATUS_OPTIONS.toTypedArray()))
    private val rangeBox = ComboBox(DefaultComboBoxModel(TimeRange.values()))
    private var syncing = false

    val component = JPanel(BorderLayout())

    init {
        list.emptyText.text = "No activity yet"
        statusBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it.label }
        rangeBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it.label }
        statusBox.accessibleContext.accessibleName = "Status filter"
        rangeBox.accessibleContext.accessibleName = "Time range filter"

        unread.addActionListener { if (!syncing) { filter = filter.copy(unreadOnly = unread.isSelected); refresh() } }
        favs.addActionListener { if (!syncing) { filter = filter.copy(favouritesOnly = favs.isSelected); refresh() } }
        subs.addActionListener { if (!syncing) { filter = filter.copy(subscribedOnly = subs.isSelected); refresh() } }
        statusBox.addActionListener {
            if (!syncing) {
                val s = (statusBox.selectedItem as StatusOption).status
                filter = filter.copy(statuses = if (s == null) emptySet() else setOf(s)); refresh()
            }
        }
        rangeBox.addActionListener { if (!syncing) { filter = filter.copy(range = rangeBox.selectedItem as TimeRange); refresh() } }

        val controls = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))).apply {
            isOpaque = false
            add(statusBox); add(rangeBox); add(unread); add(favs); add(subs)
            add(ActionLink("Mark shown as read") { service.markRead(shown.map { it.eventKey }, true) }.also {
                it.toolTipText = "Marks only the items currently shown (after filters) as read"
            })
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

    private fun reset() {
        filter = InboxFilter()
        search.setTextSilently("")
        refresh()
    }

    private fun refresh() {
        val state = service.state
        val now = Instant.now()
        val all = state.inbox.ordered
        shown = filter.apply(all, service.attention, now)
        list.replace(shown) { it.eventKey }

        syncing = true
        unread.isSelected = filter.unreadOnly; favs.isSelected = filter.favouritesOnly; subs.isSelected = filter.subscribedOnly
        statusBox.selectedItem = STATUS_OPTIONS.first { it.status == filter.statuses.firstOrNull() }
        rangeBox.selectedItem = filter.range
        syncing = false

        val chipList = ArrayList<Pair<String, () -> Unit>>()
        if (filter.search.isNotEmpty()) chipList += "Search: ${filter.search}" to { filter = filter.copy(search = ""); search.setTextSilently(""); refresh() }
        filter.statuses.forEach { s -> chipList += "Status: ${s.label}" to { filter = filter.copy(statuses = emptySet()); refresh() } }
        if (filter.unreadOnly) chipList += "Unread" to { filter = filter.copy(unreadOnly = false); refresh() }
        if (filter.favouritesOnly) chipList += "Favourites" to { filter = filter.copy(favouritesOnly = false); refresh() }
        if (filter.subscribedOnly) chipList += "Subscribed" to { filter = filter.copy(subscribedOnly = false); refresh() }
        if (filter.range != TimeRange.ANY) chipList += filter.range.label to { filter = filter.copy(range = TimeRange.ANY); refresh() }
        chips.setChips(chipList)

        val unreadCount = all.count { it.unread }
        count.text = "Showing ${shown.size} of ${all.size} · $unreadCount unread"
        list.emptyText.text = when {
            state.lastSuccess == null && state.failure == null -> "Loading…"
            state.lastSuccess == null -> "No data: see the message above"
            all.isEmpty() -> "No activity yet. New build changes will appear here"
            else -> "No activity matches the active filters"
        }
        if (all.isNotEmpty() && shown.isEmpty()) list.emptyText.appendLine("Reset filters", com.intellij.ui.SimpleTextAttributes.LINK_ATTRIBUTES) { reset() }
    }

    private fun describe(i: InboxItem): RowContent {
        val b = i.build
        val hint = service.stepHint(b)
        val reason = when (hint) {
            is StepHint.Failed -> " · failed step: ${hint.stepName}"
            is StepHint.Unavailable -> " · step details unavailable"
            StepHint.Loading -> " · checking step…"
            null -> ""
        }
        val paused = if (i.pipelinePaused) " · pipeline paused" else ""
        val prev = i.previousStatus?.let { " (was ${it.label.lowercase()})" } ?: ""
        val time = StatusUi.relative(i.changedAt) + if (i.changedAtIsObserved) " (observed)" else ""
        val kindLabel = if (i.kind == ActivityKind.RECOVERED) "Recovered" else i.status.label
        val detail = "${b.key.title} · $kindLabel$prev · $time$reason$paused"
        val title = (if (i.unread) "● " else "") + i.pipeline.displayName
        return RowContent(
            StatusUi.icon(i.status), title,
            if (i.unread) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES,
            detail = detail,
            accessibleName = (if (i.unread) "Unread. " else "") + "${i.pipeline.displayName}, $detail",
            tooltip = "<html>${StringUtil.escapeXmlEntities(i.pipeline.displayName)}<br>${StringUtil.escapeXmlEntities(b.key.title)}: $kindLabel<br>${StatusUi.absolute(i.changedAt)}" +
                (if (i.changedAtIsObserved) "<br>Time observed locally; the server did not provide one." else "") + "</html>",
        )
    }

    private fun open(i: InboxItem) {
        service.markRead(listOf(i.eventKey), true)
        nav.openPipeline(i.pipeline, i.jobName, i.build.key.id)
    }

    private fun menu(i: InboxItem) = DefaultActionGroup().apply {
        add(action("View Details") { open(i) })
        add(action("View Build Logs") { service.markRead(listOf(i.eventKey), true); nav.openLogs(i.build.key) })
        addSeparator()
        add(action(if (i.unread) "Mark as Read" else "Mark as Unread") { service.markRead(listOf(i.eventKey), i.unread) })
        add(action(if (service.isFavourite(i.pipeline)) "Remove from Favourites" else "Add to Favourites") { service.toggleFavourite(i.pipeline) })
        add(action(if (service.isSubscribed(i.pipeline)) "Unsubscribe" else "Subscribe") { service.toggleSubscribed(i.pipeline) })
        add(action("Copy Build ID") { CopyPasteManager.getInstance().setContents(StringSelection(i.build.key.id)) })
    }

    override fun dispose() = search.dispose()

    private data class StatusOption(val status: BuildStatus?) {
        val label get() = status?.label ?: "Any status"
    }

    companion object {
        private val STATUS_OPTIONS = listOf(null, BuildStatus.RUNNING, BuildStatus.PENDING, BuildStatus.SUCCEEDED, BuildStatus.FAILED, BuildStatus.ERRORED, BuildStatus.ABORTED, BuildStatus.UNKNOWN)
            .map { StatusOption(it) }
    }
}

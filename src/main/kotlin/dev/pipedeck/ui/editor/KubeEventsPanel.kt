package dev.pipedeck.ui.editor

import dev.pipedeck.ui.common.*
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.workload.EventsResult
import dev.pipedeck.application.workload.KubeEventInfo
import dev.pipedeck.application.workload.WorkloadEvents
import dev.pipedeck.ui.common.RowColors
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.common.WrappingText
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.common.smallFont
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.time.Instant
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.SortOrder
import javax.swing.RowSorter
import javax.swing.Timer
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter

/**
 * Kubernetes events for a Deployment (with its ReplicaSets and pods) or one pod (PD-065). Read with `get events`
 * and matched by object UID. Refreshed every [REFRESH_MS] while the tab is visible; never a watch.
 */
class KubeEventsPanel(private val project: Project, private val file: KubeEventsFile, private val autoLoad: Boolean = true) : Disposable {
    private val service = PipeDeckService.getInstance(project)
    private val model = EventsModel()
    /** Fills the width when there is room; below the columns' minimum it scrolls sideways instead of squashing Message. */
    private val table = object : JBTable(model) {
        override fun getScrollableTracksViewportWidth() = (parent?.width ?: 0) >= columnModel.columns.toList().sumOf { it.minWidth }
    }
    private val sorter = TableRowSorter(model)
    private val warningsOnly = JBCheckBox("Warnings only")
    private val reason = ComboBox<String>()
    private val metaLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); font = smallFont() }
    private val bannerHolder = JPanel(BorderLayout()).apply { isOpaque = false }
    private val emptyLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.empty(16) }
    private val timer = Timer(REFRESH_MS) { if (component.isShowing) refresh() }
    private var loading: Job? = null
    private var result: EventsResult? = null
    /** Last successful load; kept (marked stale) when a later refresh fails. */
    private var lastGood: EventsResult? = null
    private var disposed = false

    val component = JPanel(BorderLayout())
    val preferredFocus: JComponent get() = table

    init {
        table.rowSorter = sorter
        sorter.sortKeys = listOf(RowSorter.SortKey(0, SortOrder.DESCENDING))
        sorter.setComparator(0, Comparator<Instant?> { a, b -> compareValues(a, b) })
        table.setShowGrid(false)
        table.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        intArrayOf(110, 80, 170, 230, 55).forEachIndexed { i, w ->
            table.columnModel.getColumn(i).apply { preferredWidth = JBUI.scale(w); width = JBUI.scale(w); minWidth = JBUI.scale(w * 2 / 3) }
        }
        table.columnModel.getColumn(table.columnCount - 1).minWidth = JBUI.scale(240)
        Renderer().let { r -> table.setDefaultRenderer(Any::class.java, r); table.setDefaultRenderer(Integer::class.java, r) }
        if (autoLoad) table.emptyText.loading("events") else table.emptyText.empty("Events are read on request.", "Read Events" to { refresh() })

        warningsOnly.addActionListener { applyFilter() }
        reason.addActionListener { applyFilter() }

        val group = DefaultActionGroup().apply {
            add(dev.pipedeck.ui.common.refreshAction("Refresh", "Read events again now", { loading?.isActive == true }, enabled = { loading?.isActive != true }) { refresh() })
            add(action("Copy Selected", "Copy the selected events as text", AllIcons.Actions.Copy, enabled = { table.selectedRowCount > 0 }) { copySelected() })
            add(action("Copy kubectl Command", "The equivalent read-only command, to run yourself", AllIcons.Actions.Copy) {
                CopyPasteManager.getInstance().setContents(StringSelection(
                    "kubectl --context ${file.scope.binding.context} -n ${file.scope.binding.namespace} get events -o json"))
            })
            addSeparator()
            add(dev.pipedeck.ui.ai.AiEntryPoints.toolbarAction("Ask your AI command what these events mean (masked)",
                hasText = { (result?.events ?: lastGood?.events).orEmpty().isNotEmpty() }) {
                val events = (result?.events?.takeIf { result?.failure == null } ?: lastGood?.events).orEmpty()
                dev.pipedeck.ui.ai.AiEntryPoints.summariseEvents(project, file) { events }
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("PipeDeckEvents", group, true)
        toolbar.targetComponent = table
        toolbar.component.isOpaque = false

        val title = JPanel(com.intellij.ui.components.panels.HorizontalLayout(0)).apply {
            isOpaque = false
            add(JBLabel("Events", AllIcons.General.Information, JBLabel.LEFT).apply { font = font.deriveFont(Font.BOLD) })
            add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(JBLabel(file.scope.title).apply { font = font.deriveFont(Font.BOLD) })
            toolTipText = file.scopeText
        }
        val filters = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS); isOpaque = false; border = JBUI.Borders.emptyTop(6)
            add(warningsOnly); add(Box.createHorizontalStrut(JBUI.scale(12)))
            add(JBLabel("Reason:")); add(Box.createHorizontalStrut(JBUI.scale(4)))
            add(reason.apply { maximumSize = preferredSize.also { it.width = JBUI.scale(220) } })
            add(Box.createHorizontalGlue())
        }
        val note = JBLabel("The cluster keeps events only for a limited time (typically about 1 hour); this is not a full history.").apply {
            foreground = UIUtil.getContextHelpForeground(); font = smallFont()
        }
        val info = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false
            for (c in listOf<JComponent>(title, metaLabel, note, bannerHolder, filters)) { c.alignmentX = 0f; add(c) }
        }
        val header = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(RowColors.separator), JBUI.Borders.empty(8, 12, 8, 6))
            add(info, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }
        component.add(header, BorderLayout.NORTH)
        component.add(ScrollPaneFactory.createScrollPane(table, true), BorderLayout.CENTER)

        updateHeader()
        if (autoLoad) { refresh(); timer.start() }
    }

    fun refresh() {
        if (disposed || loading?.isActive == true) return
        loading = service.scope.launch {
            val r = WorkloadEvents.load(service.kubectl, file.scope, Instant.now())
            ApplicationManager.getApplication().invokeLater({ if (!disposed) show(r) }, ModalityState.any())
        }
        updateHeader()
    }

    internal fun show(r: EventsResult) {
        result = r
        if (r.failure == null) {
            lastGood = r
            model.set(r.events)
            val reasons = listOf(ALL) + r.events.map { it.reason }.distinct().sorted()
            val selected = reason.selectedItem as? String
            reason.removeAllItems(); reasons.forEach { reason.addItem(it) }
            reason.selectedItem = if (selected in reasons) selected else ALL
        }
        applyFilter()
        updateHeader()
    }

    private fun applyFilter() {
        val warn = warningsOnly.isSelected
        val r = (reason.selectedItem as? String)?.takeIf { it != ALL }
        sorter.rowFilter = object : javax.swing.RowFilter<EventsModel, Int>() {
            override fun include(entry: Entry<out EventsModel, out Int>): Boolean {
                val e = model.rows[entry.identifier]
                return (!warn || e.warning) && (r == null || e.reason == r)
            }
        }
        val good = lastGood
        when {
            good == null && result?.failure != null -> { table.emptyText.failed("events") { refresh() }; return }
            good == null && loading?.isActive != true && !autoLoad -> { table.emptyText.empty("Events are read on request.", "Read Events" to { refresh() }); return }
            good == null -> { table.emptyText.loading("events"); return }
        }
        table.emptyText.text = when {
            result?.failure != null && good.events.isEmpty() -> "No events when last read ${StatusUi.relative(good.observedAt)}; the latest refresh failed."
            good.events.isEmpty() -> "No events for ${file.scope.title} in the cluster's retention window."
            else -> "No events match the filters."
        }
    }

    private fun updateHeader() {
        val r = result
        val good = lastGood
        metaLabel.text = listOfNotNull(
            "${file.scope.binding.context} / ${file.scope.binding.namespace}",
            good?.let { "${it.events.size} events" + (if (it.events.any { e -> e.warning }) ", ${it.events.count { e -> e.warning }} warnings" else "") },
            good?.let { "${it.objects} objects" },
            good?.let { "observed ${StatusUi.relative(it.observedAt)}" },
            if (loading?.isActive == true) "refreshing…" else "refreshes every ${REFRESH_MS / 1000}s while open",
        ).joinToString("  ·  ")
        metaLabel.toolTipText = file.scopeText
        bannerHolder.removeAll()
        val lines = mutableListOf<Pair<Boolean, String>>()
        r?.failure?.let { f ->
            lines += true to (if (good != null) "Showing events from ${StatusUi.relative(good.observedAt)} (stale): " else "") +
                "${f.kind.title}. ${f.message}"
        }
        (r?.partial ?: good?.partial).orEmpty().takeIf { it.isNotEmpty() }?.let {
            lines += true to "Partial: events for ${it.joinToString()} could not be included because those objects could not be read."
        }
        lines.forEach { (warn, text) ->
            bannerHolder.add(WrappingText.row(if (warn) AllIcons.General.Warning else AllIcons.General.Information, text, UIUtil.getLabelFont(),
                UIUtil.getErrorForeground()).apply { border = JBUI.Borders.emptyTop(4) }, if (bannerHolder.componentCount == 0) BorderLayout.NORTH else BorderLayout.SOUTH)
        }
        component.revalidate(); component.repaint()
    }

    private fun copySelected() {
        val text = table.selectedRows.map { model.rows[table.convertRowIndexToModel(it)] }.joinToString("\n") { e ->
            listOf(e.lastSeen?.let { StatusUi.absolute(it) } ?: "", e.type, e.reason, "${e.objectKind}/${e.objectName}", "x${e.count}", e.message).joinToString("\t")
        }
        CopyPasteManager.getInstance().setContents(StringSelection(text))
    }

    override fun dispose() {
        disposed = true
        timer.stop()
        loading?.cancel()
    }

    class EventsModel : AbstractTableModel() {
        var rows: List<KubeEventInfo> = emptyList(); private set

        fun set(list: List<KubeEventInfo>) { rows = list; fireTableDataChanged() }

        override fun getRowCount() = rows.size
        override fun getColumnCount() = COLUMNS.size
        override fun getColumnName(column: Int) = COLUMNS[column]
        override fun getColumnClass(columnIndex: Int): Class<*> = when (columnIndex) {
            0 -> Instant::class.java
            4 -> Integer::class.java
            else -> String::class.java
        }

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any? = rows[rowIndex].let { e ->
            when (columnIndex) {
                0 -> e.lastSeen
                1 -> e.type
                2 -> e.reason
                3 -> "${e.objectKind}/${e.objectName}"
                4 -> e.count
                else -> e.message
            }
        }
    }

    private inner class Renderer : ColoredTableCellRenderer() {
        override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
            val e = model.rows[table.convertRowIndexToModel(row)]
            val attrs = if (e.warning && column in setOf(1, 2)) SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, RowColors.warning)
                else SimpleTextAttributes.REGULAR_ATTRIBUTES
            when (column) {
                0 -> {
                    append(e.lastSeen?.let { StatusUi.relative(it) } ?: "—", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    toolTipText = listOfNotNull(e.firstSeen?.let { "first ${StatusUi.absolute(it)}" }, e.lastSeen?.let { "last ${StatusUi.absolute(it)}" }).joinToString(" · ")
                }
                1 -> { icon = if (e.warning) AllIcons.General.Warning else AllIcons.General.Information; append(e.type, attrs) }
                4 -> append(if (e.count > 1) "×${e.count}" else "", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                5 -> { append(e.message, attrs); toolTipText = e.message + (e.source?.let { "\n— $it" } ?: "") }
                else -> append(value?.toString() ?: "", attrs)
            }
        }
    }

    companion object {
        const val REFRESH_MS = 15_000
        private const val ALL = "All reasons"
        private val COLUMNS = arrayOf("Last seen", "Type", "Reason", "Object", "Count", "Message")
    }
}

package dev.pipedeck.ui.editor

import dev.pipedeck.ui.common.*
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.workload.GoneTest
import dev.pipedeck.application.workload.PodInfo
import dev.pipedeck.application.workload.PodTable
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.infrastructure.kube.KubeFailure
import dev.pipedeck.infrastructure.kube.KubeResource
import dev.pipedeck.ui.common.RowColors
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.common.WrappingText
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.common.smallFont
import dev.pipedeck.ui.details.PodActions
import dev.pipedeck.ui.terminal.KubeTerminal
import java.awt.BorderLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Instant
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.Timer
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter

/**
 * Pods of one Deployment, or a Helm release's test pods, in an editor tab (decision 99). Data comes from the workload
 * monitor's snapshots (no extra kubectl); while the tab is showing it asks the monitor for fresh observations at the
 * usual poll interval, like the RUNTIME section does.
 */
class KubePodsPanel(private val project: Project, private val file: KubePodsFile, private val autoRequest: Boolean = true) : Disposable {
    /** What the monitor knows about this tab's pods. [pods] null: not read yet, or pods could not be read. */
    data class Source(
        val pods: List<PodInfo>?,
        val gone: List<GoneTest> = emptyList(),
        val observedAt: Instant? = null,
        val failure: KubeFailure? = null,
        val podsFailure: KubeFailure? = null,
        val loading: Boolean = false,
        val selector: String? = null,
        /** Leader-election Leases held by these pods (decision 102). */
        val leases: List<dev.pipedeck.application.workload.LeaseInfo> = emptyList(),
    )

    private val service = PipeDeckService.getInstance(project)
    private val actions = PodActions(project, file.pipeline)
    private val model = PodsModel(file.tests)
    private val table = object : JBTable(model) {
        override fun getScrollableTracksViewportWidth() = (parent?.width ?: 0) >= columnModel.columns.toList().sumOf { it.minWidth }
    }
    private val sorter = TableRowSorter(model)
    private val unhealthyOnly = JBCheckBox(if (file.tests) "Failed or running only" else "Unhealthy only")
    private val metaLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); font = smallFont() }
    private val bannerHolder = JPanel(BorderLayout()).apply { isOpaque = false }
    private val timer = Timer(TICK_MS) { if (component.isShowing) tick() }
    private var source: Source? = null
    private var disposed = false

    val component = JPanel(BorderLayout())
    val preferredFocus: JComponent get() = table

    init {
        table.rowSorter = sorter
        sorter.sortsOnUpdates = true
        model.comparators().forEach { (i, c) -> sorter.setComparator(i, c) }
        table.setShowGrid(false)
        table.autoResizeMode = JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS
        model.widths.forEachIndexed { i, w ->
            table.columnModel.getColumn(i).apply { preferredWidth = JBUI.scale(w); width = JBUI.scale(w); minWidth = JBUI.scale(w * 2 / 3) }
        }
        val r = Renderer()
        table.setDefaultRenderer(Any::class.java, r); table.setDefaultRenderer(Integer::class.java, r); table.setDefaultRenderer(Instant::class.java, r)
        table.emptyText.loading("pods")
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) selectedLive().firstOrNull()?.let { actions.logs(file.binding, it) }
            }
        })
        PopupHandler.installPopupMenu(table, DefaultActionGroup().apply {
            add(object : com.intellij.openapi.actionSystem.ActionGroup(), com.intellij.openapi.project.DumbAware {
                override fun getChildren(e: com.intellij.openapi.actionSystem.AnActionEvent?) =
                    selectedLive().singleOrNull()?.let { actions.menuGroup(file.binding, it).childActionsOrStubs }
                        ?: arrayOf(copyNames())
                override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
            }.apply { isPopup = false })
        }, "PipeDeckPods")
        unhealthyOnly.addActionListener { apply() }

        val one = { selectedLive().size == 1 }
        val group = DefaultActionGroup().apply {
            add(dev.pipedeck.ui.common.refreshAction("Refresh", "Read the pods again now (read-only)", { source?.loading == true }, enabled = { source?.loading != true }) {
                service.requestWorkload(file.link, force = true)
            })
            addSeparator()
            add(action("Logs", "Main container: last ${KubeLogFile.TAIL} lines, then live (double-click a row)", dev.pipedeck.ui.details.PipelineDetailPanel.LOGS_ICON, enabled = one) {
                selectedLive().singleOrNull()?.let { actions.logs(file.binding, it) }
            })
            add(action("Previous Logs", "Main container before its last restart", AllIcons.Vcs.History, enabled = one) {
                selectedLive().singleOrNull()?.let { actions.logs(file.binding, it, previous = true) }
            })
            add(action("Pod Events", "Recent events for the selected pod", AllIcons.General.Information, enabled = one) {
                selectedLive().singleOrNull()?.let { actions.events(file.binding, it) }
            })
            add(action("Shell in Terminal", "A Terminal tab with kubectl exec … -- sh typed in; you press Enter", dev.pipedeck.ui.details.WorkloadCard.TERMINAL_ICON,
                enabled = one, visible = { KubeTerminal.available() }) {
                selectedLive().singleOrNull()?.let { actions.terminal(file.binding, it) }
            })
            addSeparator()
            add(copyNames())
            add(action("Copy kubectl Command", "The equivalent read-only command, to run yourself", AllIcons.Actions.Copy) {
                CopyPasteManager.getInstance().setContents(StringSelection(kubectl()))
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("PipeDeckPods", group, true)
        toolbar.targetComponent = table
        toolbar.component.isOpaque = false

        val title = JPanel(com.intellij.ui.components.panels.HorizontalLayout(0)).apply {
            isOpaque = false
            add(JBLabel(if (file.tests) "Helm tests" else "Pods", AllIcons.Nodes.DataTables, JBLabel.LEFT).apply { font = font.deriveFont(Font.BOLD) })
            add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(JBLabel(if (file.tests) file.link.name else file.binding.name).apply { font = font.deriveFont(Font.BOLD) })
            toolTipText = file.scopeText
        }
        val filters = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS); isOpaque = false; border = JBUI.Borders.emptyTop(6)
            add(unhealthyOnly); add(Box.createHorizontalGlue())
        }
        val info = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false
            for (c in listOf<JComponent>(title, metaLabel, bannerHolder, filters)) { c.alignmentX = 0f; add(c) }
        }
        val header = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(RowColors.separator), JBUI.Borders.empty(8, 12, 8, 6))
            add(info, BorderLayout.CENTER)
            add(toolbar.component, BorderLayout.EAST)
        }
        component.add(header, BorderLayout.NORTH)
        component.add(ScrollPaneFactory.createScrollPane(table, true).apply { setColumnHeaderView(table.tableHeader) }, BorderLayout.CENTER)

        if (autoRequest) {
            service.addListener(this) { reload() }
            reload()
            timer.start()
        } else updateHeader()
    }

    private fun copyNames() = action("Copy Pod Names", "Names of the selected pods, one per line", AllIcons.Actions.Copy, enabled = { table.selectedRowCount > 0 }) {
        CopyPasteManager.getInstance().setContents(StringSelection(selectedRows().joinToString("\n") { it.name }))
    }

    private fun selectedRows(): List<PodTable.Row> = table.selectedRows.map { model.rows[table.convertRowIndexToModel(it)] }

    /** Selected pods that still exist (a remembered Helm test pod has no logs or events left to read). */
    private fun selectedLive(): List<PodInfo> = selectedRows().filter { !it.gone }.map { it.pod }

    private fun kubectl(): String {
        val b = file.binding
        val names = selectedRows().filter { !it.gone }.map { it.name }
        val what = when {
            names.isNotEmpty() -> "pod ${names.joinToString(" ")}"
            file.tests -> "pods -l ${file.link.releaseSelector}"
            source?.selector != null -> "pods -l ${source?.selector}"
            else -> "pods"
        }
        return "kubectl --context ${b.context} -n ${b.namespace} get $what -o wide"
    }

    private fun tick() {
        if (!service.state.monitoringPaused) service.requestWorkload(file.link)
        table.repaint()
        updateHeader()
    }

    private fun read(): Source {
        val monitor = service.workloads
        val loading = monitor.loading(file.link.id)
        if (file.link.isRelease) {
            val r = monitor.release(file.link.id) ?: return Source(null, loading = loading)
            if (file.tests) return Source(r.tests, r.goneTests, r.observedAt, r.failure, r.unavailable[KubeResource.PODS], loading)
            val s = r.deployments.firstOrNull { it.binding.id == file.binding.id }
                ?: return Source(emptyList(), observedAt = r.observedAt, failure = r.failure ?: KubeFailure(
                    dev.pipedeck.infrastructure.kube.KubeFailureKind.NOT_FOUND, "${file.binding.name} is no longer part of release ${file.link.name}."), loading = loading)
            return Source(s.pods, observedAt = s.observedAt, failure = s.failure, podsFailure = s.unavailable[KubeResource.PODS], loading = loading, selector = selector(s), leases = s.leases.orEmpty())
        }
        val s = monitor.snapshot(file.link.id) ?: return Source(null, loading = loading)
        return Source(s.pods, observedAt = s.observedAt, failure = s.failure, podsFailure = s.unavailable[KubeResource.PODS], loading = loading, selector = selector(s), leases = s.leases.orEmpty())
    }

    private fun selector(s: dev.pipedeck.application.workload.WorkloadSnapshot) =
        s.deployment?.takeIf { !it.selectorHasExpressions }?.let { dev.pipedeck.infrastructure.kube.KubeScope.selector(it.selector) }

    private fun reload() {
        if (disposed) return
        val s = read()
        if (s != source) show(s)
    }

    /** Applies [s], keeping the selection by pod name. */
    internal fun show(s: Source) {
        val keep = selectedRows().map { it.name }.toSet()
        source = s
        apply()
        if (keep.isNotEmpty()) {
            for (i in 0 until table.rowCount) if (model.rows[table.convertRowIndexToModel(i)].name in keep) table.addRowSelectionInterval(i, i)
        }
        updateHeader()
    }

    private fun apply() {
        val s = source
        model.set(PodTable.rows(s?.pods, s?.gone.orEmpty(), unhealthyOnly.isSelected))
        when {
            s == null || s.pods == null && s.failure == null && s.podsFailure == null -> { table.emptyText.loading("pods"); return }
            s.pods == null -> { table.emptyText.failed("pods") { reload() }; return }
        }
        table.emptyText.text = when {
            s.pods.isEmpty() && s.gone.isEmpty() -> if (file.tests) "No Helm test pods seen yet. Run helm test to create them." else "${file.binding.name} has no pods."
            else -> if (file.tests) "No failed or running tests." else "All pods are healthy."
        }
    }

    private fun updateHeader() {
        val s = source
        val pods = s?.pods
        val b = file.binding
        metaLabel.text = listOfNotNull(
            "${b.context} / ${b.namespace}",
            pods?.let { p ->
                val bad = p.count(PodTable::unhealthy)
                "${p.size} pod${if (p.size == 1) "" else "s"}" + (if (bad > 0) ", $bad need${if (bad == 1) "s" else ""} attention" else "") +
                    (s.gone.takeIf { it.isNotEmpty() }?.let { ", ${it.size} remembered" } ?: "")
            },
            s?.observedAt?.let { "observed ${StatusUi.relative(it)}" },
            if (s?.loading == true) "refreshing…" else "refreshes every ${dev.pipedeck.application.workload.WorkloadMonitor.POLL_INTERVAL.seconds}s while open",
        ).joinToString("  ·  ")
        metaLabel.toolTipText = file.scopeText
        val lines = listOfNotNull(
            s?.failure?.let { (if (pods != null) "Latest read failed; showing pods observed ${s.observedAt?.let { t -> StatusUi.relative(t) } ?: "earlier"}: " else "") + "${it.kind.title}. ${it.message}" },
            s?.podsFailure?.let { "Pods could not be read: ${it.kind.title}. ${it.message}" },
            if (file.tests && s?.gone?.isNotEmpty() == true) "Helm deletes a test pod when it passes or the next test run starts, so greyed rows are the last ones PipeDeck saw; their logs and events are gone." else null,
        )
        bannerHolder.removeAll()
        lines.forEachIndexed { i, text ->
            val warn = i < lines.size - (if (file.tests && s?.gone?.isNotEmpty() == true) 1 else 0)
            bannerHolder.add(WrappingText.row(if (warn) AllIcons.General.Warning else AllIcons.General.Information, text, UIUtil.getLabelFont(),
                if (warn) UIUtil.getErrorForeground() else UIUtil.getContextHelpForeground()).apply { border = JBUI.Borders.emptyTop(4) },
                if (bannerHolder.componentCount == 0) BorderLayout.NORTH else BorderLayout.SOUTH)
        }
        component.revalidate(); component.repaint()
    }

    override fun dispose() {
        disposed = true
        timer.stop()
    }

    internal fun rowNames(): List<String> = (0 until table.rowCount).map { model.rows[table.convertRowIndexToModel(it)].name }

    class PodsModel(private val tests: Boolean) : AbstractTableModel() {
        var rows: List<PodTable.Row> = emptyList(); private set
        private val columns = if (tests) TEST_COLUMNS else POD_COLUMNS
        val widths: IntArray = if (tests) intArrayOf(300, 90, 110, 90, 90, 160) else intArrayOf(300, 130, 60, 70, 70, 120, 200, 200)

        fun set(list: List<PodTable.Row>) {
            if (list == rows) return
            rows = list; fireTableDataChanged()
        }

        override fun getRowCount() = rows.size
        override fun getColumnCount() = columns.size
        override fun getColumnName(column: Int) = columns[column]
        override fun getColumnClass(columnIndex: Int): Class<*> = when (columns[columnIndex]) {
            "Restarts" -> Integer::class.java
            "Age", "Started", "Finished", "Last termination" -> Instant::class.java
            else -> String::class.java
        }

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any? = rows[rowIndex].pod.let { p ->
            when (columns[columnIndex]) {
                "Pod" -> p.name
                "Status" -> PodTable.status(p)
                "Ready" -> PodTable.ready(p)
                "Restarts" -> p.restarts
                "Age", "Started" -> p.created
                "Node" -> p.node ?: ""
                "Image" -> PodTable.images(p)
                "Last termination" -> PodTable.lastTermination(p)?.at
                "Result" -> PodTable.result(p)
                "Exit" -> PodTable.exit(p) ?: ""
                "Finished" -> p.finishedAt
                else -> null
            }
        }

        /** Times sort oldest-first with unknown last; the rest sort naturally. */
        fun comparators(): List<Pair<Int, Comparator<*>>> = columns.indices.filter { getColumnClass(it) == Instant::class.java }
            .map { it to Comparator<Instant?> { a, b -> compareValues(a ?: Instant.MAX, b ?: Instant.MAX) } }

        companion object {
            val POD_COLUMNS = arrayOf("Pod", "Status", "Ready", "Restarts", "Age", "Node", "Image", "Last termination")
            val TEST_COLUMNS = arrayOf("Pod", "Result", "Exit", "Started", "Finished", "Node")
        }
    }

    private inner class Renderer : ColoredTableCellRenderer() {
        override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
            val r = model.rows[table.convertRowIndexToModel(row)]
            val p = r.pod
            val now = Instant.now()
            val name = model.getColumnName(column)
            val bad = PodTable.unhealthy(p)
            val plain = if (r.gone) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES
            val problem = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, if (p.problem || p.phase == "Failed") RowColors.failure else RowColors.warning)
            val grey = SimpleTextAttributes.GRAYED_ATTRIBUTES
            toolTipText = null
            when (name) {
                "Pod" -> {
                    icon = when {
                        r.gone -> StatusUi.icon(BuildStatus.UNKNOWN)
                        p.deleting -> StatusUi.icon(BuildStatus.ABORTED)
                        p.problem || p.phase == "Failed" -> AllIcons.General.Error
                        p.phase == "Succeeded" -> StatusUi.icon(BuildStatus.SUCCEEDED)
                        bad -> StatusUi.icon(BuildStatus.PENDING)
                        else -> StatusUi.icon(BuildStatus.SUCCEEDED)
                    }
                    append(p.name, plain)
                    val leads = source?.leases.orEmpty().filter { it.pod == p.name && !r.gone }
                    if (leads.isNotEmpty()) append("  leader", if (leads.any { it.overdue(now) }) problem else grey)
                    if (!p.current && !p.helmTest) append("  old ReplicaSet", grey)
                    r.goneSince?.let { append("  gone, last seen ${StatusUi.relative(it, now)}", grey) }
                    toolTipText = "<html><b>${esc(p.name)}</b>" + (p.replicaSet?.let { "<br>ReplicaSet ${esc(it)}" } ?: "") +
                        PodTable.imagesFull(p).joinToString("") { "<br>${esc(it)}" } +
                        (if (leads.isNotEmpty()) "<br>" + dev.pipedeck.ui.details.WorkloadCard.leaderTip(leads, now) else "") + "</html>"
                }
                "Status", "Result" -> {
                    append(value as String, if (r.gone) plain else if (bad) problem else plain)
                    p.containers.firstNotNullOfOrNull { it.message }?.let { toolTipText = it }
                }
                "Restarts" -> append(if (p.restarts > 0) "${p.restarts}" else "0", if (p.restarts > 0 && !r.gone) problem else grey)
                "Age", "Started" -> {
                    append(p.created?.let { StatusUi.relative(it, now) } ?: "–", grey)
                    toolTipText = p.created?.let { StatusUi.absolute(it) }
                }
                "Finished" -> {
                    append(p.finishedAt?.let { StatusUi.clock(it) } ?: "–", grey)
                    toolTipText = p.finishedAt?.let { StatusUi.absolute(it) }
                }
                "Last termination" -> {
                    val t = PodTable.lastTermination(p)
                    if (t == null) append("–", grey) else {
                        append(listOfNotNull(t.reason, t.exitCode?.let { "exit $it" }).joinToString(", "), if (r.gone) plain else problem)
                        t.at?.let { append("  ${StatusUi.relative(it, now)}", grey); toolTipText = StatusUi.absolute(it) }
                    }
                }
                "Node" -> {
                    val node = value as String
                    append(node.substringBefore('.').ifEmpty { "–" }, if (node.isEmpty()) grey else plain)
                    if (node.contains('.')) toolTipText = node
                }
                "Image" -> { append(value as String, plain); toolTipText = PodTable.imagesFull(p).joinToString("\n").ifEmpty { null } }
                else -> append(value?.toString() ?: "", plain)
            }
        }
    }

    private fun esc(s: String) = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(s)

    companion object {
        const val TICK_MS = 5_000
    }
}

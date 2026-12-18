package dev.pipedeck.ui.pipelines

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.correlation.BindingSuggestions
import dev.pipedeck.application.correlation.PipelineBinding
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.presentation.PipelinePresentation
import dev.pipedeck.domain.model.CiResult
import dev.pipedeck.domain.model.GitResource
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.domain.model.PushState
import dev.pipedeck.infrastructure.vcs.ProjectBranches
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import javax.swing.DefaultCellEditor
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellEditor

/**
 * Lets the user choose which pipelines belong to this project and, per pipeline, the branch it builds, the Concourse
 * Git resource that fetches this project's code and (multi-root projects) the Git root. Nothing is linked
 * automatically: resource/root suggestions are prefilled only when unambiguous and saved only when the user saves.
 */
class LinkPipelinesDialog(
    private val project: Project,
    private val proposals: List<dev.pipedeck.application.correlation.DiscoveredLink> = emptyList(),
) : DialogWrapper(project) {
    private val service = PipeDeckService.getInstance(project)
    private val roots = ProjectBranches.states(project)
    private val multiRoot = roots.size > 1

    private class Entry(
        val key: String, val name: String, val team: String, val pipeline: PipelineKey?, val instanceBranches: List<String>,
        var linked: Boolean, var branch: String, var resource: String, var rootPath: String,
    ) {
        /** null = not loaded; empty = no Git resources. */
        var resources: List<GitResource>? = null
        var loading = false
        var loadError: String? = null
        var suggestion: String? = null
    }

    private val entries: List<Entry> = run {
        val bindings = service.bindings()
        val visible = service.state.pipelines.groupBy { PipelinePresentation.pipelineGroupKey(it) }.map { (k, views) ->
            val first = views.first().key
            val branches = views.mapNotNull { v -> v.key.instanceVars.entries.firstOrNull { PipelinePresentation.isBranchKey(it.key) }?.value?.display }
            val b = bindings[k] ?: PipelineBinding()
            Entry(k, first.name, first.team, first, branches.distinct(), k in bindings, b.branch, b.resource, b.rootPath)
        }
        // Links to pipelines that are not visible right now are kept and shown, never silently dropped.
        val known = visible.map { it.key }.toSet()
        val missing = bindings.filterKeys { it !in known }.map { (k, b) ->
            Entry(k, k.substringAfterLast('|') + " (unavailable)", k.split('|').getOrElse(2) { "" }, null, emptyList(), true, b.branch, b.resource, b.rootPath)
        }
        // Verified discoveries are prefilled as suggestions; they are saved only with Save.
        visible.forEach { e ->
            val d = proposals.firstOrNull { it.groupKey == e.key } ?: return@forEach
            if (e.linked) return@forEach
            e.linked = true; e.resource = d.resource; e.rootPath = d.rootPath
            if (e.instanceBranches.isEmpty()) e.branch = d.branch
            e.suggestion = "its Git resource ${d.resource} fetches ${d.repo}"
        }
        (visible + missing).sortedWith(compareBy({ !it.linked }, { it.name.lowercase() }))
    }

    private val columns = listOfNotNull("Linked", "Pipeline", "Team", "Branch it builds", "Git resource", "Git root".takeIf { multiRoot })
    private val resourceColumn = 4
    private val rootColumn = 5

    private val model = object : AbstractTableModel() {
        override fun getRowCount() = entries.size
        override fun getColumnCount() = columns.size
        override fun getColumnName(c: Int) = columns[c]
        override fun getColumnClass(c: Int) = if (c == 0) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(r: Int, c: Int) = entries[r].let { e ->
            c == 0 || (c == 3 && e.instanceBranches.isEmpty()) || (c == resourceColumn && e.pipeline != null) || c == rootColumn
        }
        override fun getValueAt(r: Int, c: Int): Any = entries[r].let { e ->
            when (c) {
                0 -> e.linked
                1 -> e.name
                2 -> e.team
                3 -> if (e.instanceBranches.isNotEmpty()) "per instance: " + e.instanceBranches.joinToString(", ") else e.branch
                resourceColumn -> e.resource
                else -> e.rootPath
            }
        }
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            val e = entries[r]
            when (c) {
                0 -> { e.linked = v as Boolean; if (e.linked) load(e) }
                3 -> { e.branch = (v as? String).orEmpty().trim(); if (e.branch.isNotEmpty()) e.linked = true }
                resourceColumn -> { e.resource = (v as? String).orEmpty(); e.suggestion = null; if (e.resource.isNotEmpty()) e.linked = true }
                rootColumn -> e.rootPath = (v as? String).orEmpty()
            }
            fireTableRowsUpdated(r, r)
        }
    }

    private val table = object : JBTable(model) {
        override fun getCellEditor(row: Int, column: Int): TableCellEditor = when (column) {
            resourceColumn -> combo(listOf("") + entries[row].resources.orEmpty().map { it.name }) {
                if (it.isEmpty()) "(none)" else it + (entries[row].resources?.firstOrNull { r -> r.name == it }?.repo?.let { repo -> "  ·  $repo" } ?: "")
            }
            rootColumn -> combo(listOf("") + roots.map { it.rootPath }) { path -> if (path.isEmpty()) "(not set)" else rootLabel(path) }
            else -> super.getCellEditor(row, column)
        }
    }

    private fun combo(values: List<String>, label: (String) -> String): TableCellEditor =
        DefaultCellEditor(ComboBox(values.toTypedArray()).apply {
            renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { label(it ?: "") }
        })

    private fun rootLabel(path: String) = roots.firstOrNull { it.rootPath == path }?.rootName ?: "$path (missing)"

    init {
        title = "Link Pipelines to ${project.name}"
        setOKButtonText("Save")
        init()
        entries.filter { it.linked }.forEach { load(it) }
    }

    /** Lists the pipeline's Git resources once (read-only `fly resources` + newest version) and applies a safe suggestion. */
    private fun load(e: Entry) {
        val key = e.pipeline ?: return
        if (e.resources != null || e.loading) return
        e.loading = true
        service.scope.launch {
            val r = service.provider.gitResources(key)
            ApplicationManager.getApplication().invokeLater({
                e.loading = false
                when (r) {
                    is CiResult.Success -> e.resources = r.data
                    is CiResult.Partial -> e.resources = r.data
                    is CiResult.Failure -> { e.resources = emptyList(); e.loadError = r.message }
                }
                if (e.resource.isEmpty()) BindingSuggestions.suggest(e.resources.orEmpty(), roots)?.let { s ->
                    e.resource = s.resource
                    if (e.rootPath.isEmpty()) e.rootPath = s.rootPath
                    if (e.branch.isEmpty() && e.instanceBranches.isEmpty()) e.branch = s.branch.orEmpty()
                    e.suggestion = s.reason
                }
                entries.indexOf(e).takeIf { it >= 0 }?.let { model.fireTableRowsUpdated(it, it) }
            }, ModalityState.any())
        }
    }

    override fun createCenterPanel(): JComponent {
        table.apply {
            putClientProperty("terminateEditOnFocusLost", true)
            setShowGrid(false)
            rowHeight = JBUI.scale(24)
            columnModel.getColumn(0).apply { maxWidth = JBUI.scale(60); preferredWidth = JBUI.scale(60) }
            columnModel.getColumn(1).preferredWidth = JBUI.scale(190)
            columnModel.getColumn(2).preferredWidth = JBUI.scale(80)
            columnModel.getColumn(3).preferredWidth = JBUI.scale(140)
            columnModel.getColumn(resourceColumn).apply { preferredWidth = JBUI.scale(170); cellRenderer = ResourceRenderer() }
            if (multiRoot) columnModel.getColumn(rootColumn).apply {
                preferredWidth = JBUI.scale(110)
                cellRenderer = object : ColoredTableCellRenderer() {
                    override fun customizeCellRenderer(t: JTable, v: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int) {
                        val path = v as? String
                        if (path.isNullOrEmpty()) append(if (entries[row].linked) "choose…" else "", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        else append(rootLabel(path))
                    }
                }
            }
            emptyText.text = "No pipelines loaded yet"
        }
        val git = when {
            roots.isEmpty() -> "No Git root detected in this project; \"My branch\" and commit tracking are unavailable."
            else -> roots.joinToString("<br>") { r ->
                val branch = r.branch?.let { "on <b>${esc(it)}</b>" } ?: "detached HEAD"
                val remote = (r.upstreamRepo ?: r.repoIds.firstOrNull())?.let { " · ${esc(it.display)}" }.orEmpty()
                val push = when (r.pushState) {
                    PushState.PUSHED -> " · pushed to ${esc(r.upstream.orEmpty())}"
                    PushState.DIFFERS -> " · not the same as ${esc(r.upstream.orEmpty())} (as last fetched)"
                    PushState.NO_UPSTREAM -> " · no upstream branch"
                    else -> ""
                }
                "${esc(r.rootName)}: $branch$remote$push"
            }
        }
        val hint = JBLabel("<html>Linked pipelines appear under <b>This project</b>. Set the branch a pipeline builds so " +
            "<b>My branch</b> can match it; pipelines with a branch instance variable are matched per instance. " +
            "Choose the <b>Git resource</b> that fetches this project's code so PipeDeck can tell when Concourse has detected your commits. " +
            "Suggestions are marked and only saved when you click Save.<br><br>$git</html>").apply {
            foreground = UIUtil.getContextHelpForeground()
            border = JBUI.Borders.emptyBottom(8)
        }
        return JPanel(BorderLayout()).apply {
            add(hint, BorderLayout.NORTH)
            add(JBScrollPane(table), BorderLayout.CENTER)
            preferredSize = JBUI.size(if (multiRoot) 820 else 720, 420)
        }
    }

    private inner class ResourceRenderer : ColoredTableCellRenderer() {
        override fun customizeCellRenderer(t: JTable, v: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int) {
            val e = entries[row]
            toolTipText = null
            when {
                e.loading -> append("Loading…", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                e.resource.isNotEmpty() -> {
                    append(e.resource)
                    e.suggestion?.let { append("  suggested", SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES); toolTipText = "Suggested: $it" }
                    e.resources?.firstOrNull { it.name == e.resource }?.repo?.let { if (toolTipText == null) toolTipText = it.display }
                }
                e.loadError != null -> { append("could not be read", SimpleTextAttributes.GRAYED_ATTRIBUTES); toolTipText = e.loadError }
                e.resources?.isEmpty() == true -> append("no Git resources", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                e.linked && e.resources != null -> append("choose…", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
    }

    private fun esc(s: String) = StringUtil.escapeXmlEntities(s)

    override fun doOKAction() {
        if (table.isEditing) table.cellEditor.stopCellEditing()
        service.setBindings(entries.filter { it.linked }.associate { it.key to PipelineBinding(it.branch, it.rootPath, it.resource) })
        super.doOKAction()
    }
}

package dev.pipedeck.ui.pipelines

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.presentation.PipelinePresentation
import dev.pipedeck.infrastructure.vcs.ProjectBranches
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.table.AbstractTableModel

/**
 * Lets the user choose which pipelines belong to this project and, for pipelines without a branch instance variable,
 * which branch they build. Links are explicit; nothing is matched automatically.
 */
class LinkPipelinesDialog(private val project: Project) : DialogWrapper(project) {
    private val service = PipeDeckService.getInstance(project)

    private class Entry(val key: String, val name: String, val team: String, val instanceBranches: List<String>, var linked: Boolean, var branch: String)

    private val entries: List<Entry> = run {
        val links = service.attention.links
        val visible = service.state.pipelines.groupBy { PipelinePresentation.pipelineGroupKey(it) }.map { (k, views) ->
            val first = views.first().key
            val branches = views.mapNotNull { v -> v.key.instanceVars.entries.firstOrNull { PipelinePresentation.isBranchKey(it.key) }?.value?.display }
            Entry(k, first.name, first.team, branches.distinct(), k in links, links[k].orEmpty())
        }
        // Links to pipelines that are not visible right now are kept and shown, never silently dropped.
        val known = visible.map { it.key }.toSet()
        val missing = links.filterKeys { it !in known }.map { (k, b) -> Entry(k, k.substringAfterLast('|') + " (unavailable)", k.split('|').getOrElse(2) { "" }, emptyList(), true, b) }
        (visible + missing).sortedWith(compareBy({ !it.linked }, { it.name.lowercase() }))
    }

    private val model = object : AbstractTableModel() {
        override fun getRowCount() = entries.size
        override fun getColumnCount() = 4
        override fun getColumnName(c: Int) = listOf("Linked", "Pipeline", "Team", "Branch it builds")[c]
        override fun getColumnClass(c: Int) = if (c == 0) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(r: Int, c: Int) = c == 0 || (c == 3 && entries[r].instanceBranches.isEmpty())
        override fun getValueAt(r: Int, c: Int): Any = entries[r].let { e ->
            when (c) {
                0 -> e.linked
                1 -> e.name
                2 -> e.team
                else -> if (e.instanceBranches.isNotEmpty()) "per instance: " + e.instanceBranches.joinToString(", ") else e.branch
            }
        }
        override fun setValueAt(v: Any?, r: Int, c: Int) {
            val e = entries[r]
            when (c) {
                0 -> e.linked = v as Boolean
                3 -> { e.branch = (v as? String).orEmpty().trim(); if (e.branch.isNotEmpty()) e.linked = true }
            }
            fireTableRowsUpdated(r, r)
        }
    }

    private val table = JBTable(model)

    init {
        title = "Link Pipelines to ${project.name}"
        setOKButtonText("Save")
        init()
    }

    override fun createCenterPanel(): JComponent {
        table.apply {
            putClientProperty("terminateEditOnFocusLost", true)
            setShowGrid(false)
            columnModel.getColumn(0).apply { maxWidth = JBUI.scale(60); preferredWidth = JBUI.scale(60) }
            columnModel.getColumn(1).preferredWidth = JBUI.scale(200)
            columnModel.getColumn(2).preferredWidth = JBUI.scale(90)
            columnModel.getColumn(3).preferredWidth = JBUI.scale(180)
            emptyText.text = "No pipelines loaded yet"
        }
        val repos = ProjectBranches.current(project)
        val git = when {
            repos.isEmpty() -> "No VCS root detected in this project; \"My branch\" is unavailable."
            else -> repos.joinToString("<br>") { "${it.rootName}: " + (it.branch?.let { b -> "on <b>$b</b>" } ?: "detached HEAD") }
        }
        val hint = JBLabel("<html>Linked pipelines appear under <b>This project</b>. Set the branch a pipeline builds so " +
            "<b>My branch</b> can match it; pipelines with a branch instance variable are matched per instance.<br><br>$git</html>").apply {
            foreground = UIUtil.getContextHelpForeground()
            border = JBUI.Borders.emptyBottom(8)
        }
        return JPanel(BorderLayout()).apply {
            add(hint, BorderLayout.NORTH)
            add(JBScrollPane(table), BorderLayout.CENTER)
            preferredSize = JBUI.size(600, 380)
        }
    }

    override fun doOKAction() {
        if (table.isEditing) table.cellEditor.stopCellEditing()
        service.setLinks(entries.filter { it.linked }.associate { it.key to it.branch })
        super.doOKAction()
    }
}

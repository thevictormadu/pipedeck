package dev.pipedeck.ui.details

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.presentation.PipelinePresentation
import dev.pipedeck.application.workload.WorkloadBinding
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.common.smallFont
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.BoxLayout
import javax.swing.JPanel

/**
 * RUNTIME section of a pipeline detail tab: the Kubernetes workloads the user linked to this pipeline.
 * Hidden unless Kubernetes is enabled in settings. Live status arrives with PD-062.
 */
internal class WorkloadSection(private val project: Project, private val key: PipelineKey, private val jobs: () -> List<String>) {
    private val service = PipeDeckService.getInstance(project)
    private val group = PipelinePresentation.pipelineGroupKey(key)
    private val rows = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
    private var shown: List<WorkloadBinding>? = null

    val component = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 12, 8, 8))
        val head = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(JBLabel("RUNTIME").apply { font = smallFont().deriveFont(java.awt.Font.BOLD); foreground = UIUtil.getContextHelpForeground() }, BorderLayout.WEST)
            add(ActionLink("Link Workload…") { openDialog(null) }.apply { toolTipText = "Link a Kubernetes Deployment that this pipeline deploys (read-only)" }, BorderLayout.EAST)
        }
        add(head, BorderLayout.NORTH)
        add(rows, BorderLayout.CENTER)
    }

    fun refresh() {
        component.isVisible = service.kubernetesEnabled
        if (!component.isVisible) return
        val bindings = service.workloadBindings(group).sortedWith(compareBy({ it.environment.lowercase() }, { it.name }))
        if (bindings == shown) return
        shown = bindings
        rows.removeAll()
        if (bindings.isEmpty()) {
            rows.add(JBLabel("No workloads linked.").apply { foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.emptyTop(4) })
        }
        for (b in bindings) rows.add(row(b))
        rows.revalidate(); rows.repaint()
    }

    private fun row(b: WorkloadBinding): JPanel {
        val text = "<html><b>${esc(b.environment)}</b>&nbsp;&nbsp;${esc(b.name)}" +
            "<font color='${UIUtil.colorToHex(UIUtil.getContextHelpForeground())}'>&nbsp;&nbsp;${esc(b.namespace)} · ${esc(b.context)}" +
            (b.job?.let { " · job ${esc(it)}" } ?: "") + "</font></html>"
        val label = JBLabel(text).apply {
            toolTipText = "<html>Deployment <b>${esc(b.name)}</b><br>Context ${esc(b.context)}<br>Namespace ${esc(b.namespace)}" +
                (b.container?.let { "<br>Container ${esc(it)}" } ?: "") +
                (b.verifiedAt?.let { "<br>Linked and verified ${TIME.format(it.atZone(ZoneId.systemDefault()))}" } ?: "") + "</html>"
        }
        val more = InplaceButton(com.intellij.openapi.ui.popup.IconButton("More actions", AllIcons.Actions.More)) { e ->
            val menu = DefaultActionGroup().apply {
                add(action("Edit Link…", null, AllIcons.Actions.Edit) { openDialog(b) })
                add(action("Copy kubectl Command", "A read-only command for this workload, to run yourself", AllIcons.Actions.Copy) {
                    CopyPasteManager.getInstance().setContents(StringSelection("kubectl --context ${b.context} -n ${b.namespace} get deployment ${b.name}"))
                })
                addSeparator()
                add(action("Remove Link", null, AllIcons.General.Remove) { remove(b) })
            }
            val c = e.source as java.awt.Component
            ActionManager.getInstance().createActionPopupMenu("PipeDeckWorkload", menu).component.show(c, 0, c.height)
        }
        return JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(4)
            alignmentX = 0f
            add(label, BorderLayout.CENTER)
            add(more, BorderLayout.EAST)
        }
    }

    private fun openDialog(existing: WorkloadBinding?) {
        WorkloadLinkDialog(project, group, key.name, jobs(), existing).show()
        refresh()
    }

    private fun remove(b: WorkloadBinding) {
        val ok = Messages.showYesNoDialog(
            project, "Remove the link to ${b.name} (${b.environment})? Nothing changes in the cluster.", "Remove Workload Link",
            "Remove", "Cancel", Messages.getQuestionIcon(),
        ) == Messages.YES
        if (ok) { service.removeWorkloadBinding(b.id); refresh() }
    }

    private fun esc(t: String) = StringUtil.escapeXmlEntities(t)

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM HH:mm")
    }
}

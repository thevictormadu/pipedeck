package dev.pipedeck.ui.details

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import dev.pipedeck.application.workload.EventScope
import dev.pipedeck.application.workload.KubeTerminalCommands
import dev.pipedeck.application.workload.PodInfo
import dev.pipedeck.application.workload.WorkloadBinding
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.editor.KubeEditorOpener
import dev.pipedeck.ui.editor.KubeLogFile
import dev.pipedeck.ui.terminal.KubeTerminal
import java.awt.datatransfer.StringSelection

/** Pod actions shared by the RUNTIME details and the pods tab: logs per container, previous logs, events, shell, copy. */
class PodActions(private val project: Project, private val pipeline: PipelineKey?) {
    private val kubectlPath get() = dev.pipedeck.application.settings.AppSettings.getInstance().state.kubectlPath

    /** The linked container if the pod has it, else the first app container. */
    fun mainContainer(b: WorkloadBinding, p: PodInfo) =
        p.app.firstOrNull { it.name == b.container }?.name ?: p.app.firstOrNull()?.name ?: b.container ?: b.name

    fun logs(b: WorkloadBinding, p: PodInfo, previous: Boolean = false, container: String = mainContainer(b, p)) =
        KubeEditorOpener.openLogs(project, b, pipeline, p, container, previous)

    fun events(b: WorkloadBinding, p: PodInfo) = KubeEditorOpener.openEvents(project, EventScope.Pod(b, p.name, p.uid), pipeline)

    fun terminal(b: WorkloadBinding, p: PodInfo, container: String = mainContainer(b, p)) =
        KubeTerminal.open(project, "${p.name} · $container", KubeTerminalCommands.exec(kubectlPath, b, p.name, container))

    fun menuGroup(b: WorkloadBinding, p: PodInfo): DefaultActionGroup {
        val containers = p.app.sortedBy { if (it.name == b.container) 0 else 1 }
        return DefaultActionGroup().apply {
            for (ct in containers) {
                val suffix = if (containers.size > 1) " · ${ct.name}" else ""
                add(action("Logs$suffix", "Last ${KubeLogFile.TAIL} lines, then live, in the editor", PipelineDetailPanel.LOGS_ICON) {
                    logs(b, p, previous = false, container = ct.name)
                })
                add(action("Previous Logs$suffix", "The container instance before its last restart" +
                    if (ct.restarts == 0) " (no restarts recorded)" else "", AllIcons.Vcs.History) {
                    logs(b, p, previous = true, container = ct.name)
                })
            }
            addSeparator()
            add(action("Pod Events", "Recent events for this pod only", AllIcons.General.Information) { events(b, p) })
            if (KubeTerminal.available()) {
                addSeparator()
                for (ct in containers) {
                    val suffix = if (containers.size > 1) " · ${ct.name}" else ""
                    add(action("Shell in Terminal$suffix", "A Terminal tab with kubectl exec … -- sh typed in; you press Enter", WorkloadCard.TERMINAL_ICON) { terminal(b, p, ct.name) })
                }
            }
            add(action("Copy Pod Name", null, AllIcons.Actions.Copy) { CopyPasteManager.getInstance().setContents(StringSelection(p.name)) })
        }
    }

    fun menu(b: WorkloadBinding, p: PodInfo, c: java.awt.Component, x: Int = 0, y: Int = c.height) =
        ActionManager.getInstance().createActionPopupMenu("PipeDeckWorkload", menuGroup(b, p)).component.show(c, x, y)
}

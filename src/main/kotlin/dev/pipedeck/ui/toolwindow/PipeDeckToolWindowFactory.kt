package dev.pipedeck.ui.toolwindow

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.common.toggle
import dev.pipedeck.ui.settings.PipeDeckConfigurable

class PipeDeckToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val service = PipeDeckService.getInstance(project)
        val home = HomePanel(project)
        val content = toolWindow.contentManager.factory.createContent(home.component, "Pipelines", false)
        content.isCloseable = false
        content.putUserData(PipeDeckNavigator.HOME_KEY, true)
        content.setDisposer(home)
        toolWindow.contentManager.addContent(content)
        // The tab strip alone is enough; the "PipeDeck" id label is redundant.
        toolWindow.component.putClientProperty("HideIdLabel", "true")
        service.start()
        project.messageBus.connect(toolWindow.disposable).subscribe(
            com.intellij.openapi.wm.ex.ToolWindowManagerListener.TOPIC,
            object : com.intellij.openapi.wm.ex.ToolWindowManagerListener {
                override fun stateChanged(manager: com.intellij.openapi.wm.ToolWindowManager) = service.setVisible(toolWindow.isVisible)
            },
        )

        val titleActions: List<AnAction> = listOf(
            object : com.intellij.openapi.project.DumbAwareAction("Refresh", "Refresh now", AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) = service.refreshNow()
                override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
                override fun update(e: com.intellij.openapi.actionSystem.AnActionEvent) {
                    val s = service.state
                    e.presentation.text = when {
                        s.refreshing -> "Refreshing…"
                        s.lastSuccess != null -> "Refresh (last refreshed ${dev.pipedeck.ui.common.StatusUi.clock(s.lastSuccess!!)})"
                        else -> "Refresh"
                    }
                }
            },
            toggle("Pause Monitoring", "Stop automatic refresh", { service.state.monitoringPaused }) { service.setMonitoringPaused(it) }
                .also { it.templatePresentation.icon = AllIcons.Actions.Suspend },
            action("Simulate Activity (demo)", "Advance the synthetic provider so a build changes status", AllIcons.Actions.Execute, visible = { service.isDemo }) { service.simulateActivity() },
            action("Settings", "Open PipeDeck settings", AllIcons.General.GearPlain) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, PipeDeckConfigurable::class.java)
            },
        )
        toolWindow.setTitleActions(titleActions)
        toolWindow.setAdditionalGearActions(com.intellij.openapi.actionSystem.DefaultActionGroup(
            action("Link Pipelines to This Project…", "Choose which pipelines belong to this project") { home.pipelines.openLinkDialog() },
            action("Find Pipelines That Build This Project", "Check every visible pipeline's Git resources for this project's repository", null,
                enabled = { !service.discovery.state.running }) { service.scanAllForProject(fresh = true) },
            action("Mark Shown Pipelines as Read", "Mark every pipeline in the current list as read", null,
                enabled = { home.pipelines.unreadShown > 0 }) { home.pipelines.markShownRead() },
        ))
    }
}

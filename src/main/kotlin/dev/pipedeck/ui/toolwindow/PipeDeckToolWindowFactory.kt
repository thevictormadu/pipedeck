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
                    e.presentation.icon = if (s.refreshing) dev.pipedeck.ui.common.RefreshIcons.spinning else AllIcons.Actions.Refresh
                    e.presentation.text = when {
                        s.refreshing -> "Refreshing…"
                        s.lastSuccess != null -> "Refresh (last refreshed ${dev.pipedeck.ui.common.StatusUi.clock(s.lastSuccess!!)})"
                        else -> "Refresh"
                    }
                }
            },
            object : com.intellij.openapi.project.DumbAwareAction() {
                override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) =
                    service.setMonitoringPaused(!service.state.monitoringPaused)
                override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
                // Shows what a click does: stop while monitoring, play while paused.
                override fun update(e: com.intellij.openapi.actionSystem.AnActionEvent) {
                    val paused = service.state.monitoringPaused
                    e.presentation.icon = if (paused) AllIcons.Actions.Execute else AllIcons.Actions.Suspend
                    e.presentation.text = if (paused) "Resume Monitoring" else "Pause Monitoring"
                    e.presentation.description = if (paused) "Start automatic refresh again" else "Stop automatic refresh (pipelines and runtime)"
                }
            },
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

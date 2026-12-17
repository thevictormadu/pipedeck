package dev.pipedeck.ui.terminal

import com.intellij.openapi.project.Project
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Touches Terminal plugin classes; loaded only when [KubeTerminal.available]. */
internal object TerminalTabs {
    private const val SHELL_READY_MS = 5_000L

    fun open(project: Project, tabName: String, command: String) {
        val tab = TerminalToolWindowTabsManager.getInstance(project).createTabBuilder()
            .tabName(tabName)
            .apply { project.basePath?.let { workingDirectory(it) } }
            .requestFocus(true)
            .createTab()
        val view = tab.view
        view.coroutineScope.launch {
            // Wait for the prompt so the text lands on it; shells without integration get it after the timeout.
            withTimeoutOrNull(SHELL_READY_MS) { view.shellIntegrationDeferred.await() }
            view.sendText(command)
        }
    }
}

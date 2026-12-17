package dev.pipedeck.ui.terminal

import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reworked Terminal API (2025.3+); used only when [KubeTerminal] finds it. Called through reflection so the
 * plugin has no bytecode references to `com.intellij.terminal.frontend.*`, which 2025.1–2025.2 lack and which
 * the Marketplace verifier reports as missing packages (decision 81).
 */
internal object TerminalTabs {
    private const val SHELL_READY_MS = 5_000L
    private const val PKG = "com.intellij.terminal.frontend"

    private fun type(name: String): Class<*> = Class.forName("$PKG.$name", true, TerminalTabs::class.java.classLoader)

    fun open(project: Project, tabName: String, command: String) {
        val managerType = type("toolwindow.TerminalToolWindowTabsManager")
        val builderType = type("toolwindow.TerminalToolWindowTabBuilder")
        val tabType = type("toolwindow.TerminalToolWindowTab")
        val viewType = type("view.TerminalView")

        val manager = managerType.getMethod("getInstance", Project::class.java).invoke(null, project)
        var builder = managerType.getMethod("createTabBuilder").invoke(manager)
        builder = builderType.getMethod("tabName", String::class.java).invoke(builder, tabName)
        project.basePath?.let { builder = builderType.getMethod("workingDirectory", String::class.java).invoke(builder, it) }
        builder = builderType.getMethod("requestFocus", Boolean::class.javaPrimitiveType).invoke(builder, true)
        val tab = builderType.getMethod("createTab").invoke(builder)

        val view = tabType.getMethod("getView").invoke(tab)
        val scope = viewType.getMethod("getCoroutineScope").invoke(view) as CoroutineScope
        val shellReady = viewType.getMethod("getShellIntegrationDeferred").invoke(view) as Deferred<*>
        val sendText = viewType.getMethod("sendText", String::class.java)
        scope.launch {
            // Wait for the prompt so the text lands on it; shells without integration get it after the timeout.
            withTimeoutOrNull(SHELL_READY_MS) { shellReady.await() }
            sendText.invoke(view, command)
        }
    }
}

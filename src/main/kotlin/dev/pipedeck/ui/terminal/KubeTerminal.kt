package dev.pipedeck.ui.terminal

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project

/**
 * Opens a new Terminal tab with a command typed at the prompt but not run (decision 75). The bundled Terminal
 * plugin is an optional dependency; without it the terminal actions are hidden. The reworked tab API is used
 * where it exists (2025.3+), the classic one otherwise (decision 80).
 */
object KubeTerminal {
    private const val CLASSIC_API = "org.jetbrains.plugins.terminal.TerminalToolWindowManager"
    private const val REWORKED_API = "com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager"

    // Our plugin class loader sees the Terminal plugin's classes only when that optional dependency is loaded.
    private fun visible(name: String) = runCatching { Class.forName(name, false, KubeTerminal::class.java.classLoader) }.isSuccess

    private val classic: Boolean by lazy { visible(CLASSIC_API) }
    private val reworked: Boolean by lazy { visible(REWORKED_API) }

    fun available(): Boolean = classic || reworked

    fun open(project: Project, tabName: String, command: String) {
        if (!available()) return
        try {
            if (reworked) TerminalTabs.open(project, tabName, command) else ClassicTerminalTabs.open(project, tabName, command)
        } catch (e: LinkageError) {
            logger<KubeTerminal>().warn("Terminal API not available", e)
        } catch (e: ReflectiveOperationException) {
            logger<KubeTerminal>().warn("Terminal API not available", e)
        }
    }
}

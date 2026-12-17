package dev.pipedeck.ui.terminal

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project

/**
 * Opens a new Terminal tab with a command typed at the prompt but not run (decision 75). The bundled Terminal
 * plugin is an optional dependency; without it the terminal actions are hidden.
 */
object KubeTerminal {
    private val TERMINAL = PluginId.getId("org.jetbrains.plugins.terminal")

    fun available(): Boolean = PluginManagerCore.isLoaded(TERMINAL)

    fun open(project: Project, tabName: String, command: String) {
        if (!available()) return
        try {
            TerminalTabs.open(project, tabName, command)
        } catch (e: LinkageError) {
            logger<KubeTerminal>().warn("Terminal API not available", e)
        }
    }
}

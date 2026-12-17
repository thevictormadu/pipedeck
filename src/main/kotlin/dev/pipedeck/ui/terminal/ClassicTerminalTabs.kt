package dev.pipedeck.ui.terminal

import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import java.util.concurrent.TimeUnit

/** Classic Terminal API for 2025.1–2025.2, where the reworked tab API does not exist yet. */
internal object ClassicTerminalTabs {
    private const val PROMPT_DELAY_MS = 1_500L

    fun open(project: Project, tabName: String, command: String) {
        val widget = TerminalToolWindowManager.getInstance(project).createShellWidget(project.basePath, tabName, true, true)
        // Written to the TTY without a newline, so it is typed at the prompt and not run.
        widget.ttyConnectorAccessor.executeWithTtyConnector { tty ->
            AppExecutorUtil.getAppScheduledExecutorService().schedule({ if (tty.isConnected) tty.write(command) }, PROMPT_DELAY_MS, TimeUnit.MILLISECONDS)
        }
    }
}

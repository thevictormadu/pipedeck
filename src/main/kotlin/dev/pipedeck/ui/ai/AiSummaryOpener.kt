package dev.pipedeck.ui.ai

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import dev.pipedeck.application.ai.AiRequest
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.application.settings.ProjectSettings
import dev.pipedeck.infrastructure.ai.AiCli
import dev.pipedeck.infrastructure.ai.AiConfig
import dev.pipedeck.infrastructure.cli.Executables
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.ui.settings.PipeDeckConfigurable

/** Entry point for "Summarise with AI" (decision 76): prepare (mask + excerpt) → consent → summary tab. */
object AiSummaryOpener {
    /** Its own runner so AI requests never take a log stream's slot, and at most two run at once. */
    val cli: AiCli by lazy { AiCli(ProcessCommandRunner(maxConcurrent = 1, maxStreams = 2)) }
    private val files = HashMap<Pair<Project, String>, AiSummaryFile>()

    /** True when the user turned the feature on; the actions are hidden otherwise. */
    fun enabled(): Boolean = AppSettings.getInstance().state.aiEnabled

    fun config(): AiConfig = AppSettings.getInstance().state.let { AiConfig(it.aiPreset, it.aiExecutable, it.aiModel, it.aiArgsTemplate) }

    /**
     * [prepare] runs in the background (it masks the whole log); [sourceKey] identifies the tab, so asking again for
     * the same build, pod log or events reuses it.
     */
    fun summarise(project: Project, sourceKey: String, what: String, prepare: () -> AiRequest?) {
        if (!enabled()) return
        val config = config()
        val exe = cli.resolveExecutable(config)
        if (exe is Executables.Resolution.NotFound) { notifySettings(project, "AI command not found", exe.message); return }
        object : Task.Backgroundable(project, "Preparing AI summary of $what", true) {
            override fun run(indicator: ProgressIndicator) {
                val request = prepare()
                ApplicationManager.getApplication().invokeLater({
                    when {
                        request == null || request.excerpt.totalLines == 0 ->
                            notify(project, "Nothing to summarise", "$what has no text yet.", NotificationType.INFORMATION)
                        consent(project, request, config) -> open(project, sourceKey, request, config)
                    }
                }, project.disposed)
            }
        }.queue()
    }

    /** First use per project asks; presets whose tools cannot be switched off ask every time. */
    private fun consent(project: Project, request: AiRequest, config: AiConfig): Boolean {
        val settings = ProjectSettings.getInstance(project)
        if (settings.state.aiConsent && config.preset.toolsDisabled) return true
        if (!AiConsentDialog(project, request, config).showAndGet()) return false
        if (config.preset.toolsDisabled) settings.state.aiConsent = true
        return true
    }

    private fun open(project: Project, sourceKey: String, request: AiRequest, config: AiConfig) {
        val key = project to sourceKey
        val existing = synchronized(files) { files[key] }
        val manager = FileEditorManager.getInstance(project)
        if (existing != null && manager.isFileOpen(existing)) {
            existing.request = request; existing.config = config
            com.intellij.openapi.fileEditor.OpenFileDescriptor(project, existing).navigate(true)
            existing.restart?.invoke()
            return
        }
        val file = AiSummaryFile(sourceKey, request, config)
        synchronized(files) { files[key] = file }
        com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file).navigate(true)
    }

    internal fun closed(file: AiSummaryFile) {
        synchronized(files) { files.entries.removeIf { it.value === file } }
    }

    private fun notify(project: Project, title: String, text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck")
            .createNotification(title, StringUtil.escapeXmlEntities(text), type).notify(project)
    }

    private fun notifySettings(project: Project, title: String, text: String) {
        NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck")
            .createNotification(title, StringUtil.escapeXmlEntities(text), NotificationType.WARNING)
            .addAction(NotificationAction.createSimpleExpiring("Open Settings") {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, PipeDeckConfigurable::class.java)
            })
            .notify(project)
    }
}

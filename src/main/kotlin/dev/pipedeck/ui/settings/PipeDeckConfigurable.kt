package dev.pipedeck.ui.settings

import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBUI
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.*
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import dev.pipedeck.application.diagnostics.CapabilityReport
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.domain.ports.ProviderCapabilities
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.fly.FlyCall
import dev.pipedeck.infrastructure.fly.FlyCli
import java.awt.datatransfer.StringSelection
import kotlinx.coroutines.runBlocking
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.application.settings.NotificationMode

class PipeDeckConfigurable : BoundSearchableConfigurable("PipeDeck", "dev.pipedeck.settings") {
    companion object {
        /** The tab shown last, so reopening Settings returns to it (this IDE session only). */
        private var lastTab = 0
    }

    private val tabs = ArrayList<Pair<String, DialogPanel>>()
    private var tabbedPane: JBTabbedPane? = null

    override fun createPanel(): DialogPanel {
        val s = AppSettings.getInstance().state
        tabs.clear()
        tab("Concourse") {
            group("Connection") { FlyConnectionForm(s).build(this) }
            group("Build Actions") {
                row {
                    checkBox("Allow build, pause, check and pin actions").bindSelected(s::buildCommandsEnabled)
                        .comment("Adds Trigger / Rerun / Abort for builds, Pause / Unpause for pipelines and jobs, and Check Now / Pin / Unpin for " +
                            "resources. Each asks for confirmation and runs the matching <code>fly</code> command on that exact pipeline, job, build or resource.")
                }
            }
            group("Build Commits") {
                row {
                    checkBox("Show the commit each build used").bindSelected(s::concourseApiEnabled)
                        .comment("Reads the build's inputs and the commit's author and message from the Concourse API, using the token " +
                            "<code>fly login</code> saved in <code>~/.flyrc</code> for the selected target. Read-only GET requests to that server only; " +
                            "the token is never stored, logged or passed on a command line.")
                }
            }
        }
        tab("Monitoring") {
            group("Refresh") {
                row { checkBox("Enable monitoring").bindSelected(s::monitoringEnabled) }
                row("Refresh interval (seconds):") {
                    intTextField(AppSettings.MIN_REFRESH_SECONDS..AppSettings.MAX_REFRESH_SECONDS).bindIntText(s::refreshSeconds)
                        .comment("Between ${AppSettings.MIN_REFRESH_SECONDS} and ${AppSettings.MAX_REFRESH_SECONDS}; a small random jitter is added.")
                }
                row("Notifications:") {
                    comboBox(NotificationMode.values().toList()).bindItem({ s.notificationMode }, { s.notificationMode = it ?: NotificationMode.FAILURES })
                        .applyToComponent { renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it.label } }
                }
            }
            group("Logs") {
                row("Max retained log lines:") { intTextField(1_000..100_000).bindIntText(s::maxRetainedLines) }
                row("Max concurrent live logs:") { intTextField(1..10).bindIntText(s::maxLiveSessions) }
                row {
                    checkBox("Link source locations in build logs to project files").bindSelected(s::linkSourceLocations)
                        .comment("Only when exactly one existing file in this project matches, e.g. <code>src/App/File.cs:line 42</code>. Applies to newly loaded log lines.")
                }
            }
            group("Appearance") {
                row { checkBox("Compact pipeline list (one line per pipeline)").bindSelected(s::compactList) }
            }
        }
        tab("Kubernetes") { group("Cluster Access (read-only)") { KubernetesForm(s).build(this) } }
        tab("AI Summary") { group("Summarise with AI") { AiSettingsForm(s).build(this) } }
        tab("Diagnostics") {
            group("About") {
                row("Version:") { label("PipeDeck ${CapabilityReport.pluginVersion()}") }
                row("Capabilities:") {
                    text("Read-only fly commands, plus build, pause, check and pin actions only when Build Actions are enabled and confirmed; never syncs Fly or edits pipeline configuration. " +
                        "Fly builds show the full build log; structured steps are not available.", MAX_LINE_LENGTH_WORD_WRAP)
                }
                row {
                    button("Copy Capability Report") { copyReport() }
                        .comment("Versions and enabled features for support requests. Target and team names are included only if you choose.")
                }
            }
            group("Personal Data") {
                row {
                    button("Clear Personal Activity History") {
                        ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).clearActivityHistory() }
                    }.comment("Forgets recently opened pipelines and builds in every open project.")
                }
            }
        }
        val pane = JBTabbedPane().apply {
            tabs.forEach { (title, p) -> addTab(title, WidthTrackingScroll.wrap(p)) }
            selectedIndex = lastTab.coerceIn(0, tabCount - 1)
            addChangeListener { lastTab = selectedIndex }
        }
        tabbedPane = pane
        return panel {
            row { cell(pane).align(Align.FILL) }.resizableRow()
            onApply { tabs.forEach { it.second.apply() } }
            onReset { tabs.forEach { it.second.reset() } }
            onIsModified { tabs.any { it.second.isModified() } }
        }
    }

    private fun tab(title: String, content: Panel.() -> Unit) {
        tabs += title to panel(content).apply { border = JBUI.Borders.empty(8, 12, 12, 12) }
    }

    private fun copyReport() {
        val settings = AppSettings.getInstance().state
        ApplicationManager.getApplication().executeOnPooledThread {
            val fly =
                runBlocking { (FlyCli(ProcessCommandRunner(maxConcurrent = 1)) { settings.flyPath }.version() as? FlyCall.Ok)?.value }
            ApplicationManager.getApplication().invokeLater({
                val include = Messages.showYesNoDialog(
                    "Include the Fly target and team names in the report?", "Capability Report",
                    "Include Names", "Leave Out", Messages.getQuestionIcon(),
                ) == Messages.YES
                val capabilities = ProjectManager.getInstance().openProjects.firstOrNull()
                    ?.let { PipeDeckService.getInstance(it).provider.capabilities } ?: ProviderCapabilities(false, false)
                val report = CapabilityReport.build(
                    CapabilityReport.Input(
                        CapabilityReport.pluginVersion(), ApplicationInfo.getInstance().build.asString(),
                        "${SystemInfo.OS_NAME} ${SystemInfo.OS_VERSION} ${SystemInfo.OS_ARCH}", SystemInfo.JAVA_RUNTIME_VERSION,
                        settings, capabilities, fly,
                    ),
                    include,
                )
                CopyPasteManager.getInstance().setContents(StringSelection(report))
                Messages.showInfoMessage("Copied to the clipboard:\n\n$report", "Capability Report")
            }, ModalityState.any())
        }
    }

    override fun apply() {
        tabs.forEachIndexed { i, (title, p) ->
            p.validateAll().firstOrNull { !it.warning }?.let {
                tabbedPane?.selectedIndex = i
                throw ConfigurationException("$title: ${it.message}")
            }
        }
        val connectionBefore = AppSettings.getInstance().state.let { listOf(it.flyPath, it.flyTarget, it.flyTeam) }
        val compactBefore = AppSettings.getInstance().state.let { listOf(it.compactList, it.kubernetesEnabled, it.buildCommandsEnabled, it.concourseApiEnabled) }
        val kubeBefore = AppSettings.getInstance().state.let { listOf(it.kubernetesEnabled, it.kubeContext, it.kubeNamespace) }
        super.apply()
        val connectionAfter = AppSettings.getInstance().state.let { listOf(it.flyPath, it.flyTarget, it.flyTeam) }
        if (connectionAfter != connectionBefore) {
            ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).resetScope() }
        }
        if (AppSettings.getInstance().state.let { listOf(it.compactList, it.kubernetesEnabled, it.buildCommandsEnabled, it.concourseApiEnabled) } != compactBefore) {
            ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).touch() }
        }
        // New namespaces or context: discover now (a no-op when the saved discovery already covers them).
        if (AppSettings.getInstance().state.let { listOf(it.kubernetesEnabled, it.kubeContext, it.kubeNamespace) } != kubeBefore) {
            ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).scanNamespaces() }
        }
    }
}

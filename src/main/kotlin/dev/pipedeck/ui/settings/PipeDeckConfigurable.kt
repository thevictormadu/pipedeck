package dev.pipedeck.ui.settings

import com.intellij.openapi.options.BoundSearchableConfigurable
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
import dev.pipedeck.application.settings.DataSource
import dev.pipedeck.application.settings.DemoScenario
import dev.pipedeck.application.settings.NotificationMode

class PipeDeckConfigurable : BoundSearchableConfigurable("PipeDeck", "dev.pipedeck.settings") {
    private var dataSource: javax.swing.JComboBox<DataSource>? = null

    override fun createPanel(): DialogPanel {
        val s = AppSettings.getInstance().state
        return panel {
            group("Connection") {
                row("Data source:") {
                    comboBox(DataSource.values().toList()).bindItem({ s.dataSource }, { s.dataSource = it ?: DataSource.DEMO })
                        .applyToComponent { renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it.label } }
                        .also { dataSource = it.component }
                }
                FlyConnectionForm(s).build(this, dataSource!!)
            }
            group("Monitoring") {
                row { checkBox("Enable monitoring").bindSelected(s::monitoringEnabled) }
                row("Refresh interval (seconds):") {
                    intTextField(AppSettings.MIN_REFRESH_SECONDS..AppSettings.MAX_REFRESH_SECONDS).bindIntText(s::refreshSeconds)
                        .comment("Between ${AppSettings.MIN_REFRESH_SECONDS} and ${AppSettings.MAX_REFRESH_SECONDS}; a small random jitter is added.")
                }
                row("Notifications:") {
                    comboBox(NotificationMode.values().toList()).bindItem({ s.notificationMode }, { s.notificationMode = it ?: NotificationMode.FAILURES })
                        .applyToComponent { renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it.label } }
                }
                row("Max retained log lines:") { intTextField(1_000..100_000).bindIntText(s::maxRetainedLines) }
                row("Max concurrent live logs:") { intTextField(1..10).bindIntText(s::maxLiveSessions) }
            }
            group("Kubernetes (read-only)") { KubernetesForm(s).build(this) }
            group("Build Actions") {
                row {
                    checkBox("Allow triggering, rerunning and aborting builds").bindSelected(s::buildCommandsEnabled)
                        .comment("Adds Trigger New Build to jobs, and Rerun with Same Inputs / Abort to builds. Each asks for confirmation and runs " +
                            "<code>fly trigger-job</code>, <code>rerun-build</code> or <code>abort-build</code> on that exact job or build.")
                }
            }
            group("AI Summary") { AiSettingsForm(s).build(this) }
            val demoSelected = object : com.intellij.ui.layout.ComponentPredicate() {
                override fun invoke() = dataSource?.selectedItem == DataSource.DEMO
                override fun addListener(listener: (Boolean) -> Unit) = dataSource!!.addActionListener { listener(invoke()) }
            }
            group("Demo mode") {
                row("Scenario:") {
                    comboBox(DemoScenario.values().toList()).bindItem({ s.scenario }, { s.scenario = it ?: DemoScenario.NORMAL })
                        .applyToComponent { renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it.label } }
                        .comment("Simulates loading, empty, partial, stale, authentication and CLI-missing states.")
                }
                row { checkBox("Simulate build activity on each refresh").bindSelected(s::simulateTransitions) }
            }.visibleIf(demoSelected)
            group("Appearance") {
                row { checkBox("Compact pipeline list (one line per pipeline)").bindSelected(s::compactList) }
                row {
                    checkBox("Link source locations in build logs to project files").bindSelected(s::linkSourceLocations)
                        .comment("Only when exactly one existing file in this project matches, e.g. <code>src/App/File.cs:line 42</code>. Applies to newly loaded log lines.")
                }
            }
            group("Diagnostics") {
                row {
                    button("Clear Personal Activity History") {
                        ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).clearActivityHistory() }
                    }
                }
                row("Version:") { label("PipeDeck ${CapabilityReport.pluginVersion()} (job/build monitor beta)") }
                row("Capabilities:") {
                    text("Demo: synthetic data, structured steps. Fly: read-only commands, plus trigger/rerun/abort only when Build Actions are enabled and confirmed; never logs in, syncs or changes pipelines. " +
                        "Fly builds show the full build log; structured steps are not available.", MAX_LINE_LENGTH_WORD_WRAP)
                }
                row {
                    button("Copy Capability Report") { copyReport() }
                        .comment("Versions and enabled features for support requests. Target and team names are included only if you choose.")
                }
            }
        }
    }

    private fun copyReport() {
        val settings = AppSettings.getInstance().state
        ApplicationManager.getApplication().executeOnPooledThread {
            val fly = if (settings.dataSource == DataSource.FLY)
                runBlocking { (FlyCli(ProcessCommandRunner(maxConcurrent = 1)) { settings.flyPath }.version() as? FlyCall.Ok)?.value } else null
            ApplicationManager.getApplication().invokeLater({
                val include = settings.dataSource == DataSource.FLY && Messages.showYesNoDialog(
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
        val before = AppSettings.getInstance().state.scenario
        val connectionBefore = AppSettings.getInstance().state.let { listOf(it.dataSource, it.flyPath, it.flyTarget, it.flyTeam) }
        val compactBefore = AppSettings.getInstance().state.let { listOf(it.compactList, it.kubernetesEnabled, it.buildCommandsEnabled) }
        super.apply()
        val connectionAfter = AppSettings.getInstance().state.let { listOf(it.dataSource, it.flyPath, it.flyTarget, it.flyTeam) }
        if (AppSettings.getInstance().state.scenario != before || connectionAfter != connectionBefore) {
            ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).resetScope() }
        }
        if (AppSettings.getInstance().state.let { listOf(it.compactList, it.kubernetesEnabled, it.buildCommandsEnabled) } != compactBefore) {
            ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).touch() }
        }
    }
}

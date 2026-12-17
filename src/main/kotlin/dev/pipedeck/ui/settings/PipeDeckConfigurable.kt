package dev.pipedeck.ui.settings

import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.*
import dev.pipedeck.application.monitor.PipeDeckService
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
            }
            group("Diagnostics") {
                row {
                    button("Clear Personal Activity History") {
                        ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).clearActivityHistory() }
                    }
                }
                row("Version:") { label("PipeDeck 0.1.0 (Phase 1B in progress)") }
                row("Capabilities:") {
                    text("Demo: synthetic data, structured steps. Fly: read-only commands only; never logs in, syncs or changes pipelines.", MAX_LINE_LENGTH_WORD_WRAP)
                }
            }
        }
    }

    override fun apply() {
        val before = AppSettings.getInstance().state.scenario
        val connectionBefore = AppSettings.getInstance().state.let { listOf(it.dataSource, it.flyPath, it.flyTarget, it.flyTeam) }
        val compactBefore = AppSettings.getInstance().state.compactList
        super.apply()
        val connectionAfter = AppSettings.getInstance().state.let { listOf(it.dataSource, it.flyPath, it.flyTarget, it.flyTeam) }
        if (AppSettings.getInstance().state.scenario != before || connectionAfter != connectionBefore) {
            ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).resetScope() }
        }
        if (AppSettings.getInstance().state.compactList != compactBefore) {
            ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).touch() }
        }
    }
}

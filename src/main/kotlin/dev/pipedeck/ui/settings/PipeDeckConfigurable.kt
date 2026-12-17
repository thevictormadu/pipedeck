package dev.pipedeck.ui.settings

import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.*
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.application.settings.DemoScenario
import dev.pipedeck.application.settings.NotificationMode

class PipeDeckConfigurable : BoundSearchableConfigurable("PipeDeck", "dev.pipedeck.settings") {
    override fun createPanel(): DialogPanel {
        val s = AppSettings.getInstance().state
        return panel {
            group("Connections") {
                row {
                    comment(
                        "PipeDeck currently runs on synthetic demo data only. Fly detection, target selection and live " +
                            "connections arrive in Phase 1B; no network or CLI is used yet.",
                    )
                }
                row("Data source:") { label("Demo (synthetic data)") }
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
                row { checkBox("Subscribe to a pipeline when pinning it").bindSelected(s::subscribeWhenPinning) }
                row("Max retained log lines:") { intTextField(1_000..100_000).bindIntText(s::maxRetainedLines) }
                row("Max concurrent live logs:") { intTextField(1..10).bindIntText(s::maxLiveSessions) }
            }
            group("Demo mode") {
                row("Scenario:") {
                    comboBox(DemoScenario.values().toList()).bindItem({ s.scenario }, { s.scenario = it ?: DemoScenario.NORMAL })
                        .applyToComponent { renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer { it.label } }
                        .comment("Simulates loading, empty, partial, stale, authentication and CLI-missing states.")
                }
                row { checkBox("Simulate build activity on each refresh").bindSelected(s::simulateTransitions) }
            }
            group("Appearance") {
                row { checkBox("Compact pipeline list (one line per pipeline)").bindSelected(s::compactList) }
            }
            group("Diagnostics") {
                row {
                    button("Clear Personal Activity History") {
                        ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).clearActivityHistory() }
                    }
                }
                row("Version:") { label("PipeDeck 0.1.0 (Phase 1A, synthetic data)") }
                row("Capabilities:") { label("Demo provider: structured steps yes, step-level logs no. No network access.") }
            }
        }
    }

    override fun apply() {
        val before = AppSettings.getInstance().state.scenario
        val compactBefore = AppSettings.getInstance().state.compactList
        super.apply()
        if (AppSettings.getInstance().state.scenario != before) {
            ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).resetScope() }
        }
        if (AppSettings.getInstance().state.compactList != compactBefore) {
            ProjectManager.getInstance().openProjects.forEach { PipeDeckService.getInstance(it).touch() }
        }
    }
}

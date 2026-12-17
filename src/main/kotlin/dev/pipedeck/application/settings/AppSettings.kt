package dev.pipedeck.application.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.*

enum class NotificationMode(val label: String) {
    OFF("Off"),
    FAILURES("Failures of subscribed pipelines"),
    ALL("All changes of subscribed pipelines"),
}

enum class DataSource(val label: String) {
    DEMO("Demo (synthetic data)"),
    FLY("Fly CLI"),
}

enum class DemoScenario(val label: String) {
    NORMAL("Normal"),
    SLOW_LOADING("Slow loading"),
    EMPTY_TEAM("Valid empty team"),
    PARTIAL("Partial metadata"),
    OFFLINE_AFTER_FIRST("Goes offline after first refresh (stale data)"),
    AUTH_EXPIRED("Authentication expired"),
    UNAUTHORIZED("Not authorised"),
    CLI_MISSING("Fly CLI missing"),
    INCOMPATIBLE_CLI("Incompatible Fly version"),
    LARGE("Large (1,000 pipelines)"),
}

/** Non-secret, non-roaming application settings. */
@Service(Service.Level.APP)
@State(name = "PipeDeckSettings", storages = [Storage("pipedeck.xml", roamingType = RoamingType.DISABLED)])
class AppSettings : PersistentStateComponent<AppSettings.State> {
    class State {
        var dataSource: DataSource = DataSource.DEMO

        /** Absolute path to fly; empty = detect from PATH and common install locations. */
        var flyPath: String = ""

        /** Saved Fly target alias (from `fly targets`); PipeDeck never creates or changes targets. */
        var flyTarget: String = ""

        /** Concourse teams to show, comma separated; empty = the team the target was logged in with. */
        var flyTeam: String = ""
        var monitoringEnabled: Boolean = true
        var refreshSeconds: Int = 30
        var notificationMode: NotificationMode = NotificationMode.FAILURES
        var maxRetainedLines: Int = 10_000
        var maxLiveSessions: Int = 3
        var scenario: DemoScenario = DemoScenario.NORMAL
        var simulateTransitions: Boolean = true
        var compactList: Boolean = false
        /** Link source locations in build logs to local project files (only exact, unambiguous matches). */
        var linkSourceLocations: Boolean = true

        /** Kubernetes runtime status (read-only kubectl); off until the user turns it on. */
        var kubernetesEnabled: Boolean = false
        /** Absolute path to kubectl; empty = detect from PATH and common install locations. */
        var kubectlPath: String = ""
        /** Last context and namespace checked in settings; only a default for new workload links. */
        var kubeContext: String = ""
        var kubeNamespace: String = ""

        /** Trigger, rerun and abort builds (decision 74); off until the user turns it on. */
        var buildCommandsEnabled: Boolean = false

        /** Summarise logs with the user's own AI CLI (decision 76); off until the user turns it on. */
        var aiEnabled: Boolean = false
        var aiPreset: dev.pipedeck.application.ai.AiPreset = dev.pipedeck.application.ai.AiPreset.COPILOT
        /** Absolute path to the AI CLI; empty = detect the preset's executable. */
        var aiExecutable: String = ""
        /** Model name; empty = the CLI's own default (no model flag). */
        var aiModel: String = ""
        /** Custom preset only: arguments, with `{model}` optional; the prompt always goes on stdin. */
        var aiArgsTemplate: String = ""
    }

    private var state = State()
    override fun getState(): State = state
    override fun loadState(state: State) {
        this.state = state
    }

    companion object {
        const val MIN_REFRESH_SECONDS = 5
        const val MAX_REFRESH_SECONDS = 600
        fun getInstance(): AppSettings = ApplicationManager.getApplication().getService(AppSettings::class.java)
    }
}

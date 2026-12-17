package dev.pipedeck.application.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.*

enum class NotificationMode(val label: String) {
    OFF("Off"),
    FAILURES("Failures of subscribed pipelines"),
    ALL("All changes of subscribed pipelines"),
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
        var monitoringEnabled: Boolean = true
        var refreshSeconds: Int = 30
        var notificationMode: NotificationMode = NotificationMode.FAILURES
        var subscribeWhenPinning: Boolean = true
        var maxRetainedLines: Int = 10_000
        var maxLiveSessions: Int = 3
        var scenario: DemoScenario = DemoScenario.NORMAL
        var simulateTransitions: Boolean = true
        var compactList: Boolean = false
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

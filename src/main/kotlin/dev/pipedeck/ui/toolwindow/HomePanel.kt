package dev.pipedeck.ui.toolwindow

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.domain.model.FailureReason
import dev.pipedeck.ui.common.ConnectionBanner
import dev.pipedeck.ui.common.LoginRequiredPanel
import dev.pipedeck.ui.pipelines.PipelinesPanel
import java.awt.BorderLayout
import java.awt.CardLayout
import javax.swing.JPanel

/** Persistent first tab: the Pipelines list (also the activity inbox when sorted by recently updated). Never closed, so filters and scroll survive tab switches. */
class HomePanel(project: Project) : Disposable {
    val component = JPanel(BorderLayout())
    val pipelines: PipelinesPanel
    private val service = PipeDeckService.getInstance(project)
    private val cards = CardLayout()
    private val center = JPanel(cards)

    /** The user chose to see stale data instead of the sign-in page; reset once the session works again. */
    private var showLastKnown = false

    /** An expired session takes over the whole page until the user signs in or chooses the last known data. */
    private val loginPageShown: Boolean
        get() = service.state.failure?.reason == FailureReason.AUTH_EXPIRED && !showLastKnown

    init {
        pipelines = PipelinesPanel(project)
        Disposer.register(this, pipelines)
        val banner = ConnectionBanner(project, service) { loginPageShown }
        Disposer.register(this, banner)
        val login = LoginRequiredPanel(service) { showLastKnown = true; service.touch() }
        Disposer.register(this, login)
        component.add(banner.component, BorderLayout.NORTH)
        center.add(pipelines.component, LIST)
        center.add(login.component, LOGIN)
        component.add(center, BorderLayout.CENTER)
        service.addListener(this) { sync() }
        sync()
    }

    private fun sync() {
        if (service.state.failure?.reason != FailureReason.AUTH_EXPIRED) showLastKnown = false
        cards.show(center, if (loginPageShown) LOGIN else LIST)
    }

    override fun dispose() {}

    private companion object {
        const val LIST = "list"
        const val LOGIN = "login"
    }
}

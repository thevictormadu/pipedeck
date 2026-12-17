package dev.pipedeck.ui.toolwindow

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBTabbedPane
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.ui.common.ConnectionBanner
import dev.pipedeck.ui.inbox.InboxPanel
import dev.pipedeck.ui.pipelines.PipelinesPanel
import java.awt.BorderLayout
import javax.swing.JPanel

/** Persistent Home content: Inbox, Pipelines, Favourites. Never closed, so filters and scroll survive tab switches. */
class HomePanel(project: Project) : Disposable {
    val component = JPanel(BorderLayout())

    init {
        val service = PipeDeckService.getInstance(project)
        val tabs = JBTabbedPane()
        val inbox = InboxPanel(project)
        val pipelines = PipelinesPanel(project, favouritesView = false)
        val favourites = PipelinesPanel(project, favouritesView = true)
        for (p in listOf(inbox, pipelines, favourites)) Disposer.register(this, p)
        tabs.addTab("Inbox", inbox.component)
        tabs.addTab("Pipelines", pipelines.component)
        tabs.addTab("Favourites", favourites.component)
        val banner = ConnectionBanner(project, service)
        Disposer.register(this, banner)
        component.add(banner.component, BorderLayout.NORTH)
        component.add(tabs, BorderLayout.CENTER)
    }

    override fun dispose() {}
}

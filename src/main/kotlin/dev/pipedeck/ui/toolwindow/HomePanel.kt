package dev.pipedeck.ui.toolwindow

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.ui.common.ConnectionBanner
import dev.pipedeck.ui.pipelines.PipelinesPanel
import java.awt.BorderLayout
import javax.swing.JPanel

/** Persistent first tab: the Pipelines list (also the activity inbox when sorted by recently updated). Never closed, so filters and scroll survive tab switches. */
class HomePanel(project: Project) : Disposable {
    val component = JPanel(BorderLayout())
    val pipelines: PipelinesPanel

    init {
        val service = PipeDeckService.getInstance(project)
        pipelines = PipelinesPanel(project)
        Disposer.register(this, pipelines)
        val banner = ConnectionBanner(project, service)
        Disposer.register(this, banner)
        component.add(banner.component, BorderLayout.NORTH)
        component.add(pipelines.component, BorderLayout.CENTER)
    }

    override fun dispose() {}
}

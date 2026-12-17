package dev.pipedeck.ui.common

import com.intellij.openapi.Disposable
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.monitor.MonitorState
import dev.pipedeck.application.monitor.Phase
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.domain.model.FailureReason
import dev.pipedeck.ui.settings.PipeDeckConfigurable
import java.awt.datatransfer.StringSelection
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.JPanel

/** Explains connection health: loading, failed, stale, partial, paused. Never shows cached data as fresh. */
class ConnectionBanner(private val project: Project, private val service: PipeDeckService) : Disposable {
    val component = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); border = JBUI.Borders.empty(2, 8) }

    init {
        service.addListener(this) { render(service.state) }
        render(service.state)
    }

    private fun row(vararg parts: java.awt.Component): JPanel =
        JPanel(com.intellij.util.ui.WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))).apply {
            isOpaque = false
            parts.forEach { add(it) }
            alignmentX = 0f
        }

    private fun render(s: MonitorState) {
        component.removeAll()
        val demo = JBLabel("Demo mode · synthetic data").apply { foreground = UIUtil.getContextHelpForeground() }
        val fresh = s.lastSuccess?.let { JBLabel("Last refresh ${StatusUi.clock(it)}").apply { foreground = UIUtil.getContextHelpForeground() } }
        component.add(row(*listOfNotNull(demo, fresh, if (s.refreshing) JBLabel(AnimatedIcon.Default.INSTANCE).also { it.toolTipText = "Refreshing" } else null).toTypedArray()))

        val f = s.failure
        when {
            s.phase == Phase.LOADING && f == null ->
                component.add(row(JBLabel("Loading pipelines…", AnimatedIcon.Default.INSTANCE, JBLabel.LEFT)))
            f != null -> {
                val title = if (s.stale) "Showing data from ${StatusUi.clock(s.lastSuccess!!)}. Refresh failed: ${f.reason.title}" else f.reason.title
                component.add(row(wrappedLabel("<html><b>${StringUtil.escapeXmlEntities(title)}</b></html>")))
                component.add(row(wrappedLabel("<html>${StringUtil.escapeXmlEntities(f.message)}</html>")))
                when (f.reason) {
                    FailureReason.AUTH_EXPIRED -> component.add(row(
                        wrappedLabel("Log in again with your approved procedure, for example:"),
                        ActionLink("Copy login example") {
                            CopyPasteManager.getInstance().setContents(StringSelection("fly -t TARGET login -c https://CONCOURSE_URL -n TEAM"))
                        },
                    ))
                    FailureReason.CLI_MISSING, FailureReason.INCOMPATIBLE_CLI -> component.add(row(
                        ActionLink("Open settings") { ShowSettingsUtil.getInstance().showSettingsDialog(project, PipeDeckConfigurable::class.java) },
                    ))
                    else -> {}
                }
                component.add(row(ActionLink("Retry") { service.refreshNow() }))
            }
        }
        if (f == null && s.warnings.isNotEmpty()) {
            component.add(row(wrappedLabel("<html><b>Partial data:</b> ${StringUtil.escapeXmlEntities(s.warnings.joinToString(" "))}</html>")))
        }
        if (s.monitoringPaused) {
            component.add(row(JBLabel("Monitoring paused; data may be out of date."), ActionLink("Resume") { service.setMonitoringPaused(false) }))
        }
        component.revalidate(); component.repaint()
    }

    override fun dispose() {}
}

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
class ConnectionBanner(
    private val project: Project,
    private val service: PipeDeckService,
    /** The full-page sign-in state is explaining the failure, so the banner stays quiet about it. */
    private val loginPageShown: () -> Boolean = { false },
) : Disposable {
    val component = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); border = JBUI.Borders.empty(2, 8) }

    init {
        service.addListener(this) { TokenPaste.onUpdate(service); render(service.state) }
        render(service.state)
    }

    private fun row(vararg parts: java.awt.Component): JPanel =
        JPanel(com.intellij.util.ui.WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))).apply {
            isOpaque = false
            parts.forEach { add(it) }
            alignmentX = 0f
        }

    /** Word-wrapping text (UI DSL label): long messages wrap to the tool window width instead of being cut off. */
    private fun text(html: String): JPanel = com.intellij.ui.dsl.builder.panel {
        row { text(html, com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP).align(com.intellij.ui.dsl.builder.AlignX.FILL) }
    }.apply {
        isOpaque = false
        border = JBUI.Borders.empty(2, 6)
        alignmentX = 0f
    }

    private fun render(s: MonitorState) {
        // Healthy state shows nothing: demo mode is a chip in the list header and the refresh time is in the Refresh tooltip.
        component.removeAll()

        val f = s.failure?.takeUnless { loginPageShown() }
        when {
            s.phase == Phase.LOADING && f == null ->
                component.add(row(JBLabel("Loading pipelines…", AnimatedIcon.Default.INSTANCE, JBLabel.LEFT)))
            f != null -> {
                val title = if (s.stale) "Showing data from ${StatusUi.clock(s.lastSuccess!!)}. Refresh failed: ${f.reason.title}" else f.reason.title
                component.add(text("<b>${StringUtil.escapeXmlEntities(title)}</b>"))
                component.add(text(StringUtil.escapeXmlEntities(f.message)))
                // Logging in only ever starts from an explicit click (decision 58); otherwise the command is shown to copy.
                if (f.reason == FailureReason.AUTH_EXPIRED && service.loginTarget != null) {
                    val login = service.login
                    val paste = ActionLink("Paste Token…") { TokenPaste.start(service) }.apply {
                        toolTipText = "For when the sign-in page shows a token instead of signing you in (e.g. the browser is on another machine)"
                    }
                    component.add(
                        if (login is dev.pipedeck.application.monitor.LoginState.Waiting) row(*listOfNotNull<java.awt.Component>(
                            JBLabel("Waiting for the browser sign-in…", AnimatedIcon.Default.INSTANCE, JBLabel.LEFT),
                            paste.takeIf { login.url != null },
                            login.url?.let { url -> ActionLink("Copy sign-in link") { CopyPasteManager.getInstance().setContents(StringSelection(url)) } },
                            ActionLink("Cancel") { service.cancelLogin() },
                        ).toTypedArray()) else row(ActionLink("Log In with Browser…") { service.startLogin() }, paste),
                    )
                    (service.pasteError ?: (login as? dev.pipedeck.application.monitor.LoginState.Failed)?.message)?.let {
                        component.add(text("<span style='color:${com.intellij.ui.ColorUtil.toHtmlColor(com.intellij.ui.JBColor.RED)}'>${StringUtil.escapeXmlEntities(it)}</span>"))
                    }
                }
                f.hint?.let { hint ->
                    val label = if (f.reason == FailureReason.AUTH_EXPIRED) "Run in a terminal:" else "To check, run:"
                    component.add(row(
                        JBLabel(label),
                        JBLabel(hint).apply { font = com.intellij.util.ui.JBFont.create(java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, font.size)); setCopyable(true) },
                        ActionLink("Copy") { CopyPasteManager.getInstance().setContents(StringSelection(hint)) },
                    ))
                }
                if (f.reason in SETTINGS_FIXABLE) component.add(row(
                    ActionLink("Open settings") { ShowSettingsUtil.getInstance().showSettingsDialog(project, PipeDeckConfigurable::class.java) },
                ))
                component.add(row(ActionLink("Retry") { service.refreshNow() }))
            }
        }
        if (f == null && s.restored) {
            component.add(row(JBLabel(
                "Last known status from ${StatusUi.clock(s.lastSuccess!!)} (previous session). Refreshing…",
                AnimatedIcon.Default.INSTANCE, JBLabel.LEFT,
            )))
        }
        if (f == null && s.warnings.isNotEmpty()) {
            component.add(text("<b>Partial data:</b> ${StringUtil.escapeXmlEntities(s.warnings.joinToString(" "))}"))
        }
        if (s.monitoringPaused) {
            component.add(row(JBLabel("Monitoring paused; data may be out of date."), ActionLink("Resume") { service.setMonitoringPaused(false) }))
        }
        component.isVisible = component.componentCount > 0
        component.revalidate(); component.repaint()
    }

    override fun dispose() {}

    private companion object {
        val SETTINGS_FIXABLE = setOf(FailureReason.CLI_MISSING, FailureReason.INCOMPATIBLE_CLI, FailureReason.TARGET_MISSING, FailureReason.UNAUTHORIZED)
    }
}

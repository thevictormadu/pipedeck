package dev.pipedeck.ui.common

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.Disposable
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.monitor.LoginState
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.infrastructure.fly.FlyLogin
import java.awt.Component
import java.awt.FlowLayout
import java.awt.GridBagLayout
import java.awt.datatransfer.StringSelection
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Full-page "sign in" state shown instead of the pipeline list when the Fly session has expired. Logging in is
 * started only by the button (decision 58); everything else is the same read-only information as the banner.
 */
class LoginRequiredPanel(private val service: PipeDeckService, private val onShowLastKnown: () -> Unit) : Disposable {
    private val content = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); isOpaque = false }
    val component = JPanel(GridBagLayout()).apply {
        background = UIUtil.getListBackground()
        border = JBUI.Borders.empty(24)
        add(content)
    }

    private var renderedWidth = -1

    init {
        service.addListener(this) { render() }
        // Text wraps to the panel width, so re-render when the tool window is resized.
        component.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) { if (textWidth() != renderedWidth) render() }
        })
        render()
    }

    private fun textWidth() = if (component.width <= 0) 340 else (component.width - JBUI.scale(110)).coerceIn(JBUI.scale(160), JBUI.scale(380))

    private fun centered(c: javax.swing.JComponent) = c.apply { alignmentX = Component.CENTER_ALIGNMENT }

    private fun text(html: String, muted: Boolean = false) = centered(
        JBLabel("<html><div style='text-align:center;width:${renderedWidth}px'>$html</div></html>").apply {
            horizontalAlignment = SwingConstants.CENTER
            if (muted) foreground = UIUtil.getContextHelpForeground()
        },
    )

    private fun row(vararg parts: Component) = centered(JPanel(FlowLayout(FlowLayout.CENTER, JBUI.scale(12), 0)).apply {
        isOpaque = false
        parts.forEach { add(it) }
    })

    private fun gap(h: Int) = javax.swing.Box.createVerticalStrut(JBUI.scale(h))

    fun render() {
        content.removeAll()
        renderedWidth = textWidth()
        val s = service.state
        val target = service.loginTarget
        val login = service.login
        val name = StringUtil.escapeXmlEntities(target ?: "this target")

        content.add(centered(JBLabel(IconUtil.scale(AllIcons.Ide.Readonly, null, 3f))))
        content.add(gap(16))
        content.add(centered(JBLabel("Sign in to Concourse").apply { font = JBFont.h1().asBold() }))
        content.add(gap(8))
        content.add(text("Your Fly session for <b>$name</b> has expired. Sign in again to keep monitoring your pipelines."))
        s.lastSuccess?.takeIf { s.pipelines.isNotEmpty() }?.let {
            content.add(gap(4))
            content.add(text("Last successful refresh at ${StatusUi.clock(it)}.", muted = true))
        }
        content.add(gap(20))

        when (login) {
            is LoginState.Waiting -> {
                content.add(centered(JBLabel("Waiting for you to finish signing in in your browser…", AnimatedIcon.Default.INSTANCE, JBLabel.CENTER)))
                content.add(gap(10))
                val links = mutableListOf<Component>()
                login.url?.let { url ->
                    links += ActionLink("Open sign-in page again") { BrowserUtil.browse(url) }
                    links += ActionLink("Copy sign-in link") { CopyPasteManager.getInstance().setContents(StringSelection(url)) }
                }
                links += ActionLink("Cancel") { service.cancelLogin() }
                content.add(row(*links.toTypedArray()))
                if (login.url != null) {
                    content.add(gap(16))
                    content.add(text("If the page shows a token instead of signing you in (for example, the browser is on another machine), copy it and paste it here.", muted = true))
                    content.add(gap(6))
                    content.add(row(ActionLink("Paste Token…") { pasteToken() }))
                }
                pasteError?.let {
                    content.add(gap(8))
                    content.add(text(StringUtil.escapeXmlEntities(it)).apply { foreground = JBColor.RED })
                }
            }
            else -> {
                pasteError = null
                if (login is LoginState.Failed) {
                    content.add(text(StringUtil.escapeXmlEntities(login.message)).apply { foreground = JBColor.RED })
                    content.add(gap(10))
                }
                val button = JButton(if (login is LoginState.Failed) "Try Again" else "Log In with Browser").apply {
                    putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
                    isEnabled = target != null
                    addActionListener { service.startLogin() }
                }
                content.add(centered(button))
                content.add(gap(10))
                val command = target?.let { FlyLogin.args(it).dropLast(1).joinToString(" ", prefix = "fly ") }
                content.add(text(
                    if (command != null) "Runs <code>${StringUtil.escapeXmlEntities(command)}</code>. Fly opens your browser and saves the session; your password never passes through PipeDeck."
                    else "Signing in is not available in demo mode.",
                    muted = true,
                ))
                content.add(gap(14))
                val links = mutableListOf<Component>()
                command?.let { c -> links += ActionLink("Copy command") { CopyPasteManager.getInstance().setContents(StringSelection(c)) } }
                links += ActionLink("Retry") { service.refreshNow() }
                if (s.pipelines.isNotEmpty()) links += ActionLink("Show last known status") { onShowLastKnown() }
                content.add(row(*links.toTypedArray()))
            }
        }
        content.revalidate(); content.repaint()
    }

    private var pasteError: String? = null

    /** Asks for the token shown on the sign-in page and hands it to the waiting Fly process (decision 108). */
    private fun pasteToken() {
        val dialog = PasteTokenDialog(service.loginTarget ?: "this target")
        if (!dialog.showAndGet()) { dialog.clear(); return }
        val token = dialog.takeToken()
        pasteError = null
        render()
        com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
            val error = service.submitToken(token)
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                pasteError = error
                render()
            }
        }
    }

    override fun dispose() {}
}

package dev.pipedeck.ui.common

import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.infrastructure.fly.FlyLogin
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** Masked field for the token Concourse shows when the browser could not hand it to Fly. The token is never stored. */
class PasteTokenDialog(target: String) : DialogWrapper(false) {
    private val field = JBPasswordField().apply { columns = 36 }
    private val help = JBLabel(
        "<html>Paste the token from the Concourse sign-in page for <b>${com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(target)}</b>.<br>" +
            "PipeDeck passes it to the waiting <code>fly login</code> on this machine; Fly checks it and saves the session.<br>" +
            "PipeDeck does not keep, log or show it.</html>",
    ).apply { foreground = UIUtil.getContextHelpForeground() }

    init {
        title = "Paste Concourse Token"
        setOKButtonText("Sign In")
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        add(JBLabel("Token:"), BorderLayout.WEST)
        add(field, BorderLayout.CENTER)
        add(help, BorderLayout.SOUTH)
    }

    override fun getPreferredFocusedComponent() = field

    override fun doValidate(): ValidationInfo? {
        val chars = field.password
        try {
            return if (FlyLogin.normalizeToken(chars) == null)
                ValidationInfo("Paste the whole token (\"Bearer …\" or just the value).", field)
            else null
        } finally {
            chars.fill('\u0000')
        }
    }

    /** The pasted characters; the field is cleared. The caller clears the returned array. */
    fun takeToken(): CharArray = field.password.also { clear() }

    fun clear() { field.text = "" }
}

package dev.pipedeck.ui.common

import com.intellij.openapi.application.ApplicationManager
import dev.pipedeck.application.monitor.LoginState
import dev.pipedeck.application.monitor.PipeDeckService

/**
 * "Paste Token…" (decision 108). Fly must be waiting for the sign-in, so when it is not, this starts it (Fly opens the
 * browser as usual) and asks for the token as soon as Fly has printed its address.
 */
object TokenPaste {
    fun start(service: PipeDeckService) {
        if ((service.login as? LoginState.Waiting)?.url != null) { ask(service); return }
        service.pasteWhenReady = true
        service.startLogin()
    }

    /** Called on every service update; opens the dialog once if [start] is waiting for Fly's address. */
    fun onUpdate(service: PipeDeckService) {
        if (!service.pasteWhenReady) return
        val login = service.login
        if (login !is LoginState.Waiting) { service.pasteWhenReady = false; return }
        if (login.url == null) return
        service.pasteWhenReady = false
        ApplicationManager.getApplication().invokeLater { ask(service) }
    }

    private fun ask(service: PipeDeckService) {
        val dialog = PasteTokenDialog(service.loginTarget ?: "this target")
        if (!dialog.showAndGet()) { dialog.clear(); return }
        val token = dialog.takeToken()
        service.setPasteError(null)
        ApplicationManager.getApplication().executeOnPooledThread { service.setPasteError(service.submitToken(token)) }
    }
}

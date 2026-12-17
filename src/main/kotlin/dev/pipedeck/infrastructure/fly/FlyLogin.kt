package dev.pipedeck.infrastructure.fly

import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.StreamEvent
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration

/**
 * The single exception to the read-only Fly allowlist (decision 58): `fly -t TARGET login -b`, started only by an
 * explicit user click. Fly opens the browser on the target's own sign-in page and saves the session itself; PipeDeck
 * passes no credentials, never reads the saved token and shows nothing from Fly's output except the sign-in URL.
 * Stdin is /dev/null, so Fly can never prompt for a pasted token. Bounded by [timeout] and cancellable.
 */
class FlyLogin(
    private val runner: CommandRunner,
    private val executable: () -> FlyExecutable.Resolution,
    private val timeout: Duration = Duration.ofMinutes(5),
) {
    sealed interface Outcome {
        data object Success : Outcome
        data class Failed(val message: String) : Outcome
        data object TimedOut : Outcome
    }

    /** [onUrl] receives the sign-in page URL (for "open again") as soon as Fly prints it. */
    suspend fun login(target: String, onUrl: (String) -> Unit): Outcome {
        if (!validTarget(target)) return Outcome.Failed("Invalid target name.")
        val exe = when (val r = executable()) {
            is FlyExecutable.Resolution.Found -> r.path
            is FlyExecutable.Resolution.NotFound -> return Outcome.Failed(r.message)
        }
        val out = StringBuilder()
        var urlSent = false
        var result: Outcome? = null
        val finished = withTimeoutOrNull(timeout.toMillis()) {
            runner.stream(CommandSpec(exe, args(target), timeout = Duration.ZERO, maxStderrBytes = 16 * 1024)).collect { e ->
                when (e) {
                    is StreamEvent.Output -> {
                        if (out.length < MAX_SCAN) out.append(e.text)
                        if (!urlSent) signInUrl(out)?.let { urlSent = true; onUrl(it) }
                    }
                    is StreamEvent.Exited -> result =
                        if (e.exitCode == 0) Outcome.Success
                        else Outcome.Failed(failureMessage(e.stderr, target))
                    is StreamEvent.LaunchFailed -> result = Outcome.Failed(e.message)
                }
            }
            true
        }
        return if (finished == null) Outcome.TimedOut else result ?: Outcome.Failed("Fly stopped unexpectedly.")
    }

    companion object {
        private const val MAX_SCAN = 16 * 1024
        private val URL = Regex("""https?://\S+""")

        fun args(target: String) = listOf("-t", target, "login", "-b")

        fun validTarget(target: String) = target.isNotBlank() && !target.startsWith("-") && target.none { it.isWhitespace() || it.isISOControl() }

        /** Fly prints the page to open; only http(s) URLs carrying fly's callback port are accepted. */
        fun signInUrl(output: CharSequence): String? =
            URL.findAll(output).map { it.value.trimEnd('.', ',', ')') }.firstOrNull { "fly_port=" in it }

        /** A short, safe reason. Fly's stderr is classified, never shown verbatim. */
        fun failureMessage(stderr: String, target: String): String {
            val t = stderr.lowercase()
            return when {
                "unknown target" in t || "no target" in t -> "Fly has no target named \"$target\"."
                "connection refused" in t || "no such host" in t || "timeout" in t || "network" in t ->
                    "Could not reach the Concourse server for \"$target\"."
                "x509" in t || "certificate" in t -> "The server certificate for \"$target\" was not trusted."
                else -> "Fly could not complete the login."
            }
        }
    }
}

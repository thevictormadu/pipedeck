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
 *
 * When the browser cannot reach Fly's localhost callback (browser on another machine, a proxy or extension blocking
 * localhost), Concourse shows the token on its page instead. [deliverToken] hands a pasted token to the waiting Fly
 * process exactly as the browser would: an HTTP POST to Fly's own callback on 127.0.0.1 (decision 108). Fly verifies it
 * against the team and saves it; PipeDeck keeps no copy.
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

    sealed interface Delivery {
        /** [shape] describes what was sent without revealing it, e.g. "Bearer + 812 characters". */
        data class Sent(val shape: String) : Delivery
        data class Rejected(val message: String) : Delivery
    }

    /** Sends [pasted] to the Fly process waiting at [signInUrl]'s `fly_port`. The token is never logged or kept. */
    fun deliverToken(signInUrl: String, pasted: CharArray): Delivery {
        val port = callbackPort(signInUrl) ?: return Delivery.Rejected("Fly's sign-in address has no callback port.")
        val token = normalizeToken(pasted) ?: return Delivery.Rejected("That does not look like a Concourse token. Copy the whole token from the sign-in page.")
        return try {
            val body = "token=" + java.net.URLEncoder.encode(token, Charsets.UTF_8)
            val client = java.net.http.HttpClient.newBuilder()
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                .proxy(java.net.ProxySelector.of(null))
                .connectTimeout(Duration.ofSeconds(3)).build()
            val request = java.net.http.HttpRequest.newBuilder(java.net.URI("http", null, LOOPBACK, port, "/", null, null))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build()
            val status = client.send(request, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode()
            if (status in 200..399) Delivery.Sent(shape(token)) else Delivery.Rejected("Fly did not accept the token (HTTP $status).")
        } catch (e: java.io.IOException) {
            Delivery.Rejected("Fly is no longer waiting for a token. Start the sign-in again.")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); Delivery.Rejected("Cancelled.")
        }
    }

    companion object {
        private const val MAX_SCAN = 16 * 1024
        private const val LOOPBACK = "127.0.0.1"
        private const val MAX_TOKEN = 16 * 1024
        private val TOKEN_TYPE = Regex("[A-Za-z][A-Za-z0-9_-]{0,31}")

        fun shape(token: String): String {
            val (type, value) = token.split(' ', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            return "$type + ${value.length} characters"
        }

        /** The `fly_port` of a sign-in URL that Fly printed; only a plain port number is accepted. */
        fun callbackPort(signInUrl: String): Int? =
            Regex("""[?&]fly_port=(\d{1,5})(?:&|$)""").find(signInUrl)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..65535 }

        /**
         * "TYPE VALUE" as Fly expects. A bare value (what most copy buttons give) becomes "Bearer VALUE"; surrounding
         * whitespace and quotes are dropped. Null when it cannot be a token (empty, inner spaces, control characters, too long).
         */
        fun normalizeToken(pasted: CharArray): String? {
            val t = String(pasted).trim().trim('"', '\'').trim()
            if (t.isEmpty() || t.length > MAX_TOKEN || t.any { it.isISOControl() }) return null
            var parts = t.split(Regex("\\s+"))
            // "Bearer Bearer VALUE" (type typed in front of a copied "Bearer VALUE"): keep one type.
            while (parts.size > 2 && parts[0].equals(parts[1], ignoreCase = true) && TOKEN_TYPE.matches(parts[0])) parts = parts.drop(1)
            return when {
                parts.size == 1 -> "Bearer ${parts[0]}"
                parts.size == 2 && TOKEN_TYPE.matches(parts[0]) ->
                    (if (parts[0].equals("bearer", ignoreCase = true)) "Bearer" else parts[0]) + " " + parts[1]
                else -> null
            }
        }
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
                "not authorized" in t || "unauthorized" in t || "401" in t || "forbidden" in t ->
                    "Concourse did not accept the session. If you pasted a token, it may be expired or from another server."
                else -> "Fly could not complete the login."
            }
        }
    }
}

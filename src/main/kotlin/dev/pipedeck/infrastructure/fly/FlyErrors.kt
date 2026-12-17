package dev.pipedeck.infrastructure.fly

import dev.pipedeck.domain.model.FailureReason
import dev.pipedeck.infrastructure.cli.CommandResult

/** A typed Fly failure; [hint] is a copyable command for the user (never run by PipeDeck). */
data class FlyFailure(val reason: FailureReason, val message: String, val hint: String? = null)

/**
 * Interprets Fly 8.x output. Messages were captured from real runs (see docs/fly-capability.md); anything else is
 * reported as an unexpected error with the sanitised first diagnostic line, never as an empty success.
 */
object FlyErrors {
    /**
     * Removes the version-mismatch warning Fly prints on every networked command when client and server differ.
     * It is advice, not an error, and it suggests `fly sync`, which PipeDeck must never run.
     */
    fun diagnostics(stderr: String): String {
        // Fly names itself by the path it was run with, e.g. "/opt/homebrew/bin/fly -t x sync".
        val lines = stderr.replace(Regex("""\u001B\[[0-9;]*[A-Za-z]"""), "").replace("\r", "").lines()
        val out = mutableListOf<String>()
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            if (l.trim() == "WARNING:" ) { i++; continue }
            if (l.contains("is out of sync with the target") || l.trim().startsWith("to sync up, run")) { i++; continue }
            if (Regex("""^\s*(\S*[/\\])?fly(\.exe)? -t \S+ sync\s*$""").matches(l)) { i++; continue }
            out += l
            i++
        }
        return out.joinToString("\n").trim()
    }

    fun classify(result: CommandResult, target: String): FlyFailure? = when (result) {
        is CommandResult.LaunchFailed -> FlyFailure(FailureReason.CLI_MISSING, "Could not run fly: ${sanitize(result.message)}")
        is CommandResult.TimedOut -> FlyFailure(FailureReason.TIMEOUT, "fly did not answer within ${result.elapsed.seconds}s")
        is CommandResult.OutputLimitExceeded -> FlyFailure(FailureReason.UNKNOWN, "fly returned more than ${result.limitBytes / (1024 * 1024)} MB; the response was ignored")
        is CommandResult.Exited -> if (result.exitCode == 0) null else classifyText(diagnostics(result.stderr), target)
    }

    fun classifyText(text: String, target: String): FlyFailure {
        val t = text.lowercase()
        val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        return when {
            "unknown target" in t -> FlyFailure(FailureReason.TARGET_MISSING, "Fly target \"$target\" does not exist", "fly targets")
            "not authorized" in t || "unauthorized" in t -> FlyFailure(FailureReason.AUTH_EXPIRED, "Not logged in to \"$target\", or the token expired", "fly -t $target login")
            "forbidden" in t -> FlyFailure(FailureReason.UNAUTHORIZED, "Your account cannot see this team or pipeline")
            "x509:" in t || "certificate" in t -> FlyFailure(FailureReason.OFFLINE, "TLS certificate problem talking to \"$target\": ${sanitize(first)}")
            "could not reach the concourse server" in t || "connection refused" in t || "no such host" in t ||
                "i/o timeout" in t || "network is unreachable" in t -> FlyFailure(FailureReason.OFFLINE, "Cannot reach the Concourse server for \"$target\"")
            else -> FlyFailure(FailureReason.UNKNOWN, sanitize(first).ifEmpty { "fly failed without a message" })
        }
    }

    private val URL = Regex("""(https?://)(?:[^/@\s]+@)?([^/\s?#"]+)[^\s"]*""")
    private val BEARER = Regex("""(?i)(bearer|token)\s+\S+""")

    /** Keeps scheme and host only (drops userinfo, paths and query strings) and hides tokens; caps the length. */
    fun sanitize(text: String): String =
        BEARER.replace(URL.replace(text) { "${it.groupValues[1]}${it.groupValues[2]}" }, "$1 <redacted>").take(300)
}

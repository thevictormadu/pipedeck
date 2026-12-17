package dev.pipedeck.infrastructure.fly

import dev.pipedeck.domain.ports.LogEvent
import dev.pipedeck.infrastructure.cli.StreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Turns a `fly watch -b ID` process stream into log events. The exit code is not a build status (a failed build
 * exits 201): any exit without a diagnostic on stderr is a complete log. A diagnostic (expired login, network loss)
 * makes the log unavailable when nothing was received, or disconnected after partial output.
 */
object FlyLogs {
    private val NOT_RETRYABLE = setOf(
        dev.pipedeck.domain.model.FailureReason.AUTH_EXPIRED, dev.pipedeck.domain.model.FailureReason.UNAUTHORIZED,
        dev.pipedeck.domain.model.FailureReason.TARGET_MISSING, dev.pipedeck.domain.model.FailureReason.CLI_MISSING,
    )

    fun events(stream: Flow<StreamEvent>, target: String): Flow<LogEvent> = flow {
        var received = false
        stream.collect { e ->
            when (e) {
                is StreamEvent.Output -> { received = received || e.text.isNotEmpty(); emit(LogEvent.Chunk(e.text)) }
                is StreamEvent.LaunchFailed -> emit(LogEvent.Unavailable("Could not run fly: ${FlyErrors.sanitize(e.message)}", retryable = false))
                is StreamEvent.Exited -> {
                    val diagnostic = FlyErrors.diagnostics(e.stderr)
                    if (diagnostic.isBlank()) emit(LogEvent.Completed)
                    else {
                        val f = FlyErrors.classifyText(diagnostic, target)
                        val text = "${f.reason.title}: ${f.message}" + (f.hint?.let { ". Run: $it" } ?: "")
                        val retryable = f.reason !in NOT_RETRYABLE
                        emit(if (received) LogEvent.Disconnected(text, retryable) else LogEvent.Unavailable(text, retryable))
                    }
                }
            }
        }
    }
}

package dev.pipedeck.infrastructure.fly

import dev.pipedeck.domain.model.FailureReason
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import java.time.Duration

sealed interface FlyCall<out T> {
    data class Ok<T>(val value: T) : FlyCall<T>
    data class Failed(val failure: FlyFailure) : FlyCall<Nothing>
}

/**
 * Read-only Fly commands. Every networked call names its target explicitly; PipeDeck never runs `login`, `sync`
 * or any command that changes targets or pipelines.
 */
class FlyCli(private val runner: CommandRunner, private val pathOverride: () -> String?) {

    fun executable(): FlyExecutable.Resolution = FlyExecutable.resolve(pathOverride())

    /** Local only: reads the saved target list (no network). */
    suspend fun targets(): FlyCall<List<FlyTarget>> =
        call(listOf("targets", "--print-table-headers"), target = "", timeout = Duration.ofSeconds(10)) { out ->
            FlyParsers.targets(out)
        }

    suspend fun userinfo(target: String): FlyCall<FlyUser> =
        call(listOf("-t", target, "userinfo", "--json"), target) { FlyParsers.userinfo(it) }

    suspend fun version(): FlyCall<String> =
        call(listOf("--version"), target = "", timeout = Duration.ofSeconds(10)) { it.trim().takeIf { v -> v.matches(Regex("""\d+\.\d+\.\d+.*""")) } }

    /** Un-timed text stream (e.g. `fly watch`); cancelling the flow kills the process. */
    fun stream(args: List<String>): kotlinx.coroutines.flow.Flow<dev.pipedeck.infrastructure.cli.StreamEvent> =
        if (!ReadOnly.allows(args)) kotlinx.coroutines.flow.flowOf(dev.pipedeck.infrastructure.cli.StreamEvent.LaunchFailed(ReadOnly.message(args)))
        else when (val r = executable()) {
            is FlyExecutable.Resolution.Found -> runner.stream(CommandSpec(r.path, args, timeout = Duration.ZERO))
            is FlyExecutable.Resolution.NotFound ->
                kotlinx.coroutines.flow.flowOf(dev.pipedeck.infrastructure.cli.StreamEvent.LaunchFailed(r.message))
        }

    internal suspend fun <T> call(
        args: List<String>,
        target: String,
        timeout: Duration = Duration.ofSeconds(20),
        maxBytes: Int = 8 * 1024 * 1024,
        parse: (String) -> T?,
    ): FlyCall<T> {
        if (!ReadOnly.allows(args)) return FlyCall.Failed(FlyFailure(FailureReason.UNKNOWN, ReadOnly.message(args)))
        val exe = when (val r = executable()) {
            is FlyExecutable.Resolution.Found -> r.path
            is FlyExecutable.Resolution.NotFound -> return FlyCall.Failed(
                FlyFailure(FailureReason.CLI_MISSING, r.message),
            )
        }
        val result = runner.run(CommandSpec(exe, args, timeout = timeout, maxStdoutBytes = maxBytes))
        FlyErrors.classify(result, target)?.let { return FlyCall.Failed(it) }
        val text = (result as CommandResult.Exited).stdoutText
        return parse(text)?.let { FlyCall.Ok(it) } ?: FlyCall.Failed(
            FlyFailure(FailureReason.INCOMPATIBLE_CLI, "Unrecognised output from 'fly ${args.firstOrNull { !it.startsWith("-") && it != target }}'. This Fly version may not be supported."),
        )
    }
}

/**
 * The only Fly subcommands PipeDeck may run. All are read-only; `curl` is excluded because it puts the bearer token
 * in curl's process arguments (decision 47). Checked before any process starts.
 */
internal object ReadOnly {
    val SUBCOMMANDS = setOf("targets", "userinfo", "pipelines", "builds", "jobs", "watch", "resources", "resource-versions")

    fun subcommand(args: List<String>): String? {
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "-t" || a == "--target" -> i += 2
                a.startsWith("-") -> return null
                else -> return a
            }
        }
        return null
    }

    fun allows(args: List<String>): Boolean =
        args == listOf("--version") || subcommand(args) in SUBCOMMANDS

    fun message(args: List<String>) =
        "PipeDeck only runs read-only Fly commands; refused 'fly ${subcommand(args) ?: args.firstOrNull().orEmpty()}'."
}

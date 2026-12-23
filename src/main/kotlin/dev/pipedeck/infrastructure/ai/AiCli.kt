package dev.pipedeck.infrastructure.ai

import dev.pipedeck.application.ai.AiCommand
import dev.pipedeck.application.ai.AiPreset
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.Executables
import dev.pipedeck.infrastructure.cli.StreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** Settings needed to run one summary; a snapshot so a settings change mid-run does not matter. */
data class AiConfig(val preset: AiPreset, val executable: String, val model: String, val argsTemplate: String) {
    val modelLabel: String get() = model.trim().ifEmpty { "CLI default" }
}

sealed interface AiEvent {
    data class Text(val text: String) : AiEvent
    data object Done : AiEvent
    data class Failed(val message: String, val hint: String? = null) : AiEvent
}

/**
 * Runs the user's AI CLI once (decision 76): prompt on stdin (never argv), an empty private temp directory as the
 * working directory (deleted afterwards), the preset's no-tools flags, a timeout, no retry, nothing stored.
 */
class AiCli(
    private val runner: CommandRunner,
    private val resolve: (String, String?) -> Executables.Resolution = { n, o -> Executables.resolve(n, o) },
    private val timeout: Duration = Duration.ofSeconds(120),
) {
    fun resolveExecutable(config: AiConfig): Executables.Resolution {
        val name = config.preset.executable
        if (config.preset == AiPreset.CUSTOM && config.executable.isBlank()) return Executables.Resolution.NotFound("Set the AI command path in Settings › PipeDeck › AI Summary")
        return resolve(name, config.executable.takeIf { it.isNotBlank() })
    }

    /** Script CLIs (`#!/usr/bin/env node`) need their interpreter, which an IDE started from the Dock may not have on PATH. */
    private fun env(exe: Path): Map<String, String> {
        val bin = listOfNotNull(exe.parent?.toString()) + Executables.commonDirs() + System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
        return mapOf("PATH" to bin.filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator), "NO_COLOR" to "1")
    }

    /** First line of `--version`, for the settings page; runs nothing else. */
    suspend fun version(exe: Path): String? {
        val r = runner.run(CommandSpec(exe, listOf("--version"), timeout = Duration.ofSeconds(10), maxStdoutBytes = 16 * 1024, env = env(exe)))
        return (r as? dev.pipedeck.infrastructure.cli.CommandResult.Exited)?.takeIf { it.exitCode == 0 }
            ?.stdoutText?.lines()?.firstOrNull { it.isNotBlank() }?.trim()?.take(120)
    }

    suspend fun models(config: AiConfig): List<String> {
        val args = when (config.preset) {
            AiPreset.CODEX -> listOf("debug", "models")
            AiPreset.COPILOT -> listOf("--acp", "--disable-builtin-mcps", "--no-custom-instructions", "--no-auto-update", "--available-tools=")
            AiPreset.GEMINI -> listOf("--acp")
            AiPreset.CLAUDE -> listOf("-p", "--verbose", "--input-format", "stream-json", "--output-format", "stream-json",
                "--no-session-persistence", "--tools", "", "--strict-mcp-config")
            AiPreset.CUSTOM -> return emptyList()
        }
        val executable = (resolveExecutable(config) as? Executables.Resolution.Found)?.path ?: return emptyList()
        val dir = Files.createTempDirectory("pipedeck-models-")
        try {
            val spec = CommandSpec(executable, args, timeout = Duration.ofSeconds(15), env = env(executable), workingDir = dir)
            if (config.preset == AiPreset.CODEX) {
                val result = runner.run(spec) as? dev.pipedeck.infrastructure.cli.CommandResult.Exited ?: return emptyList()
                return if (result.exitCode == 0) ModelCatalog.parse(config.preset, result.stdoutText) else emptyList()
            }
            return ModelCatalog.handshake(spec, config.preset)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    fun spec(exe: Path, config: AiConfig, prompt: String, workDir: Path): CommandSpec {
        return CommandSpec(
            executable = exe,
            args = AiCommand.args(config.preset, config.model, config.argsTemplate),
            timeout = timeout,
            maxStdoutBytes = 512 * 1024,
            maxStderrBytes = 32 * 1024,
            env = env(exe),
            stdin = prompt.toByteArray(Charsets.UTF_8),
            workingDir = workDir,
        )
    }

    fun run(config: AiConfig, prompt: String): Flow<AiEvent> = flow {
        if (!AiCommand.validModel(config.model)) { emit(AiEvent.Failed("The model name \"${config.model}\" is not valid.")); return@flow }
        val exe = when (val r = resolveExecutable(config)) {
            is Executables.Resolution.Found -> r.path
            is Executables.Resolution.NotFound -> { emit(AiEvent.Failed(r.message, "Set the executable in Settings › PipeDeck › AI Summary.")); return@flow }
        }
        val dir = Files.createTempDirectory("pipedeck-ai-")
        try {
            var any = false
            var finished = false
            val completed = withTimeoutOrNull(timeout.toMillis()) {
                runner.stream(spec(exe, config, prompt, dir)).collect { e ->
                    when (e) {
                        is StreamEvent.Output -> if (e.text.isNotEmpty()) { any = any || e.text.isNotBlank(); emit(AiEvent.Text(e.text)) }
                        is StreamEvent.LaunchFailed -> { finished = true; emit(AiEvent.Failed("Could not start ${exe.fileName}: ${e.message}")) }
                        is StreamEvent.Exited -> {
                            finished = true
                            emit(when {
                                e.exitCode != 0 -> failure(config, e.exitCode, e.stderr)
                                !any -> AiEvent.Failed("${exe.fileName} returned an empty answer.", e.stderr.trim().takeLast(500).ifEmpty { null })
                                else -> AiEvent.Done
                            })
                        }
                    }
                }
                true
            }
            if (completed == null) emit(AiEvent.Failed("${exe.fileName} did not answer within ${timeout.seconds} s and was stopped."))
            else if (!finished) emit(AiEvent.Failed("${exe.fileName} stopped without an exit status."))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    companion object {
        private val AUTH = Regex("(?i)(not (logged|signed) in|log ?in|authenticat|unauthori[sz]ed|401|403|token (is )?(missing|expired|invalid)|no (valid )?credentials)")
        private val MODEL = Regex("(?i)model .*(not available|not found|unknown|invalid|unsupported)")

        fun failure(config: AiConfig, exit: Int, stderr: String): AiEvent.Failed {
            val detail = stderr.lines().map { it.trim() }.filter { it.isNotEmpty() }.takeLast(6).joinToString("\n").take(800)
            val hint = when {
                MODEL.containsMatchIn(stderr) -> "Check the model name, or leave it empty to use the CLI default."
                AUTH.containsMatchIn(stderr) -> loginHint(config.preset)
                else -> null
            }
            return AiEvent.Failed("The AI CLI exited with code $exit.${if (detail.isNotEmpty()) "\n$detail" else ""}", hint)
        }

        fun loginHint(preset: AiPreset): String = when (preset) {
            AiPreset.COPILOT -> "Sign in with `copilot` then `/login` in a terminal."
            AiPreset.CLAUDE -> "Sign in by running `claude` in a terminal."
            AiPreset.GEMINI -> "Sign in by running `gemini` in a terminal."
            AiPreset.CODEX -> "Sign in with `codex login` in a terminal."
            AiPreset.CUSTOM -> "Check that the command is signed in."
        }
    }
}

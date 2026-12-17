package dev.pipedeck.infrastructure.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * One CLI invocation: an absolute executable and an explicit argv list. Never passed through a shell, so arguments
 * (pipeline names, instance variables) are not interpreted.
 */
data class CommandSpec(
    val executable: Path,
    val args: List<String>,
    val timeout: Duration = Duration.ofSeconds(20),
    val maxStdoutBytes: Int = 8 * 1024 * 1024,
    val maxStderrBytes: Int = 64 * 1024,
    val env: Map<String, String> = emptyMap(),
    /** Written to the process's stdin, which is then closed; null means stdin is closed from the start. */
    val stdin: ByteArray? = null,
    /** Working directory; null inherits the IDE's. */
    val workingDir: Path? = null,
) {
    /** For diagnostics: the command without its arguments' values beyond the subcommand. */
    override fun toString() = "${executable.fileName} ${args.take(3).joinToString(" ")}${if (args.size > 3) " …" else ""}"
}

sealed interface CommandResult {
    val elapsed: Duration

    data class Exited(val exitCode: Int, val stdout: ByteArray, val stderr: String, override val elapsed: Duration) : CommandResult {
        val stdoutText: String get() = String(stdout, StandardCharsets.UTF_8)
        override fun equals(other: Any?) = this === other
        override fun hashCode() = System.identityHashCode(this)
    }

    data class TimedOut(val stderr: String, override val elapsed: Duration) : CommandResult
    data class OutputLimitExceeded(val limitBytes: Int, override val elapsed: Duration) : CommandResult
    data class LaunchFailed(val message: String, override val elapsed: Duration = Duration.ZERO) : CommandResult
}

sealed interface StreamEvent {
    /** Decoded stdout text; may end mid-line. */
    data class Output(val text: String) : StreamEvent
    data class Exited(val exitCode: Int, val stderr: String) : StreamEvent
    data class LaunchFailed(val message: String) : StreamEvent
}

interface CommandRunner {
    suspend fun run(spec: CommandSpec): CommandResult

    /** Long-running output (e.g. `fly watch`): no execution timeout; cancelling the collector kills the process. */
    fun stream(spec: CommandSpec): Flow<StreamEvent>
}

/**
 * Plain [ProcessBuilder] runner. Bounded concurrency for metadata commands and, separately, for streams; stdout and
 * stderr are drained concurrently with byte limits; timeouts and cancellation terminate the whole process tree.
 * Stdin is closed (or carries only [CommandSpec.stdin] and is then closed) so a CLI can never wait on a credential prompt.
 */
class ProcessCommandRunner(maxConcurrent: Int = 3, maxStreams: Int = 3) : CommandRunner {
    private val permits = Semaphore(maxConcurrent)
    private val streamPermits = Semaphore(maxStreams)

    override suspend fun run(spec: CommandSpec): CommandResult = permits.withPermit {
        withContext(Dispatchers.IO) { execute(spec) }
    }

    private suspend fun execute(spec: CommandSpec): CommandResult = coroutineScope {
        val started = System.nanoTime()
        fun elapsed() = Duration.ofNanos(System.nanoTime() - started)
        val process = try {
            start(spec)
        } catch (e: IOException) {
            return@coroutineScope CommandResult.LaunchFailed(e.message ?: "Could not start ${spec.executable}", elapsed())
        }
        try {
            val out = async(Dispatchers.IO) { drain(process.inputStream, spec.maxStdoutBytes) }
            val err = async(Dispatchers.IO) { drain(process.errorStream, spec.maxStderrBytes) }
            val exit = withTimeoutOrNull(spec.timeout.toMillis()) {
                // Stop early when stdout overflows instead of buffering an unbounded response.
                while (!process.waitFor(50, TimeUnit.MILLISECONDS)) {
                    yield()
                    if (out.isCompleted && out.await().overflowed) return@withTimeoutOrNull null
                }
                process.exitValue()
            }
            if (exit == null) {
                killTree(process)
                val stdout = out.await()
                return@coroutineScope if (stdout.overflowed) CommandResult.OutputLimitExceeded(spec.maxStdoutBytes, elapsed())
                else CommandResult.TimedOut(err.await().text(), elapsed())
            }
            val stdout = out.await()
            if (stdout.overflowed) return@coroutineScope CommandResult.OutputLimitExceeded(spec.maxStdoutBytes, elapsed())
            CommandResult.Exited(exit, stdout.bytes, err.await().text(), elapsed())
        } catch (e: CancellationException) {
            killTree(process)
            throw e
        } finally {
            if (process.isAlive) killTree(process)
        }
    }

    override fun stream(spec: CommandSpec): Flow<StreamEvent> = flow {
        streamPermits.withPermit {
            val process = try {
                start(spec)
            } catch (e: IOException) {
                emit(StreamEvent.LaunchFailed(e.message ?: "Could not start ${spec.executable}")); return@withPermit
            }
            coroutineScope {
                val err = async(Dispatchers.IO) { drain(process.errorStream, spec.maxStderrBytes) }
                // A blocked stdout read ignores cancellation; killing the process on cancel is what unblocks it.
                val killer = launch(Dispatchers.IO) {
                    try { awaitCancellation() } finally { if (process.isAlive) killTree(process) }
                }
                // Kill before leaving the scope: the stderr drain only finishes once the process is gone.
                try {
                    // A Reader decodes UTF-8 across chunk boundaries, so multi-byte characters are never split.
                    val reader = InputStreamReader(process.inputStream, StandardCharsets.UTF_8)
                    val buf = CharArray(8192)
                    while (true) {
                        val n = runInterruptible { reader.read(buf) }
                        if (n < 0) break
                        if (n > 0) emit(StreamEvent.Output(String(buf, 0, n)))
                    }
                    val code = runInterruptible { process.waitFor() }
                    emit(StreamEvent.Exited(code, err.await().text()))
                } finally {
                    if (process.isAlive) killTree(process)
                    killer.cancel()
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun start(spec: CommandSpec): Process {
        val process = ProcessBuilder(listOf(spec.executable.toString()) + spec.args)
            .redirectInput(if (spec.stdin == null) ProcessBuilder.Redirect.from(File(if (isWindows) "NUL" else "/dev/null")) else ProcessBuilder.Redirect.PIPE)
            .apply { environment().putAll(spec.env); spec.workingDir?.let { directory(it.toFile()) } }
            .start()
        spec.stdin?.let { bytes ->
            // A separate thread so a CLI that reads slowly can never block the output drains (pipe buffers are small).
            Thread({
                try { process.outputStream.use { it.write(bytes) } } catch (_: IOException) { /* process exited early */ }
            }, "PipeDeck stdin ${spec.executable.fileName}").apply { isDaemon = true }.start()
        }
        return process
    }

    private class Drained(val bytes: ByteArray, val overflowed: Boolean) {
        fun text() = String(bytes, StandardCharsets.UTF_8)
    }

    /** Reads to EOF keeping at most [limit] bytes; stops reading at the limit (the caller then kills the process). */
    private fun drain(input: InputStream, limit: Int): Drained {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        input.use {
            while (true) {
                val n = try { it.read(buf) } catch (_: IOException) { -1 }
                if (n < 0) break
                val room = limit - out.size()
                if (n > room) {
                    out.write(buf, 0, room)
                    return Drained(out.toByteArray(), true)
                }
                out.write(buf, 0, n)
            }
        }
        return Drained(out.toByteArray(), false)
    }

    companion object {
        private val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

        /** Terminates the process and its descendants: politely first, then forcibly. */
        fun killTree(process: Process) {
            val children = process.descendants().toList()
            children.forEach { it.destroy() }
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            children.filter { it.isAlive }.forEach { it.destroyForcibly() }
        }
    }
}

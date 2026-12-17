package dev.pipedeck

import dev.pipedeck.domain.model.FailureReason
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.infrastructure.fly.FlyErrors
import dev.pipedeck.infrastructure.fly.FlyExecutable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class CommandRunnerTest {
    private lateinit var dir: Path
    private val runner = ProcessCommandRunner()

    @Before fun setUp() {
        assumeFalse("fake executables are shell scripts", System.getProperty("os.name").startsWith("Windows"))
        dir = Files.createTempDirectory("pipedeck-cli")
    }

    private fun script(name: String, body: String): Path =
        dir.resolve(name).also { Files.writeString(it, "#!/bin/sh\n$body\n"); it.toFile().setExecutable(true) }

    private fun pidAlive(pidFile: Path): Boolean {
        val pid = Files.readString(pidFile).trim().toLong()
        return ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
    }

    @Test fun argumentsArePassedLiterallyAndStreamsAreSeparate() = runBlocking {
        val fake = script("fly", """for a in "$@"; do echo "[${'$'}a]"; done; echo "diag" >&2; exit 3""")
        val tricky = "web/phase:ci,pr:40; rm -rf ${'$'}HOME `id` \$(whoami)"
        val r = runner.run(CommandSpec(fake, listOf("jobs", "-p", tricky))) as CommandResult.Exited
        assertEquals(3, r.exitCode)
        assertEquals("[jobs]\n[-p]\n[$tricky]\n", r.stdoutText)
        assertEquals("diag\n", r.stderr)
    }

    @Test fun timeoutKillsTheProcessTree() = runBlocking {
        val pid = dir.resolve("child.pid")
        val fake = script("fly", "sleep 30 & echo $! > $pid; wait")
        val r = runner.run(CommandSpec(fake, emptyList(), timeout = Duration.ofMillis(400)))
        assertTrue(r is CommandResult.TimedOut)
        assertTrue("returned promptly", r.elapsed < Duration.ofSeconds(5))
        Thread.sleep(200)
        assertFalse("child process killed", pidAlive(pid))
    }

    @Test fun cancellingTheCallerKillsTheProcess() = runBlocking {
        val pid = dir.resolve("self.pid")
        val fake = script("fly", "echo $$ > $pid; exec sleep 30")
        val job = launch { runner.run(CommandSpec(fake, emptyList(), timeout = Duration.ofSeconds(60))) }
        withTimeout(5_000) { while (!Files.exists(pid) || Files.size(pid) == 0L) delay(20) }
        job.cancel(); job.join()
        Thread.sleep(200)
        assertFalse(pidAlive(pid))
    }

    @Test fun oversizedOutputIsRejectedNotBuffered() = runBlocking {
        val fake = script("fly", "yes aaaaaaaaaaaaaaaa")
        val r = runner.run(CommandSpec(fake, emptyList(), maxStdoutBytes = 64 * 1024, timeout = Duration.ofSeconds(10)))
        assertTrue(r.toString(), r is CommandResult.OutputLimitExceeded)
    }

    @Test fun missingExecutableIsALaunchFailure() = runBlocking {
        val r = runner.run(CommandSpec(dir.resolve("nope"), emptyList()))
        assertEquals(FailureReason.CLI_MISSING, FlyErrors.classify(r, "t")!!.reason)
    }

    @Test fun streamEmitsOutputThenExitAndCancelStopsIt() = runBlocking {
        val fake = script("fly", "printf 'caf\\303\\251\\r\\nfailed\\r\\n'; echo oops >&2; exit 201")
        val events = runner.stream(CommandSpec(fake, emptyList())).toList()
        assertEquals("café\r\nfailed\r\n", events.filterIsInstance<StreamEvent.Output>().joinToString("") { it.text })
        assertEquals(StreamEvent.Exited(201, "oops\n"), events.last())

        val pid = dir.resolve("watch.pid")
        val endless = script("watch", "echo $$ > $pid; while true; do echo line; sleep 0.05; done")
        withTimeout(5_000) { runner.stream(CommandSpec(endless, emptyList())).first() }
        Thread.sleep(200)
        assertFalse("collector stopping kills the watcher", pidAlive(pid))
    }

    @Test fun flyMessagesAreClassifiedAndVersionWarningIgnored() {
        val warning = "WARNING:\n\nfly version (8.3.1) is out of sync with the target (8.3.4). to sync up, run the following:\n\n    fly -t runway sync\n\n"
        fun c(stderr: String) = FlyErrors.classify(CommandResult.Exited(1, ByteArray(0), stderr, Duration.ZERO), "runway")!!
        assertNull(FlyErrors.classify(CommandResult.Exited(0, ByteArray(0), warning, Duration.ZERO), "runway"))
        assertEquals("", FlyErrors.diagnostics(warning))
        // fly watch names itself by the absolute path it was run with, with CRLF line ends.
        assertEquals("", FlyErrors.diagnostics(warning.replace("    fly ", "    /opt/homebrew/bin/fly ").replace("\n", "\r\n")))
        assertEquals("", FlyErrors.diagnostics(warning.replace("    fly ", "    C:\\tools\\fly.exe ")))
        assertEquals(FailureReason.TARGET_MISSING, c("error: unknown target: runway\n").reason)
        c(warning + "not authorized. run the following to log in:\n    fly -t runway login\n").let {
            assertEquals(FailureReason.AUTH_EXPIRED, it.reason)
            assertEquals("fly -t runway login", it.hint)
        }
        assertEquals(FailureReason.OFFLINE, c("could not reach the Concourse server called runway:\n\n    Get \"http://127.0.0.1:9/api/v1/info\": dial tcp 127.0.0.1:9: connect: connection refused\n").reason)
        val unknown = c("boom at https://user:secret@ci.example.invalid/api/v1/x?token=abc with Bearer abc.def\n")
        assertEquals(FailureReason.UNKNOWN, unknown.reason)
        assertFalse(unknown.message, "secret" in unknown.message || "abc" in unknown.message)
        assertTrue(unknown.message, "https://ci.example.invalid" in unknown.message)
    }

    @Test fun executableResolutionPrefersOverrideAndSkipsRelativePathEntries() {
        val bin = Files.createDirectories(dir.resolve("bin"))
        val fly = script("bin/fly", "exit 0")
        assertEquals(FlyExecutable.Resolution.Found(fly, false), FlyExecutable.resolve(null, ".:$bin", home = dir.toString(), windows = false))
        assertEquals(FlyExecutable.Resolution.Found(fly, true), FlyExecutable.resolve(fly.toString(), "", home = dir.toString(), windows = false))
        assertTrue(FlyExecutable.resolve("fly", "", home = dir.toString(), windows = false) is FlyExecutable.Resolution.NotFound)
        assertTrue(FlyExecutable.resolve(dir.resolve("missing").toString(), "$bin", home = dir.toString(), windows = false) is FlyExecutable.Resolution.NotFound)
    }
}

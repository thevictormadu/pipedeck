package dev.pipedeck

import dev.pipedeck.domain.model.*
import dev.pipedeck.domain.ports.LogEvent
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.fly.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * End to end through real processes: a fake `fly` shell script answers from the synthetic fixtures, in a mode chosen
 * per test (healthy, expired login, offline, malformed, oversized). Covers the runner, error classification,
 * parsing and the provider together, and records every argv to prove nothing but read-only commands ran.
 */
class FakeFlyTest {
    private lateinit var dir: Path
    private lateinit var fly: Path
    private val now = Instant.ofEpochSecond(1765901000)

    @Before fun setUp() {
        assumeFalse("fake fly is a shell script", System.getProperty("os.name").startsWith("Windows"))
        dir = Files.createTempDirectory("pipedeck-fakefly")
        listOf("targets.txt", "userinfo.json", "pipelines.json", "builds.json", "jobs.json").forEach {
            Files.writeString(dir.resolve(it), javaClass.getResource("/fly/8.3/$it")!!.readText())
        }
        fly = dir.resolve("fly")
        Files.writeString(fly, """
            |#!/bin/sh
            |D='$dir'
            |echo "$*" >> "${'$'}D/calls"
            |MODE=$(cat "${'$'}D/mode" 2>/dev/null)
            |warn() { printf 'WARNING:\n\nfly version (8.3.1) is out of sync with the target (8.3.4). to sync up, run the following:\n\n    fly -t ci-main sync\n\n' >&2; }
            |case "$*" in *targets*) cat "${'$'}D/targets.txt"; exit 0;; esac
            |warn
            |case "${'$'}MODE" in
            |  auth) printf 'not authorized. run the following to log in:\n\n    fly -t ci-main login\n' >&2; exit 1;;
            |  offline) echo "could not reach the Concourse server called ci-main:" >&2; echo "dial tcp: connect: connection refused" >&2; exit 1;;
            |esac
            |case "$*" in
            |  *userinfo*) cat "${'$'}D/userinfo.json";;
            |  *pipelines*) case "${'$'}MODE" in
            |      malformed) echo '<html>proxy error</html>';;
            |      huge) head -c 9000000 /dev/zero | tr '\0' ' ';;
            |      *) cat "${'$'}D/pipelines.json";;
            |    esac;;
            |  *" builds "*) cat "${'$'}D/builds.json";;
            |  *" jobs "*) case "$*" in *'checkout-api/phase:"ci" '*) cat "${'$'}D/jobs.json";; *) echo '[]';; esac;;
            |  *" watch "*) printf 'initializing\r\n\033[31mFAIL\033[0m pkg/b\r\nfailed\r\n'; exit 201;;
            |  *) echo "unexpected: $*" >&2; exit 2;;
            |esac
            |""".trimMargin())
        fly.toFile().setExecutable(true)
    }

    private fun mode(m: String) = Files.writeString(dir.resolve("mode"), m)
    private fun calls() = dir.resolve("calls").takeIf(Files::exists)?.let(Files::readAllLines).orEmpty()

    private fun provider(): FlyCiProvider {
        val cli = FlyCli(ProcessCommandRunner()) { fly.toString() }
        return FlyCiProvider(cli, FlyConnection(cli) { now }, { "ci-main" }, { "" }) { now }
    }

    private fun failure(m: String): CiResult.Failure<*> = runBlocking { mode(m); provider().pipelines() as CiResult.Failure }

    @Test fun healthyListingAndLogs() = runBlocking {
        mode("ok")
        val p = provider()
        val snaps = (p.pipelines() as CiResult.Success).data
        assertEquals(4, snaps.size)
        assertEquals(BuildStatus.RUNNING, PipelineSummary.of(snaps[0]).primary)

        val failed = snaps[0].jobs.single { it.key.name == "tests" }.lastCompleted!!
        val events = p.logs(failed.key).events.toList()
        assertEquals(LogEvent.Completed, events.last())
        assertTrue(events.filterIsInstance<LogEvent.Chunk>().joinToString("") { it.text }.contains("pkg/b"))

        val subcommands = calls().map { line -> line.split(" ").first { it in setOf("targets", "userinfo", "pipelines", "builds", "jobs", "watch") } }.toSet()
        assertEquals(setOf("targets", "userinfo", "pipelines", "builds", "jobs", "watch"), subcommands)
        assertTrue(calls().none { "sync" in it.split(" ") || "login" in it.split(" ") })
    }

    @Test fun expiredLoginGivesCommandToRun() {
        val f = failure("auth")
        assertEquals(FailureReason.AUTH_EXPIRED, f.reason)
        assertEquals("fly -t ci-main login", f.hint)
    }

    @Test fun offlineIsNotAnEmptySuccess() {
        assertEquals(FailureReason.OFFLINE, failure("offline").reason)
    }

    @Test fun malformedOutputIsIncompatibleCli() {
        val f = failure("malformed")
        assertEquals(FailureReason.INCOMPATIBLE_CLI, f.reason)
        assertFalse("raw output is not echoed", "proxy" in f.message)
    }

    @Test fun oversizedOutputIsRejected() {
        val f = failure("huge")
        assertTrue(f.message, "MB" in f.message)
    }

    @Test fun missingExecutable() = runBlocking {
        val cli = FlyCli(ProcessCommandRunner()) { dir.resolve("no-such-fly").toString() }
        val f = FlyCiProvider(cli, FlyConnection(cli) { now }, { "ci-main" }, { "" }) { now }.pipelines() as CiResult.Failure
        assertEquals(FailureReason.CLI_MISSING, f.reason)
    }
}

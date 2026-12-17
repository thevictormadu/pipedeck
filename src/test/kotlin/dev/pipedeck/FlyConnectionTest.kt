package dev.pipedeck

import dev.pipedeck.domain.model.CiResult
import dev.pipedeck.domain.model.FailureReason
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.infrastructure.fly.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

class FlyConnectionTest {
    private fun fixture(name: String) = javaClass.getResource("/fly/8.3/$name")!!.readText()
    private val now = Instant.parse("2026-12-17T12:00:00Z")

    /** Answers by subcommand; records every argv so tests can assert what was (not) run. */
    private class FakeRunner(val answers: Map<String, CommandResult>) : CommandRunner {
        val calls = mutableListOf<List<String>>()
        override suspend fun run(spec: CommandSpec): CommandResult {
            calls += spec.args
            val sub = spec.args.first { it in answers }
            return answers.getValue(sub)
        }
        override fun stream(spec: CommandSpec): Flow<StreamEvent> = emptyFlow()
    }

    private fun ok(out: String) = CommandResult.Exited(0, out.toByteArray(), "", Duration.ZERO)
    private fun err(stderr: String) = CommandResult.Exited(1, ByteArray(0), stderr, Duration.ZERO)

    private val fakeFly = Files.createTempFile("fly", "").also { it.toFile().setExecutable(true) }.toString()

    private fun connection(runner: FakeRunner) = FlyConnection(FlyCli(runner) { fakeFly }) { now }

    @Test fun onlyReadOnlyFlyCommandsAreLaunched() = runBlocking {
        val runner = FakeRunner(mapOf("--version" to ok("8.3.1")))
        val cli = FlyCli(runner) { fakeFly }
        for (args in listOf(
            listOf("-t", "x", "curl", "/api/v1/builds/1/events"), listOf("-t", "x", "login"), listOf("-t", "x", "sync"),
            listOf("-t", "x", "trigger-job", "-j", "p/j"), listOf("-t", "x", "set-pipeline"), listOf("-t", "x", "--team", "pipelines"),
            listOf("-t", "pipelines", "destroy-pipeline"), emptyList(),
        )) {
            val r = cli.call(args, "x") { it }
            assertTrue("$args", r is FlyCall.Failed && "read-only" in r.failure.message)
        }
        assertTrue(runner.calls.isEmpty())
        assertEquals(setOf("targets", "userinfo", "pipelines", "builds", "jobs", "watch", "resources", "resource-versions"), ReadOnly.SUBCOMMANDS)
        assertTrue(ReadOnly.allows(listOf("-t", "pipelines", "builds", "--json")))
        assertTrue(cli.version() is FlyCall.Ok)
    }

    @Test fun errorsAndReportsAreRedacted() {
        val raw = "error: Get \"https://user:pw@ci.example.com/api/v1/teams/x?token=abc\": Authorization: Bearer eyJsecret Token abc123"
        val clean = FlyErrors.sanitize(raw)
        assertTrue(clean, "https://ci.example.com" in clean)
        for (secret in listOf("user:pw", "/api/v1", "eyJsecret", "abc123", "token=abc")) assertFalse(secret, secret in clean)

        val settings = dev.pipedeck.application.settings.AppSettings.State().apply {
            dataSource = dev.pipedeck.application.settings.DataSource.FLY
            flyTarget = "corp-target"; flyTeam = "team-a, team-b"; flyPath = "/Users/someone/bin/fly"
        }
        val input = dev.pipedeck.application.diagnostics.CapabilityReport.Input(
            "0.1.0", "RD-262.1", "Mac OS X", "25", settings, dev.pipedeck.domain.ports.ProviderCapabilities(false, false), "8.3.1",
        )
        val safe = dev.pipedeck.application.diagnostics.CapabilityReport.build(input, includeIdentities = false)
        for (identity in listOf("corp-target", "team-a", "someone")) assertFalse(identity, identity in safe)
        assertTrue(safe, "Teams: 2 selected" in safe && "8.3.1" in safe && "Structured steps: no" in safe)
        val full = dev.pipedeck.application.diagnostics.CapabilityReport.build(input, includeIdentities = true)
        assertTrue(full, "corp-target" in full && "team-a, team-b" in full)
    }

    @Test fun targetsTableIsParsedByHeaderOffsets() {
        val t = FlyParsers.targets(fixture("targets.txt"))!!
        assertEquals(listOf("ci-main", "old-target", "local"), t.map { it.name })
        assertEquals("team-b", t[1].team)
        assertEquals(Instant.parse("2026-12-17T15:43:26Z"), t[0].expiry)
        assertNull("n/a expiry is unknown, not expired", t[2].expiry)
        assertFalse(t[0].expired(now)); assertTrue(t[1].expired(now)); assertFalse(t[2].expired(now))
        assertNull("unknown layout is rejected", FlyParsers.targets("alias  url\nx  y\n"))
        assertEquals(emptyList<FlyTarget>(), FlyParsers.targets("name  url  team  expiry\n"))
    }

    @Test fun userinfoParsesTeams() {
        val u = FlyParsers.userinfo(fixture("userinfo.json"))!!
        assertEquals("example", u.userName)
        assertEquals(setOf("team-a", "team-b"), u.teams.keys)
        assertTrue(u.canSee("team-a")); assertFalse(u.canSee("team-z"))
        assertNull(FlyParsers.userinfo("not json"))
    }

    @Test fun connectedUsesTargetTeamByDefault() = runBlocking {
        val r = FakeRunner(mapOf("targets" to ok(fixture("targets.txt")), "userinfo" to ok(fixture("userinfo.json"))))
        val scope = (connection(r).check("ci-main", "") as FlyCall.Ok).value
        assertEquals(listOf("team-a"), scope.teams)
        assertEquals(listOf("-t", "ci-main", "userinfo", "--json"), r.calls.last())
        assertTrue("only read-only commands", r.calls.flatten().none { it in setOf("login", "sync", "set-pipeline") })
    }

    @Test fun severalTeamsAreParsedAndVerified() = runBlocking {
        assertEquals(listOf("a", "b"), parseTeams(" a, ,b,a "))
        val r = FakeRunner(mapOf("targets" to ok(fixture("targets.txt")), "userinfo" to ok(fixture("userinfo.json"))))
        val scope = (connection(r).check("ci-main", "team-b, team-a") as FlyCall.Ok).value
        assertEquals(listOf("team-b", "team-a"), scope.teams)
        assertEquals(listOf("--team", "team-b"), scope.teamFlag("team-b"))
        assertEquals(emptyList<String>(), scope.teamFlag("team-a"))
    }

    @Test fun failuresAreTypedWithCopyableHints() = runBlocking {
        val targets = ok(fixture("targets.txt"))
        fun check(target: String, team: String = "", userinfo: CommandResult = ok(fixture("userinfo.json"))): Pair<FlyFailure, FakeRunner> {
            val r = FakeRunner(mapOf("targets" to targets, "userinfo" to userinfo))
            return (runBlocking { connection(r).check(target, team) } as FlyCall.Failed).failure to r
        }
        assertEquals(FailureReason.TARGET_MISSING, check("").first.reason)
        assertEquals(FailureReason.TARGET_MISSING, check("nope").first.reason)

        val (expired, r) = check("old-target")
        assertEquals(FailureReason.AUTH_EXPIRED, expired.reason)
        assertEquals("fly -t old-target login", expired.hint)
        assertTrue("known-expired token makes no network call", r.calls.none { "userinfo" in it })

        val (rejected, _) = check("ci-main", userinfo = err("not authorized. run the following to log in:\n    fly -t ci-main login\n"))
        assertEquals(FailureReason.AUTH_EXPIRED, rejected.reason)
        assertEquals("fly -t ci-main login", rejected.hint)

        val notMember = check("ci-main", team = "team-a, team-z, team-y").first
        assertEquals(FailureReason.UNAUTHORIZED, notMember.reason)
        assertTrue(notMember.message, "\"team-z\", \"team-y\"" in notMember.message && "team-a\"" !in notMember.message)
        assertEquals(FailureReason.OFFLINE, check("ci-main", userinfo = err("could not reach the Concourse server called ci-main:\n dial tcp: connection refused\n")).first.reason)
        assertEquals(FailureReason.INCOMPATIBLE_CLI, check("ci-main", userinfo = ok("<html>")).first.reason)
    }

    @Test fun missingExecutableAndProviderMapping() = runBlocking {
        val cli = FlyCli(FakeRunner(emptyMap())) { "/definitely/not/here/fly" }
        val f = (FlyConnection(cli).check("ci-main", "") as FlyCall.Failed).failure
        assertEquals(FailureReason.CLI_MISSING, f.reason)

        val r = FakeRunner(mapOf("targets" to ok(fixture("targets.txt")), "userinfo" to ok(fixture("userinfo.json"))))
        val provider = FlyCiProvider(FlyCli(r) { fakeFly }, connection(r), { "old-target" }, { "" })
        val failure = provider.pipelines() as CiResult.Failure
        assertEquals(FailureReason.AUTH_EXPIRED, failure.reason)
        assertEquals("fly -t old-target login", failure.hint)
    }
}

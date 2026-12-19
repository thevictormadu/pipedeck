package dev.pipedeck

import dev.pipedeck.domain.model.*
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.infrastructure.fly.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import dev.pipedeck.domain.ports.LogEvent
import dev.pipedeck.domain.ports.LogMode
import dev.pipedeck.domain.ports.BuildCommand
import dev.pipedeck.domain.ports.PipelineCommand
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

class FlyListingTest {
    private fun fixture(name: String) = javaClass.getResource("/fly/8.3/$name")!!.readText()
    private val now = Instant.ofEpochSecond(1765901000)
    private val server = "https://ci.example.invalid"

    private fun pipelines() = FlyJson.pipelines(fixture("pipelines.json"))!!.items
    private fun feed() = FlyJson.builds(fixture("builds.json"))!!.items
    private fun jobs() = FlyJson.jobs(fixture("jobs.json"))!!.items

    @Test fun concourseLinksUseTheVerifiedRouteAndNeverGuess() {
        val server = "https://prod.runway.example"
        val p = PipelineKey("concourse", server, "cp-olympus", "1", "argus_argus-consumer", mapOf("phase" to JsonScalar.Str("et")))
        val b = BuildKey(JobKey(p, "extended_tests"), "9001", "310")
        // As printed by Concourse in the build log.
        assertEquals("$server/teams/cp-olympus/pipelines/argus_argus-consumer/jobs/extended_tests/builds/310?vars.phase=%22et%22", ConcourseLinks.build(b))
        assertEquals("$server/teams/cp-olympus/pipelines/argus_argus-consumer?vars.phase=%22et%22", ConcourseLinks.pipeline(p))
        val multi = p.copy(instanceVars = mapOf("pr" to JsonScalar.Num("12"), "phase" to JsonScalar.Str("ci x")))
        assertEquals("$server/teams/cp-olympus/pipelines/argus_argus-consumer?vars.phase=%22ci%20x%22&vars.pr=12", ConcourseLinks.pipeline(multi))
        assertEquals("$server/teams/cp-olympus/pipelines/plain/jobs/a%2Fb", ConcourseLinks.job(JobKey(p.copy(name = "plain", instanceVars = emptyMap()), "a/b")))
        assertNull("demo", ConcourseLinks.pipeline(p.copy(provider = "demo")))
        assertNull("no web server", ConcourseLinks.pipeline(p.copy(serverIdentity = "demo-server-1")))
        assertNull("dotted var = nested path", ConcourseLinks.pipeline(p.copy(instanceVars = mapOf("a.b" to JsonScalar.Str("x")))))
        assertNull("nested value", ConcourseLinks.pipeline(p.copy(instanceVars = mapOf("cfg" to JsonScalar.Str("{\"a\":1}")))))
    }

    @Test fun parsersKeepTypesAndRejectUnknownShapes() {
        val p = pipelines()
        assertEquals(4, p.size)
        assertEquals(mapOf("phase" to JsonScalar.Str("ci"), "pr" to JsonScalar.Str("40")), p[1].instanceVars)
        assertTrue(p[2].paused)
        assertEquals(listOf("ci" to listOf("build", "tests")), p[0].groups)
        assertEquals(Instant.ofEpochSecond(1765900000), p[0].lastUpdated)

        val check = feed().single { it.id == 70005L }
        assertNull("resource check builds have no job", check.jobName)
        assertNull(feed().single { it.id == 70011L }.start)

        val j = jobs()
        assertEquals(70010L, j[1].next!!.id); assertEquals(70002L, j[1].finished!!.id); assertNull(j[2].finished)

        val typed = FlyJson.pipelines("""[{"id":1,"name":"x","instance_vars":{"n":3,"b":true,"o":{"k":"v"}}}]""")!!.items[0]
        assertEquals(JsonScalar.Num("3"), typed.instanceVars["n"])
        assertEquals(JsonScalar.Bool(true), typed.instanceVars["b"])
        assertEquals(JsonScalar.Str("""{"k":"v"}"""), typed.instanceVars["o"])

        assertEquals(0, FlyJson.builds("null")!!.items.size)
        assertNull(FlyJson.builds("""{"error":"x"}"""))
        assertNull(FlyJson.builds("not json"))
        val partial = FlyJson.builds("""[{"id":1,"name":"1","status":"failed","job_name":"a"},{"name":"broken"}]""")!!
        assertEquals(1, partial.items.size); assertEquals(1, partial.skipped)
    }

    @Test fun refsQuoteValuesAndServerIsCanonical() {
        assertEquals("reports", FlyRefs.pipeline("reports", emptyMap()))
        assertEquals("""checkout-api/phase:"ci",pr:"40"""", FlyRefs.pipeline(pipelines()[1].name, pipelines()[1].instanceVars))
        assertEquals("p/b:true,n:3", FlyRefs.pipeline("p", mapOf("n" to JsonScalar.Num("3"), "b" to JsonScalar.Bool(true))))
        assertEquals("""p/"a b":"x"""", FlyRefs.pipeline("p", mapOf("a b" to JsonScalar.Str("x"))))
        val job = JobKey(FlySnapshots.key(server, pipelines()[0]), "tests")
        assertEquals("""checkout-api/phase:"ci"/tests""", FlyRefs.job(job))
        assertEquals("https://old.example.invalid", FlyRefs.server("HTTPS://Old.Example.invalid:443/"))
        assertEquals("http://127.0.0.1:8080", FlyRefs.server("http://127.0.0.1:8080"))
    }

    @Test fun exactJobsGiveCompleteSnapshot() {
        val p = FlySnapshots.pipeline(server, pipelines()[0], feed().filter { it.pipelineId == 101L }, jobs(), now)
        assertTrue(p.jobsComplete)
        assertEquals(listOf("build", "tests", "lint"), p.jobs.map { it.key.name })
        val tests = p.jobs[1]
        assertEquals(BuildStatus.RUNNING, tests.latest!!.status); assertEquals("13", tests.latest!!.key.number)
        assertEquals(BuildStatus.FAILED, tests.lastCompleted!!.status)
        assertEquals(listOf("ci"), tests.groups)
        assertNull(p.jobs[2].latest)
        assertEquals("101", p.key.pipelineId); assertEquals("concourse", p.key.provider)
        assertEquals(BuildStatus.RUNNING, PipelineSummary.of(p).primary)
    }

    @Test fun feedOnlySnapshotIsIncompleteAndCompletedStatusWins() {
        val p101 = pipelines()[0]
        val done = feed().single { it.id == 70010L }.copy(status = "succeeded", end = Instant.ofEpochSecond(1765900900))
        val snap = FlySnapshots.pipeline(server, p101, feed().filter { it.pipelineId == 101L } + done, null, now)
        assertFalse(snap.jobsComplete)
        assertEquals("only jobs seen in the feed; check builds ignored", listOf("tests"), snap.jobs.map { it.key.name })
        assertEquals(BuildStatus.SUCCEEDED, snap.jobs[0].latest!!.status)
        assertEquals("70010", snap.jobs[0].lastCompleted!!.key.id)
        assertEquals("configured groups used when jobs were not fetched", listOf("ci"), snap.jobs[0].groups)

        val quiet = FlySnapshots.pipeline(server, p101, emptyList(), null, now)
        assertEquals("No recent activity", PipelineSummary.of(quiet).reason)
        assertEquals(BuildStatus.UNKNOWN, PipelineSummary.of(quiet).primary)
    }

    @Test fun cachedPendingNextBuildLosesToTheStartedFeedCopy() {
        val p101 = pipelines()[0]
        val started = Instant.ofEpochSecond(1765900000)
        val running = FlyBuild(70100, "4", "started", "main", "build", 101, started, null)
        val stale = FlyJob("build", 101, emptyList(), false, next = running.copy(status = "pending", start = null), finished = null)
        for (feed in listOf(listOf(running), emptyList())) {
            val latest = FlySnapshots.pipeline(server, p101, feed, listOf(stale), now).jobs.single().latest!!
            if (feed.isEmpty()) assertEquals(BuildStatus.PENDING, latest.status)
            else { assertEquals(BuildStatus.RUNNING, latest.status); assertEquals(started, latest.startedAt) }
        }
    }

    // ---- provider ---------------------------------------------------------------------------------------------

    internal class Runner(val streamed: List<StreamEvent> = emptyList(), val answer: (List<String>) -> CommandResult) : CommandRunner {
        val calls = mutableListOf<List<String>>()
        override suspend fun run(spec: CommandSpec): CommandResult = synchronized(calls) { calls += spec.args }.let { answer(spec.args) }
        override fun stream(spec: CommandSpec): Flow<StreamEvent> { synchronized(calls) { calls += spec.args }; return streamed.asFlow() }
        fun sub(name: String) = synchronized(calls) { calls.filter { name in it } }
    }

    private fun ok(out: String) = CommandResult.Exited(0, out.toByteArray(), "", Duration.ZERO)
    private fun err(stderr: String) = CommandResult.Exited(1, ByteArray(0), stderr, Duration.ZERO)
    private val fakeFly = Files.createTempFile("fly", "").also { it.toFile().setExecutable(true) }.toString()

    private fun provider(runner: Runner, clock: () -> Instant = { now }, teams: String = ""): FlyCiProvider {
        val cli = FlyCli(runner) { fakeFly }
        return FlyCiProvider(cli, FlyConnection(cli, clock), { "ci-main" }, { teams }, clock = clock)
    }

    private fun standard(streamed: List<StreamEvent> = emptyList(), builds: () -> CommandResult = { ok(fixture("builds.json")) }) = Runner(streamed) { args ->
        when {
            "targets" in args -> ok(fixture("targets.txt"))
            "userinfo" in args -> ok(fixture("userinfo.json"))
            "pipelines" in args -> ok(fixture("pipelines.json"))
            "builds" in args -> builds()
            "jobs" in args && """checkout-api/phase:"ci"""" in args -> ok(fixture("jobs.json"))
            "jobs" in args -> ok("[]")
            else -> err("unexpected")
        }
    }

    @Test fun listingRunsReadOnlyCommandsAndEnrichesActivePipelines() = runBlocking {
        val r = standard()
        val res = provider(r).pipelines()
        val snaps = (res as CiResult.Success).data
        assertEquals(4, snaps.size)
        val all = r.calls.flatten()
        assertTrue(listOf("login", "sync", "trigger-job", "pause-pipeline", "set-pipeline").none { it in all })
        assertEquals(listOf("-t", "ci-main", "pipelines", "--json"), r.sub("pipelines").single())
        val b = r.sub("builds").single()
        assertTrue(b.containsAll(listOf("--current-team", "-c", "5000", "--since", "--json")))
        assertEquals("one jobs call per active pipeline", 4, r.sub("jobs").size)
        assertTrue(r.sub("jobs").any { it == listOf("-t", "ci-main", "jobs", "-p", """checkout-api/phase:"ci"""", "--json") })
        assertTrue(snaps.all { it.jobsComplete })
        assertEquals("the listing's order is kept", snaps.indices.toList(), snaps.map { it.position })
        assertEquals(BuildStatus.RUNNING, PipelineSummary.of(snaps[0]).primary)
    }

    @Test fun laterRefreshFetchesOnePageAndReusesJobs() = runBlocking {
        val r = standard()
        val p = provider(r)
        p.pipelines(); p.pipelines()
        val second = r.sub("builds").last()
        assertEquals(listOf("-t", "ci-main", "builds", "--current-team", "-c", "300", "--json"), second)
        assertEquals("unchanged pipelines are not re-inspected", 4, r.sub("jobs").size)
        assertEquals("connection is checked once", 1, r.sub("userinfo").size)
    }

    @Test fun pipelinesWithRunningBuildsHaveTheirJobsReadAgainEveryMinute() = runBlocking {
        val r = standard()
        var t = now
        val p = provider(r, clock = { t })
        p.pipelines()
        val first = r.sub("jobs").size
        t = now.plusSeconds(30); p.pipelines()
        assertEquals("not again within a minute", first, r.sub("jobs").size)
        t = now.plus(FlyCiProvider.BUSY_JOBS_TTL); val res = p.pipelines()
        val again = r.sub("jobs").drop(first)
        assertEquals("only pipelines with a running or pending build",
            setOf("""checkout-api/phase:"ci"""", """checkout-api/phase:"cd",target:"prod",type:"deploy""""), again.map { it[4] }.toSet())
        assertEquals(2, again.size)
        assertTrue("no partial banner for the re-read", res is CiResult.Success)
    }

    @Test fun idlePipelinesAreLoadedOnceInTheBackground() = runBlocking {
        val r = standard { ok("[]") }
        val p = provider(r)
        val first = p.pipelines() as CiResult.Success
        assertEquals("no banner for background loading", 4, r.sub("jobs").size)
        assertEquals(BuildStatus.RUNNING, PipelineSummary.of(first.data[0]).primary)
        p.pipelines()
        assertEquals("not fetched again while unchanged", 4, r.sub("jobs").size)
    }

    @Test fun favouritesHaveTheirJobsLoadedFirst() {
        val stale = listOf("a1", "a2", "fa", "a3")
        val idle = listOf("i1", "fi", "i2")
        val fav = setOf("fa", "fi")
        assertEquals("favourites first, even idle ones, then active, then idle",
            listOf("fa", "fi", "a1", "a2", "a3", "i1"), FlyCiProvider.pick(stale, idle, 6, 3) { it in fav })
        assertEquals(listOf("fa", "fi", "a1"), FlyCiProvider.pick(stale, idle, 3, 3) { it in fav })
        assertEquals(listOf("a1", "a2", "fa", "a3", "i1", "fi"), FlyCiProvider.pick(stale, idle, 6, 2) { false })
    }

    @Test fun pageGapTriggersCatchUpWindow() = runBlocking {
        var calls = 0
        val full = (1..FlyCiProvider.PAGE).joinToString(",", "[", "]") { """{"id":${80000 + it},"name":"$it","status":"succeeded","job_name":"tests","pipeline_id":101,"start_time":1765900900,"end_time":1765900950}""" }
        val r = standard { if (++calls == 2) ok(full) else ok(fixture("builds.json")) }
        val p = provider(r)
        p.pipelines(); p.pipelines()
        val b = r.sub("builds")
        assertEquals(3, b.size)
        assertTrue("catch-up uses --since", "--since" in b[2])
    }

    @Test fun severalTeamsShareOneBuildsCallAndOneFailingTeamIsAWarning() = runBlocking {
        val r = Runner { args ->
            when {
                "targets" in args -> ok(fixture("targets.txt"))
                "userinfo" in args -> ok(fixture("userinfo.json"))
                "pipelines" in args && "team-b" in args -> err("forbidden")
                "pipelines" in args -> ok(fixture("pipelines.json"))
                "builds" in args -> ok(fixture("builds.json"))
                "jobs" in args -> ok("[]")
                else -> err("unexpected")
            }
        }
        val result = provider(r, teams = "team-a, team-b").pipelines() as CiResult.Partial
        assertTrue(result.data.isNotEmpty())
        assertTrue(result.warnings.toString(), result.warnings.any { "Team team-b could not be read" in it })
        assertEquals(listOf(listOf("pipelines", "--json"), listOf("pipelines", "--json", "--team", "team-b")),
            r.sub("pipelines").map { it.drop(2) }.sortedBy { it.size })
        val builds = r.sub("builds").single()
        assertEquals(listOf("-n", "team-a", "-n", "team-b"), builds.subList(builds.indexOf("-n"), builds.indexOf("-n") + 4))
        assertFalse(builds.contains("--current-team"))
    }

    @Test fun authFailureFailsWholeRefreshButEnrichmentFailureIsAWarning() = runBlocking {
        val auth = provider(standard { err("not authorized. run the following to log in:\n\n    fly -t ci-main login") }).pipelines()
        assertEquals(FailureReason.AUTH_EXPIRED, (auth as CiResult.Failure).reason)

        val r = Runner { args ->
            when {
                "targets" in args -> ok(fixture("targets.txt"))
                "userinfo" in args -> ok(fixture("userinfo.json"))
                "pipelines" in args -> ok(fixture("pipelines.json"))
                "builds" in args -> ok(fixture("builds.json"))
                else -> err("error: something odd")
            }
        }
        val partial = provider(r).pipelines() as CiResult.Partial
        assertEquals(4, partial.data.size)
        assertTrue(partial.warnings.single().startsWith("Job details of 4 pipeline(s)"))
        assertTrue(partial.data.none { it.jobsComplete })
    }

    @Test fun jobHistoryAndExactPipeline() = runBlocking {
        val r = standard()
        val p = provider(r)
        val snaps = (p.pipelines() as CiResult.Success).data
        val tests = JobKey(snaps[0].key, "tests")
        val hist = (p.builds(tests, 10) as CiResult.Success).data
        assertEquals(listOf("-t", "ci-main", "builds", "-j", """checkout-api/phase:"ci"/tests""", "-c", "10", "--json"), r.sub("builds").last())
        assertEquals(listOf("13", "12"), hist.map { it.key.number })

        val exact = (p.pipeline(snaps[0].key) as CiResult.Success).data
        assertTrue(exact.jobsComplete)
        assertEquals(5, r.sub("jobs").size)
    }

    // ---- build commands (decision 74) ---------------------------------------------------------------------------

    @Test fun writeAllowlistAcceptsOnlyExactCommandShapes() {
        val j = listOf("-t", "ci-main")
        for (a in listOf(
            j + listOf("trigger-job", "-j", "p/build"), j + listOf("trigger-job", "-j", "p/build", "--team", "other"),
            j + listOf("rerun-build", "-j", "p/build", "-b", "12"), j + listOf("rerun-build", "-j", "p/build", "-b", "12.1"),
            j + listOf("abort-build", "-j", "p/build", "-b", "12"), j + listOf("abort-build", "-j", "p/build", "-b", "12", "--team", "other"),
            j + listOf("pause-pipeline", "-p", "p"), j + listOf("unpause-pipeline", "-p", "p/phase:\"ci\"", "--team", "other"),
            j + listOf("pause-job", "-j", "p/build"), j + listOf("unpause-job", "-j", "p/build", "--team", "other"),
            j + listOf("check-resource", "-r", "p/src"), j + listOf("check-resource", "-r", "p/src", "--team", "other"),
            j + listOf("pin-resource", "-r", "p/src", "-v", "ref:0123abcd"), j + listOf("unpin-resource", "-r", "p/src"),
        )) assertTrue("$a", FlyWrite.allows(a))
        for (a in listOf(
            j + listOf("trigger-job", "-j", "p/build", "--watch"), j + listOf("abort-build", "-j", "p/build", "-b", "12", "--force"),
            j + listOf("abort-build", "-b", "4711"), j + listOf("rerun-build", "-j", "p/build", "-b", "12", "--team", "x"),
            j + listOf("rerun-build", "-j", "p/build", "-b", "--all"), j + listOf("trigger-job", "-j", "--team"),
            j + listOf("trigger-job", "-j", "build"), j + listOf("set-pipeline", "-p", "p"),
            listOf("trigger-job", "-j", "p/build"), j + listOf("destroy-pipeline", "-p", "p", "-n"),
            j + listOf("pause-pipeline", "-a"), j + listOf("pause-pipeline", "--all", "x"), j + listOf("unpause-pipeline", "-p", "--all"),
            j + listOf("pause-job", "-j", "build"), j + listOf("check-resource", "-r", "p/src", "--async"),
            j + listOf("check-resource", "-r", "p/src", "-f", "ref:1"), j + listOf("check-resource", "-r", "p/src", "--shallow"),
            j + listOf("pin-resource", "-r", "p/src"), j + listOf("pin-resource", "-r", "p/src", "-c", "why"),
            j + listOf("pin-resource", "-r", "p/src", "-v", "ref:1", "--team", "x"), j + listOf("pin-resource", "-r", "p/src", "-v", "-x:1"),
            j + listOf("unpin-resource", "-r", "p/src", "--team", "x"), j + listOf("clear-versions", "-r", "p/src"),
            j + listOf("check-resource", "-r", "p/"), j + listOf("pause-component", "-n", "x", "y"),
        )) assertFalse("$a", FlyWrite.allows(a))
        assertFalse("read path never runs writes", ReadOnly.allows(j + listOf("trigger-job", "-j", "p/build")))
        assertFalse(ReadOnly.allows(j + listOf("abort-build", "-j", "p/build", "-b", "1")))
    }

    @Test fun commandsTargetTheExactJobAndBuildInTheirTeam() = runBlocking {
        val r = Runner { args ->
            when {
                "trigger-job" in args -> ok("started checkout-api/phase:\"ci\"/tests #14\n")
                "rerun-build" in args -> ok("started checkout-api/phase:\"ci\"/tests #13.1\n")
                "abort-build" in args -> ok("build successfully aborted\n")
                else -> standard().answer(args)
            }
        }
        val p = provider(r)
        val snaps = (p.pipelines() as CiResult.Success).data
        val tests = JobKey(snaps[0].key, "tests")
        val b13 = BuildKey(tests, "4711", "13")
        assertEquals("Started #14", (p.run(BuildCommand.Trigger(tests)) as CiResult.Success).data)
        assertEquals(listOf("-t", "ci-main", "trigger-job", "-j", """checkout-api/phase:"ci"/tests"""), r.sub("trigger-job").single())
        assertEquals("Started #13.1", (p.run(BuildCommand.Rerun(b13)) as CiResult.Success).data)
        assertEquals(listOf("-t", "ci-main", "rerun-build", "-j", """checkout-api/phase:"ci"/tests""", "-b", "13"), r.sub("rerun-build").single())
        assertEquals("Abort requested for #13", (p.run(BuildCommand.Abort(b13)) as CiResult.Success).data)
        assertEquals(listOf("-t", "ci-main", "abort-build", "-j", """checkout-api/phase:"ci"/tests""", "-b", "13"), r.sub("abort-build").single())

        // Another team: trigger/abort pass --team; rerun has no --team in Fly and is refused rather than run in the wrong team.
        val other = JobKey(snaps[0].key.copy(team = "other"), "tests")
        p.run(BuildCommand.Abort(BuildKey(other, "1", "2")))
        assertEquals(listOf("--team", "other"), r.sub("abort-build").last().takeLast(2))
        val rerun = p.run(BuildCommand.Rerun(BuildKey(other, "1", "2"))) as CiResult.Failure
        assertTrue(rerun.message, "own team" in rerun.message)
        assertEquals(1, r.sub("rerun-build").size)
    }

    @Test fun pipelineCommandsTargetTheExactPipelineJobAndResource() = runBlocking {
        val r = Runner { args ->
            when {
                "check-resource" in args -> ok("checking checkout-api/app-source in build 99\ninitializing check: app-source\nsucceeded\n")
                listOf("pause-pipeline", "unpause-pipeline", "pause-job", "unpause-job", "pin-resource", "unpin-resource").any { it in args } -> ok("done\n")
                else -> standard().answer(args)
            }
        }
        val p = provider(r)
        val key = (p.pipelines() as CiResult.Success).data[0].key
        val ref = """checkout-api/phase:"ci""""
        assertEquals("Pipeline paused", (p.run(PipelineCommand.SetPipelinePaused(key, true)) as CiResult.Success).data)
        assertEquals(listOf("-t", "ci-main", "pause-pipeline", "-p", ref), r.sub("pause-pipeline").single())
        assertTrue("paused shows before the next poll", (p.pipeline(key) as CiResult.Success).data.paused)
        p.run(PipelineCommand.SetJobPaused(JobKey(key, "tests"), false))
        assertEquals(listOf("-t", "ci-main", "unpause-job", "-j", "$ref/tests"), r.sub("unpause-job").single())
        assertEquals("Check of app-source succeeded", (p.run(PipelineCommand.CheckResource(key, "app-source")) as CiResult.Success).data)
        assertEquals(listOf("-t", "ci-main", "check-resource", "-r", "$ref/app-source"), r.sub("check-resource").single())
        p.run(PipelineCommand.Pin(key, "app-source", "ref", "0123abcd", "0123abc"))
        assertEquals(listOf("-t", "ci-main", "pin-resource", "-r", "$ref/app-source", "-v", "ref:0123abcd"), r.sub("pin-resource").single())
        p.run(PipelineCommand.Unpin(key, "app-source"))
        assertEquals(listOf("-t", "ci-main", "unpin-resource", "-r", "$ref/app-source"), r.sub("unpin-resource").single())

        // Another team: pause/check pass --team; pin/unpin have no --team in Fly and are refused.
        val other = key.copy(team = "other")
        p.run(PipelineCommand.CheckResource(other, "app-source"))
        assertEquals(listOf("--team", "other"), r.sub("check-resource").last().takeLast(2))
        assertTrue(p.run(PipelineCommand.Pin(other, "app-source", "ref", "1", "1")) is CiResult.Failure)
        assertTrue(p.run(PipelineCommand.Unpin(other, "app-source")) is CiResult.Failure)
        assertEquals(1, r.sub("pin-resource").size)
        assertEquals(1, r.sub("unpin-resource").size)
    }

    @Test fun resourcesCarryCheckBuildAndPinButNeverThePlan() = runBlocking {
        val parsed = FlyJson.resources(fixture("resources-checks.json"))!!
        assertEquals(0, parsed.skipped)
        val (src, image, never) = parsed.items
        assertEquals(9001L, src.build!!.id)
        assertEquals("errored", src.build!!.status)
        assertEquals(mapOf("digest" to "sha256:abc"), image.pinnedVersion)
        assertEquals("hold for incident", image.pinComment)
        assertNull(never.build); assertNull(never.lastChecked)
        val r = Runner { args -> if ("resources" in args) ok(fixture("resources-checks.json")) else standard().answer(args) }
        val p = provider(r)
        val key = (p.pipelines() as CiResult.Success).data[0].key
        val snaps = (p.resources(key) as CiResult.Success).data
        assertFalse("check plan (pipeline config) never reaches the domain", snaps.toString().contains("SECRET"))
        assertEquals(BuildStatus.ERRORED, snaps[0].check!!.status)
        val log = snaps[0].checkBuildKey!!
        assertEquals("app-source", log.checkedResource)
        assertEquals("Check of app-source", log.title)
        val info = p.logs(log)
        assertEquals("a finished check opens as history", LogMode.HISTORICAL, info.mode)
        assertEquals(listOf("-t", "ci-main", "watch", "-b", "9001"), r.sub("watch").single())
        assertNull("job builds are not checks", BuildKey(JobKey(key, "check"), "1", "check").checkedResource)
    }

    @Test fun jobsCarryInputsAndPausedState() {
        val build = jobs().first { it.name == "build" }
        assertEquals(listOf(JobInput("source", "source", true)), build.inputs)
        val paused = FlyJson.jobs("""[{"name":"deploy","paused":true,"inputs":[{"name":"app","resource":"app-source","passed":["build","tests"]}]}]""")!!.items.single()
        assertTrue(paused.paused)
        assertEquals(listOf(JobInput("app", "app-source", false, listOf("build", "tests"))), paused.inputs)
    }

    @Test fun versionsOfAnyResourceTypePinByRefOrTheOnlyField() {
        val v = FlyJson.versions("""[
            {"id":7,"version":{"ref":"0123456789abcdef0123456789abcdef01234567"},"metadata":[{"name":"author","value":"Ada"}],"enabled":true},
            {"id":8,"version":{"digest":"sha256:abc"},"enabled":false},
            {"id":9,"version":{"a":"1","b":"2"}}
        ]""")!!.items
        assertEquals("ref" to "0123456789abcdef0123456789abcdef01234567", v[0].pinField)
        assertEquals("0123456789", v[0].label)
        assertEquals("Ada", v[0].metadata["author"])
        assertEquals("digest" to "sha256:abc", v[1].pinField); assertFalse(v[1].enabled)
        assertNull("several fields: ambiguous, not offered", v[2].pinField)
    }

    @Test fun failedCommandIsReportedNotRetried() = runBlocking {
        val r = Runner { args -> if ("trigger-job" in args) err("error: forbidden") else standard().answer(args) }
        val p = provider(r)
        val snaps = (p.pipelines() as CiResult.Success).data
        assertTrue(p.run(BuildCommand.Trigger(JobKey(snaps[0].key, "tests"))) is CiResult.Failure)
        assertEquals(1, r.sub("trigger-job").size)
    }

    @Test fun manualTriggerDisabledIsReadFromJobs() {
        val parsed = FlyJson.jobs("""[{"name":"a","disable_manual_trigger":true},{"name":"b"}]""")!!.items
        assertEquals(listOf(true, false), parsed.map { it.disableManualTrigger })
    }

    // ---- logs -------------------------------------------------------------------------------------------------

    private val versionWarning = "WARNING:\n\nfly version (8.3.1) is out of sync with the target (8.3.4). to sync up, run the following:\n\n    fly -t ci-main sync\n"

    private fun logs(vararg e: StreamEvent) = runBlocking { FlyLogs.events(flowOf(*e), "ci-main").toList() }

    @Test fun watchExitCodeIsNotABuildStatus() {
        val out = logs(StreamEvent.Output("running tests\r\n"), StreamEvent.Output("failed\r\n"), StreamEvent.Exited(201, versionWarning))
        assertEquals(listOf(LogEvent.Chunk("running tests\r\n"), LogEvent.Chunk("failed\r\n"), LogEvent.Completed), out)
    }

    @Test fun watchDiagnosticsBecomeUnavailableOrDisconnected() {
        val auth = logs(StreamEvent.Exited(1, versionWarning + "not authorized. run the following to log in:\n\n    fly -t ci-main login\n")).single()
        assertTrue(auth is LogEvent.Unavailable && "fly -t ci-main login" in auth.reason && "sync" !in auth.reason)

        val lost = logs(StreamEvent.Output("step 1\n"), StreamEvent.Exited(1, "could not reach the Concourse server called ci-main: connection refused")).last()
        assertTrue(lost is LogEvent.Disconnected && "Server unreachable" in lost.reason)

        assertTrue(logs(StreamEvent.LaunchFailed("no such file")).single() is LogEvent.Unavailable)
    }

    @Test fun logsWatchTheBuildReadOnly() = runBlocking {
        val r = standard(streamed = listOf(StreamEvent.Output("hello\n"), StreamEvent.Exited(0, "")))
        val p = provider(r)
        val snaps = (p.pipelines() as CiResult.Success).data
        val tests = snaps[0].jobs.single { it.key.name == "tests" }

        val finished = p.logs(tests.lastCompleted!!.key)
        assertEquals(LogMode.HISTORICAL, finished.mode)
        assertEquals(listOf(LogEvent.Chunk("hello\n"), LogEvent.Completed), finished.events.toList())
        assertEquals(listOf("-t", "ci-main", "watch", "-b", "70002"), r.calls.last())

        assertEquals(LogMode.LIVE, p.logs(tests.latest!!.key).mode)
        p.logs(tests.lastCompleted!!.key, timestamps = true)
        assertEquals(listOf("-t", "ci-main", "watch", "-b", "70002", "--timestamps"), r.calls.last())
        assertTrue("never aborts or hijacks", r.calls.flatten().none { it in setOf("abort-build", "hijack", "intercept", "execute") })
    }
}

package dev.pipedeck

import dev.pipedeck.application.filter.*
import dev.pipedeck.application.inbox.InboxReducer
import dev.pipedeck.application.inbox.InboxState
import dev.pipedeck.application.logs.LogBuffer
import dev.pipedeck.application.logs.ReplayFilter
import dev.pipedeck.application.monitor.LastKnownCache
import dev.pipedeck.application.monitor.LastKnownCodec
import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.domain.model.*
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.infrastructure.fly.FlyCiProvider
import dev.pipedeck.infrastructure.fly.FlyCli
import dev.pipedeck.infrastructure.fly.FlyConnection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * PD-036: measures the hot paths at several times the largest real team seen (runway: 217 pipelines, 1,661 builds
 * a week). Budgets are loose so the suite isn't flaky; the printed numbers are recorded in docs/testing.md.
 */
class PerformanceTest {
    private val now = Instant.ofEpochSecond(1765901000)
    private val pipelines = 2_000
    private val feedBuilds = 5_000

    private inline fun ms(block: () -> Unit): Long { val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1_000_000 }
    private fun report(name: String, value: Any) = println("PERF $name: $value")

    private val pipelinesJson = (1..pipelines).joinToString(",", "[", "]") { i ->
        """{"id":$i,"name":"svc-${i / 4}","instance_vars":{"phase":"ci","pr":"$i"},"paused":false,"archived":false,"team_name":"t","last_updated":${now.epochSecond - i}}"""
    }
    private val feedJson = (1..feedBuilds).joinToString(",", "[", "]") { n ->
        val p = (n % pipelines) + 1
        val status = listOf("succeeded", "failed", "started", "errored")[n % 4]
        """{"id":${100_000 - n},"team_name":"t","name":"$n","status":"$status","job_name":"job-${n % 5}","pipeline_id":$p,"pipeline_name":"svc-${p / 4}","pipeline_instance_vars":{"phase":"ci","pr":"$p"},"start_time":${now.epochSecond - n * 60}}"""
    }
    private val jobsJson = (0 until 5).joinToString(",", "[", "]") { j ->
        """{"id":$j,"name":"job-$j","team_name":"t","next_build":null,"finished_build":{"id":${j + 1},"team_name":"t","name":"1","status":"succeeded","job_name":"job-$j","start_time":${now.epochSecond - 600},"end_time":${now.epochSecond - 500}}}"""
    }

    private class Runner(val answer: (List<String>) -> String) : CommandRunner {
        val runs = AtomicInteger()
        override suspend fun run(spec: CommandSpec): CommandResult { runs.incrementAndGet(); return CommandResult.Exited(0, answer(spec.args).toByteArray(), "", Duration.ZERO) }
        override fun stream(spec: CommandSpec): Flow<StreamEvent> = emptyFlow()
    }

    private fun answer(args: List<String>): String = when {
        "targets" in args -> javaClass.getResource("/fly/8.3/targets.txt")!!.readText()
        "userinfo" in args -> """{"user_name":"me","teams":{"t":["viewer"]}}"""
        "pipelines" in args -> pipelinesJson
        "builds" in args -> feedJson
        "jobs" in args -> jobsJson
        else -> "[]"
    }

    @Test fun largeTeamRefreshFilterInboxAndCache() = runBlocking {
        val runner = Runner(::answer)
        val fly = Files.createTempFile("fly", "").also { it.toFile().setExecutable(true) }.toString()
        val cli = FlyCli(runner) { fly }
        val provider = FlyCiProvider(cli, FlyConnection(cli) { now }, { "ci-main" }, { "t" }) { now }

        lateinit var snaps: List<PipelineSnapshot>
        lateinit var firstResult: CiResult<List<PipelineSnapshot>>
        val first = ms { firstResult = provider.pipelines() }
        // Thousands of active pipelines leave a job-loading backlog, reported as a warning.
        snaps = (firstResult as CiResult.Partial).data
        report("first refresh warning", (firstResult as CiResult.Partial).warnings.joinToString())
        val firstRuns = runner.runs.getAndSet(0)
        val steady = ms { provider.pipelines() }
        val steadyRuns = runner.runs.getAndSet(0)
        report("first refresh ($pipelines pipelines, $feedBuilds builds)", "$first ms, $firstRuns fly runs")
        report("next refresh", "$steady ms, $steadyRuns fly runs")
        assertEquals(pipelines, snaps.size)
        assertTrue("per-refresh process cap", firstRuns <= 2 + 2 + 24 + 12 && steadyRuns <= 2 + 24 + 12)
        assertTrue(first < 5_000 && steady < 3_000)

        val views = snaps.map { PipelineView(it, PipelineSummary.of(it)) }
        val att = Attention(views.take(50).map { dev.pipedeck.application.presentation.PipelinePresentation.pipelineGroupKey(it) }.toSet(), emptySet())
        val filter = PipelineFilter(search = "svc-1", statuses = setOf(PipelineStatusChoice.FAILED))
        val filterMs = ms { repeat(10) { views.filter { filter.matches(it, att, false, now) }.sortedWith(PipelineSort.RECENT.comparator()) } } / 10
        report("filter + sort $pipelines rows", "$filterMs ms")
        assertTrue(filterMs < 200)

        var state = InboxState()
        val inboxMs = ms { repeat(5) { state = InboxReducer.reduce(state, InboxReducer.observe(snaps), now).state } } / 5
        report("inbox observe + reduce", "$inboxMs ms, ${state.items.size} items kept")
        assertTrue(inboxMs < 500 && state.items.size <= InboxReducer.MAX_ITEMS)

        val dir = Files.createTempDirectory("pd-perf")
        val cache = LastKnownCache(dir)
        val saveMs = ms { cache.save("s", LastKnownCache.Entry(now, snaps)) }
        val size = Files.list(dir).use { s -> s.mapToLong { Files.size(it) }.sum() }
        lateinit var loaded: LastKnownCache.Entry
        val loadMs = ms { loaded = cache.load("s")!! }
        report("last-known cache", "save $saveMs ms, load $loadMs ms, ${size / 1024} KB")
        assertEquals(pipelines, loaded.pipelines.size)
        assertTrue(saveMs < 2_000 && loadMs < 2_000 && size < 20L * 1024 * 1024)
        assertNotNull(LastKnownCodec)
    }

    @Test fun rapidLogOutputStaysBounded() {
        val buffer = LogBuffer(maxLines = 50_000)
        val replay = ReplayFilter()
        val line = "2026-12-17T12:00:00Z  \u001B[32mok\u001B[0m  running step with some typical output text here\r\n"
        val chunk = line.repeat(64)
        val chunks = 6_000 // ~30 MB, ~384k lines
        var drained = 0
        val t = ms {
            repeat(chunks) { i ->
                val r = replay.accept(chunk) as ReplayFilter.Result.Pass
                buffer.append(r.text)
                if (i % 50 == 0) drained += buffer.drain().added.size // the UI drains every ~100 ms
            }
            buffer.flush(); drained += buffer.drain().added.size
        }
        val mb = chunks.toLong() * chunk.length / (1024 * 1024)
        report("log ingest", "$mb MB in $t ms (${if (t > 0) mb * 1000 / t else mb} MB/s), ${buffer.lineCount} lines kept")
        assertEquals(50_000, buffer.lineCount)
        assertEquals(chunks * 64, drained)
        assertTrue("must outpace any realistic build output", t < 10_000)

        replay.beginReplay()
        val skip = ms { repeat(chunks) { replay.accept(chunk) } }
        report("reconnect replay skip", "$mb MB in $skip ms")
        assertFalse(replay.isSkipping)
    }
}

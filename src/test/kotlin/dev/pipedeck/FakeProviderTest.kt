package dev.pipedeck

import dev.pipedeck.application.settings.DemoScenario
import dev.pipedeck.domain.model.*
import dev.pipedeck.infrastructure.fake.FakeCiProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FakeProviderTest {
    private fun provider(s: DemoScenario = DemoScenario.NORMAL) = FakeCiProvider({ s }, { TestData.T0 }, latencyMs = 0)

    private fun snaps(r: CiResult<List<PipelineSnapshot>>) = when (r) {
        is CiResult.Success -> r.data
        is CiResult.Partial -> r.data
        is CiResult.Failure -> fail("unexpected failure ${r.reason}").let { emptyList() }
    }

    @Test fun normalHasInstancedPipelinesWithDistinctIds() = runBlocking {
        val all = snaps(provider().pipelines())
        val reports = all.filter { it.key.name == "reports" }
        assertEquals(2, reports.size)
        assertEquals(all.size, all.map { it.key.stableId }.toSet().size)
    }

    @Test fun failureScenariosAreFailuresNotEmpty() = runBlocking {
        assertTrue(provider(DemoScenario.AUTH_EXPIRED).pipelines() is CiResult.Failure)
        assertTrue(provider(DemoScenario.CLI_MISSING).pipelines() is CiResult.Failure)
        assertTrue(provider(DemoScenario.UNAUTHORIZED).pipelines() is CiResult.Failure)
    }

    @Test fun partialScenarioIsPartial() = runBlocking {
        assertTrue(provider(DemoScenario.PARTIAL).pipelines() is CiResult.Partial)
    }

    @Test fun tickIsDeterministicAndChangesState() = runBlocking {
        val a = provider(); val b = provider()
        repeat(3) { a.tick(); b.tick() }
        suspend fun sig(p: FakeCiProvider) = snaps(p.pipelines()).flatMap { it.jobs }.map { it.key.stableId to it.latest?.status }
        assertEquals(sig(a), sig(b))
        assertNotEquals(sig(provider()), sig(a))
    }

    @Test fun largeScenarioProducesThousandPipelines() = runBlocking {
        assertTrue(snaps(provider(DemoScenario.LARGE).pipelines()).size >= 1000)
    }

    @Test fun demoCommandsStartAndAbortBuildsLocally() = runBlocking {
        val p = provider()
        val job = snaps(p.pipelines()).flatMap { it.jobs }.first { it.latest != null }
        val latest = job.latest!!.key.number.toInt()
        val started = p.run(dev.pipedeck.domain.ports.BuildCommand.Trigger(job.key)) as CiResult.Success
        assertEquals("Demo: started #${latest + 1}", started.data)
        val fresh = snaps(p.pipelines()).flatMap { it.jobs }.first { it.key == job.key }.latest!!
        assertEquals(BuildStatus.PENDING, fresh.status)
        assertTrue(p.run(dev.pipedeck.domain.ports.BuildCommand.Abort(fresh.key)) is CiResult.Success)
        assertEquals(BuildStatus.ABORTED, snaps(p.pipelines()).flatMap { it.jobs }.first { it.key == job.key }.latest!!.status)
        assertTrue("finished builds cannot be aborted", p.run(dev.pipedeck.domain.ports.BuildCommand.Abort(fresh.key)) is CiResult.Failure)
    }
}

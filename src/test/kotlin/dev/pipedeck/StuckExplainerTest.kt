package dev.pipedeck

import dev.pipedeck.domain.model.*
import dev.pipedeck.domain.model.StuckExplainer.Level
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class StuckExplainerTest {
    private val now = Instant.parse("2026-12-17T10:00:00Z")
    private val pipeline = PipelineKey("concourse", "https://ci", "team", "1", "app", emptyMap())
    private val jobKey = JobKey(pipeline, "deploy")

    private fun job(status: BuildStatus?, paused: Boolean = false, inputs: List<JobInput> = listOf(JobInput("src", "app-source", true))): JobSnapshot {
        val b = status?.let { BuildSummary(BuildKey(jobKey, "1", "3"), it, null, null, now) }
        return JobSnapshot(jobKey, latest = b, lastCompleted = b?.takeIf { it.status.isCompleted }, paused = paused, inputs = inputs)
    }

    private fun resource(check: BuildStatus? = BuildStatus.SUCCEEDED, pinned: Map<String, String>? = null, lastChecked: Instant? = now) =
        ResourceSnapshot(pipeline, "app-source", "git", lastChecked, check?.let { ResourceSnapshot.CheckBuild("9", it, now) }, pinned)

    @Test fun healthyJobNeedsNoExplanation() {
        assertEquals(emptyList<StuckExplainer.Finding>(), StuckExplainer.explain(false, job(BuildStatus.SUCCEEDED), listOf(resource())))
    }

    @Test fun pausedPipelineAndJobBlock() {
        val f = StuckExplainer.explain(true, job(BuildStatus.PENDING, paused = true), listOf(resource()))
        assertEquals(listOf(Level.BLOCKING, Level.BLOCKING), f.map { it.level })
        assertTrue(f[0].text.startsWith("The pipeline is paused"))
        assertTrue(f[1].text.startsWith("This job is paused"))
    }

    @Test fun failingInputCheckBlocksAPendingBuildAndWarnsOtherwise() {
        val pending = StuckExplainer.explain(false, job(BuildStatus.PENDING), listOf(resource(BuildStatus.ERRORED)))
        assertEquals(Level.BLOCKING, pending.single().level)
        assertEquals("app-source", pending.single().resource)
        assertTrue(pending.single().text.contains("errored"))
        val idle = StuckExplainer.explain(false, job(BuildStatus.SUCCEEDED), listOf(resource(BuildStatus.FAILED)))
        assertEquals(Level.WARNING, idle.single().level)
    }

    @Test fun pendingWithoutAKnownCauseSaysWhatItMayBeWaitingFor() {
        val f = StuckExplainer.explain(false, job(BuildStatus.PENDING), listOf(resource()))
        assertEquals(Level.INFO, f.single().level)
        assertTrue(f.single().text.startsWith("Pending"))
        assertTrue("unloaded resources still explain", StuckExplainer.explain(false, job(BuildStatus.PENDING), null).single().text.startsWith("Pending"))
    }

    @Test fun uncheckedAndPinnedInputsAreNamed() {
        val unchecked = StuckExplainer.explain(false, job(null), listOf(resource(check = null, lastChecked = null)))
        assertEquals(Level.WARNING, unchecked.single().level)
        val pinned = StuckExplainer.explain(false, job(BuildStatus.SUCCEEDED), listOf(resource(pinned = mapOf("ref" to "0123456789abcdef"))))
        assertEquals(Level.INFO, pinned.single().level)
        assertTrue(pinned.single().text.contains("0123456789") && !pinned.single().text.contains("abcdef"))
        assertTrue("inputs of other resources are ignored", StuckExplainer.explain(false, job(BuildStatus.SUCCEEDED, inputs = emptyList()), listOf(resource(BuildStatus.ERRORED))).isEmpty())
    }
}

package dev.pipedeck

import dev.pipedeck.TestData.T0
import dev.pipedeck.TestData.job
import dev.pipedeck.TestData.pipeline
import dev.pipedeck.TestData.snapshot
import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.application.presentation.AttentionGroup
import dev.pipedeck.application.presentation.PipelinePresentation
import dev.pipedeck.application.presentation.RowGrouping
import dev.pipedeck.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class PipelinePresentationTest {
    private val p = pipeline()

    private fun view(s: PipelineSnapshot) = PipelineView(s, PipelineSummary.of(s))

    @Test
    fun `job states prefer the active build and show never-run jobs as null`() {
        val s = snapshot(
            p,
            job(p, "build", 2 to BuildStatus.RUNNING, 1 to BuildStatus.FAILED),
            job(p, "test", 5 to BuildStatus.SUCCEEDED),
            job(p, "deploy"),
        )
        assertEquals(listOf(BuildStatus.RUNNING, BuildStatus.SUCCEEDED, null), PipelinePresentation.jobStates(s).map { it.status })
    }

    @Test
    fun `running build is the longest running one and failures pick the latest`() {
        val a = JobKey(p, "a"); val b = JobKey(p, "b")
        val early = BuildSummary(BuildKey(a, "1", "1"), BuildStatus.RUNNING, T0.minusSeconds(600), null, T0)
        val late = BuildSummary(BuildKey(b, "2", "2"), BuildStatus.RUNNING, T0.minusSeconds(60), null, T0)
        val s = snapshot(p, JobSnapshot(a, emptyList(), early, null), JobSnapshot(b, emptyList(), late, null))
        assertEquals(early, PipelinePresentation.runningBuild(s))
        assertEquals(2, PipelinePresentation.runningCount(s))
        assertNull(PipelinePresentation.latestFailure(s))

        val f1 = TestData.build(a, 1, BuildStatus.FAILED, T0.minusSeconds(300))
        val f2 = TestData.build(b, 2, BuildStatus.ERRORED, T0)
        val failed = snapshot(p, JobSnapshot(a, emptyList(), f1, f1), JobSnapshot(b, emptyList(), f2, f2))
        assertEquals(f2, PipelinePresentation.latestFailure(failed))
        assertNull(PipelinePresentation.runningBuild(failed))
    }

    @Test
    fun `status grouping keeps sort order, orders groups by attention and drops empty groups`() {
        val ok1 = view(snapshot(pipeline("ok1"), job(pipeline("ok1"), "j", 1 to BuildStatus.SUCCEEDED)))
        val bad = view(snapshot(pipeline("bad"), job(pipeline("bad"), "j", 1 to BuildStatus.FAILED)))
        val ok2 = view(snapshot(pipeline("ok2"), job(pipeline("ok2"), "j", 1 to BuildStatus.SUCCEEDED)))
        assertEquals(AttentionGroup.NEEDS_ATTENTION, PipelinePresentation.attentionGroup(bad.summary))
        val groups = PipelinePresentation.group(listOf(ok1, bad, ok2), RowGrouping.STATUS) { it }
        assertEquals(listOf("Needs attention", "Healthy"), groups.map { it.title })
        assertEquals(listOf("ok1", "ok2"), groups[1].items.map { it.key.name })
        assertEquals(1, PipelinePresentation.group(listOf(ok1, bad), RowGrouping.NONE) { it }.size)
    }

    @Test
    fun `middle ellipsis keeps both ends and respects the limit`() {
        val fits = { s: String -> s.length <= 10 }
        assertEquals("short", PipelinePresentation.middleEllipsis("short", fits))
        val r = PipelinePresentation.middleEllipsis("payments-api-staging", fits)
        assertEquals(10, r.length)
        assertTrue(r, r.startsWith("paym") && r.endsWith("ging") && "…" in r)
        assertEquals("…", PipelinePresentation.middleEllipsis("abc") { it.length <= 1 })
    }
}

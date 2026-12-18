package dev.pipedeck

import dev.pipedeck.domain.model.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class BuildProgressTest {
    private val job = JobKey(PipelineKey("concourse", "https://ci", "main", "1", "p"), "build")
    private val t = Instant.ofEpochSecond(1_000_000)
    private fun b(id: Int, status: BuildStatus, started: Instant? = t, observed: Instant = t) =
        BuildSummary(BuildKey(job, id.toString(), id.toString()), status, started, if (status.isCompleted) t.plusSeconds(60) else null, observed)

    @Test fun sameBuildMostAdvancedCopyWins() {
        val pending = b(4, BuildStatus.PENDING, started = null)
        val running = b(4, BuildStatus.RUNNING)
        val failed = b(4, BuildStatus.FAILED)
        assertSame(running, BuildProgress.newer(pending, running))
        assertSame(running, BuildProgress.newer(running, pending))
        assertSame(failed, BuildProgress.newer(running, failed))
        assertSame(failed, BuildProgress.newer(failed, running))
        val later = b(4, BuildStatus.RUNNING, observed = t.plusSeconds(5))
        assertSame(later, BuildProgress.newer(running, later))
        assertEquals("5", BuildProgress.newer(failed, b(5, BuildStatus.PENDING, null))!!.key.id)
        assertSame(running, BuildProgress.newer(null, running))
    }

    @Test fun reconcileTakesFresherHistory() {
        val snap = JobSnapshot(job, latest = b(4, BuildStatus.PENDING, started = null), lastCompleted = b(3, BuildStatus.FAILED))
        val r = BuildProgress.reconcile(snap, listOf(b(4, BuildStatus.RUNNING), b(3, BuildStatus.FAILED)))
        assertEquals(BuildStatus.RUNNING, r.latest!!.status)
        assertEquals("3", r.lastCompleted!!.key.id)
        val done = BuildProgress.reconcile(snap, listOf(b(4, BuildStatus.SUCCEEDED)))
        assertEquals("4", done.lastCompleted!!.key.id)
        val newer = BuildProgress.reconcile(snap, listOf(b(5, BuildStatus.PENDING, null), b(4, BuildStatus.RUNNING)))
        assertEquals("5", newer.latest!!.key.id)
        // Stale history never moves a build back, and another job's history is ignored.
        val ahead = snap.copy(latest = b(4, BuildStatus.SUCCEEDED))
        assertEquals(BuildStatus.SUCCEEDED, BuildProgress.reconcile(ahead, listOf(b(4, BuildStatus.RUNNING))).latest!!.status)
        val other = JobSnapshot(JobKey(job.pipeline, "other"), latest = null, lastCompleted = null)
        assertSame(other, BuildProgress.reconcile(other, listOf(b(4, BuildStatus.RUNNING))))
    }

    @Test fun liveLogMeansStarted() {
        assertEquals(BuildStatus.RUNNING, BuildProgress.streaming(b(4, BuildStatus.PENDING, null)).status)
        assertEquals(BuildStatus.FAILED, BuildProgress.streaming(b(4, BuildStatus.FAILED)).status)
    }
}

package dev.pipedeck

import dev.pipedeck.TestData.T0
import dev.pipedeck.TestData.build
import dev.pipedeck.TestData.pipeline
import dev.pipedeck.application.inbox.ActivityKind
import dev.pipedeck.application.inbox.InboxItem
import dev.pipedeck.application.notification.NotificationCoalescer
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.JobKey
import org.junit.Assert.*
import org.junit.Test

class NotificationCoalescerTest {
    private fun item(p: String, job: String, s: BuildStatus): InboxItem {
        val b = build(JobKey(pipeline(p, id = p), job), 1, s)
        return InboxItem(b.key.stableId, b, b.key.job.pipeline, ActivityKind.SUCCEEDED, null, T0, true, true, false)
    }

    @Test fun oneBalloonPerPipelineFailuresFirstAndSummaryBeyondThree() {
        val web = listOf(item("web", "test", BuildStatus.FAILED), item("web", "build", BuildStatus.SUCCEEDED), item("web", "lint", BuildStatus.FAILED))
        val api = item("api", "deploy", BuildStatus.SUCCEEDED)
        val batches = NotificationCoalescer.batches(web + api)
        assertEquals(listOf("web", "api"), batches.map { it.pipeline!!.name })
        assertEquals(listOf("lint", "test", "build"), batches[0].items.map { it.jobName })

        val many = listOf("a", "b", "c", "d").map { item(it, "j", BuildStatus.FAILED) }
        val summary = NotificationCoalescer.batches(many).single()
        assertNull(summary.pipeline)
        assertEquals(4, summary.items.size)
        assertTrue(NotificationCoalescer.batches(emptyList()).isEmpty())
    }

    private fun item(p: String, job: String, n: Int, s: BuildStatus): InboxItem {
        val b = build(JobKey(pipeline(p, id = p), job), n, s)
        return InboxItem(b.key.stableId, b, b.key.job.pipeline, ActivityKind.SUCCEEDED, null, T0, true, true, false)
    }

    @Test fun laterChangesUpdateTheOpenBalloonNewestPerJob() {
        class Balloon(var open: Boolean = true)
        val m = dev.pipedeck.application.notification.BalloonMerger<InboxItem, Balloon>({ it.build.key.job.stableId }, { it.open })
        val first = Balloon()
        val (a, oldA) = m.merge("web", listOf(item("web", "build", 1, BuildStatus.SUCCEEDED)), T0)
        assertEquals(1, a.size); assertNull(oldA)
        m.shown("web", first)
        val (b, oldB) = m.merge("web", listOf(item("web", "test", 1, BuildStatus.FAILED), item("web", "build", 2, BuildStatus.SUCCEEDED)), T0.plusSeconds(60))
        assertSame("the earlier balloon is replaced", first, oldB)
        assertEquals("newest build per job", listOf("build #2", "test #1"), b.map { it.build.key.title }.sorted())
        val second = Balloon(); m.shown("web", second)
        assertEquals("other subjects are separate", 1, m.merge("api", listOf(item("api", "deploy", 1, BuildStatus.SUCCEEDED)), T0.plusSeconds(61)).first.size)
        second.open = false
        val (c, oldC) = m.merge("web", listOf(item("web", "lint", 1, BuildStatus.FAILED)), T0.plusSeconds(90))
        assertEquals("a closed balloon starts over", 1 to null, c.size to oldC)
        m.shown("web", Balloon())
        val (d, oldD) = m.merge("web", listOf(item("web", "lint", 2, BuildStatus.SUCCEEDED)), T0.plusSeconds(90 + 301))
        assertEquals("quiet for longer than the window starts over", 1 to null, d.size to oldD)
        val big = (1..30).map { item("web", "j$it", 1, BuildStatus.SUCCEEDED) }
        assertEquals(dev.pipedeck.application.notification.BalloonMerger.MAX_ITEMS, m.merge("web", big, T0.plusSeconds(400)).first.size)
    }

    @Test fun titlesCountByStatusFailuresFirst() {
        val c = NotificationCoalescer
        assertEquals("web: test #1 failed", c.title("web", listOf(item("web", "test", 1, BuildStatus.FAILED))))
        assertEquals("web: 3 jobs succeeded", c.title("web", listOf("a", "b", "c").map { item("web", it, 1, BuildStatus.SUCCEEDED) }))
        val mixed = listOf(item("web", "a", 1, BuildStatus.SUCCEEDED), item("web", "b", 1, BuildStatus.FAILED), item("web", "c", 1, BuildStatus.SUCCEEDED))
        assertEquals("web: 1 failed, 2 succeeded", c.title("web", mixed))
        val many = (1..10).map { item("web", "j$it", 1, BuildStatus.SUCCEEDED) }
        assertTrue(c.listing(many).endsWith(" and 2 more"))
    }
}

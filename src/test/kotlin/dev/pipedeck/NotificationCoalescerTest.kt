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
}

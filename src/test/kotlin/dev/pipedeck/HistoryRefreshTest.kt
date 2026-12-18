package dev.pipedeck

import dev.pipedeck.domain.model.*
import dev.pipedeck.ui.details.PipelineDetailPanel.Companion.historyIsBehind
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class HistoryRefreshTest {
    private val now = Instant.parse("2026-12-17T10:00:00Z")
    private val job = JobKey(PipelineKey("concourse", "https://ci", "team", "1", "app", emptyMap()), "update")
    private fun b(id: Long, status: BuildStatus) = BuildSummary(BuildKey(job, id.toString(), (id - 100).toString()), status, null, null, now)

    @Test fun pendingBuildAheadOfTheJobViewDoesNotReloadEveryRefresh() {
        // Fly's job view says #399 (running) while the history already starts with pending #400.
        val history = listOf(b(400, BuildStatus.PENDING), b(399, BuildStatus.RUNNING), b(398, BuildStatus.FAILED))
        assertFalse(historyIsBehind(b(399, BuildStatus.RUNNING), history))
    }

    @Test fun reloadsWhenTheLatestBuildChangesStatusOrIsNew() {
        val history = listOf(b(399, BuildStatus.RUNNING), b(398, BuildStatus.FAILED))
        assertTrue(historyIsBehind(b(399, BuildStatus.SUCCEEDED), history))
        assertTrue(historyIsBehind(b(401, BuildStatus.PENDING), history))
        assertFalse(historyIsBehind(b(397, BuildStatus.FAILED), history))
        assertFalse(historyIsBehind(null, history))
    }
}

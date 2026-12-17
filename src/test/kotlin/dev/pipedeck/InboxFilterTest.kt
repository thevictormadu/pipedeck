package dev.pipedeck

import dev.pipedeck.TestData.T0
import dev.pipedeck.TestData.job
import dev.pipedeck.TestData.pipeline
import dev.pipedeck.TestData.snapshot
import dev.pipedeck.application.filter.*
import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.application.inbox.*
import dev.pipedeck.domain.model.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Duration

class InboxFilterTest {
    private val p = pipeline("alpha")

    private fun observed(vararg builds: Pair<Int, BuildStatus>) =
        InboxReducer.observe(listOf(snapshot(p, job(p, "build", *builds))))

    @Test fun firstSyncIsReadBaselineAndNotChanged() {
        val u = InboxReducer.reduce(InboxState(), observed(1 to BuildStatus.FAILED), T0)
        assertTrue(u.state.initialized)
        assertTrue(u.changed.isEmpty())
        assertTrue(u.state.items.values.none { it.unread })
    }

    @Test fun repeatedPollsDoNotDuplicateOrRenotify() {
        var s = InboxReducer.reduce(InboxState(), observed(1 to BuildStatus.FAILED), T0).state
        val u1 = InboxReducer.reduce(s, observed(2 to BuildStatus.FAILED, 1 to BuildStatus.FAILED), T0.plusSeconds(30))
        assertEquals(1, u1.changed.size)
        s = u1.state
        val u2 = InboxReducer.reduce(s, observed(2 to BuildStatus.FAILED, 1 to BuildStatus.FAILED), T0.plusSeconds(60))
        assertTrue(u2.changed.isEmpty())
        assertEquals(s.items.size, u2.state.items.size)
    }

    @Test fun transitionMarksUnreadAgain() {
        var s = InboxReducer.reduce(InboxState(), observed(1 to BuildStatus.SUCCEEDED), T0).state
        s = InboxReducer.reduce(s, observed(2 to BuildStatus.RUNNING, 1 to BuildStatus.SUCCEEDED), T0.plusSeconds(30)).state
        s = InboxReducer.markRead(s, s.items.keys, true)
        assertTrue(s.items.values.none { it.unread })
        val u = InboxReducer.reduce(s, observed(2 to BuildStatus.FAILED, 1 to BuildStatus.SUCCEEDED), T0.plusSeconds(60))
        assertEquals(1, u.changed.size)
        assertTrue(u.changed.single().unread)
    }

    @Test fun markUnreadAndRead() {
        var s = InboxReducer.reduce(InboxState(), observed(1 to BuildStatus.FAILED), T0).state
        val key = s.items.keys.single()
        s = InboxReducer.markRead(s, listOf(key), false)
        assertTrue(s.items.getValue(key).unread)
        s = InboxReducer.markRead(s, listOf(key), true)
        assertFalse(s.items.getValue(key).unread)
    }

    @Test fun recoveryIsDetected() {
        assertEquals(ActivityKind.RECOVERED, InboxReducer.kindOf(BuildStatus.SUCCEEDED, BuildStatus.FAILED))
    }

    @Test fun scopeRemovalDropsItems() {
        val s = InboxReducer.reduce(InboxState(), observed(1 to BuildStatus.FAILED), T0).state
        assertTrue(InboxReducer.retainScope(s) { false }.items.isEmpty())
    }

    @Test fun oldReadItemsAreRetired() {
        val s = InboxReducer.reduce(InboxState(), observed(1 to BuildStatus.FAILED), T0).state
        val later = T0.plus(InboxReducer.MAX_AGE).plus(Duration.ofDays(1))
        assertTrue(InboxReducer.reduce(s, emptyList(), later).state.items.isEmpty())
    }

    private fun view(name: String, vararg builds: Pair<Int, BuildStatus>): PipelineView {
        val k = pipeline(name)
        val snap = snapshot(k, job(k, "build", *builds))
        return PipelineView(snap, PipelineSummary.of(snap))
    }

    @Test fun pipelineFiltersCombine() {
        val a = view("alpha", 1 to BuildStatus.FAILED)
        val b = view("beta", 1 to BuildStatus.SUCCEEDED)
        val none = Attention(emptySet(), emptySet())
        val now = T0.plusSeconds(60)
        fun f(flt: PipelineFilter, att: Attention = none, unread: Set<String> = emptySet()) =
            listOf(a, b).filter { flt.matches(it, att, it.key.stableId in unread, now) }
        assertEquals(2, f(PipelineFilter()).size)
        assertEquals(listOf(a), f(PipelineFilter(statuses = setOf(PipelineStatusChoice.FAILED))))
        assertEquals(listOf(b), f(PipelineFilter(search = "BET")))
        assertTrue(f(PipelineFilter(scope = PipelineScope.FAVOURITES)).isEmpty())
        assertEquals(listOf(b), f(PipelineFilter(scope = PipelineScope.FAVOURITES), Attention(setOf(b.key.stableId), emptySet())))
        assertEquals(listOf(a), f(PipelineFilter(scope = PipelineScope.UNREAD), unread = setOf(a.key.stableId)))
        assertEquals(2, f(PipelineFilter(range = TimeRange.HOUR)).size)
    }

    @Test fun recentlyUpdatedSortPutsNewestFirstAndNoActivityLast() {
        val old = view("old", 1 to BuildStatus.SUCCEEDED)
        val empty = view("empty")
        val k = pipeline("fresh")
        val fresh = PipelineView(snapshot(k), old.summary.copy(lastActivityAt = T0.plusSeconds(500)))
        val sorted = listOf(empty, old, fresh).sortedWith(PipelineSort.RECENT.comparator())
        assertEquals(listOf("fresh", "old", "empty"), sorted.map { it.key.name })
        val byStatus = listOf(view("ok", 1 to BuildStatus.SUCCEEDED), view("bad", 1 to BuildStatus.FAILED)).sortedWith(PipelineSort.STATUS.comparator())
        assertEquals("bad", byStatus.first().key.name)
    }
}

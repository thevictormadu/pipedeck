package dev.pipedeck

import dev.pipedeck.TestData.T0
import dev.pipedeck.TestData.job
import dev.pipedeck.TestData.pipeline
import dev.pipedeck.TestData.snapshot
import dev.pipedeck.application.filter.*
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

    private fun items(): List<InboxItem> {
        var s = InboxReducer.reduce(InboxState(), observed(1 to BuildStatus.SUCCEEDED), T0).state
        s = InboxReducer.reduce(s, observed(2 to BuildStatus.FAILED, 1 to BuildStatus.SUCCEEDED), T0.plusSeconds(30)).state
        return s.ordered
    }

    @Test fun filtersCombine() {
        val all = items()
        val none = Attention(emptySet(), emptySet())
        val now = T0.plusSeconds(60)
        assertEquals(all.size, InboxFilter().apply(all, none, now).size)
        val failed = InboxFilter(statuses = setOf(BuildStatus.FAILED)).apply(all, none, now)
        assertTrue(failed.isNotEmpty() && failed.all { it.status == BuildStatus.FAILED })
        assertTrue(InboxFilter(favouritesOnly = true).apply(all, none, now).isEmpty())
        assertEquals(all.size, InboxFilter(favouritesOnly = true).apply(all, Attention(setOf(p.stableId), emptySet()), now).size)
        assertTrue(InboxFilter(search = "no-such").apply(all, none, now).isEmpty())
        assertTrue(InboxFilter(search = "ALPHA").apply(all, none, now).isNotEmpty())
        assertTrue(InboxFilter(unreadOnly = true).apply(all, none, now).all { it.unread })
    }
}

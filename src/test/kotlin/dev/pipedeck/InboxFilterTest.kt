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
        assertEquals(listOf(b), f(PipelineFilter(scope = PipelineScope.FAVOURITES), Attention(setOf(dev.pipedeck.application.presentation.PipelinePresentation.pipelineGroupKey(b)), emptySet())))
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

    @Test fun concourseOrderFollowsTheServerAndBreaksTies() {
        fun v(phase: String, pos: Int) = snapshot(pipeline("ui", vars = mapOf("phase" to JsonScalar.Str(phase)))).copy(position = pos)
            .let { PipelineView(it, PipelineSummary.of(it)) }
        val views = listOf(v("prod", 3), v("ci", 0), v("et", 1), v("stable-it", 2))
        val order = listOf("ci", "et", "stable-it", "prod")
        fun names(s: PipelineSort) = views.sortedWith(s.comparator()).map { (it.key.instanceVars["phase"] as JsonScalar.Str).value }
        assertEquals(order, names(PipelineSort.CONCOURSE))
        assertEquals("instances of one pipeline keep the server's order, not alphabetical", order, names(PipelineSort.NAME))
        assertEquals("equal activity falls back to the server's order", order, names(PipelineSort.RECENT))
    }

    @Test fun instanceFacetsAreDerivedFromVariablesPresent() {
        fun v(vararg vars: Pair<String, JsonScalar>) = snapshot(pipeline("api", vars = mapOf(*vars))).let { PipelineView(it, PipelineSummary.of(it)) }
        val ci = v("phase" to JsonScalar.Str("ci"), "team" to JsonScalar.Str("x"))
        val pr = v("phase" to JsonScalar.Str("ci"), "pr" to JsonScalar.Num("40"), "team" to JsonScalar.Str("x"))
        val cd = v("phase" to JsonScalar.Str("cd"), "team" to JsonScalar.Str("x"))
        val facets = InstanceFacets.compute(listOf(ci, pr, cd))
        // "team" has one value everywhere, so it cannot narrow anything.
        assertEquals(listOf("phase", "pr"), facets.map { it.key })
        val prFacet = facets.first { it.key == "pr" }
        assertEquals(listOf("Has PR", "No PR"), prFacet.options.map(prFacet::label))
        val phase = facets.first { it.key == "phase" }
        assertEquals(listOf("cd", "ci"), phase.options.map(phase::label))

        val none = Attention(emptySet(), emptySet())
        fun f(vars: Map<String, VarChoice>) = listOf(ci, pr, cd).filter { PipelineFilter(vars = vars).matches(it, none, false, T0) }
        assertEquals(listOf(ci, pr), f(mapOf("phase" to VarChoice.Is(JsonScalar.Str("ci")))))
        assertEquals(listOf(ci), f(mapOf("phase" to VarChoice.Is(JsonScalar.Str("ci")), "pr" to VarChoice.Absent)))
        assertEquals(listOf(pr), f(mapOf("pr" to VarChoice.Present)))
        assertTrue(PipelineFilter(vars = mapOf("pr" to VarChoice.Present)).isNarrowing)

        // Many values are still listed (searchable), not collapsed to "has / no".
        val many = (1..20).map { v("target" to JsonScalar.Str("env-$it")) }
        val target = InstanceFacets.compute(many).single()
        assertEquals(20, target.options.size)
        assertTrue(target.options.all { it is VarChoice.Is })
    }

    @Test fun teamFilterMatchesOnlyThatTeam() {
        val a = snapshot(pipeline("api")).let { PipelineView(it, PipelineSummary.of(it)) }
        val b = snapshot(pipeline("api", id = "other").copy(team = "other-team")).let { PipelineView(it, PipelineSummary.of(it)) }
        val none = Attention(emptySet(), emptySet())
        assertEquals(listOf(b), listOf(a, b).filter { PipelineFilter(team = "other-team").matches(it, none, false, T0) })
        assertTrue(PipelineFilter(team = "x").isNarrowing)
    }

    @Test fun projectScopeAndMyBranchUseOnlyLinksAndKnownBranches() {
        fun v(name: String, vars: Map<String, JsonScalar> = emptyMap()) =
            snapshot(pipeline(name, id = name + vars.values.joinToString(), vars = vars)).let { PipelineView(it, PipelineSummary.of(it)) }
        val main = v("web", mapOf("branch" to JsonScalar.Str("main")))
        val feature = v("web", mapOf("branch" to JsonScalar.Str("feature/x")))
        val pinned = v("api")
        val unknown = v("batch")
        val other = v("billing")
        val key = { v: PipelineView -> dev.pipedeck.application.presentation.PipelinePresentation.pipelineGroupKey(v) }
        // Linking "web" links all its instances; "batch" is linked without saying which branch it builds.
        val att = Attention(emptySet(), emptySet(), mapOf(key(main) to "", key(pinned) to "main", key(unknown) to ""))
        val all = listOf(main, feature, pinned, unknown, other)
        fun f(flt: PipelineFilter) = all.filter { flt.matches(it, att, false, T0) }
        assertEquals(listOf(main, feature, pinned, unknown), f(PipelineFilter(scope = PipelineScope.PROJECT)))
        // An instance variable decides per instance; otherwise the linked branch; unknown never matches.
        assertEquals(listOf(main, pinned), f(PipelineFilter(scope = PipelineScope.PROJECT, branch = "main")))
        assertEquals(listOf(feature), f(PipelineFilter(scope = PipelineScope.PROJECT, branch = "feature/x")))
        assertTrue(all.none { PipelineFilter(scope = PipelineScope.PROJECT).matches(it, Attention(emptySet(), emptySet()), false, T0) })
    }

    @Test fun pullRequestInstancesMatchTheirHeadBranchNotTheLinkedOne() {
        fun v(vars: Map<String, JsonScalar>) =
            snapshot(pipeline("orch", id = vars.values.joinToString(), vars = vars)).let { PipelineView(it, PipelineSummary.of(it)) }
        val ci = v(mapOf("phase" to JsonScalar.Str("ci")))
        val pr670 = v(mapOf("phase" to JsonScalar.Str("ci"), "pr" to JsonScalar.Str("670")))
        val pr671 = v(mapOf("phase" to JsonScalar.Str("ci"), "pr" to JsonScalar.Str("671")))
        val group = dev.pipedeck.application.presentation.PipelinePresentation.pipelineGroupKey(ci)
        val att = Attention(emptySet(), emptySet(), mapOf(group to "main"), mapOf(pr670.key.stableId to "fix/vulns"))
        val all = listOf(ci, pr670, pr671)
        fun f(branch: String) = all.filter { PipelineFilter(scope = PipelineScope.PROJECT, branch = branch).matches(it, att, false, T0) }
        assertEquals(listOf(pr670), f("fix/vulns"))
        // On main only the non-PR instances; a PR instance whose head is not known yet is not assumed to build main.
        assertEquals(listOf(ci), f("main"))
    }

    @Test fun favouritingAPipelineIncludesAllItsInstances() {
        fun v(name: String, branch: String) = snapshot(pipeline(name, id = name + branch, vars = mapOf("branch" to JsonScalar.Str(branch))))
            .let { PipelineView(it, PipelineSummary.of(it)) }
        val main = v("web", "main"); val feature = v("web", "feature/x"); val other = v("api", "main")
        val key = { v: PipelineView -> dev.pipedeck.application.presentation.PipelinePresentation.pipelineGroupKey(v) }
        val att = Attention(setOf(key(main)), emptySet())
        assertEquals(listOf(main, feature), listOf(main, feature, other).filter { PipelineFilter(scope = PipelineScope.FAVOURITES).matches(it, att, false, T0) })
        // A favourite saved per instance (older settings) no longer matches until migrated to the pipeline key.
        assertTrue(listOf(main).none { PipelineFilter(scope = PipelineScope.FAVOURITES).matches(it, Attention(setOf(main.key.stableId), emptySet()), false, T0) })
    }

    @Test
    fun `list view settings round trip without search text`() {
        val f = PipelineFilter(search = "deploy", statuses = setOf(PipelineStatusChoice.FAILED), scope = PipelineScope.PROJECT,
            range = TimeRange.DAY, sort = PipelineSort.STATUS, vars = mapOf("target" to VarChoice.Is(JsonScalar.Str("stable-it")), "pr" to VarChoice.Absent),
            branch = "main", team = "cp-olympus")
        val saved = PipelineViewStore.read(PipelineViewStore.write(f, "TEAM", mapOf("env" to "n:3")))
        assertEquals(f.copy(search = "", vars = emptyMap()), saved.filter)
        assertEquals("TEAM", saved.grouping)
        assertEquals(mapOf("target" to "s:stable-it", "pr" to "absent", "env" to "n:3"), saved.varTokens)
    }

    @Test
    fun `stale list view values read back as defaults`() {
        val saved = PipelineViewStore.read(mapOf("sort" to "GONE", "scope" to "ALL", "status" to "NOPE", "branch" to "main", "team" to ""))
        assertEquals(PipelineFilter(), saved.filter) // a branch only applies to "This project"
        assertEquals(PipelineFilter(), PipelineViewStore.read(emptyMap()).filter)
    }
}

package dev.pipedeck

import dev.pipedeck.application.correlation.*
import dev.pipedeck.domain.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.Instant

class CommitTrackerTest {
    private val revA = "a".repeat(40)
    private val revB = "b".repeat(40)
    private val old = "0".repeat(40)
    private fun p(name: String, vararg vars: Pair<String, String>) =
        PipelineKey("fly", "s", "t", null, name, vars.associate { it.first to JsonScalar.Str(it.second) })
    private fun gk(name: String) = "fly|s|t|$name"
    private fun v(rev: String, branch: String = "main") = ResourceVersion(rev, branch, null, null)
    private fun ok(vararg vs: ResourceVersion) = CiResult.Success(vs.toList(), Instant.EPOCH)
    private val t0 = Instant.parse("2026-12-17T10:00:00Z")
    private fun at(s: Long) = t0.plusSeconds(s)
    private fun build(job: PipelineKey, n: Int, start: Instant?, revision: String? = null) =
        BuildSummary(BuildKey(JobKey(job, "unit"), "$n", "$n"), BuildStatus.SUCCEEDED, start, start, start ?: t0, revision)

    @Test fun targetsAreLinkedInstancesWithAResourceForThatRootAndBranch() {
        val bindings = mapOf(
            gk("app") to PipelineBinding("", "/w/app", "src"),
            gk("app-unbound") to PipelineBinding("main", "/w/app", ""),
            gk("lib") to PipelineBinding("", "/w/lib", "src"),
            gk("any-root") to PipelineBinding("", "", "src"),
        )
        val instances = mapOf(
            gk("app") to listOf(p("app", "phase" to "ci"), p("app", "phase" to "ci", "pr" to "40"), p("app", "branch" to "feature"), p("app", "branch" to "main")),
            gk("lib") to listOf(p("lib")),
            gk("any-root") to listOf(p("any-root")),
        )
        val (multi, unbound) = CommitTargets.select("/w/app", singleRoot = false, branch = "main", bindings = bindings, instances = instances)
        assertEquals(listOf(p("app", "phase" to "ci"), p("app", "branch" to "main")), multi.map { it.pipeline })
        assertEquals(listOf("app-unbound"), unbound)
        // In a single-root project a binding without a root applies too.
        val (single, _) = CommitTargets.select("/w/app", singleRoot = true, branch = "main", bindings = bindings, instances = instances)
        assertTrue(single.any { it.pipeline == p("any-root") })
    }

    private fun track(vararg targets: TrackTarget) =
        CommitTrack(1, "/w/app", "app", revA, "origin/main", t0, at(600), targets.toList())

    /** Spec acceptance example with Fly's evidence: A pushed, B detected later; only builds in A's window are candidates. */
    @Test fun revisionAVersusBAndUnrelatedBuilds() {
        val ci = p("app", "phase" to "ci")
        val other = p("other")
        var tr = track(TrackTarget(ci, "src"))
        tr = CommitTracker.update(tr, mapOf(0 to ok(v(old))), null, at(1))
        assertEquals(TrackPhase.WAITING, tr.phase)
        tr = CommitTracker.update(tr, mapOf(0 to ok(v(revA), v(old))), at(1), at(21))
        assertEquals(TrackPhase.DETECTED, tr.phase)
        assertEquals(at(1), tr.targets[0].detectedAfter)
        assertTrue(tr.active) // keeps watching for a newer version
        tr = CommitTracker.update(tr, mapOf(0 to ok(v(revB), v(revA), v(old))), at(21), at(41))
        assertEquals(at(21), tr.targets[0].supersededAfter)
        assertFalse(tr.active)

        assertEquals(Confidence.CANDIDATE, BuildMatcher.classify(ci, build(ci, 142, at(15)), tr))
        assertNull("started after B was detected", BuildMatcher.classify(ci, build(ci, 143, at(50)), tr))
        assertNull("before A was detected", BuildMatcher.classify(ci, build(ci, 141, t0), tr))
        assertNull("unrelated pipeline", BuildMatcher.classify(other, build(other, 144, at(15)), tr))
        assertNull("no start time", BuildMatcher.classify(ci, build(ci, 145, null), tr))
        // A provider that reports the input revision gives exact answers either way.
        assertEquals(Confidence.EXACT, BuildMatcher.classify(other, build(other, 146, at(50), revA), tr))
        assertNull(BuildMatcher.classify(ci, build(ci, 147, at(15), revB), tr))
    }

    @Test fun alreadyKnownOtherBranchAndFailuresAreExplicit() {
        val ci = p("app")
        val known = CommitTracker.update(track(TrackTarget(ci, "src")), mapOf(0 to ok(v(revA))), null, at(1))
        assertEquals(TrackPhase.DETECTED, known.phase)
        assertNull("window start unknown", known.targets[0].detectedAfter)
        assertNull(BuildMatcher.classify(ci, build(ci, 1, at(5)), known))

        val other = CommitTracker.update(track(TrackTarget(ci, "src")), mapOf(0 to ok(v(old, "develop"))), null, at(1))
        assertEquals(TrackPhase.NOT_FOLLOWED, other.phase)
        assertEquals("tracks develop", other.targets[0].note)

        val failed = CommitTracker.update(track(TrackTarget(ci, "src")), mapOf(0 to CiResult.Failure(FailureReason.UNKNOWN, "offline")), null, at(1))
        assertEquals(TrackPhase.WAITING, failed.phase)
        assertEquals("offline", failed.targets[0].note)
    }

    @Test fun waitingIsBoundedCancellableAndReplacedByANewerPush() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            var calls = 0
            val tracker = CommitTracker(scope, { _, _ -> calls++; ok(v(old)) }, {}, poll = Duration.ofMillis(20), timeout = Duration.ofMillis(200))
            val a = tracker.start("/w/app", "app", revA, "origin/main", listOf(TrackTarget(p("app"), "src")), emptyList())
            withTimeout(3_000) { while (tracker.tracks.single().phase == TrackPhase.WAITING) delay(10) }
            assertEquals(TrackPhase.TIMED_OUT, tracker.tracks.single().phase)
            val stopped = calls
            delay(100)
            assertEquals("no polling after the deadline", stopped, calls)

            val b = tracker.start("/w/app", "app", revB, "origin/main", listOf(TrackTarget(p("app"), "src")), emptyList())
            assertEquals(listOf(b.id), tracker.tracks.map { it.id }) // replaces the older push of the same root
            tracker.cancel(b.id)
            assertEquals(TrackPhase.CANCELLED, tracker.tracks.single().phase)
            assertNotEquals(a.id, b.id)

            val none = tracker.start("/w/app", "app", revA, "origin/main", emptyList(), listOf("app-unbound"))
            assertEquals(TrackPhase.NOT_FOLLOWED, none.phase)
        } finally { scope.cancel() }
    }
}

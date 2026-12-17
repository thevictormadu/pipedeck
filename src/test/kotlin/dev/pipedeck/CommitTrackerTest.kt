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
        assertEquals("no resource, or no root in a multi-root project", listOf("any-root", "app-unbound"), unbound)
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

    /** Related group: one row per job, only for detected targets, newest track wins, nothing for unrelated pipelines. */
    @Test fun relatedBuildsComeOnlyFromDetectionWindows() {
        val ci = p("app", "phase" to "ci")
        val other = p("other")
        var tr = track(TrackTarget(ci, "src"))
        tr = CommitTracker.update(tr, mapOf(0 to ok(v(old))), null, at(1))
        tr = CommitTracker.update(tr, mapOf(0 to ok(v(revA), v(old))), at(1), at(21))
        fun job(key: PipelineKey, name: String, latest: BuildSummary?, completed: BuildSummary? = latest) =
            JobSnapshot(JobKey(key, name), latest = latest, lastCompleted = completed)
        fun b(key: PipelineKey, job: String, n: Int, start: Instant, status: BuildStatus = BuildStatus.SUCCEEDED) =
            BuildSummary(BuildKey(JobKey(key, job), "$n", "$n"), status, start, null, start)
        val unitRunning = b(ci, "unit", 12, at(30), BuildStatus.RUNNING)
        val unitDone = b(ci, "unit", 11, at(10))
        val snaps = listOf(
            PipelineSnapshot(ci, false, false, listOf(
                job(ci, "unit", unitRunning, unitDone),
                job(ci, "lint", b(ci, "lint", 3, t0)), // started before detection
            ), true, at(30)),
            PipelineSnapshot(other, false, false, listOf(job(other, "x", b(other, "x", 1, at(30)))), true, at(30)),
        )
        val related = RelatedBuilds.find(listOf(tr), snaps)
        assertEquals(listOf(unitRunning.key), related.map { it.build.key })
        assertEquals(Confidence.CANDIDATE, related.single().confidence)

        // Once B supersedes A at 40s, a build starting later is not related, but the job's earlier candidate is.
        val later = b(ci, "unit", 13, at(50))
        val superseded = CommitTracker.update(tr, mapOf(0 to ok(v(revB), v(revA))), at(40), at(60))
        val snaps2 = listOf(snaps[0].copy(jobs = listOf(job(ci, "unit", later, unitDone.copy(startedAt = at(25))))))
        assertEquals(listOf("11"), RelatedBuilds.find(listOf(superseded), snaps2).map { it.build.key.number })
        assertTrue("waiting track relates nothing", RelatedBuilds.find(listOf(track(TrackTarget(ci, "src"))), snaps).isEmpty())
    }

    @Test fun relatedNotificationsNeverClaimTheCommitWithoutExactEvidence() {
        val ci = p("app")
        val tr = track(TrackTarget(ci, "src"))
        fun rb(status: BuildStatus, c: Confidence) = RelatedBuild(ci,
            BuildSummary(BuildKey(JobKey(ci, "unit"), "7", "7"), status, at(5), at(9), at(9)), c, tr)
        val candidate = rb(BuildStatus.SUCCEEDED, Confidence.CANDIDATE)
        assertEquals("Possibly related to your push · app: unit #7 succeeded", dev.pipedeck.application.notification.RelatedNotifications.title(candidate))
        assertTrue(dev.pipedeck.application.notification.RelatedNotifications.content(candidate).contains("does not report"))
        assertEquals("Your changes built · app: unit #7 succeeded", dev.pipedeck.application.notification.RelatedNotifications.title(rb(BuildStatus.SUCCEEDED, Confidence.EXACT)))
        val running = rb(BuildStatus.RUNNING, Confidence.CANDIDATE)
        val done = rb(BuildStatus.FAILED, Confidence.CANDIDATE)
        assertEquals(listOf(done), dev.pipedeck.application.notification.RelatedNotifications.due(listOf(running, done), emptySet()))
        assertTrue("once only", dev.pipedeck.application.notification.RelatedNotifications.due(listOf(done), setOf(done.build.key.stableId)).isEmpty())
    }
}

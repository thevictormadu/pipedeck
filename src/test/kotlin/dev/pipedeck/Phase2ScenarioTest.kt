package dev.pipedeck

import dev.pipedeck.application.correlation.*
import dev.pipedeck.application.notification.RelatedNotifications
import dev.pipedeck.domain.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** PD-056: the spec's correlation scenarios through the whole chain, with only the evidence Fly provides. */
class Phase2ScenarioTest {
    private val old = "0".repeat(40)
    private val revA = "a".repeat(40)
    private val revB = "b".repeat(40)
    private val t0 = Instant.parse("2026-12-17T10:00:00Z")
    private fun at(s: Long) = t0.plusSeconds(s)
    private fun p(name: String, vararg vars: Pair<String, String>) =
        PipelineKey("fly", "s", "t", null, name, vars.associate { it.first to JsonScalar.Str(it.second) })
    private fun gk(name: String) = "fly|s|t|$name"
    private fun v(rev: String, branch: String = "main") = ResourceVersion(rev, branch, null, null)
    private fun ok(vararg vs: ResourceVersion) = CiResult.Success(vs.toList(), Instant.EPOCH)
    private fun b(key: PipelineKey, job: String, n: Int, start: Instant, status: BuildStatus = BuildStatus.FAILED, revision: String? = null) =
        BuildSummary(BuildKey(JobKey(key, job), "$n", "$n"), status, start, start.plusSeconds(60), start, revision)
    private fun snap(key: PipelineKey, vararg jobs: JobSnapshot) = PipelineSnapshot(key, false, false, jobs.toList(), true, at(100))
    private fun job(key: PipelineKey, name: String, latest: BuildSummary?, completed: BuildSummary? = latest) =
        JobSnapshot(JobKey(key, name), latest = latest, lastCompleted = completed)
    private fun repo(head: String, upstreamHead: String, branch: String? = "main", path: String = "/w/payment") =
        RepoState(path, path.substringAfterLast('/'), branch, head, branch?.let { "origin/$it" }, upstreamHead)

    private fun pushed(before: RepoState, after: RepoState) =
        RepoChanges.diff(listOf(before), listOf(after)).filterIsInstance<RepoChange.Pushed>()

    /**
     * Spec acceptance example: payment-service mapped, A pushed, #142 ran with A, #143 with B, unrelated #144. With Fly
     * there is no build input revision, so #142 is only a candidate for A and #143 for B; #144 is never related.
     */
    @Test fun revisionAThenBWithAnUnrelatedBuild() {
        val ci = p("payment-service", "phase" to "ci")
        val unrelated = p("reports")
        // A local commit is not a push; pushing A is.
        assertTrue(pushed(repo(old, old), repo(revA, old)).isEmpty())
        val pushA = pushed(repo(revA, old), repo(revA, revA)).single()
        assertEquals(revA, pushA.revision)

        val bindings = mapOf(gk("payment-service") to PipelineBinding("main", "/w/payment", "src"))
        val instances = mapOf(gk("payment-service") to listOf(ci), gk("reports") to listOf(unrelated))
        val (targets, unbound) = CommitTargets.select("/w/payment", true, "main", bindings, instances)
        assertEquals(listOf(ci), targets.map { it.pipeline })
        assertTrue(unbound.isEmpty())

        var a = CommitTrack(1, "/w/payment", "payment", revA, "origin/main", at(0), at(600), targets)
        a = CommitTracker.update(a, mapOf(0 to ok(v(old))), null, at(1))
        a = CommitTracker.update(a, mapOf(0 to ok(v(revA), v(old))), at(1), at(21))
        // B pushed at 30 s; Concourse detects it between 30 s and 50 s, which closes A's window at A's last poll (41 s).
        var bt = CommitTrack(2, "/w/payment", "payment", revB, "origin/main", at(30), at(630), targets)
        bt = CommitTracker.update(bt, mapOf(0 to ok(v(revA), v(old))), null, at(30))
        a = CommitTracker.update(a, mapOf(0 to ok(v(revA), v(old))), at(21), at(41))
        bt = CommitTracker.update(bt, mapOf(0 to ok(v(revB), v(revA))), at(30), at(50))
        a = CommitTracker.update(a, mapOf(0 to ok(v(revB), v(revA))), at(41), at(61))
        assertEquals(at(41), a.targets[0].supersededAfter)

        val b142 = b(ci, "unit", 142, at(25))
        val b143 = b(ci, "unit", 143, at(55), BuildStatus.SUCCEEDED)
        val b144 = b(unrelated, "nightly", 144, at(55))
        val related = RelatedBuilds.find(listOf(a, bt), listOf(snap(ci, job(ci, "unit", b143, b142)), snap(unrelated, job(unrelated, "nightly", b144))))
        assertEquals(mapOf("142" to revA, "143" to revB), related.associate { it.build.key.number to it.track.revision })
        assertTrue(related.all { it.confidence == Confidence.CANDIDATE })

        val titles = RelatedNotifications.due(related, emptySet()).map(RelatedNotifications::title)
        assertEquals(2, titles.size)
        assertTrue("never claims the user's changes without exact evidence", titles.all { it.startsWith("Possibly related") && "Your changes" !in it })
        assertTrue(RelatedNotifications.due(related, related.map { it.build.key.stableId }.toSet()).isEmpty())
    }

    /** When a provider does report revisions, A's build is exact for A only and B's build is never claimed for A. */
    @Test fun exactEvidenceMatchesOnlyItsRevision() {
        val ci = p("payment-service")
        var a = CommitTrack(1, "/w/payment", "payment", revA, "origin/main", at(0), at(600), listOf(TrackTarget(ci, "src")))
        a = CommitTracker.update(a, mapOf(0 to ok(v(old))), null, at(1))
        a = CommitTracker.update(a, mapOf(0 to ok(v(revA), v(old))), at(1), at(21))
        val withA = b(ci, "unit", 142, at(25), BuildStatus.SUCCEEDED, revision = revA)
        val withB = b(ci, "lint", 143, at(26), revision = revB)
        val related = RelatedBuilds.find(listOf(a), listOf(snap(ci, job(ci, "unit", withA), job(ci, "lint", withB))))
        assertEquals(listOf("142" to Confidence.EXACT), related.map { it.build.key.number to it.confidence })
        assertEquals("Your changes built · payment-service: unit #142 succeeded", RelatedNotifications.title(related.single()))
    }

    /** Branch ambiguity: only the instance building the pushed branch is followed; a resource on another branch is reported, not guessed. */
    @Test fun branchAmbiguityIsExplicit() {
        val mainI = p("web", "branch" to "main")
        val featureI = p("web", "branch" to "feature/login")
        val plain = p("api")
        val bindings = mapOf(gk("web") to PipelineBinding("", "/w/payment", "src"), gk("api") to PipelineBinding("", "/w/payment", "repo"))
        val instances = mapOf(gk("web") to listOf(mainI, featureI), gk("api") to listOf(plain))
        val push = pushed(repo(revA, old, "feature/login"), repo(revA, revA, "feature/login")).single()
        val (targets, _) = CommitTargets.select("/w/payment", true, push.upstream.substringAfter('/'), bindings, instances)
        assertEquals(setOf(featureI, plain), targets.map { it.pipeline }.toSet())

        var t = CommitTrack(1, "/w/payment", "payment", revA, push.upstream, at(0), at(600), targets)
        val apiIndex = targets.indexOfFirst { it.pipeline == plain }
        val webIndex = 1 - apiIndex
        t = CommitTracker.update(t, mapOf(apiIndex to ok(v(old, "main")), webIndex to ok(v(old, "feature/login"))), null, at(1))
        assertEquals(TargetState.OTHER_BRANCH, t.targets[apiIndex].state)
        assertEquals("tracks main", t.targets[apiIndex].note)
        assertEquals(TrackPhase.WAITING, t.phase) // still following the feature instance
        t = CommitTracker.update(t, mapOf(webIndex to ok(v(revA, "feature/login"), v(old, "feature/login"))), at(1), at(21))
        assertEquals(TrackPhase.DETECTED, t.phase)
        val api = b(plain, "build", 9, at(25))
        assertTrue("other-branch target never yields candidates", RelatedBuilds.find(listOf(t), listOf(snap(plain, job(plain, "build", api)))).isEmpty())

        // Detached HEAD has no upstream, so nothing is followed.
        assertTrue(pushed(repo(revA, old, null), repo(revB, old, null)).isEmpty())
    }

    /** Multi-root: a push in one root follows only pipelines bound to that root; pipelines without a root are named. */
    @Test fun multiRootFollowsOnlyTheRootThatWasPushed() {
        val api = p("api"); val web = p("web"); val legacy = p("legacy")
        val bindings = mapOf(
            gk("api") to PipelineBinding("", "/w/api", "src"),
            gk("web") to PipelineBinding("", "/w/web", "src"),
            gk("legacy") to PipelineBinding("", "", "src"),
        )
        val instances = mapOf(gk("api") to listOf(api), gk("web") to listOf(web), gk("legacy") to listOf(legacy))
        val before = listOf(repo(old, old, path = "/w/api"), repo(revA, old, path = "/w/web"))
        val after = listOf(repo(old, old, path = "/w/api"), repo(revA, revA, path = "/w/web"))
        val push = RepoChanges.diff(before, after).filterIsInstance<RepoChange.Pushed>().single()
        assertEquals("/w/web", push.rootPath)
        val (targets, unbound) = CommitTargets.select(push.rootPath, false, "main", bindings, instances)
        assertEquals(listOf(web), targets.map { it.pipeline })
        assertEquals(listOf("legacy"), unbound)
    }

    /** A newer push keeps an older one that Concourse already detected (its builds stay related) but replaces one still waiting. */
    @Test fun newerPushKeepsDetectedOlderPush() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val ci = p("payment-service")
            val tracker = CommitTracker(scope, { _, _ -> ok(v(revA), v(old)) }, {}, poll = Duration.ofMillis(20), timeout = Duration.ofSeconds(5))
            val a = tracker.start("/w/payment", "payment", revA, "origin/main", listOf(TrackTarget(ci, "src")), emptyList())
            withTimeout(3_000) { while (tracker.tracks.single().targets[0].state != TargetState.DETECTED) delay(10) }
            val b = tracker.start("/w/payment", "payment", revB, "origin/main", listOf(TrackTarget(ci, "src")), emptyList())
            assertEquals(listOf(a.id, b.id), tracker.tracks.map { it.id })
            val c = tracker.start("/w/payment", "payment", "c".repeat(40), "origin/main", listOf(TrackTarget(ci, "src")), emptyList())
            assertEquals("B was still waiting, so C replaces it", listOf(a.id, c.id), tracker.tracks.map { it.id })
        } finally { scope.cancel() }
    }
}

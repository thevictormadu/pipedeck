package dev.pipedeck

import com.google.gson.JsonParser
import dev.pipedeck.application.workload.EnvLock
import dev.pipedeck.application.workload.EnvLocks
import dev.pipedeck.application.workload.KubeParse
import dev.pipedeck.domain.model.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class EnvLockTest {
    private val now = Instant.parse("2026-12-18T12:00:00Z")
    private val sha = "314422fb9c0d1e2f3a4b5c6d7e8f9a0b1c2d3e4f"
    private fun lock(holder: String?, renewed: Instant? = now.minusSeconds(5), duration: Int? = 60) =
        EnvLock("leas-ed-orchestrator", holder, now.minusSeconds(1320), renewed, duration)

    private fun build(pr: String, job: String, n: Int, startedMinAgo: Long): BuildSummary {
        val p = PipelineKey("fly", "s", "t", null, "olympus", mapOf("pr" to JsonScalar.Str(pr)))
        val started = now.minusSeconds(startedMinAgo * 60)
        return BuildSummary(BuildKey(JobKey(p, job), "$pr$n", "$n"), BuildStatus.RUNNING, started, null, now)
    }
    private fun commit(s: String) = BuildCommit("source", "source", s)

    @Test fun leasesWithoutHolderAndAcquireTimeAreRead() {
        val raw = KubeParse.leases(JsonParser.parseString("""{"items":[
            {"metadata":{"name":"leas-ed-orchestrator"},"spec":{"holderIdentity":"leas-ed-orchestrator-0.325.0-SNAPSHOT-314422fb","acquireTime":"2026-12-18T11:38:00.000000Z","renewTime":"2026-12-18T11:59:55.000000Z","leaseDurationSeconds":60}},
            {"metadata":{"name":"leas-ecp-api"},"spec":{}},
            {"metadata":{"name":"unrelated"},"spec":{"holderIdentity":"x-1234567"}}]}""").asJsonObject)
        assertEquals(Instant.parse("2026-12-18T11:38:00Z"), raw[0].acquired)
        assertNull(raw[1].holder)
        val locks = EnvLocks.locks(raw, setOf("leas-ed-orchestrator", "leas-ecp-api"), emptyList())
        assertEquals("held first, free after; others ignored", listOf("leas-ed-orchestrator", "leas-ecp-api"), locks.map { it.name })
        assertEquals("314422fb", locks[0].commit)
        assertEquals("0.325.0-SNAPSHOT-314422fb", locks[0].version)
        assertFalse(locks[1].stale(now))
    }

    @Test fun commitIsTheTrailingHexOnly() {
        assertEquals("314422fb", EnvLocks.commitOf("app-0.325.0-SNAPSHOT-314422fb"))
        assertEquals(sha, EnvLocks.commitOf("app:${sha.uppercase()}"))
        assertNull("a word is not a commit", EnvLocks.commitOf("app-deadbeef"))
        assertNull("too short", EnvLocks.commitOf("app-1.2.3-ab12c"))
        assertNull("not at the end", EnvLocks.commitOf("314422fb-app"))
    }

    @Test fun staleWhenNotRenewedWithinItsDuration() {
        assertFalse(lock("a-314422fb").stale(now))
        assertTrue(lock("a-314422fb", renewed = now.minusSeconds(61)).stale(now))
        assertFalse("free is never stale", lock(null, renewed = now.minusSeconds(600)).stale(now))
    }

    @Test fun deployedHereMatchesImageTagOrCommit() {
        val l = lock("leas-ed-orchestrator-0.325.0-SNAPSHOT-314422fb")
        assertTrue(EnvLocks.deployedHere(l, listOf("reg.example/team/orchestrator:0.325.0-SNAPSHOT-314422fb")))
        assertTrue(EnvLocks.deployedHere(l, listOf("reg.example/orchestrator:build-314422fb@sha256:abc")))
        assertFalse(EnvLocks.deployedHere(l, listOf("reg.example/orchestrator:0.324.0-SNAPSHOT-aa11bb22")))
        assertFalse(EnvLocks.deployedHere(lock(null), listOf("x:0.325.0")))
    }

    @Test fun holderIsTheRunningBuildWithTheCommitPreferringKnownJobs() {
        val l = lock("leas-ed-orchestrator-0.325.0-SNAPSHOT-314422fb")
        val build671 = build("671", "build", 3, 30)
        val tests671 = build("671", "stubbed_functional_tests", 3, 22)
        val tests670 = build("670", "stubbed_functional_tests", 8, 40)
        val candidates = listOf(tests670 to listOf(commit("aa11bb22cc")), build671 to listOf(commit(sha)), tests671 to listOf(commit(sha)))
        assertEquals("longest running of the commit", build671, EnvLocks.holder(l, candidates))
        assertEquals(tests671, EnvLocks.holder(l, candidates, preferJobs = setOf("stubbed_functional_tests")))
        assertNull(EnvLocks.holder(lock("leas-ed-orchestrator-1.0.0"), candidates))
        assertEquals("PR #671 · stubbed_functional_tests #3", EnvLocks.holderLabel(tests671))
    }
}

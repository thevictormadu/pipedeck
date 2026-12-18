package dev.pipedeck

import dev.pipedeck.TestData.T0
import dev.pipedeck.TestData.pipeline
import dev.pipedeck.application.correlation.PrBranchResolver
import dev.pipedeck.application.correlation.PrBranches
import dev.pipedeck.domain.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PrBranchesTest {
    @Test fun recognisesPullRequestResourceTypesAndHeadBranchMetadata() {
        listOf("pull-request", "pull-request-instances", "github-pr", "gitlab-mr", "github_pull_request").forEach { assertTrue(it, PrBranches.isPrType(it)) }
        listOf("git", "registry-image", "time", "semver", "prometheus").forEach { assertFalse(it, PrBranches.isPrType(it)) }
        assertEquals("fix/x", PrBranches.headBranch(mapOf("pr" to "670", "head_name" to "fix/x", "base_name" to "main")))
        assertEquals("feat", PrBranches.headBranch(mapOf("source_branch" to "feat")))
        assertNull(PrBranches.headBranch(mapOf("head_name" to " ", "base_name" to "main")))
    }

    @Test fun resolvesEachInstanceOnceFromItsPullRequestResource() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pr = pipeline("orch", id = "1", vars = mapOf("pr" to JsonScalar.Str("670")))
        val plain = pipeline("orch", id = "2", vars = mapOf("phase" to JsonScalar.Str("ci")))
        val resourceCalls = AtomicInteger()
        val versionCalls = mutableListOf<String>()
        fun res(p: PipelineKey, n: String, t: String) = ResourceSnapshot(p, n, t, null, null)
        val changed = java.util.concurrent.CountDownLatch(2)
        val r = PrBranchResolver(
            scope,
            { p ->
                resourceCalls.incrementAndGet()
                CiResult.Success(listOf(res(p, "src", "git"), res(p, "pr", "pull-request-instances")), T0)
            },
            { p, name ->
                synchronized(versionCalls) { versionCalls += name }
                val meta = if (p == pr) mapOf("head_name" to "fix/vulns") else emptyMap()
                CiResult.Success(listOf(ResourceVersionInfo("1", mapOf("ref" to "abc"), meta, true)), T0)
            },
            { changed.countDown() },
        )
        r.request(listOf(pr, plain))
        assertTrue(changed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(mapOf(pr.stableId to "fix/vulns"), r.branches())
        assertEquals(PullRequest(null, head = "fix/vulns"), r.pullRequest(pr))
        assertNull(r.pullRequest(plain))
        assertEquals(listOf("pr", "pr"), versionCalls) // only the PR-like resource is read
        r.request(listOf(pr, plain)) // cached
        Thread.sleep(50)
        assertEquals(2, resourceCalls.get())
        assertFalse(r.resolving)
        scope.cancel()
    }
}

package dev.pipedeck

import dev.pipedeck.application.workload.DiscoveredNamespaces
import dev.pipedeck.application.workload.KubeDiscoveryService
import dev.pipedeck.application.workload.NamespaceDiscovery
import dev.pipedeck.application.workload.WorkloadFinder
import dev.pipedeck.application.workload.WorkloadSuggest
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.infrastructure.kube.KubeFailure
import dev.pipedeck.infrastructure.kube.KubeFailureKind
import dev.pipedeck.infrastructure.kube.KubeReadOnly
import dev.pipedeck.infrastructure.kube.KubectlCli
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

/** Decision 87: namespaces next to the configured ones, found through HNC by name only; cache freshness; exact matches. */
class NamespaceDiscoveryTest {
    private val kubectl = Files.createTempDirectory("kbin").resolve("kubectl").also { Files.createFile(it); it.toFile().setExecutable(true) }
    private val now = Instant.parse("2026-12-18T12:00:00Z")

    private class Runner(val answer: (List<String>) -> CommandResult) : CommandRunner {
        val calls = mutableListOf<List<String>>()
        override suspend fun run(spec: CommandSpec): CommandResult { calls += spec.args; return answer(spec.args) }
        override fun stream(spec: CommandSpec): Flow<StreamEvent> = emptyFlow()
    }

    private fun ok(out: String) = CommandResult.Exited(0, out.toByteArray(), "", Duration.ZERO)
    private fun err(stderr: String) = CommandResult.Exited(1, ByteArray(0), stderr, Duration.ZERO)
    private fun hierarchy(parent: String?, vararg children: String) =
        ok("""{"spec":{${parent?.let { "\"parent\":\"$it\"" } ?: ""}},"status":{"children":[${children.joinToString { "\"$it\"" }}]}}""")
    private fun ns(a: List<String>) = a[a.indexOf("--namespace") + 1]

    @Test fun discoversSiblingsThroughTheParentOneLevelUpOnly() = runBlocking {
        val runner = Runner { a ->
            when (ns(a)) {
                "team-a" -> hierarchy("team", )
                "team-b" -> hierarchy("team")
                "team" -> hierarchy("org", "team-a", "team-b", "team-c", "Bad_NS")
                "solo" -> err("Error from server (NotFound): hierarchyconfigurations.hnc.x-k8s.io \"hierarchy\" not found")
                else -> error("unexpected read of ${ns(a)}")
            }
        }
        val d = NamespaceDiscovery.discover(KubectlCli(runner) { kubectl.toString() }, "ctx", listOf("team-a", "team-b", "solo"), now)

        assertEquals(mapOf("team" to listOf("team-a", "team-b", "team-c")), d.parents)
        assertEquals(listOf("team-a", "team-b", "team-c"), d.namespaces)
        assertNull("one namespace without HNC does not fail the rest", d.failure)
        // Each namespace read once, the shared parent once, never the parent's parent ("org").
        assertEquals(listOf("team-a", "team-b", "solo", "team"), runner.calls.map(::ns))
        for (a in runner.calls) {
            assertTrue("$a", KubeReadOnly.allows(a))
            assertEquals("by name only: $a", listOf("get", "hierarchyconfigurations.hnc.x-k8s.io", "hierarchy", "-o", "json"), a.takeLast(5))
        }
    }

    @Test fun clustersWithoutHncFallBackAfterOneRead() = runBlocking {
        val runner = Runner { err("error: the server doesn't have a resource type \"hierarchyconfigurations\"") }
        val d = NamespaceDiscovery.discover(KubectlCli(runner) { kubectl.toString() }, "ctx", listOf("team-a", "team-b"), now)
        assertTrue(d.namespaces.isEmpty())
        assertEquals(KubeFailureKind.UNSUPPORTED, d.failure?.kind)
        assertEquals(1, runner.calls.size)
    }

    @Test fun aHugeTreeIsCapped() = runBlocking {
        val many = (1..500).map { "team-$it" }.toTypedArray()
        val runner = Runner { a -> if (ns(a) == "team") hierarchy(null, *many) else hierarchy("team") }
        val d = NamespaceDiscovery.discover(KubectlCli(runner) { kubectl.toString() }, "ctx", listOf("team-1"), now)
        assertEquals(NamespaceDiscovery.MAX_NAMESPACES, d.namespaces.size)
    }

    @Test fun cacheIsReusedUntilStale() {
        val tree = DiscoveredNamespaces("ctx", listOf("team-a"), now, mapOf("team" to listOf("team-a", "team-b")), null)
        assertFalse(KubeDiscoveryService.treeStale(tree, listOf("team-a"), now.plus(Duration.ofHours(23))))
        assertTrue(KubeDiscoveryService.treeStale(tree, listOf("team-a"), now.plus(Duration.ofHours(25))))
        // Linking a suggestion adds a discovered namespace: no rediscovery needed. A new, unrelated one needs it.
        assertFalse(KubeDiscoveryService.treeStale(tree, listOf("team-a", "team-b"), now))
        assertTrue(KubeDiscoveryService.treeStale(tree, listOf("team-a", "other"), now))
        assertTrue(KubeDiscoveryService.treeStale(null, listOf("team-a"), now))
        val noHnc = tree.copy(parents = emptyMap(), failure = KubeFailure(KubeFailureKind.UNSUPPORTED, "x"))
        assertFalse(KubeDiscoveryService.treeStale(noHnc, listOf("team-a"), now.plus(Duration.ofMinutes(30))))
        assertTrue(KubeDiscoveryService.treeStale(noHnc, listOf("team-a"), now.plus(Duration.ofHours(2))))

        val listed = WorkloadFinder.Listing(now, listOf("web"), null)
        val failed = WorkloadFinder.Listing(now, null, KubeFailure(KubeFailureKind.FORBIDDEN, "x"))
        assertFalse(KubeDiscoveryService.listingStale(listed, now.plus(Duration.ofHours(11))))
        assertTrue(KubeDiscoveryService.listingStale(listed, now.plus(Duration.ofHours(13))))
        assertTrue("failures are retried sooner", KubeDiscoveryService.listingStale(failed, now.plus(Duration.ofHours(2))))
        assertTrue(KubeDiscoveryService.listingStale(null, now))
    }

    @Test fun onlyTheSameNameIsAnExactMatch() {
        val found = mapOf("ns" to listOf("leas-ed-orchestrator", "leas-ed-orchestrator-worker", "orchestrator"))
        val plain = WorkloadSuggest.rank("leas-ed-orchestrator", emptyMap(), "ctx", found)
        assertEquals(listOf("leas-ed-orchestrator"), plain.filter { it.exact }.map { it.deployment })
        // "team_app" pipelines deploying "app" count as the same name.
        val prefixed = WorkloadSuggest.rank("cp_leas-ed-orchestrator", emptyMap(), "ctx", found)
        assertEquals(listOf("leas-ed-orchestrator"), prefixed.filter { it.exact }.map { it.deployment })
        assertTrue(prefixed.first().reasons.first().startsWith("same name as the pipeline without"))
    }
}

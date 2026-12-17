package dev.pipedeck

import dev.pipedeck.application.correlation.*
import dev.pipedeck.domain.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

class DiscoveryTest {
    private val repo = RepoId("git.example.com", "team-x/team-x-orders-exporter")
    private val fork = RepoId("git.example.com", "me/team-x-orders-exporter")
    private val root = RepoState("/p", "p", "main", "a".repeat(40), remotes = listOf(RepoRemote("origin", repo)))
    private fun key(name: String, team: String = "team-x") = PipelineKey("fly", "s", team, null, name)
    private fun gk(name: String) = "fly|s|team-x|$name"

    @Test fun nameShortlistMatchesSameNameTeamPrefixAndContainment() {
        assertEquals(2, NameShortlist.score("team-x-orders-exporter", "team-x", "orders-exporter"))
        assertEquals(2, NameShortlist.score("orders_exporter", "t", "Orders-Exporter"))
        assertEquals(1, NameShortlist.score("orders-exporter", "t", "orders-exporter-pr"))
        assertEquals(0, NameShortlist.score("api", "t", "api-gateway")) // too short to trust containment
        assertEquals(0, NameShortlist.score("orders-exporter", "t", "billing"))
        val groups = mapOf(gk("billing") to key("billing"), gk("orders-exporter-pr") to key("orders-exporter-pr"), gk("orders-exporter") to key("orders-exporter"))
        assertEquals(listOf(gk("orders-exporter"), gk("orders-exporter-pr")), NameShortlist.shortlist(groups, listOf("team-x-orders-exporter")))
    }

    @Test fun monorepoSubprojectsAreShortlistedToo() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("pd-mono").toFile()
        try {
            listOf("orders-migrator" to "build.gradle", "Orders.Api" to "Orders.Api.csproj", "shared" to "build.gradle", "notes" to "readme.md", ".task" to "build.gradle",
                "orders-tool/orders-tool-it" to "build.gradle", "deep/a/b" to "build.gradle")
                .forEach { (d, f) -> java.io.File(dir, d).mkdirs(); java.io.File(dir, "$d/$f").writeText("") }
            assertEquals(listOf("Orders.Api", "orders-migrator", "orders-tool"), NameShortlist.subprojects(dir))
            val calls = CopyOnWriteArrayList<String>()
            val d = discovery(this, calls)
            val mono = groups + (gk("orders-migrator") to ProjectDiscovery.Group(key("orders-migrator"), false))
            d.quick(mono, listOf(root), emptySet(), NameShortlist.subprojects(dir))
            withTimeout(5_000) { while (d.state.running) delay(10) }
            assertEquals(setOf("orders-exporter", "orders-migrator"), calls.toSet())
            assertEquals(2, d.state.found.size)
        } finally { dir.deleteRecursively() }
    }

    @Test fun verifyNeedsTheSameRepositoryAndPrefersTheCheckedOutBranch() {
        val k = key("orders-exporter")
        assertNull(NameShortlist.verify(gk("x"), k, listOf(GitResource("src", fork, "main")), listOf(root), false))
        val d = NameShortlist.verify(gk("x"), k, listOf(GitResource("a-rel", repo, "release"), GitResource("src", repo, "main"), GitResource("tasks", null, null)), listOf(root), false)!!
        assertEquals(listOf("src", "/p", "main"), listOf(d.resource, d.rootPath, d.branch))
        assertEquals("", NameShortlist.verify(gk("x"), k, listOf(GitResource("src", repo, "main")), listOf(root), true)!!.branch)
    }

    private fun discovery(scope: CoroutineScope, calls: MutableList<String>, slow: Boolean = false) = ProjectDiscovery(scope, { k ->
        calls += k.name
        if (slow) delay(10_000)
        val r = if (k.name.startsWith("orders") || k.name == "deploy-all") listOf(GitResource("src", repo, "main")) else listOf(GitResource("src", fork, "main"))
        CiResult.Success(r, Instant.EPOCH)
    }, {})

    private val groups = listOf("orders-exporter", "billing", "deploy-all", "linked-one").associate { gk(it) to ProjectDiscovery.Group(key(it), false) }

    @Test fun quickCheckCallsOnlyShortlistedPipelinesAndFullScanTheRest() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val d = discovery(this, calls)
        d.quick(groups, listOf(root), exclude = setOf(gk("linked-one")))
        withTimeout(5_000) { while (d.state.running) delay(10) }
        assertEquals(listOf("orders-exporter"), calls)
        assertEquals(listOf(gk("orders-exporter")), d.state.found.map { it.groupKey })
        d.quick(groups, listOf(root), emptySet()) // once per scope
        assertEquals(1, calls.size)

        d.full(groups, listOf(root), exclude = setOf(gk("linked-one")))
        withTimeout(5_000) { while (d.state.running) delay(10) }
        assertEquals(setOf("orders-exporter", "billing", "deploy-all"), calls.toSet())
        assertEquals(3, calls.size) // already-checked pipelines are not fetched again
        assertEquals(setOf(gk("orders-exporter"), gk("deploy-all")), d.state.found.map { it.groupKey }.toSet())
        assertTrue(d.state.fullScanDone)
    }

    @Test fun noRemotesMeansNoCallsAndCancelStopsTheScan() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        val d = discovery(this, calls, slow = true)
        d.quick(groups, listOf(root.copy(remotes = emptyList())), emptySet())
        assertEquals(DiscoveryPhase.IDLE, d.state.phase)
        d.full(groups, listOf(root), emptySet())
        withTimeout(5_000) { while (calls.isEmpty()) delay(10) }
        d.cancel()
        assertEquals(DiscoveryPhase.CANCELLED, d.state.phase)
        assertTrue("at most 2 at a time", calls.size <= 2)
    }
}

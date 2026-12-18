package dev.pipedeck

import dev.pipedeck.ui.details.RuntimeNav

import dev.pipedeck.application.workload.*
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.infrastructure.kube.KubeReadOnly
import dev.pipedeck.infrastructure.kube.KubectlCli
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

/** Decision 91: a Helm release link groups its Deployments (stubs scaled to 0 folded) and remembers its test pods. */
class ReleaseTest {
    private var now = Instant.parse("2026-12-18T12:00:00Z")
    private val release = WorkloadBinding("r1", "fly|s|t|leas-ed", null, "nft", "dev-eks", "team-a-nft", "leas-ed", null, null, now,
        kind = WorkloadBinding.KIND_RELEASE)

    private fun deployment(name: String, replicas: Int) =
        """{"metadata":{"name":"$name","uid":"$name-uid","generation":1,"labels":{"app.kubernetes.io/instance":"leas-ed"}},
        "spec":{"replicas":$replicas,"selector":{"matchLabels":{"app":"$name"}},
          "template":{"metadata":{"labels":{"app":"$name"}},"spec":{"containers":[{"name":"$name"}]}}},
        "status":{"observedGeneration":1,"updatedReplicas":$replicas,"readyReplicas":$replicas,"availableReplicas":$replicas,
          "conditions":[{"type":"Available","status":"True"}]}}"""

    private fun rs(name: String, replicas: Int) =
        """{"metadata":{"name":"$name-rs","uid":"$name-rs-uid","ownerReferences":[{"kind":"Deployment","name":"$name","uid":"$name-uid","controller":true}]},
           "spec":{"replicas":$replicas},"status":{"readyReplicas":$replicas}}"""

    private fun pod(name: String, owner: String) =
        """{"metadata":{"name":"$name","uid":"$name-uid","labels":{"app":"${owner.removeSuffix("-rs")}"},"creationTimestamp":"2026-12-18T11:00:00Z",
           "ownerReferences":[{"kind":"ReplicaSet","name":"$owner","uid":"$owner-uid","controller":true}]},
           "status":{"phase":"Running","containerStatuses":[{"name":"c","ready":true,"restartCount":0,"state":{"running":{}}}]}}"""

    private fun testPod(name: String, phase: String, exit: Int?) =
        """{"metadata":{"name":"$name","uid":"$name-uid","labels":{"app.kubernetes.io/version":"0.325.0"},"creationTimestamp":"2026-12-18T11:30:00Z",
           "annotations":{"helm.sh/hook":"test","helm.sh/hook-delete-policy":"hook-succeeded,before-hook-creation"}},
           "status":{"phase":"$phase","containerStatuses":[{"name":"nft","ready":false,"restartCount":0,"state":""" +
            (if (exit == null) """{"running":{}}""" else """{"terminated":{"exitCode":$exit,"reason":"Error","finishedAt":"2026-12-18T11:45:00Z"}}""") + "}]}}"

    private fun list(items: List<String>) = """{"items":[${items.joinToString(",")}]}"""

    private val kubectl = Files.createTempDirectory("kbin").resolve("kubectl").also { Files.createFile(it); it.toFile().setExecutable(true) }

    private var pods = listOf<String>()
    private val calls = mutableListOf<List<String>>()
    private val runner = object : CommandRunner {
        override suspend fun run(spec: CommandSpec): CommandResult {
            calls += spec.args
            val a = spec.args
            val out = when {
                "deployments" in a -> list(listOf(deployment("orchestrator", 1), deployment("wiremock", 0), deployment("kafka-mock", 0)))
                "replicasets" in a -> list(listOf(rs("orchestrator", 1)))
                "pods" in a -> list(pods)
                else -> list(emptyList())
            }
            return CommandResult.Exited(0, out.toByteArray(), "", Duration.ZERO)
        }
        override fun stream(spec: CommandSpec): Flow<StreamEvent> = emptyFlow()
    }
    private val monitor = WorkloadMonitor(CoroutineScope(Dispatchers.Unconfined), { KubectlCli(runner) { kubectl.toString() } }, {}, { now })

    @Test fun groupsDeploymentsFoldsStubsAndShowsHelmTests() = runBlocking {
        pods = listOf(pod("orchestrator-1", "orchestrator-rs"), testPod("leas-nft", "Failed", 1))
        val r = monitor.fetchRelease(release, light = true)
        assertNull(r.failure)
        assertEquals(listOf("orchestrator"), r.active.map { it.binding.name })
        assertEquals(listOf("kafka-mock", "wiremock"), r.scaledDown.map { it.binding.name })
        assertEquals("stubs scaled to 0 do not make the release unhealthy", WorkloadHealth.READY, r.health)
        assertEquals("r1/orchestrator", r.active.single().binding.id)
        assertEquals("orchestrator", r.active.single().binding.container)
        assertEquals(listOf("orchestrator-1"), r.active.single().pods!!.map { it.name })
        val t = r.tests!!.single()
        assertTrue(t.helmTest)
        assertEquals(1, t.app.single().exitCode)
        assertEquals(Instant.parse("2026-12-18T11:45:00Z"), t.finishedAt)
        assertTrue(ReleaseRules.summary(r).contains("1 test failed"))
        assertTrue("every read uses the release label", calls.all { KubeReadOnly.allows(it) && it.contains("--selector=app.kubernetes.io/instance=leas-ed") })
    }

    @Test fun aTestHelmDeletedIsRememberedAndAReRunReplacesIt() = runBlocking {
        pods = listOf(testPod("leas-nft", "Running", null))
        monitor.fetchRelease(release, light = true)
        now = now.plusSeconds(60)
        pods = emptyList()
        val gone = monitor.fetchRelease(release, light = true)
        assertEquals(emptyList<PodInfo>(), gone.tests)
        assertEquals("Running", gone.goneTests.single().pod.phase)
        assertEquals(Instant.parse("2026-12-18T12:00:00Z"), gone.goneTests.single().lastSeen)
        pods = listOf(testPod("leas-nft", "Failed", 1))
        val rerun = monitor.fetchRelease(release, light = true)
        assertTrue(rerun.goneTests.isEmpty())
        assertEquals("Failed", rerun.tests!!.single().phase)
    }

    @Test fun requestStoresChildrenUnderTheReleaseAndForgetClearsThem() {
        pods = listOf(pod("orchestrator-1", "orchestrator-rs"))
        val seen = mutableListOf<String>()
        val m = WorkloadMonitor(CoroutineScope(Dispatchers.Unconfined), { KubectlCli(runner) { kubectl.toString() } }, {}, { now },
            onSnapshot = { seen += it.binding.id })
        m.request(release)
        assertNotNull(m.release("r1"))
        assertNotNull(m.snapshot("r1/wiremock"))
        assertEquals(setOf("r1/orchestrator", "r1/wiremock", "r1/kafka-mock"), seen.toSet())
        m.forget("r1")
        assertNull(m.release("r1"))
        assertNull(m.snapshot("r1/orchestrator"))
    }

    @Test fun nothingLabelledIsAFailure() = runBlocking {
        val empty = object : CommandRunner {
            override suspend fun run(spec: CommandSpec) = CommandResult.Exited(0, list(emptyList()).toByteArray(), "", Duration.ZERO)
            override fun stream(spec: CommandSpec): Flow<StreamEvent> = emptyFlow()
        }
        val m = WorkloadMonitor(CoroutineScope(Dispatchers.Unconfined), { KubectlCli(empty) { kubectl.toString() } }, {}, { now })
        val r = m.fetchRelease(release)
        assertNotNull(r.failure)
        assertEquals(WorkloadHealth.UNKNOWN, r.health)
    }

    @Test fun storeAcceptsReleaseLinksWithAValidName() {
        val rows = listOf(release, release.copy(id = "r2", name = "bad name!"), release.copy(id = "r3/x"))
            .map { WorkloadBindingStore.write(it) }
        assertEquals(listOf("r1"), WorkloadBindingStore.read(rows).map { it.id })
    }

    /** Decision 92: release-first linking. */
    @Test fun excludedDeploymentsAreHiddenAndPersisted() = runBlocking {
        val b = release.copy(excluded = listOf("wiremock"))
        val r = monitor.fetchRelease(b, light = true)
        assertEquals(listOf("kafka-mock"), r.scaledDown.map { it.binding.name })
        assertEquals(listOf("orchestrator"), r.active.map { it.binding.name })
        assertEquals(b, WorkloadBindingStore.read(listOf(WorkloadBindingStore.write(b))).single())
    }

    @Test fun workloadNamesGroupByReleaseAndKeepUnlabelledDeploymentsSingle() {
        val json = com.google.gson.JsonParser.parseString(list(listOf(deployment("orchestrator", 1), deployment("wiremock", 0),
            """{"metadata":{"name":"stubbed-nft"}}"""))).asJsonObject
        val n = WorkloadNames.of(json)
        assertEquals(mapOf("leas-ed" to listOf("orchestrator", "wiremock")), n.releases)
        assertEquals(listOf("stubbed-nft"), n.single)
        assertEquals(listOf("leas-ed", "stubbed-nft"), n.names)
    }

    @Test fun suggestionsKnowWhichNamesAreReleases() {
        val s = WorkloadSuggest.rank("leas-ed", emptyMap(), "dev-eks", mapOf("team-a" to listOf("leas-ed", "leas-ed-stub")),
            mapOf("team-a" to setOf("leas-ed")))
        assertTrue(s.first { it.deployment == "leas-ed" }.release)
        assertFalse(s.first { it.deployment == "leas-ed-stub" }.release)
        assertEquals("Helm release leas-ed", s.first { it.deployment == "leas-ed" }.label)
    }

    /** Decision 95: the RUNTIME columns. */
    @Test fun runtimeMembersFoldStubsAndListHelmTests() = runBlocking {
        pods = listOf(pod("orchestrator-1", "orchestrator-rs"), testPod("leas-nft", "Failed", 1))
        val r = monitor.fetchRelease(release, light = true)
        val folded = RuntimeNav.members(release, r, null, stubsExpanded = false)
        assertEquals(listOf("r1/orchestrator", "r1#stubs", "r1#tests"), folded.map { it.id })
        assertEquals(1, (folded.last() as RuntimeNav.Tests).failed)
        val open = RuntimeNav.members(release, r, null, stubsExpanded = true)
        assertEquals(listOf("r1/orchestrator", "r1#stubs", "r1/kafka-mock", "r1/wiremock", "r1#tests"), open.map { it.id })
        assertTrue(open.filterIsInstance<RuntimeNav.Deployment>().filter { it.stub }.size == 2)
        assertTrue("nothing read yet: no members", RuntimeNav.members(release, null, null, false).isEmpty())
    }

    @Test fun runtimeSelectionFallsBackSensibly() {
                val dep = release.copy(id = "d1", kind = WorkloadBinding.KIND_DEPLOYMENT, name = "web")
        val single = RuntimeNav.members(dep, null, null, false)
        assertEquals("a Deployment link selects itself", "d1", RuntimeNav.pick(dep, single, null)?.id)
        val members = listOf(RuntimeNav.Deployment(release.copy(id = "r1/a"), null), RuntimeNav.Stubs("r1", 2, false))
        assertEquals("r1/a", RuntimeNav.pick(release, members, "r1/a")?.id)
        assertNull("a member that is gone is not replaced by another", RuntimeNav.pick(release, members, "r1/gone"))
        assertNull("the folded group is never the selection", RuntimeNav.pick(release, members, "r1#stubs"))
        assertEquals("d1", RuntimeNav.pickLink(listOf(dep, release), "gone")?.id)
        assertEquals("r1", RuntimeNav.pickLink(listOf(dep, release), "r1")?.id)
    }

    @Test fun narrowPanesShowTheDeepestColumns() {
                assertEquals(0..2, RuntimeNav.visible(1000, 0, 860, 540))
        assertEquals(0..1, RuntimeNav.visible(600, 1, 860, 540))
        assertEquals(1..2, RuntimeNav.visible(600, 2, 860, 540))
        assertEquals(0..0, RuntimeNav.visible(300, 0, 860, 540))
        assertEquals(2..2, RuntimeNav.visible(300, 2, 860, 540))
        // A Deployment link has two columns (workloads, details): a wide pane shows both, a narrow one drills down.
        assertEquals(0..1, RuntimeNav.visible(1000, 1, 860, 540, count = 2))
        assertEquals(1..1, RuntimeNav.visible(300, 1, 860, 540, count = 2))
    }
}

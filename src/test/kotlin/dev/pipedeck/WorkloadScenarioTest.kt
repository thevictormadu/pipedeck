package dev.pipedeck

import dev.pipedeck.application.settings.NotificationMode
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

/**
 * PD-066/PD-067: synthetic clusters stepped through time. Each step is what kubectl would answer for one poll; the
 * monitor reads it, the status model judges it and [WorkloadAlerts] decides what a watching user is told.
 * (Logs without a previous container are covered in KubectlTest.)
 */
class WorkloadScenarioTest {
    private val now = Instant.parse("2026-12-17T12:00:00Z")
    private val binding = WorkloadBinding("b1", "fly|s|t|leas-ed", null, "stable-it", "dev-eks", "team-a", "web", null, "dep-uid", now)

    // ---- a scripted cluster ------------------------------------------------------------------------------------

    /** One poll's worth of cluster state; null fields answer with [error]. */
    private data class Cluster(
        val deployment: String?,
        val sets: List<String> = emptyList(),
        val pods: List<String>? = emptyList(),
        val error: String = "Error from server (NotFound): deployments.apps \"web\" not found",
    )

    private fun deployment(
        replicas: Int = 3, ready: Int = replicas, updated: Int = replicas, revision: String = "7", uid: String = "dep-uid",
        generation: Int = 4, progressing: String = """{"type":"Progressing","status":"True","reason":"NewReplicaSetAvailable"}""",
    ) = """{"metadata":{"name":"web","uid":"$uid","generation":$generation,"annotations":{"deployment.kubernetes.io/revision":"$revision"}},
        "spec":{"replicas":$replicas,"selector":{"matchLabels":{"app":"web"}},
          "template":{"metadata":{"labels":{"app":"web"}},"spec":{"containers":[{"name":"app"},{"name":"sidecar"}]}}},
        "status":{"observedGeneration":$generation,"updatedReplicas":$updated,"readyReplicas":$ready,"availableReplicas":$ready,
          "conditions":[{"type":"Available","status":"True"},$progressing]}}"""

    private fun rs(name: String, revision: String, replicas: Int, owner: String = "dep-uid") =
        """{"metadata":{"name":"$name","uid":"$name-uid","annotations":{"deployment.kubernetes.io/revision":"$revision"},
           "ownerReferences":[{"kind":"Deployment","name":"web","uid":"$owner","controller":true}]},
           "spec":{"replicas":$replicas},"status":{"readyReplicas":$replicas}}"""

    private val running = """{"running":{"startedAt":"2026-12-17T11:00:00Z"}}"""
    private fun waiting(reason: String) = """{"waiting":{"reason":"$reason","message":"$reason for container"}}"""

    private fun container(name: String, ready: Boolean = true, state: String = running, restarts: Int = 0) =
        """{"name":"$name","ready":$ready,"restartCount":$restarts,"state":$state,"image":"registry.example.test/team/$name:1"}"""

    /** A pod with an app container and a sidecar; [app] overrides the app container's status. */
    private fun pod(name: String, rs: String, app: String = container("app"), sidecar: String = container("sidecar")) =
        """{"metadata":{"name":"$name","uid":"$name-uid","labels":{"app":"web"},"creationTimestamp":"2026-12-17T11:00:00Z",
           "ownerReferences":[{"kind":"ReplicaSet","name":"$rs","uid":"$rs-uid","controller":true}]},
           "spec":{"containers":[{"name":"app"},{"name":"sidecar"}]},
           "status":{"phase":"Running","containerStatuses":[$app,$sidecar]}}"""

    private fun list(items: List<String>) = """{"items":[${items.joinToString(",")}]}"""

    private val kubectl = Files.createTempDirectory("kbin").resolve("kubectl").also { Files.createFile(it); it.toFile().setExecutable(true) }

    private inner class Scenario(steps: List<Cluster>) {
        private val queue = ArrayDeque(steps)
        private var current: Cluster = steps.first()
        val calls = mutableListOf<List<String>>()
        private val runner = object : CommandRunner {
            override suspend fun run(spec: CommandSpec): CommandResult {
                calls += spec.args
                val a = spec.args
                val c = current
                val out: String? = when {
                    "deployments" in a -> c.deployment
                    "replicasets" in a -> if (c.deployment == null) null else list(c.sets)
                    "pods" in a -> c.pods?.let { list(it) }
                    else -> list(emptyList())
                }
                return if (out != null) CommandResult.Exited(0, out.toByteArray(), "", Duration.ZERO)
                else CommandResult.Exited(1, ByteArray(0), if ("pods" in a) "Error from server (Forbidden): pods is forbidden" else c.error, Duration.ZERO)
            }
            override fun stream(spec: CommandSpec): Flow<StreamEvent> = emptyFlow()
        }
        private val cli = KubectlCli(runner) { kubectl.toString() }
        val alerts = WorkloadAlerts()
        val monitor = WorkloadMonitor(CoroutineScope(Dispatchers.Unconfined), { cli }, {}, { now })

        /** Polls every remaining step like the background watcher does; returns the snapshot and alert of each. */
        fun run(mode: NotificationMode = NotificationMode.FAILURES): List<Pair<WorkloadSnapshot, WorkloadAlert?>> = runBlocking {
            val out = mutableListOf<Pair<WorkloadSnapshot, WorkloadAlert?>>()
            while (queue.isNotEmpty()) {
                current = queue.removeFirst()
                val s = monitor.fetch(binding, light = true)
                out += s to alerts.observe(s, mode, "leas-ed")
            }
            out
        }
    }

    private val healthy = Cluster(deployment(), listOf(rs("web-a", "7", 3)), (1..3).map { pod("web-a-$it", "web-a") })

    // ---- scenarios -------------------------------------------------------------------------------------------------

    @Test fun rollingUpdateIsQuietByDefaultAndReportsCompletionOnlyInAllMode() {
        val rolling = Cluster(
            deployment(revision = "8", updated = 1, ready = 3, generation = 5),
            listOf(rs("web-b", "8", 1), rs("web-a", "7", 2)),
            listOf(pod("web-b-1", "web-b", container("app", ready = false, state = waiting("ContainerCreating"))), pod("web-a-1", "web-a"), pod("web-a-2", "web-a")),
        )
        val done = Cluster(deployment(revision = "8", generation = 5), listOf(rs("web-b", "8", 3), rs("web-a", "7", 0)), (1..3).map { pod("web-b-$it", "web-b") })
        val steps = listOf(healthy, rolling, rolling, done)

        val quiet = Scenario(steps).run()
        assertEquals(listOf(WorkloadHealth.READY, WorkloadHealth.PROGRESSING, WorkloadHealth.PROGRESSING, WorkloadHealth.READY), quiet.map { it.first.health })
        assertTrue(quiet.all { it.second == null })

        val all = Scenario(steps).run(NotificationMode.ALL)
        val ready = all.mapNotNull { it.second }.single()
        assertEquals(WorkloadAlert.Kind.READY, ready.kind)
        assertEquals("stable-it web rollout complete · leas-ed", ready.title)
        assertTrue(ready.content.contains("revision 8"))
        assertTrue("never claims a build", ready.content.contains("Not verified to be running a particular build"))
    }

    @Test fun twoOfThreeReadyMustPersistBeforeItIsReportedAndRecoveryFollows() {
        val partial = Cluster(deployment(ready = 2), listOf(rs("web-a", "7", 3)),
            listOf(pod("web-a-1", "web-a"), pod("web-a-2", "web-a"), pod("web-a-3", "web-a", container("app", ready = false))))
        val r = Scenario(listOf(healthy, partial, partial, partial, healthy)).run()
        assertEquals(WorkloadHealth.DEGRADED, r[1].first.health)
        assertNull("one degraded poll may be a blip", r[1].second)
        val degraded = r[2].second!!
        assertEquals(WorkloadAlert.Kind.DEGRADED, degraded.kind)
        assertTrue(degraded.warning)
        assertNull("reported once per episode", r[3].second)
        assertEquals(WorkloadAlert.Kind.RECOVERED, r[4].second?.kind)
        assertTrue(r[4].second!!.content.contains("was degraded"))
    }

    @Test fun imagePullAndCrashLoopNameTheFailingContainerReason() {
        for ((reason, restarts) in listOf("ImagePullBackOff" to 0, "CrashLoopBackOff" to 5)) {
            val broken = Cluster(deployment(ready = 2), listOf(rs("web-a", "7", 3)),
                listOf(pod("web-a-1", "web-a"), pod("web-a-2", "web-a"), pod("web-a-3", "web-a", container("app", false, waiting(reason), restarts))))
            val alert = Scenario(listOf(healthy, broken, broken)).run().last().second!!
            assertEquals(WorkloadAlert.Kind.DEGRADED, alert.kind)
            assertTrue(alert.content, alert.content.contains("web-a-3: $reason"))
            assertEquals(restarts > 0, alert.content.contains("($restarts restarts)"))
        }
    }

    @Test fun aProblemAlreadyPresentWhenWatchingStartsIsNotAnnounced() {
        val broken = Cluster(deployment(ready = 2), listOf(rs("web-a", "7", 3)),
            listOf(pod("web-a-1", "web-a"), pod("web-a-2", "web-a"), pod("web-a-3", "web-a", container("app", false, waiting("CrashLoopBackOff"), 3))))
        val r = Scenario(listOf(broken, broken, broken, healthy)).run()
        assertEquals(listOf(null, null, null), r.take(3).map { it.second })
        assertEquals(WorkloadAlert.Kind.RECOVERED, r[3].second?.kind)
    }

    @Test fun forbiddenPodsKeepHealthFromTheDeploymentAndForbiddenDeploymentIsReportedOnce() {
        val noPods = healthy.copy(pods = null)
        val pods = Scenario(listOf(healthy, noPods, noPods)).run()
        assertTrue(pods.all { it.first.health == WorkloadHealth.READY && it.second == null })

        val denied = Cluster(null, error = "Error from server (Forbidden): deployments.apps \"web\" is forbidden: User \"dev\" cannot get resource")
        val r = Scenario(listOf(healthy, denied, denied, healthy)).run()
        assertEquals(WorkloadAlert.Kind.UNREADABLE, r[1].second?.kind)
        assertFalse(r[1].second!!.warning)
        assertNull(r[2].second)
        assertEquals(WorkloadAlert.Kind.RECOVERED, r[3].second?.kind)
    }

    @Test fun transientReadErrorsAreIgnored() {
        val timeout = Cluster(null, error = "Unable to connect to the server: dial tcp 10.0.0.1:443: i/o timeout")
        val r = Scenario(listOf(healthy, timeout, timeout, healthy)).run(NotificationMode.ALL)
        assertTrue(r.all { it.second == null })
    }

    @Test fun deletedPodIsReplacedQuietlyButDeletedOrRecreatedDeploymentIsReported() {
        val replaced = healthy.copy(pods = listOf(pod("web-a-1", "web-a"), pod("web-a-2", "web-a"), pod("web-a-9", "web-a")))
        assertTrue(Scenario(listOf(healthy, replaced)).run(NotificationMode.ALL).all { it.second == null })

        val gone = Cluster(null)
        val g = Scenario(listOf(healthy, gone, gone)).run()
        assertEquals(WorkloadAlert.Kind.GONE, g[1].second?.kind)
        assertTrue(g[1].second!!.warning)
        assertNull(g[2].second)

        val recreated = Cluster(deployment(uid = "new-uid"), listOf(rs("web-c", "1", 3, owner = "new-uid")),
            (1..3).map { pod("web-c-$it", "web-c") })
        val r = Scenario(listOf(healthy, gone, recreated)).run(NotificationMode.ALL)
        assertTrue(r[2].first.recreated)
        assertEquals("the new UID is the news; it also ends the not-found episode", WorkloadAlert.Kind.RECREATED, r[2].second?.kind)
        assertEquals(4, Scenario(listOf(healthy, gone, recreated, recreated)).run(NotificationMode.ALL).size)
        assertNull(Scenario(listOf(healthy, gone, recreated, recreated)).run(NotificationMode.ALL).last().second)
        assertNull(Scenario(listOf(healthy, recreated)).run().last().second)
    }

    @Test fun aSidecarThatIsNotReadyDegradesThePodWithItsOwnReason() {
        val sidecar = Cluster(deployment(ready = 2), listOf(rs("web-a", "7", 3)),
            listOf(pod("web-a-1", "web-a"), pod("web-a-2", "web-a"), pod("web-a-3", "web-a", sidecar = container("sidecar", false, waiting("CrashLoopBackOff"), 2))))
        val r = Scenario(listOf(sidecar)).run()
        val p = r.single().first.pods!!.single { it.name == "web-a-3" }
        assertEquals(listOf("app", "sidecar"), p.app.map { it.name })
        assertEquals(1, p.readyCount)
        assertTrue(p.problem)
        assertEquals("CrashLoopBackOff", p.reason)
    }

    @Test fun notificationsOffSaysNothingAndBackgroundReadsStayReadOnlyAndLight() {
        val partial = Cluster(deployment(ready = 1), listOf(rs("web-a", "7", 3)), listOf(pod("web-a-1", "web-a")))
        val s = Scenario(listOf(healthy, partial, partial, Cluster(null)))
        assertTrue(s.run(NotificationMode.OFF).all { it.second == null })
        assertTrue(s.calls.all { KubeReadOnly.allows(it) })
        // Light (background) reads: only the Deployment, its ReplicaSets and pods; no routes, services or leases.
        assertTrue(s.calls.none { a -> a.any { it.startsWith("httproutes") || it.startsWith("leases") || it == "services" } })
    }

    @Test fun watchingFeedsEveryCompletedObservationToTheHook() {
        val seen = mutableListOf<WorkloadSnapshot>()
        val runner = object : CommandRunner {
            override suspend fun run(spec: CommandSpec) = CommandResult.Exited(0,
                (if ("deployments" in spec.args) deployment() else list(emptyList())).toByteArray(), "", Duration.ZERO)
            override fun stream(spec: CommandSpec): Flow<StreamEvent> = emptyFlow()
        }
        val cli = KubectlCli(runner) { kubectl.toString() }
        val m = WorkloadMonitor(CoroutineScope(Dispatchers.Unconfined), { cli }, {}, { now }, onSnapshot = { seen += it })
        m.request(binding, light = true)
        assertEquals(1, seen.size)
        m.request(binding, light = true)
        assertEquals("fresh observations are reused, not re-read", 1, seen.size)
    }
}

package dev.pipedeck

import dev.pipedeck.application.workload.*
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.infrastructure.kube.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

/**
 * PD-068: every Kubernetes feature run once through a recording kubectl, then audited as a whole: only allowlisted
 * read verbs, always an explicit context and namespace, no watch, Secrets only by name when the user opens one. Plus the request budget of polling,
 * on a virtual clock.
 */
class KubeSafetyAuditTest {
    private val now = Instant.parse("2026-12-17T12:00:00Z")
    private val scope = KubeScope("dev-eks", "team-a")
    private val binding = WorkloadBinding("b1", "fly|s|t|web", null, "dev", "dev-eks", "team-a", "web", null, "dep-uid", now)
    private val kubectl = Files.createTempDirectory("kbin").resolve("kubectl").also { Files.createFile(it); it.toFile().setExecutable(true) }

    private val deployment = """{"metadata":{"name":"web","uid":"dep-uid","generation":1,"annotations":{"deployment.kubernetes.io/revision":"1"}},
        "spec":{"replicas":1,"selector":{"matchLabels":{"app":"web"}},"template":{"metadata":{"labels":{"app":"web"}},"spec":{"containers":[{"name":"app"}]}}},
        "status":{"observedGeneration":1,"updatedReplicas":1,"readyReplicas":1,"availableReplicas":1}}"""
    private val route = """{"items":[{"metadata":{"name":"web"},"spec":{"hostnames":["web.example.test"],"rules":[{"backendRefs":[{"name":"web","port":80}]}]}}]}"""

    private inner class Recorder : CommandRunner {
        val calls = java.util.Collections.synchronizedList(mutableListOf<List<String>>())
        override suspend fun run(spec: CommandSpec): CommandResult {
            calls += spec.args
            val a = spec.args
            val out = when {
                "version" in a -> """{"clientVersion":{"gitVersion":"v1.36.1"},"serverVersion":{"gitVersion":"v1.36.5"}}"""
                "get-contexts" in a -> "dev-eks\n"
                "deployments" in a && "web" in a -> deployment
                "deployments" in a -> """{"items":[$deployment]}"""
                "httproutes.gateway.networking.k8s.io" in a -> route
                else -> """{"items":[]}"""
            }
            return CommandResult.Exited(0, out.toByteArray(), "", Duration.ZERO)
        }
        override fun stream(spec: CommandSpec): Flow<StreamEvent> { calls += spec.args; return flowOf(StreamEvent.Output("line\n"), StreamEvent.Exited(0, "")) }
    }

    @Test fun everyKubernetesFeatureRunsOnlyScopedReadOnlyCommands() = runBlocking {
        val rec = Recorder()
        val cli = KubectlCli(rec) { kubectl.toString() }
        var clock = now
        val bg = CoroutineScope(Dispatchers.Unconfined)

        // Settings: version, contexts, Check Access.
        cli.clientVersion(); cli.contexts(); cli.serverVersion("dev-eks"); KubeAccess.check(cli, scope)
        // Link dialog: list, verify; suggestions.
        WorkloadVerifier.deployments(cli, scope); WorkloadVerifier.verify(cli, scope, "web")
        WorkloadFinder(bg, { cli }, {}, { clock }).listings("dev-eks", listOf("team-a", "team-b"))
        // Namespace discovery (HNC): hierarchy read by name in a configured namespace.
        NamespaceDiscovery.discover(cli, "dev-eks", listOf("team-a"), now)
        // RUNTIME status (full and background), events (Deployment and pod scope), logs (live and previous).
        val m = WorkloadMonitor(bg, { cli }, {}, { clock })
        m.fetch(binding); m.fetch(binding, light = true)
        WorkloadEvents.load(cli, EventScope.Deployment(binding), now)
        WorkloadEvents.load(cli, EventScope.Pod(binding, "web-1", "web-1-uid"), now)
        cli.logs(binding.scope, KubeLogRequest("web-1", "app", previous = false, follow = true, tail = 1000, timestamps = true)).toList()
        cli.logs(binding.scope, KubeLogRequest("web-1", "app", previous = true, follow = false, tail = 1000)).toList()
        cli.logs(binding.scope, KubeLogRequest("web", "app", previous = false, follow = true, tail = 300, selector = "app=web", maxRequests = 5)).toList()
        WorkloadConfigMaps.load(cli, binding.scope, "app-config")
        val beforeSecret = rec.calls.size
        WorkloadConfigMaps.load(cli, binding.scope, "creds", secret = true)

        val calls = rec.calls.toList()
        assertEquals("only the explicit open reads a Secret", listOf(beforeSecret), calls.indices.filter { "secrets" in calls[it] })
        assertEquals(listOf("get", "secrets", "creds", "-o", "json"), calls.last().takeLast(5))
        val verbs = calls.map { a -> a.first { !it.startsWith("-") && it != "dev-eks" && it != "team-a" && it != "team-b" } }.toSet()
        assertEquals(setOf("version", "config", "get", "logs"), verbs)
        val resources = calls.filter { "get" in it }.map { it[it.indexOf("get") + 1] }.toSet()
        assertEquals(KubeResource.entries.map { it.arg }.toSet(), resources)
        for (a in calls) {
            assertTrue("$a", KubeReadOnly.allows(a))
            assertFalse("$a", a.any { it in setOf("-w", "--watch", "-A", "--all-namespaces", "--raw", "exec", "auth") })
            if ("get" in a || "logs" in a) {
                assertEquals("$a", listOf("--context", "dev-eks", "--namespace"), a.take(3))
                assertTrue("$a", a[3] == "team-a" || a[3] == "team-b")
            }
            if ("hierarchyconfigurations.hnc.x-k8s.io" in a) assertEquals("hierarchy is read by name only: $a", "hierarchy", a[a.indexOf("hierarchyconfigurations.hnc.x-k8s.io") + 1])
            if ("configmaps" in a) assertEquals("ConfigMaps are read by name only: $a", "app-config", a[a.indexOf("configmaps") + 1])
            if ("config" in a) assertEquals(listOf("config", "get-contexts", "-o", "name"), a)
        }
        // Every non-streaming cluster call is bounded by a request timeout; only a followed log stream is not.
        for (a in calls.filter { "get" in it || "--previous" in it }) assertTrue("$a", KubectlCli.TIMEOUT_FLAG in a)
        Unit
    }

    /** kubectl gets for one link over [minutes], polled every [everySeconds] (non-forced), on a virtual clock. */
    private fun reads(minutes: Int, vararg pollers: Pair<Int, Boolean>): List<List<String>> {
        val rec = Recorder()
        val cli = KubectlCli(rec) { kubectl.toString() }
        var t = now
        val m = WorkloadMonitor(CoroutineScope(Dispatchers.Unconfined), { cli }, {}, { t })
        for (s in 0 until minutes * 60 step 5) {
            t = now.plusSeconds(s.toLong())
            for ((every, light) in pollers) if (s % every == 0) m.request(binding, light = light)
        }
        return rec.calls.toList().also { c -> assertTrue("polling never reads Secrets", c.none { "secrets" in it || "secret" in it }) }
    }

    @Test fun pollingStaysWithinTheMeasuredBudget() {
        // Detail tab open (asks every 15 s): 3 core reads + leases per 30 s (environment locks, decision 102), routes/services every 2 minutes.
        val tab = reads(10, 15 to false)
        assertEquals(20 * 4 + 5 * 2, tab.size)
        // Background watching only: 3 core reads a minute, never the optional ones.
        val watch = reads(10, 60 to true)
        assertEquals(10 * 3, watch.size)
        assertTrue(watch.none { a -> a.any { it.contains('.') || it == "services" } })
        // Both at once share the cache: watching adds nothing while the tab is open.
        assertEquals(tab.size, reads(10, 15 to false, 60 to true).size)
        assertTrue((tab + watch).all { KubeReadOnly.allows(it) })
    }
}

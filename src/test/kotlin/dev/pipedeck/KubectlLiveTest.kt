package dev.pipedeck

import kotlinx.coroutines.flow.toList
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.kube.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Read-only check against a real cluster, only with -Ppipedeck.kubeScope=CONTEXT/NAMESPACE (owner-approved).
 * Runs the same code as Settings › Check Access through the real process runner (PATH, sign-in plugin).
 */
class KubectlLiveTest {
    @Test fun accessCheckAgainstApprovedNamespace() = runBlocking {
        val raw = System.getProperty("pipedeck.kubeScope")
        assumeTrue("set -Ppipedeck.kubeScope to run", !raw.isNullOrBlank())
        val scope = KubeScope.of(raw!!.substringBeforeLast('/'), raw.substringAfterLast('/'))!!
        val cli = KubectlCli(ProcessCommandRunner(maxConcurrent = 3)) { "" }
        val started = System.nanoTime()
        val report = KubeAccess.check(cli, scope)
        val ms = (System.nanoTime() - started) / 1_000_000
        println("LIVE server=${report.server} blocking=${report.blocking} usable=${report.usable} in ${ms}ms")
        report.resources.forEach { (r, o) -> println("LIVE ${r.label}: $o") }
        assertTrue((cli.contexts() as KubeCall.Ok).value.contains(scope.context))
        assertNull(report.blocking)
        val names = (dev.pipedeck.application.workload.WorkloadVerifier.deployments(cli, scope) as KubeCall.Ok).value
        println("LIVE deployments=$names")
        names.forEach { n ->
            val s = dev.pipedeck.application.workload.WorkloadSuggest.rank(n, mapOf("phase" to "cd", "target" to "stable-it"), scope.context, mapOf(scope.namespace to names))
            println("LIVE suggest for pipeline $n target=stable-it: ${s.map { "${it.deployment} score=${it.score} env=${it.environment}" }}")
        }
        names.firstOrNull()?.let { name ->
            val v = dev.pipedeck.application.workload.WorkloadVerifier.verify(cli, scope, name)
            println("LIVE verify $name: ${(v as? dev.pipedeck.application.workload.Verification.Verified)?.facts?.copy(uid = "<uid>") ?: v}")
            assertTrue(v is dev.pipedeck.application.workload.Verification.Verified)
            val binding = dev.pipedeck.application.workload.WorkloadBinding("live", "live", null, "live", scope.context, scope.namespace, name, null,
                (v as dev.pipedeck.application.workload.Verification.Verified).facts.uid, null)
            val monitor = dev.pipedeck.application.workload.WorkloadMonitor(this, { cli }, {})
            val t0 = System.nanoTime()
            val snap = monitor.fetch(binding)
            println("LIVE snapshot in ${(System.nanoTime() - t0) / 1_000_000}ms health=${snap.health} failure=${snap.failure?.kind} " +
                "summary=${dev.pipedeck.application.workload.WorkloadRules.summary(snap)} pods=${snap.pods?.size} old=${snap.oldPods} " +
                "routes=${snap.routes?.size} leases=${snap.leases?.size} unavailable=${snap.unavailable.keys}")
            assertNull(snap.failure)
            assertNotNull(snap.pods)

            // PD-064: log content is never printed, only shapes and counts.
            val pod = snap.pods!!.first { it.current }
            val c = pod.app.first()
            fun lines(evs: List<dev.pipedeck.domain.ports.LogEvent>) =
                evs.filterIsInstance<dev.pipedeck.domain.ports.LogEvent.Chunk>().sumOf { it.text.count { ch -> ch == '\n' } }
            val prev = cli.logs(scope, KubeLogRequest(pod.name, c.name, previous = true, follow = false, tail = 5)).toList()
            println("LIVE previous logs (restarts=${c.restarts}): lines=${lines(prev)} end=${prev.lastOrNull()?.let { it::class.simpleName }} " +
                ((prev.lastOrNull() as? dev.pipedeck.domain.ports.LogEvent.Unavailable)?.reason ?: ""))
            val t1 = System.nanoTime()
            val follow = mutableListOf<dev.pipedeck.domain.ports.LogEvent>()
            kotlinx.coroutines.withTimeoutOrNull(4_000) {
                cli.logs(scope, KubeLogRequest(pod.name, c.name, previous = false, follow = true, tail = 20)).collect { follow += it }
            }
            println("LIVE follow tail=20 for 4s: lines=${lines(follow)} ended=${follow.lastOrNull()?.takeIf { it !is dev.pipedeck.domain.ports.LogEvent.Chunk }} " +
                "cancelled after ${(System.nanoTime() - t1) / 1_000_000}ms")
            assertTrue(follow.none { it is dev.pipedeck.domain.ports.LogEvent.Unavailable })

            // PD-065
            val t2 = System.nanoTime()
            val ev = dev.pipedeck.application.workload.WorkloadEvents.load(cli, dev.pipedeck.application.workload.EventScope.Deployment(binding), java.time.Instant.now())
            println("LIVE events in ${(System.nanoTime() - t2) / 1_000_000}ms objects=${ev.objects} events=${ev.events.size} " +
                "warnings=${ev.events.count { it.warning }} reasons=${ev.events.map { it.reason }.distinct()} partial=${ev.partial} failure=${ev.failure?.kind}")
            assertNull(ev.failure)
        }
        Unit
    }
}

package dev.pipedeck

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
        }
        Unit
    }
}

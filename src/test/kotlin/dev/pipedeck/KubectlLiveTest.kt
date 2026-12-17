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
        }
        Unit
    }
}

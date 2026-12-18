package dev.pipedeck.application.workload

import dev.pipedeck.infrastructure.kube.*
import java.time.Instant

/** A Helm test pod seen earlier that no longer exists (Helm deletes tests that pass); [pod] is its last observation. */
data class GoneTest(val pod: PodInfo, val lastSeen: Instant)

/**
 * One observation of a release link (decision 91): its Deployments as ordinary [WorkloadSnapshot]s, and its Helm test
 * pods. [failure] means the release could not be read at all.
 */
data class ReleaseSnapshot(
    val binding: WorkloadBinding,
    val observedAt: Instant,
    val deployments: List<WorkloadSnapshot> = emptyList(),
    /** Helm test pods that exist now, newest first; null when pods could not be read. */
    val tests: List<PodInfo>? = null,
    val goneTests: List<GoneTest> = emptyList(),
    val failure: KubeFailure? = null,
    val unavailable: Map<KubeResource, KubeFailure> = emptyMap(),
    /** Environment locks (decision 102): Leases named after the release or one of its Deployments, not held by its pods. */
    val locks: List<EnvLock>? = null,
) {
    /** Deployments scaled to 0 with no pods left, e.g. stubs that only run during tests. */
    val scaledDown: List<WorkloadSnapshot> get() = deployments.filter { it.health == WorkloadHealth.SCALED_DOWN }
    val active: List<WorkloadSnapshot> get() = deployments.filter { it.health != WorkloadHealth.SCALED_DOWN }
    val health: WorkloadHealth get() = ReleaseRules.health(this)
}

object ReleaseRules {
    /** The worst of the running Deployments; scaled down only when every Deployment is. Tests do not change it. */
    fun health(s: ReleaseSnapshot): WorkloadHealth {
        if (s.failure != null || s.deployments.isEmpty()) return WorkloadHealth.UNKNOWN
        val active = s.active.map { it.health }
        return when {
            active.isEmpty() -> WorkloadHealth.SCALED_DOWN
            WorkloadHealth.DEGRADED in active -> WorkloadHealth.DEGRADED
            WorkloadHealth.UNKNOWN in active -> WorkloadHealth.UNKNOWN
            WorkloadHealth.PROGRESSING in active -> WorkloadHealth.PROGRESSING
            else -> WorkloadHealth.READY
        }
    }

    /**
     * Merges the test pods seen now into [memory] (pod name → last observation and time) and returns the ones that are
     * gone, newest first. A pod name seen again is a new run and replaces the memory.
     */
    fun rememberTests(memory: MutableMap<String, GoneTest>, now: List<PodInfo>, at: Instant, keep: Int = 10): List<GoneTest> {
        now.forEach { memory[it.name] = GoneTest(it, at) }
        val names = now.map { it.name }.toSet()
        val gone = memory.values.filter { it.pod.name !in names }.sortedByDescending { it.lastSeen }
        gone.drop(keep).forEach { memory.remove(it.pod.name) }
        return gone.take(keep)
    }

    fun summary(s: ReleaseSnapshot): String {
        if (s.failure != null) return "${s.failure.kind.title}: ${s.failure.message}"
        val running = s.active.size
        val down = s.scaledDown.size
        return listOfNotNull(
            "${s.deployments.size} Deployment${if (s.deployments.size == 1) "" else "s"}",
            "$running running".takeIf { down > 0 },
            "$down scaled to 0".takeIf { down > 0 },
            s.tests?.let { t -> testSummary(t) },
        ).joinToString(" · ")
    }

    private fun testSummary(t: List<PodInfo>): String? {
        if (t.isEmpty()) return null
        val failed = t.count { it.phase == "Failed" }
        val running = t.count { it.phase == "Running" || it.phase == "Pending" }
        return when {
            failed > 0 -> "$failed test${if (failed == 1) "" else "s"} failed"
            running > 0 -> "tests running"
            else -> "tests passed"
        }
    }
}

/** Facts shown before a release link is saved. */
data class ReleaseFacts(val name: String, val deployments: List<DeploymentStatus>, val tests: List<PodInfo>)

object ReleaseVerifier {
    /** Reads the release's Deployments and pods by label (read-only) and checks ReplicaSets and pods can be read. */
    suspend fun verify(cli: KubectlCli, scope: KubeScope, name: String): Verification {
        val selector = "${WorkloadBinding.RELEASE_LABEL}=$name"
        if (name.isBlank() || !KubeScope.validSelector(selector)) return Verification.Problem(KubeFailure(KubeFailureKind.REJECTED, "\"$name\" is not a valid release name"))
        val deployments = when (val r = cli.get(scope, KubeResource.DEPLOYMENTS, selector = selector)) {
            is KubeCall.Failed -> return Verification.Problem(r.failure)
            is KubeCall.Ok -> KubeParse.deployments(r.value)
        }
        val pods = when (val r = cli.get(scope, KubeResource.PODS, selector = selector)) {
            is KubeCall.Failed -> return Verification.Problem(r.failure.copy(message = "Pods: ${r.failure.message}. PipeDeck needs to read Pods to show this release."))
            is KubeCall.Ok -> KubeParse.pods(r.value)
        }
        (cli.get(scope, KubeResource.REPLICASETS, selector = selector) as? KubeCall.Failed)?.let { f ->
            return Verification.Problem(f.failure.copy(message = "ReplicaSets: ${f.failure.message}. PipeDeck needs to read ReplicaSets to show this release."))
        }
        val tests = pods.filter { it.helmTest }
        if (deployments.isEmpty() && tests.isEmpty())
            return Verification.Problem(KubeFailure(KubeFailureKind.NOT_FOUND, "Nothing in ${scope.namespace} is labelled $selector"))
        return Verification.ReleaseVerified(ReleaseFacts(name, deployments.sortedBy { it.name }, tests))
    }

    /** The release names (`app.kubernetes.io/instance`) of the Deployments in a namespace, with their Deployment count. */
    suspend fun releases(cli: KubectlCli, scope: KubeScope): KubeCall<Map<String, Int>> = when (val r = cli.get(scope, KubeResource.DEPLOYMENTS)) {
        is KubeCall.Failed -> r
        is KubeCall.Ok -> KubeCall.Ok(KubeParse.releaseNames(r.value))
    }
}

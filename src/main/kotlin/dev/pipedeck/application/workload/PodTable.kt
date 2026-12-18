package dev.pipedeck.application.workload

import java.time.Instant

/**
 * Rows of the pods editor tab (decision 99), built from monitor snapshots only (no extra kubectl).
 * A Deployment's pods, or a release's Helm test pods with the remembered ones Helm already deleted.
 */
object PodTable {
    data class Row(
        val pod: PodInfo,
        /** Set for a Helm test pod that no longer exists: when PipeDeck last saw it. */
        val goneSince: Instant? = null,
    ) {
        val name: String get() = pod.name
        val gone: Boolean get() = goneSince != null
    }

    data class Termination(val reason: String?, val exitCode: Int?, val at: Instant?)

    /** Problems and not-ready pods first, then current before old ReplicaSets, then by name; gone tests last. */
    fun rows(pods: List<PodInfo>?, gone: List<GoneTest> = emptyList(), unhealthyOnly: Boolean = false): List<Row> {
        val live = pods.orEmpty().filter { !unhealthyOnly || unhealthy(it) }
            .sortedWith(compareBy({ !unhealthy(it) }, { !it.current && !it.helmTest }, { it.name }))
            .map { Row(it) }
        val names = live.mapTo(HashSet()) { it.name }
        val remembered = gone.filter { it.pod.name !in names && (!unhealthyOnly || unhealthy(it.pod)) }
            .sortedByDescending { it.lastSeen }
            .map { Row(it.pod, it.lastSeen) }
        return live + remembered
    }

    /** Needs attention: a problem reason, being deleted, failed, still pending, or running without every container ready. */
    fun unhealthy(p: PodInfo): Boolean = p.problem || p.deleting || p.phase == "Failed" || p.phase == "Pending" ||
        p.phase == "Unknown" || (p.phase == "Running" && p.readyCount < p.app.size)

    fun status(p: PodInfo): String = p.reason ?: p.phase

    fun ready(p: PodInfo): String = "${p.readyCount}/${p.app.size}"

    /** Distinct app images as `name:tag` (registry path dropped; the full reference is in [imagesFull]). */
    fun images(p: PodInfo): String = p.app.mapNotNull { it.image?.substringAfterLast('/') }.distinct().joinToString(", ")

    fun imagesFull(p: PodInfo): List<String> = p.app.mapNotNull { c -> c.image?.let { "${c.name}: $it" + (c.digest?.let { d -> " ($d)" } ?: "") } }

    /** The most recent previous termination of any app container (the reason a container restarted). */
    fun lastTermination(p: PodInfo): Termination? = p.app.filter { it.lastTerminationReason != null || it.lastTerminationExitCode != null }
        .maxByOrNull { it.lastTerminatedAt ?: Instant.EPOCH }
        ?.let { Termination(it.lastTerminationReason, it.lastTerminationExitCode, it.lastTerminatedAt) }

    /** Helm test result: Passed, Failed, Running or the phase. */
    fun result(p: PodInfo): String = when (p.phase) {
        "Succeeded" -> "Passed"
        else -> p.phase
    }

    /** Exit code of the failing (else the first) app container of a finished test, with its reason. */
    fun exit(p: PodInfo): String? {
        val c = p.app.firstOrNull { it.exitCode != null && it.exitCode != 0 } ?: p.app.firstOrNull { it.exitCode != null } ?: return null
        return "${c.exitCode}" + (c.reason?.takeIf { it != "Completed" }?.let { " ($it)" } ?: "")
    }
}

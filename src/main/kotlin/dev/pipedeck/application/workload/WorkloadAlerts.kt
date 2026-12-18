package dev.pipedeck.application.workload

import dev.pipedeck.application.settings.NotificationMode
import dev.pipedeck.infrastructure.kube.KubeFailureKind

/** A workload health change worth a notification (PD-066). [warning] picks the balloon type. */
data class WorkloadAlert(val binding: WorkloadBinding, val kind: Kind, val title: String, val content: String, val warning: Boolean) {
    enum class Kind { DEGRADED, RECOVERED, READY, SCALED_DOWN, GONE, UNREADABLE, RECREATED }
}

/**
 * Turns successive observations of watched workloads into alerts. The first observation is a baseline (no alert,
 * even when already degraded); a degraded state must be seen twice in a row before it is reported, so a pod that is
 * briefly not ready during a rollout is not reported; each episode is reported once. Transient read errors
 * (timeouts, unreachable cluster) are ignored. "Ready" never claims a particular build is running: CI gives no
 * digest or revision evidence, so every ready message says so.
 */
class WorkloadAlerts {
    private data class Track(
        val signal: String,
        val degradedRuns: Int,
        val reported: String?,
        val recreated: Boolean,
    )

    private val tracks = HashMap<String, Track>()

    @Synchronized
    fun forget(id: String) { tracks.remove(id); tracks.keys.removeIf { it.startsWith("$id/") } }

    @Synchronized
    fun observe(s: WorkloadSnapshot, mode: NotificationMode, pipelineName: String): WorkloadAlert? {
        val signal = signal(s) ?: return null
        val b = s.binding
        val prev = tracks[b.id]
        val degradedRuns = if (signal == DEGRADED) (prev?.degradedRuns ?: 0) + 1 else 0
        if (prev == null) {
            // Baseline: a problem that already exists when watching starts counts as reported.
            tracks[b.id] = Track(signal, degradedRuns, signal.takeIf { isProblem(it) }, s.recreated)
            return null
        }
        var reported = prev.reported
        val alert: WorkloadAlert? = when {
            mode == NotificationMode.OFF -> null
            s.recreated && !prev.recreated && mode == NotificationMode.ALL -> {
                if (reported == GONE) reported = null
                alert(s, WorkloadAlert.Kind.RECREATED, pipelineName, "recreated", false,
                    "The Deployment now has a different UID than when it was linked. Use Edit Link… to verify it again.")
            }
            signal == prev.signal && signal != DEGRADED -> null
            signal == DEGRADED && degradedRuns >= CONFIRMATIONS && reported != DEGRADED -> {
                reported = DEGRADED
                alert(s, WorkloadAlert.Kind.DEGRADED, pipelineName, "degraded", true, degradedText(s))
            }
            signal == GONE && reported != GONE -> {
                reported = GONE
                alert(s, WorkloadAlert.Kind.GONE, pipelineName, "no longer exists", true,
                    "Deployment ${b.name} was not found in ${b.namespace}. It may have been deleted or renamed.")
            }
            signal.startsWith(UNREADABLE) && reported != signal -> {
                reported = signal
                alert(s, WorkloadAlert.Kind.UNREADABLE, pipelineName, "cannot be read", false,
                    (s.failure?.let { "${it.kind.title}: ${it.message}" } ?: "Reading failed") + ". Runtime status is unknown until this is resolved.")
            }
            signal == READY && reported != null -> {
                val was = reported
                reported = null
                // A recovery is always worth knowing about once its problem was reported.
                alert(s, WorkloadAlert.Kind.RECOVERED, pipelineName, "ready again", false,
                    "${readyText(s)} (was ${describe(was)}).")
            }
            signal == READY && prev.signal in setOf(PROGRESSING, SCALED_DOWN) && mode == NotificationMode.ALL ->
                alert(s, WorkloadAlert.Kind.READY, pipelineName, if (prev.signal == PROGRESSING) "rollout complete" else "ready", false, readyText(s) + ".")
            signal == SCALED_DOWN && mode == NotificationMode.ALL ->
                alert(s, WorkloadAlert.Kind.SCALED_DOWN, pipelineName, "scaled down", false, "Scaled to 0 replicas.")
            else -> null
        }
        // A reported problem stays reported (e.g. degraded, then a new rollout) until the workload is ready again.
        tracks[b.id] = Track(signal, degradedRuns, reported, s.recreated)
        return alert
    }

    private fun alert(s: WorkloadSnapshot, kind: WorkloadAlert.Kind, pipeline: String, what: String, warning: Boolean, content: String): WorkloadAlert {
        val b = s.binding
        val env = b.environment.takeIf { it.isNotBlank() }?.let { "$it " }.orEmpty()
        return WorkloadAlert(b, kind, "$env${b.name} $what · $pipeline", content, warning)
    }

    companion object {
        const val CONFIRMATIONS = 2
        private const val READY = "READY"
        private const val DEGRADED = "DEGRADED"
        private const val PROGRESSING = "PROGRESSING"
        private const val SCALED_DOWN = "SCALED_DOWN"
        private const val GONE = "GONE"
        private const val UNREADABLE = "UNREADABLE:"

        /** Null for observations that say nothing new about the workload (transient errors). */
        internal fun signal(s: WorkloadSnapshot): String? {
            val f = s.failure
            if (f != null) return when (f.kind) {
                KubeFailureKind.NOT_FOUND -> GONE
                KubeFailureKind.FORBIDDEN, KubeFailureKind.AUTH, KubeFailureKind.CONTEXT_MISSING -> UNREADABLE + f.kind.name
                else -> null
            }
            if (s.deployment == null) return null
            return when (s.health) {
                WorkloadHealth.UNKNOWN -> null
                else -> s.health.name
            }
        }

        private fun isProblem(signal: String) = signal == DEGRADED || signal == GONE || signal.startsWith(UNREADABLE)

        private fun describe(reported: String?) = when {
            reported == DEGRADED -> "degraded"
            reported == GONE -> "not found"
            else -> "unreadable"
        }

        internal fun readyText(s: WorkloadSnapshot): String {
            val d = s.deployment!!
            return "Observed ready (${d.ready}/${d.desired})" + (d.revision?.let { ", Deployment revision $it" } ?: "") +
                ". Not verified to be running a particular build: no digest or revision evidence from CI"
        }

        internal fun degradedText(s: WorkloadSnapshot): String {
            val pod = s.pods?.firstOrNull { it.current && it.problem }
            val cond = s.deployment?.condition("Progressing")?.takeIf { it.status == "False" }
            return listOfNotNull(
                WorkloadRules.summary(s),
                pod?.let { "${it.name}: ${it.reason}" + if (it.restarts > 0) " (${it.restarts} restarts)" else "" },
                cond?.reason?.let { r -> r + (cond.message?.let { ": $it" } ?: "") },
            ).joinToString(" · ")
        }
    }
}

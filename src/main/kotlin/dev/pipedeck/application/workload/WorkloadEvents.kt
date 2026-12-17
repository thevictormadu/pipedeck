package dev.pipedeck.application.workload

import dev.pipedeck.infrastructure.kube.KubeCall
import dev.pipedeck.infrastructure.kube.KubeFailure
import dev.pipedeck.infrastructure.kube.KubeFailureKind
import dev.pipedeck.infrastructure.kube.KubeResource
import dev.pipedeck.infrastructure.kube.KubeScope
import dev.pipedeck.infrastructure.kube.KubectlCli
import java.time.Instant

data class KubeEventInfo(
    val uid: String,
    val type: String,
    val reason: String,
    val message: String,
    val objectKind: String,
    val objectName: String,
    val objectUid: String?,
    val count: Int,
    val firstSeen: Instant?,
    val lastSeen: Instant?,
    val source: String?,
) {
    val warning: Boolean get() = type == "Warning"
}

/** Which objects' events a tab shows. Matching is by object UID, never by name prefix. */
sealed interface EventScope {
    val binding: WorkloadBinding
    val title: String

    /** The Deployment, its ReplicaSets and their current pods. */
    data class Deployment(override val binding: WorkloadBinding) : EventScope {
        override val title get() = "Deployment ${binding.name}"
    }

    /** Exactly one pod (by UID, so a recreated pod with the same name is not mixed in). */
    data class Pod(override val binding: WorkloadBinding, val pod: String, val podUid: String) : EventScope {
        override val title get() = "Pod $pod"
    }
}

data class EventsResult(
    val observedAt: Instant,
    val events: List<KubeEventInfo> = emptyList(),
    /** The events themselves could not be read. */
    val failure: KubeFailure? = null,
    /** Parts of the scope that could not be resolved (e.g. Pods forbidden): their events are missing, not absent. */
    val partial: List<String> = emptyList(),
    /** Objects whose events were included. */
    val objects: Int = 0,
)

/** Loads events for an [EventScope] with read-only `get` calls in the link's exact context and namespace. */
object WorkloadEvents {
    suspend fun load(kube: KubectlCli, scope: EventScope, now: Instant): EventsResult {
        val s = scope.binding.scope
        val partial = mutableListOf<String>()
        val uids: Set<String> = when (scope) {
            is EventScope.Pod -> setOf(scope.podUid)
            is EventScope.Deployment -> {
                val d = when (val r = kube.get(s, KubeResource.DEPLOYMENTS, scope.binding.name)) {
                    is KubeCall.Failed -> return EventsResult(now, failure =
                        if (r.failure.kind == KubeFailureKind.NOT_FOUND) r.failure.copy(message = "Deployment ${scope.binding.name} no longer exists in ${s.namespace}") else r.failure)
                    is KubeCall.Ok -> KubeParse.deployment(r.value) ?: return EventsResult(now, failure = KubeFailure(KubeFailureKind.UNKNOWN, "Unrecognised Deployment"))
                }
                val selector = if (d.selectorHasExpressions) null else KubeScope.selector(d.selector)
                val sets = when (val r = kube.get(s, KubeResource.REPLICASETS, selector = selector)) {
                    is KubeCall.Ok -> WorkloadRules.owned(d, KubeParse.replicaSets(r.value))
                    is KubeCall.Failed -> { partial += "ReplicaSets and Pods (${r.failure.kind.title.lowercase()})"; emptyList() }
                }
                val pods = if (sets.isEmpty()) emptyList() else when (val r = kube.get(s, KubeResource.PODS, selector = selector)) {
                    is KubeCall.Ok -> WorkloadRules.pods(d, sets, KubeParse.pods(r.value))
                    is KubeCall.Failed -> { partial += "Pods (${r.failure.kind.title.lowercase()})"; emptyList() }
                }
                setOf(d.uid) + sets.map { it.uid } + pods.map { it.uid }
            }
        }
        val all = when (val r = kube.get(s, KubeResource.EVENTS)) {
            is KubeCall.Failed -> return EventsResult(now, failure = r.failure, partial = partial)
            is KubeCall.Ok -> KubeParse.events(r.value)
        }
        return EventsResult(now, related(all, uids), partial = partial, objects = uids.size)
    }

    /** Events about exactly these objects, oldest first. */
    fun related(events: List<KubeEventInfo>, uids: Set<String>): List<KubeEventInfo> =
        events.filter { it.objectUid != null && it.objectUid in uids }.sortedWith(compareBy(nullsFirst()) { it.lastSeen })
}

package dev.pipedeck.application.workload

import com.google.gson.JsonObject
import dev.pipedeck.infrastructure.kube.*
import java.time.Instant

/**
 * A link from a pipeline (all its instances; optionally one deploy job) to one Kubernetes workload in an exact context
 * and namespace: one Deployment, or ([KIND_RELEASE], decision 91) every Deployment and Helm test pod labelled
 * `app.kubernetes.io/instance=`[name]. User-confirmed, or ([PROVENANCE_AUTO]) an exact name match in a namespace the user listed. [uid] is the Deployment's UID when it was verified: the same
 * name with another UID is a different (recreated) workload.
 */
data class WorkloadBinding(
    val id: String,
    val pipelineGroup: String,
    val job: String?,
    val environment: String,
    val context: String,
    val namespace: String,
    val name: String,
    val container: String?,
    val uid: String?,
    val verifiedAt: Instant?,
    val kind: String = KIND_DEPLOYMENT,
    val provenance: String = PROVENANCE_MANUAL,
    /** Release links: Deployments of the release the user unticked; Deployments the chart adds later are shown. */
    val excluded: List<String> = emptyList(),
) {
    val scope: KubeScope get() = KubeScope(context, namespace)

    val isRelease: Boolean get() = kind == KIND_RELEASE

    /** The label selector of a release link. */
    val releaseSelector: String get() = "$RELEASE_LABEL=$name"

    /** One Deployment of a release link, shown and read like a Deployment link; never saved. */
    fun child(deployment: String, uid: String?, containers: Collection<String>): WorkloadBinding = copy(
        id = "$id/$deployment", kind = KIND_DEPLOYMENT, name = deployment, uid = uid,
        container = containers.firstOrNull { it == deployment } ?: containers.singleOrNull(), provenance = PROVENANCE_MANUAL,
        excluded = emptyList(),
    )

    /** The saved link this binding belongs to (itself, or the release of a [child]). */
    val linkId: String get() = id.substringBefore('/')

    /** Same workload regardless of label, job or container. */
    val target: String get() = "$context|$namespace|$kind|$name"

    companion object {
        const val PROVENANCE_MANUAL = "manual"
        /** Linked by PipeDeck: an exact name match in one of the user's own namespaces (decision 87). */
        const val PROVENANCE_AUTO = "auto"
        const val KIND_DEPLOYMENT = "Deployment"
        const val KIND_RELEASE = "Release"
        /** Helm and most charts set this on every object of a release. */
        const val RELEASE_LABEL = "app.kubernetes.io/instance"
    }
}

/** What PipeDeck learned about a Deployment when verifying a binding. */
data class DeploymentFacts(
    val name: String,
    val uid: String,
    val desired: Int,
    val ready: Int,
    val containers: List<String>,
    val hasSelector: Boolean,
    val revision: String?,
    /** The Helm release (`app.kubernetes.io/instance` label) this Deployment belongs to, if any. */
    val release: String? = null,
) {
    companion object {
        fun parse(o: JsonObject): DeploymentFacts? = runCatching {
            val meta = o.getAsJsonObject("metadata")
            val spec = o.getAsJsonObject("spec")
            val status = o.getAsJsonObject("status")
            val selector = spec.getAsJsonObject("selector")
            DeploymentFacts(
                name = meta.get("name").asString,
                uid = meta.get("uid").asString,
                desired = spec.get("replicas")?.asInt ?: 1,
                ready = status?.get("readyReplicas")?.asInt ?: 0,
                containers = spec.getAsJsonObject("template").getAsJsonObject("spec").getAsJsonArray("containers").map { it.asJsonObject.get("name").asString },
                hasSelector = selector != null && (selector.getAsJsonObject("matchLabels")?.size() ?: 0) + (selector.getAsJsonArray("matchExpressions")?.size() ?: 0) > 0,
                revision = meta.getAsJsonObject("annotations")?.get("deployment.kubernetes.io/revision")?.asString,
                release = meta.getAsJsonObject("labels")?.get(WorkloadBinding.RELEASE_LABEL)?.asString?.takeIf { it.isNotBlank() },
            )
        }.getOrNull()
    }
}

/** Linkable names in a namespace: [releases] maps each release to its Deployments; [single] are unlabelled Deployments. */
data class WorkloadNames(val releases: Map<String, List<String>>, val single: List<String>) {
    /** Releases and single Deployments together, sorted; a name that is both is offered once, as the release. */
    val names: List<String> get() = (releases.keys + single).distinct().sorted()

    companion object {
        fun of(list: JsonObject): WorkloadNames {
            val items = list.getAsJsonArray("items")?.mapNotNull { runCatching {
                val meta = it.asJsonObject.getAsJsonObject("metadata")
                meta.get("name").asString to meta.getAsJsonObject("labels")?.get(WorkloadBinding.RELEASE_LABEL)?.asString?.takeIf { r -> r.isNotBlank() }
            }.getOrNull() }.orEmpty()
            return WorkloadNames(
                items.filter { it.second != null }.groupBy({ it.second!! }, { it.first }).mapValues { it.value.sorted() }.toSortedMap(),
                items.filter { it.second == null }.map { it.first }.sorted(),
            )
        }
    }
}

/** Result of the explicit, read-only preview shown before a binding is saved. */
sealed interface Verification {
    data class Verified(val facts: DeploymentFacts, val optional: Map<KubeResource, KubeFailure?>) : Verification
    data class Problem(val failure: KubeFailure) : Verification
    data class ReleaseVerified(val facts: ReleaseFacts) : Verification
}

object WorkloadVerifier {
    /** Reads the Deployment by name, then checks the reads PipeDeck needs to show it (pods, ReplicaSets) and the optional ones. */
    suspend fun verify(cli: KubectlCli, scope: KubeScope, name: String): Verification {
        if (!KubeScope.validName(name)) return Verification.Problem(KubeFailure(KubeFailureKind.REJECTED, "\"$name\" is not a valid Deployment name"))
        val facts = when (val d = cli.get(scope, KubeResource.DEPLOYMENTS, name)) {
            is KubeCall.Failed -> return Verification.Problem(
                if (d.failure.kind == KubeFailureKind.NOT_FOUND) d.failure.copy(message = "No Deployment \"$name\" in ${scope.namespace} on ${scope.context}") else d.failure,
            )
            is KubeCall.Ok -> DeploymentFacts.parse(d.value)
                ?: return Verification.Problem(KubeFailure(KubeFailureKind.UNKNOWN, "Unrecognised Deployment data for \"$name\""))
        }
        if (!facts.hasSelector) return Verification.Problem(KubeFailure(KubeFailureKind.UNSUPPORTED, "Deployment \"$name\" has no pod selector, so its pods cannot be identified"))
        val optional = mutableMapOf<KubeResource, KubeFailure?>()
        for (r in listOf(KubeResource.REPLICASETS, KubeResource.PODS, KubeResource.EVENTS)) {
            val f = (cli.get(scope, r) as? KubeCall.Failed)?.failure
            if (f != null && r in KubeAccess.REQUIRED) return Verification.Problem(f.copy(message = "${r.label}: ${f.message}. PipeDeck needs to read ${r.label} to show this workload."))
            optional[r] = f
        }
        return Verification.Verified(facts, optional)
    }

    /**
     * What can be linked in a namespace (decision 92): each Helm release (`app.kubernetes.io/instance`), and each
     * Deployment without that label under its own name.
     */
    suspend fun workloads(cli: KubectlCli, scope: KubeScope): KubeCall<WorkloadNames> = when (val r = cli.get(scope, KubeResource.DEPLOYMENTS)) {
        is KubeCall.Failed -> r
        is KubeCall.Ok -> KubeCall.Ok(WorkloadNames.of(r.value))
    }

    /** Deployment names in a namespace. */
    suspend fun deployments(cli: KubectlCli, scope: KubeScope): KubeCall<List<String>> = when (val r = cli.get(scope, KubeResource.DEPLOYMENTS)) {
        is KubeCall.Failed -> r
        is KubeCall.Ok -> KubeCall.Ok(
            r.value.getAsJsonArray("items")?.mapNotNull { runCatching { it.asJsonObject.getAsJsonObject("metadata").get("name").asString }.getOrNull() }.orEmpty().sorted(),
        )
    }
}

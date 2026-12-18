package dev.pipedeck.application.workload

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dev.pipedeck.infrastructure.kube.KubeFailure
import dev.pipedeck.infrastructure.kube.KubeResource
import dev.pipedeck.infrastructure.kube.KubeScope
import java.time.Duration
import java.time.Instant

/** Runtime health of a Deployment as observed now. Independent of CI status: a green build can deploy a degraded workload. */
enum class WorkloadHealth(val label: String) {
    READY("Ready"),
    PROGRESSING("Progressing"),
    DEGRADED("Degraded"),
    SCALED_DOWN("Scaled down"),
    UNKNOWN("Unknown"),
}

data class DeploymentCondition(val type: String, val status: String, val reason: String?, val message: String?, val lastUpdate: Instant?)

data class DeploymentStatus(
    val name: String,
    val uid: String,
    val generation: Long,
    val observedGeneration: Long?,
    val desired: Int,
    val updated: Int,
    val ready: Int,
    val available: Int,
    val unavailable: Int,
    val revision: String?,
    val paused: Boolean,
    val selector: Map<String, String>,
    /** matchExpressions present: [selector] alone is not the whole selector, so it is never used to narrow a request. */
    val selectorHasExpressions: Boolean,
    val templateLabels: Map<String, String>,
    val images: Map<String, String>,
    val conditions: List<DeploymentCondition>,
    /** ConfigMaps the pod template references (env, envFrom, volumes), in first-use order. */
    val configMaps: List<ConfigMapRef> = emptyList(),
    /** Secrets the pod template references the same way (not imagePullSecrets). */
    val secrets: List<ConfigMapRef> = emptyList(),
    /** `app.kubernetes.io/instance` label: the Helm release it belongs to. */
    val release: String? = null,
) {
    fun condition(type: String) = conditions.firstOrNull { it.type == type }
}

data class ReplicaSetInfo(
    val name: String,
    val uid: String,
    val ownerUid: String?,
    val revision: String?,
    val desired: Int,
    val ready: Int,
    val created: Instant?,
)

data class ContainerInfo(
    val name: String,
    val image: String?,
    /** Image digest actually running (`sha256:…`), when the kubelet reports it. */
    val digest: String?,
    val ready: Boolean,
    val restarts: Int,
    /** `running`, `waiting`, `terminated` or null. */
    val state: String?,
    val reason: String?,
    val message: String?,
    val lastTerminationReason: String?,
    val lastTerminationExitCode: Int?,
    val lastTerminatedAt: Instant?,
    val init: Boolean = false,
    /** When the current instance stopped, and its exit code (terminated containers only). */
    val finishedAt: Instant? = null,
    val exitCode: Int? = null,
)

data class PodInfo(
    val name: String,
    val uid: String,
    val ownerUid: String?,
    val replicaSet: String?,
    val labels: Map<String, String>,
    val phase: String,
    val containers: List<ContainerInfo>,
    val created: Instant?,
    val deleting: Boolean,
    val node: String?,
    /** Set when the pod is related to the workload: true for the current ReplicaSet, false for older ones. */
    val current: Boolean = false,
    /** The `helm.sh/hook` annotation, e.g. `test` for a Helm test pod. */
    val helmHook: String? = null,
) {
    /** A Helm test pod (`helm test`): not owned by any controller, run once. */
    val helmTest: Boolean get() = ownerUid == null && helmHook?.split(',')?.any { it.trim().startsWith("test") } == true

    /** When the last app container stopped; null while any still runs. */
    val finishedAt: Instant? get() = app.takeIf { a -> a.isNotEmpty() && a.all { it.finishedAt != null } }?.maxOf { it.finishedAt!! }

    val app: List<ContainerInfo> get() = containers.filterNot { it.init }
    val readyCount: Int get() = app.count { it.ready }
    val restarts: Int get() = app.sumOf { it.restarts }

    /** The most important reason actually reported: a waiting/terminated reason beats the phase. */
    val reason: String?
        get() = if (deleting) "Terminating"
        else containers.firstNotNullOfOrNull { c -> c.reason?.takeIf { it in PROBLEM_REASONS } }
            ?: containers.firstNotNullOfOrNull { c -> c.reason?.takeIf { c.state != "running" && it != "Completed" || (c.init && c.state == "waiting") } }

    val problem: Boolean get() = containers.any { it.reason in PROBLEM_REASONS } || phase == "Failed"

    companion object {
        val PROBLEM_REASONS = setOf(
            "CrashLoopBackOff", "ImagePullBackOff", "ErrImagePull", "InvalidImageName", "CreateContainerConfigError",
            "CreateContainerError", "RunContainerError", "OOMKilled", "Error", "ContainerCannotRun",
        )
    }
}

/** A Service whose selector matches the Deployment's pod template, so traffic to it reaches these pods. */
data class ServiceInfo(val name: String, val selector: Map<String, String>)

/** How the pod template uses a ConfigMap or [secret], e.g. "envFrom app", "env app: LOG_LEVEL", "volume config". */
data class ConfigMapRef(val name: String, val usages: List<String>, val optional: Boolean, val secret: Boolean = false) {
    val kind: String get() = if (secret) "Secret" else "ConfigMap"
}

/**
 * An HTTPRoute sending traffic to this workload's Services. [accepted]/[resolved] come from the route's status
 * (any parent Gateway reporting False wins; null when no Gateway reported); [problem] is that condition's reason/message.
 */
data class RouteInfo(
    val name: String,
    val hostnames: List<String>,
    val services: List<String>,
    val paths: List<String> = emptyList(),
    val gateways: List<String> = emptyList(),
    val accepted: Boolean? = null,
    val resolved: Boolean? = null,
    val problem: String? = null,
)

data class LeaseInfo(val name: String, val holder: String, val pod: String, val renewed: Instant?, val durationSeconds: Int? = null) {
    /** The holder has not renewed within the lease duration: leadership may be about to move. */
    fun overdue(now: Instant): Boolean = renewed != null && durationSeconds != null && renewed.plusSeconds(durationSeconds.toLong()).isBefore(now)
}

/** A Lease as read; [holder] is null when nobody holds it (a released lock). */
data class RawLease(val name: String, val holder: String?, val renewed: Instant?, val durationSeconds: Int?, val acquired: Instant? = null)

/** One observation of a bound workload. [failure] means the Deployment itself could not be read. */
data class WorkloadSnapshot(
    val binding: WorkloadBinding,
    val observedAt: Instant,
    val deployment: DeploymentStatus? = null,
    val replicaSets: List<ReplicaSetInfo> = emptyList(),
    /** Pods owned (through ReplicaSets) by this Deployment; null when pods could not be read. */
    val pods: List<PodInfo>? = null,
    val routes: List<RouteInfo>? = null,
    val leases: List<LeaseInfo>? = null,
    /** Environment locks (decision 102) of a Deployment link; a release's are on [ReleaseSnapshot.locks]. Null: not read. */
    val locks: List<EnvLock>? = null,
    val failure: KubeFailure? = null,
    /** Optional resource types this cluster does not have (e.g. no Gateway API). */
    val unsupported: Set<KubeResource> = emptySet(),
    /** Reads that failed without hiding the Deployment (e.g. pods forbidden); shown, never treated as empty. */
    val unavailable: Map<KubeResource, KubeFailure> = emptyMap(),
) {
    val health: WorkloadHealth get() = WorkloadRules.health(this)

    /** The Deployment now has another UID than when it was linked: it was deleted and recreated. */
    val recreated: Boolean get() = deployment != null && binding.uid != null && deployment.uid != binding.uid

    val currentReplicaSet: ReplicaSetInfo? get() = WorkloadRules.currentReplicaSet(deployment, replicaSets)
    val oldPods: Int get() = pods?.count { !it.current } ?: 0
}

/** Parses kubectl `-o json` objects. Unknown or missing fields degrade to null/empty, never to "healthy". */
object KubeParse {
    fun deployment(o: JsonObject): DeploymentStatus? = runCatching {
        val meta = o.obj("metadata")!!
        val spec = o.obj("spec")!!
        val status = o.obj("status")
        val selector = spec.obj("selector")
        val template = spec.obj("template")
        DeploymentStatus(
            name = meta.str("name")!!,
            uid = meta.str("uid")!!,
            generation = meta.long("generation") ?: 0,
            observedGeneration = status?.long("observedGeneration"),
            desired = spec.int("replicas") ?: 1,
            updated = status?.int("updatedReplicas") ?: 0,
            ready = status?.int("readyReplicas") ?: 0,
            available = status?.int("availableReplicas") ?: 0,
            unavailable = status?.int("unavailableReplicas") ?: 0,
            revision = meta.obj("annotations")?.str(REVISION),
            paused = spec.bool("paused") ?: false,
            selector = selector?.obj("matchLabels").strings(),
            selectorHasExpressions = (selector?.arr("matchExpressions")?.size() ?: 0) > 0,
            templateLabels = template?.obj("metadata")?.obj("labels").strings(),
            images = template?.obj("spec")?.arr("containers").objects().mapNotNull { c -> c.str("name")?.let { it to c.str("image").orEmpty() } }.toMap(),
            conditions = status?.arr("conditions").objects().mapNotNull { c ->
                val type = c.str("type") ?: return@mapNotNull null
                DeploymentCondition(type, c.str("status") ?: "Unknown", c.str("reason"), c.str("message"), c.time("lastUpdateTime") ?: c.time("lastTransitionTime"))
            },
            configMaps = configMapRefs(template?.obj("spec")),
            secrets = configMapRefs(template?.obj("spec"), secret = true),
            release = meta.obj("labels")?.str(WorkloadBinding.RELEASE_LABEL)?.takeIf { it.isNotBlank() },
        )
    }.getOrNull()

    fun deployments(list: JsonObject): List<DeploymentStatus> = list.arr("items").objects().mapNotNull { deployment(it) }

    /** The `app.kubernetes.io/instance` values of a Deployment list, with how many Deployments carry each. */
    fun releaseNames(list: JsonObject): Map<String, Int> = list.arr("items").objects()
        .mapNotNull { it.obj("metadata")?.obj("labels")?.str(WorkloadBinding.RELEASE_LABEL) }
        .groupingBy { it }.eachCount().toSortedMap()

    fun replicaSets(list: JsonObject): List<ReplicaSetInfo> = list.arr("items").objects().mapNotNull { o ->
        runCatching {
            val meta = o.obj("metadata")!!
            ReplicaSetInfo(
                name = meta.str("name")!!,
                uid = meta.str("uid")!!,
                ownerUid = controller(meta),
                revision = meta.obj("annotations")?.str(REVISION),
                desired = o.obj("spec")?.int("replicas") ?: 0,
                ready = o.obj("status")?.int("readyReplicas") ?: 0,
                created = meta.time("creationTimestamp"),
            )
        }.getOrNull()
    }

    fun pods(list: JsonObject): List<PodInfo> = list.arr("items").objects().mapNotNull { o ->
        runCatching {
            val meta = o.obj("metadata")!!
            val status = o.obj("status")
            val owner = meta.arr("ownerReferences").objects().firstOrNull { it.bool("controller") == true }
            val specImages = (o.obj("spec")?.arr("containers").objects() + o.obj("spec")?.arr("initContainers").objects())
                .mapNotNull { c -> c.str("name")?.let { it to c.str("image") } }.toMap()
            val statuses = status?.arr("initContainerStatuses").objects().map { container(it, true) } +
                status?.arr("containerStatuses").objects().map { container(it, false) }
            // Containers without a status yet (just scheduled) still count towards ready/total.
            val missing = o.obj("spec")?.arr("containers").objects().mapNotNull { it.str("name") }.filter { n -> statuses.none { it.name == n } }
                .map { ContainerInfo(it, specImages[it], null, false, 0, null, null, null, null, null, null) }
            PodInfo(
                name = meta.str("name")!!,
                uid = meta.str("uid")!!,
                ownerUid = owner?.str("uid"),
                replicaSet = owner?.takeIf { it.str("kind") == "ReplicaSet" }?.str("name"),
                labels = meta.obj("labels").strings(),
                phase = status?.str("phase") ?: "Unknown",
                containers = statuses.map { it.copy(image = it.image ?: specImages[it.name]) } + missing,
                created = meta.time("creationTimestamp"),
                deleting = meta.has("deletionTimestamp") && !meta.get("deletionTimestamp").isJsonNull,
                node = o.obj("spec")?.str("nodeName"),
                helmHook = meta.obj("annotations")?.str("helm.sh/hook"),
            )
        }.getOrNull()
    }

    fun services(list: JsonObject): List<ServiceInfo> = list.arr("items").objects().mapNotNull { o ->
        val name = o.obj("metadata")?.str("name") ?: return@mapNotNull null
        ServiceInfo(name, o.obj("spec")?.obj("selector").strings())
    }

    /** HTTPRoutes with their hostnames and the Services (same namespace) their rules send traffic to. */
    fun routes(list: JsonObject, namespace: String): List<RouteInfo> = list.arr("items").objects().mapNotNull { o ->
        val name = o.obj("metadata")?.str("name") ?: return@mapNotNull null
        val spec = o.obj("spec")
        val services = spec?.arr("rules").objects().flatMap { it.arr("backendRefs").objects() }
            .filter { (it.str("kind") ?: "Service") == "Service" && (it.str("group") ?: "").isEmpty() && (it.str("namespace") ?: namespace) == namespace }
            .mapNotNull { it.str("name") }.distinct()
        val rules = spec?.arr("rules").objects()
        val paths = rules.flatMap { it.arr("matches").objects() }.mapNotNull { m ->
            m.obj("path")?.let { p -> (p.str("value") ?: "/") + if (p.str("type") == "Exact") "" else if ((p.str("value") ?: "/").endsWith("/")) "*" else "/*" }
        }.distinct()
        val parents = o.obj("status")?.arr("parents").objects()
        fun cond(type: String): List<JsonObject> = parents.flatMap { it.arr("conditions").objects() }.filter { it.str("type") == type }
        fun state(type: String): Boolean? = cond(type).takeIf { it.isNotEmpty() }?.let { cs -> cs.none { it.str("status") == "False" } && cs.any { it.str("status") == "True" } }
        val bad = (cond("Accepted") + cond("ResolvedRefs")).firstOrNull { it.str("status") == "False" }
        RouteInfo(
            name, spec?.arr("hostnames")?.mapNotNull { runCatching { it.asString }.getOrNull() }.orEmpty(), services,
            paths = paths,
            gateways = spec?.arr("parentRefs").objects().mapNotNull { it.str("name") }.distinct(),
            accepted = state("Accepted"), resolved = state("ResolvedRefs"),
            problem = bad?.let { c -> listOfNotNull(c.str("type") + ": " + (c.str("reason") ?: "False"), c.str("message")?.takeIf { it.isNotBlank() }).joinToString(" — ") },
        )
    }

    /** Raw leases, held or not. Matching to pods is in [WorkloadRules.leases], locks in [EnvLocks.locks]. */
    fun leases(list: JsonObject): List<RawLease> = list.arr("items").objects().mapNotNull { o ->
        val name = o.obj("metadata")?.str("name") ?: return@mapNotNull null
        val spec = o.obj("spec")
        val holder = spec?.str("holderIdentity")?.takeIf { it.isNotBlank() }
        RawLease(name, holder, spec?.time("renewTime"), spec?.int("leaseDurationSeconds"), spec?.time("acquireTime"))
    }

    /**
     * ConfigMaps (or with [secret], Secrets) used by a pod template: env valueFrom, envFrom, and plain or projected
     * volumes. A Secret volume names its Secret in `secretName`.
     */
    internal fun configMapRefs(podSpec: JsonObject?, secret: Boolean = false): List<ConfigMapRef> {
        if (podSpec == null) return emptyList()
        val (fromKey, keyRef, source) = if (secret) Triple("secretRef", "secretKeyRef", "secret") else Triple("configMapRef", "configMapKeyRef", "configMap")
        val uses = LinkedHashMap<String, MutableList<String>>()
        val required = HashSet<String>()
        fun use(ref: JsonObject?, usage: String, nameKey: String = "name") {
            val name = ref?.str(nameKey)?.takeIf { KubeScope.validName(it) } ?: return
            uses.getOrPut(name) { mutableListOf() }.let { if (usage !in it) it += usage }
            if (ref.bool("optional") != true) required += name
        }
        for (c in podSpec.arr("initContainers").objects() + podSpec.arr("containers").objects()) {
            val cn = c.str("name") ?: "?"
            c.arr("envFrom").objects().forEach { use(it.obj(fromKey), "envFrom $cn") }
            c.arr("env").objects().forEach { e -> use(e.obj("valueFrom")?.obj(keyRef), "env $cn: ${e.str("name")}") }
        }
        for (v in podSpec.arr("volumes").objects()) {
            val vn = v.str("name") ?: "?"
            use(v.obj(source), "volume $vn", if (secret) "secretName" else "name")
            v.obj("projected")?.arr("sources").objects().forEach { use(it.obj(source), "volume $vn") }
        }
        return uses.map { (n, u) -> ConfigMapRef(n, u, optional = n !in required, secret = secret) }
    }

    /** core/v1 Events (as returned by `kubectl get events -o json`); malformed items are skipped. */
    fun events(list: JsonObject): List<KubeEventInfo> = list.arr("items").objects().mapNotNull { o ->
        runCatching {
            val meta = o.obj("metadata")!!
            val obj = o.obj("involvedObject")!!
            val series = o.obj("series")
            KubeEventInfo(
                uid = meta.str("uid") ?: meta.str("name")!!,
                type = o.str("type") ?: "Normal",
                reason = o.str("reason").orEmpty(),
                message = o.str("message").orEmpty().trim(),
                objectKind = obj.str("kind").orEmpty(),
                objectName = obj.str("name").orEmpty(),
                objectUid = obj.str("uid"),
                count = series?.int("count") ?: o.int("count") ?: 1,
                firstSeen = o.time("firstTimestamp") ?: o.time("eventTime") ?: meta.time("creationTimestamp"),
                lastSeen = series?.time("lastObservedTime") ?: o.time("lastTimestamp") ?: o.time("eventTime") ?: meta.time("creationTimestamp"),
                source = o.str("reportingComponent")?.takeIf { it.isNotBlank() } ?: o.obj("source")?.str("component"),
            )
        }.getOrNull()
    }

    private fun container(c: JsonObject, init: Boolean): ContainerInfo {
        val state = c.obj("state")
        val (kind, detail) = listOf("waiting", "terminated", "running").firstNotNullOfOrNull { k -> state?.obj(k)?.let { k to it } } ?: (null to null)
        val last = c.obj("lastState")?.obj("terminated")
        return ContainerInfo(
            name = c.str("name").orEmpty(),
            image = c.str("image"),
            digest = c.str("imageID")?.substringAfter('@', "")?.takeIf { it.startsWith("sha256:") },
            ready = c.bool("ready") ?: false,
            restarts = c.int("restartCount") ?: 0,
            state = kind,
            reason = detail?.str("reason"),
            message = detail?.str("message"),
            lastTerminationReason = last?.str("reason"),
            lastTerminationExitCode = last?.int("exitCode"),
            lastTerminatedAt = last?.time("finishedAt"),
            init = init,
            finishedAt = detail?.takeIf { kind == "terminated" }?.time("finishedAt"),
            exitCode = detail?.takeIf { kind == "terminated" }?.int("exitCode"),
        )
    }

    private fun controller(meta: JsonObject): String? =
        meta.arr("ownerReferences").objects().firstOrNull { it.bool("controller") == true }?.str("uid")

    const val REVISION = "deployment.kubernetes.io/revision"

    private fun JsonObject.obj(k: String): JsonObject? = get(k)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.arr(k: String): JsonArray? = get(k)?.takeIf { it.isJsonArray }?.asJsonArray
    private fun JsonObject.prim(k: String): JsonElement? = get(k)?.takeIf { it.isJsonPrimitive }
    private fun JsonObject.str(k: String): String? = prim(k)?.asString
    private fun JsonObject.int(k: String): Int? = prim(k)?.let { runCatching { it.asInt }.getOrNull() }
    private fun JsonObject.long(k: String): Long? = prim(k)?.let { runCatching { it.asLong }.getOrNull() }
    private fun JsonObject.bool(k: String): Boolean? = prim(k)?.let { runCatching { it.asBoolean }.getOrNull() }
    private fun JsonObject.time(k: String): Instant? = str(k)?.let { runCatching { Instant.parse(it) }.getOrNull() }
    private fun JsonArray?.objects(): List<JsonObject> = this?.filter { it.isJsonObject }?.map { it.asJsonObject }.orEmpty()
    private fun JsonObject?.strings(): Map<String, String> =
        this?.entrySet()?.mapNotNull { (k, v) -> if (v.isJsonPrimitive) k to v.asString else null }?.toMap().orEmpty()
}

/** Relationship and health rules. Pods belong to a Deployment only through ReplicaSet ownership (UIDs), never by name. */
object WorkloadRules {
    /** Owned ReplicaSets, newest revision first. */
    fun owned(d: DeploymentStatus, sets: List<ReplicaSetInfo>): List<ReplicaSetInfo> =
        sets.filter { it.ownerUid == d.uid }.sortedByDescending { it.revision?.toLongOrNull() ?: -1 }

    /** The ReplicaSet of the Deployment's current revision. */
    fun currentReplicaSet(d: DeploymentStatus?, sets: List<ReplicaSetInfo>): ReplicaSetInfo? {
        if (d == null) return null
        val owned = owned(d, sets)
        return owned.firstOrNull { d.revision != null && it.revision == d.revision } ?: owned.firstOrNull().takeIf { d.revision == null }
    }

    /** Pods whose controlling owner is one of the Deployment's ReplicaSets, and whose labels match its selector. */
    fun pods(d: DeploymentStatus, sets: List<ReplicaSetInfo>, pods: List<PodInfo>): List<PodInfo> {
        val owned = owned(d, sets).associateBy { it.uid }
        val current = currentReplicaSet(d, sets)?.uid
        return pods.filter { p -> p.ownerUid in owned && d.selector.all { (k, v) -> p.labels[k] == v } }
            .map { it.copy(current = it.ownerUid == current) }
            .sortedWith(compareByDescending<PodInfo> { it.current }.thenBy { it.name })
    }

    /** Services selecting this Deployment's pod template (a Service with no selector selects nothing). */
    fun services(d: DeploymentStatus, services: List<ServiceInfo>): List<String> =
        services.filter { s -> s.selector.isNotEmpty() && s.selector.all { (k, v) -> d.templateLabels[k] == v } }.map { it.name }

    fun routes(d: DeploymentStatus, services: List<ServiceInfo>, routes: List<RouteInfo>): List<RouteInfo> {
        val mine = services(d, services).toSet()
        return routes.mapNotNull { r -> r.services.filter { it in mine }.takeIf { it.isNotEmpty() }?.let { r.copy(services = it) } }
    }

    /**
     * Leases held by one of these pods. Leader-election holder identities are the pod name, or the pod name followed by
     * `_` and a unique suffix (client-go convention); nothing else is matched.
     */
    fun leases(pods: List<PodInfo>, raw: List<RawLease>): List<LeaseInfo> = raw.mapNotNull { l ->
        val holder = l.holder ?: return@mapNotNull null
        pods.firstOrNull { heldBy(holder, it.name) }?.let { LeaseInfo(l.name, holder, it.name, l.renewed, l.durationSeconds) }
    }

    fun heldBy(holder: String, pod: String) = holder == pod || holder.startsWith(pod + "_")

    fun health(s: WorkloadSnapshot): WorkloadHealth {
        val d = s.deployment ?: return WorkloadHealth.UNKNOWN
        val pods = s.pods
        val progressing = d.condition("Progressing")
        if (progressing?.status == "False" && progressing.reason == "ProgressDeadlineExceeded") return WorkloadHealth.DEGRADED
        if (pods != null && pods.any { it.current && it.problem }) return WorkloadHealth.DEGRADED
        if (d.desired == 0) return if (pods.orEmpty().isEmpty() && d.ready == 0) WorkloadHealth.SCALED_DOWN else WorkloadHealth.PROGRESSING
        val observed = d.observedGeneration != null && d.observedGeneration >= d.generation
        val complete = observed && d.updated >= d.desired && d.ready >= d.desired && d.available >= d.desired &&
            (s.replicaSets.isEmpty() || WorkloadRules.owned(d, s.replicaSets).filter { it != s.currentReplicaSet }.all { it.desired == 0 }) &&
            (pods == null || pods.none { !it.current && !it.deleting })
        if (complete) return WorkloadHealth.READY
        // A rollout in progress, or replicas still starting: the controller says it is still making progress.
        val rolling = !observed || d.updated < d.desired || (pods != null && pods.any { !it.current && !it.deleting })
        if (rolling && progressing?.status != "False") return WorkloadHealth.PROGRESSING
        if (d.condition("Available")?.status == "False") return WorkloadHealth.DEGRADED
        if (d.ready < d.desired && progressing?.status == "True" && progressing.reason in setOf("ReplicaSetUpdated", "NewReplicaSetCreated", "FoundNewReplicaSet"))
            return WorkloadHealth.PROGRESSING
        return if (d.ready < d.desired) WorkloadHealth.DEGRADED else WorkloadHealth.UNKNOWN
    }

    /** One line explaining [WorkloadSnapshot.health]. */
    fun summary(s: WorkloadSnapshot): String {
        val d = s.deployment ?: return s.failure?.message ?: "Not observed yet"
        val counts = "${d.ready}/${d.desired} ready"
        return when (s.health) {
            WorkloadHealth.READY -> counts
            WorkloadHealth.SCALED_DOWN -> "Scaled to 0 replicas"
            WorkloadHealth.PROGRESSING -> when {
                d.observedGeneration == null || d.observedGeneration < d.generation -> "$counts · change not yet picked up by the controller"
                d.updated < d.desired -> "$counts · rolling out (${d.updated}/${d.desired} updated)"
                (s.pods?.count { !it.current && !it.deleting } ?: 0) > 0 -> "$counts · old pods still running"
                else -> "$counts · starting"
            }
            WorkloadHealth.DEGRADED -> {
                val reason = s.pods?.filter { it.current }?.firstNotNullOfOrNull { p -> p.reason?.takeIf { p.problem } }
                val deadline = d.condition("Progressing")?.takeIf { it.reason == "ProgressDeadlineExceeded" }
                listOfNotNull(counts, reason, deadline?.let { "rollout deadline exceeded" }).joinToString(" · ")
            }
            WorkloadHealth.UNKNOWN -> counts
        }
    }

    /** Distinct image digests running in current pods, per container. Empty if not reported. */
    fun digests(s: WorkloadSnapshot): Map<String, Set<String>> =
        s.pods.orEmpty().filter { it.current }.flatMap { p -> p.app.mapNotNull { c -> c.digest?.let { c.name to it } } }
            .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }

    fun age(from: Instant?, now: Instant): String {
        if (from == null) return "?"
        val d = Duration.between(from, now).coerceAtLeast(Duration.ZERO)
        return when {
            d.toMinutes() < 1 -> "${d.seconds}s"
            d.toHours() < 1 -> "${d.toMinutes()}m"
            d.toDays() < 1 -> "${d.toHours()}h${(d.toMinutes() % 60).takeIf { it > 0 && d.toHours() < 10 }?.let { "${it}m" } ?: ""}"
            else -> "${d.toDays()}d"
        }
    }
}

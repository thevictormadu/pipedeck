package dev.pipedeck.application.workload

import dev.pipedeck.infrastructure.kube.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Observes bound workloads on request only (a detail tab showing them asks, at most every [POLL_INTERVAL]); nothing
 * is watched in the background. Required reads: the Deployment by name, its ReplicaSets and pods (narrowed to the
 * Deployment's equality selector when it has one). Optional reads (Services, HTTPRoutes, Leases) are cached for
 * [OPTIONAL_TTL]; a resource type the cluster does not have is not asked for again in that scope.
 */
class WorkloadMonitor(
    private val scope: CoroutineScope,
    private val cli: () -> KubectlCli,
    private val onChange: () -> Unit,
    private val clock: () -> Instant = Instant::now,
    /** Every completed observation, e.g. for health notifications (PD-066). */
    private val onSnapshot: (WorkloadSnapshot) -> Unit = {},
) {
    private val snapshots = ConcurrentHashMap<String, WorkloadSnapshot>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val optional = ConcurrentHashMap<String, Pair<Instant, Optional>>()
    private val unsupported = ConcurrentHashMap.newKeySet<String>()

    private val releases = ConcurrentHashMap<String, ReleaseSnapshot>()
    /** Helm test pods seen per release link, so a passed test Helm deleted is still shown (decision 91). */
    private val testMemory = ConcurrentHashMap<String, MutableMap<String, GoneTest>>()

    fun snapshot(id: String): WorkloadSnapshot? = snapshots[id]
    fun release(id: String): ReleaseSnapshot? = releases[id]
    fun loading(id: String): Boolean = id.substringBefore('/') in inFlight

    /**
     * Fetches unless a fresh observation exists (or [force]) or one is already in flight. [light] (background
     * watching) skips the optional reads and reuses their last cached values, keeping cluster load to three reads.
     */
    fun request(b: WorkloadBinding, force: Boolean = false, light: Boolean = false) {
        val last = if (b.isRelease) releases[b.id]?.let { it.binding to it.observedAt } else snapshots[b.id]?.let { it.binding to it.observedAt }
        if (last != null && last.first != b) forget(b.id)
        if (!force && last != null && last.first == b && Duration.between(last.second, clock()) < POLL_INTERVAL) return
        if (!inFlight.add(b.id)) return
        onChange()
        scope.launch {
            try {
                if (b.isRelease) {
                    val r = fetchRelease(b, light)
                    val ids = r.deployments.map { it.binding.id }.toSet()
                    snapshots.keys.removeIf { it.startsWith("${b.id}/") && it !in ids }
                    r.deployments.forEach { snapshots[it.binding.id] = it }
                    releases[b.id] = r
                    r.deployments.forEach(onSnapshot)
                } else {
                    val snap = fetch(b, light)
                    snapshots[b.id] = snap
                    onSnapshot(snap)
                }
            } finally {
                inFlight.remove(b.id)
                onChange()
            }
        }
    }

    fun forget(id: String) {
        snapshots.remove(id)
        snapshots.keys.removeIf { it.startsWith("$id/") }
        releases.remove(id)
        testMemory.remove(id)
    }

    fun reset() { snapshots.clear(); releases.clear(); testMemory.clear(); optional.clear(); unsupported.clear() }

    /**
     * A release link: its Deployments, ReplicaSets and pods by the release label (three reads), each Deployment then
     * shown like a Deployment link. A Deployment whose pods lack the label (a chart that does not set it on the pod
     * template) gets its pods by its own selector.
     */
    internal suspend fun fetchRelease(b: WorkloadBinding, light: Boolean = false): ReleaseSnapshot = coroutineScope {
        val kube = cli()
        val now = clock()
        val s = b.scope
        val selector = b.releaseSelector
        val podsCall = async { kube.get(s, KubeResource.PODS, selector = selector) }
        val setsCall = async { kube.get(s, KubeResource.REPLICASETS, selector = selector) }
        val deployments = when (val r = kube.get(s, KubeResource.DEPLOYMENTS, selector = selector)) {
            is KubeCall.Failed -> { podsCall.cancel(); setsCall.cancel(); return@coroutineScope ReleaseSnapshot(b, now, failure = r.failure) }
            is KubeCall.Ok -> KubeParse.deployments(r.value).filter { it.name !in b.excluded }.sortedBy { it.name }
        }
        val unavailable = mutableMapOf<KubeResource, KubeFailure>()
        val sets = when (val r = setsCall.await()) {
            is KubeCall.Ok -> KubeParse.replicaSets(r.value)
            is KubeCall.Failed -> { unavailable[KubeResource.REPLICASETS] = r.failure; null }
        }
        val pods = when (val r = podsCall.await()) {
            is KubeCall.Ok -> KubeParse.pods(r.value)
            is KubeCall.Failed -> { unavailable[KubeResource.PODS] = r.failure; null }
        }
        val opt = if (light) optional["${b.context}|${b.namespace}"]?.second ?: Optional(null, null, null, emptyMap()) else optional(kube, b, now)
        val children = deployments.map { d ->
            var dPods = if (sets != null && pods != null) WorkloadRules.pods(d, sets, pods) else null
            var dSets = sets
            val expectsPods = d.ready + d.available + d.unavailable > 0
            if (dPods != null && dPods.isEmpty() && expectsPods && !d.selectorHasExpressions) {
                val own = KubeScope.selector(d.selector)
                val more = (kube.get(s, KubeResource.REPLICASETS, selector = own) as? KubeCall.Ok)?.value?.let(KubeParse::replicaSets)
                val morePods = (kube.get(s, KubeResource.PODS, selector = own) as? KubeCall.Ok)?.value?.let(KubeParse::pods)
                if (more != null && morePods != null) { dSets = (sets.orEmpty() + more).distinctBy { it.uid }; dPods = WorkloadRules.pods(d, dSets, morePods) }
            }
            val child = b.child(d.name, d.uid, d.images.keys)
            WorkloadSnapshot(
                binding = child, observedAt = now, deployment = d, replicaSets = dSets.orEmpty(), pods = dPods,
                routes = if (opt.services != null && opt.routes != null) WorkloadRules.routes(d, opt.services, opt.routes) else null,
                leases = if (dPods != null && opt.leases != null) WorkloadRules.leases(dPods, opt.leases) else null,
                unavailable = unavailable + opt.failures,
                unsupported = KubeResource.entries.filter { "${b.context}|${b.namespace}|${it.name}" in unsupported }.toSet(),
            )
        }
        val tests = pods?.filter { it.helmTest }?.sortedByDescending { it.created }
        val gone = if (tests == null) emptyList()
            else ReleaseRules.rememberTests(testMemory.getOrPut(b.id) { ConcurrentHashMap() }, tests, now)
        ReleaseSnapshot(
            b, now, children, tests, gone,
            failure = if (deployments.isEmpty() && tests.isNullOrEmpty())
                KubeFailure(KubeFailureKind.NOT_FOUND, "Nothing in ${b.namespace} is labelled $selector") else null,
            unavailable = unavailable,
            locks = opt.leases?.let { EnvLocks.locks(it, setOf(b.name) + deployments.map { d -> d.name }, pods) },
        )
    }

    internal suspend fun fetch(b: WorkloadBinding, light: Boolean = false): WorkloadSnapshot = coroutineScope {
        val kube = cli()
        val now = clock()
        val s = b.scope
        val d = when (val r = kube.get(s, KubeResource.DEPLOYMENTS, b.name)) {
            is KubeCall.Failed -> return@coroutineScope WorkloadSnapshot(b, now, failure =
                if (r.failure.kind == KubeFailureKind.NOT_FOUND) r.failure.copy(message = "Deployment ${b.name} no longer exists in ${b.namespace}") else r.failure)
            is KubeCall.Ok -> KubeParse.deployment(r.value)
                ?: return@coroutineScope WorkloadSnapshot(b, now, failure = KubeFailure(KubeFailureKind.UNKNOWN, "Unrecognised Deployment data for ${b.name}"))
        }
        val selector = if (d.selectorHasExpressions) null else KubeScope.selector(d.selector)
        val setsCall = async { kube.get(s, KubeResource.REPLICASETS, selector = selector) }
        val podsCall = async { kube.get(s, KubeResource.PODS, selector = selector) }
        val extra = async { if (light) optional["${b.context}|${b.namespace}"]?.second ?: Optional(null, null, null, emptyMap()) else optional(kube, b, now) }
        val unavailable = mutableMapOf<KubeResource, KubeFailure>()
        val sets = when (val r = setsCall.await()) {
            is KubeCall.Ok -> KubeParse.replicaSets(r.value)
            is KubeCall.Failed -> { unavailable[KubeResource.REPLICASETS] = r.failure; null }
        }
        val pods = when (val r = podsCall.await()) {
            // Without ReplicaSets, ownership cannot be established, so pods are not shown rather than guessed.
            is KubeCall.Ok -> sets?.let { WorkloadRules.pods(d, it, KubeParse.pods(r.value)) }
            is KubeCall.Failed -> { unavailable[KubeResource.PODS] = r.failure; null }
        }
        val opt = extra.await()
        unavailable += opt.failures
        WorkloadSnapshot(
            binding = b,
            observedAt = now,
            deployment = d,
            replicaSets = sets.orEmpty(),
            pods = pods,
            routes = if (opt.services != null && opt.routes != null) WorkloadRules.routes(d, opt.services, opt.routes) else null,
            leases = if (pods != null && opt.leases != null) WorkloadRules.leases(pods, opt.leases) else null,
            locks = opt.leases?.let { EnvLocks.locks(it, setOf(b.name), pods) },
            unavailable = unavailable,
            unsupported = KubeResource.entries.filter { "${b.context}|${b.namespace}|${it.name}" in unsupported }.toSet(),
        )
    }

    internal data class Optional(
        val services: List<ServiceInfo>?,
        val routes: List<RouteInfo>?,
        val leases: List<RawLease>?,
        val failures: Map<KubeResource, KubeFailure>,
        val leasesAt: Instant = Instant.EPOCH,
    )

    private suspend fun optional(kube: KubectlCli, b: WorkloadBinding, now: Instant): Optional {
        val key = "${b.context}|${b.namespace}"
        val cached = optional[key]?.takeIf { (at, _) -> Duration.between(at, now) < OPTIONAL_TTL }
        val failures = mutableMapOf<KubeResource, KubeFailure>()
        suspend fun <T> read(r: KubeResource, parse: (com.google.gson.JsonObject) -> T): T? {
            if ("$key|${r.name}" in unsupported) return null
            return when (val c = kube.get(b.scope, r)) {
                is KubeCall.Ok -> parse(c.value)
                is KubeCall.Failed -> {
                    if (c.failure.kind == KubeFailureKind.UNSUPPORTED) unsupported += "$key|${r.name}" else failures[r] = c.failure
                    null
                }
            }
        }
        if (cached != null) {
            val v = cached.second
            if (Duration.between(v.leasesAt, now) < LEASE_TTL) return v
            // Locks change hands between builds, so Leases are read on every poll; the rest every OPTIONAL_TTL.
            val leases = read(KubeResource.LEASES) { KubeParse.leases(it) }
            val fresh = v.copy(leases = leases, failures = v.failures.filterKeys { it != KubeResource.LEASES } + failures, leasesAt = now)
            optional[key] = cached.first to fresh
            return fresh
        }
        val routes = read(KubeResource.HTTPROUTES) { KubeParse.routes(it, b.namespace) }
        val services = if (routes.isNullOrEmpty()) null else read(KubeResource.SERVICES) { KubeParse.services(it) }
        val leases = read(KubeResource.LEASES) { KubeParse.leases(it) }
        // Routes need Services to be matched; no routes at all means nothing to match.
        val v = Optional(services ?: if (routes != null && routes.isEmpty()) emptyList() else null, routes, leases, failures, leasesAt = now)
        optional[key] = now to v
        return v
    }

    companion object {
        val POLL_INTERVAL: Duration = Duration.ofSeconds(30)
        val OPTIONAL_TTL: Duration = Duration.ofMinutes(2)
        val LEASE_TTL: Duration = Duration.ofSeconds(20)
    }
}

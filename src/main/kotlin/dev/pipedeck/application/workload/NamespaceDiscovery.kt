package dev.pipedeck.application.workload

import com.google.gson.JsonObject
import dev.pipedeck.infrastructure.kube.KubeCall
import dev.pipedeck.infrastructure.kube.KubeFailure
import dev.pipedeck.infrastructure.kube.KubeFailureKind
import dev.pipedeck.infrastructure.kube.KubeResource
import dev.pipedeck.infrastructure.kube.KubeScope
import dev.pipedeck.infrastructure.kube.KubectlCli
import java.time.Instant

/** What HNC's `hierarchy` object says about one namespace. */
data class NamespaceHierarchy(val parent: String?, val children: List<String>) {
    companion object {
        fun parse(o: JsonObject): NamespaceHierarchy? = runCatching {
            val parent = o.getAsJsonObject("spec")?.get("parent")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { KubeScope.validNamespace(it) }
            val children = o.getAsJsonObject("status")?.getAsJsonArray("children")
                ?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive }?.asString?.takeIf { KubeScope.validNamespace(it) } }.orEmpty()
            NamespaceHierarchy(parent, children.distinct())
        }.getOrNull()
    }
}

/** Namespaces found through HNC for one context: each parent with its children. */
data class DiscoveredNamespaces(
    val context: String,
    /** The configured namespaces discovery started from; a different list means discovery is redone. */
    val seeds: List<String>,
    val at: Instant,
    val parents: Map<String, List<String>>,
    /** Why nothing was found (HNC not installed, not readable, cluster unreachable); null when something was. */
    val failure: KubeFailure?,
) {
    val namespaces: List<String> get() = parents.values.flatten().distinct().sorted()
}

/**
 * Finds the namespaces next to the ones the user configured, using the Hierarchical Namespace Controller (HNC):
 * each configured namespace's `hierarchy` names its parent, and the parent's `hierarchy` lists its children.
 * Goes one level up only (never the parent's parent) and reads by name only, so it works where listing namespaces is
 * forbidden. Clusters without HNC simply return nothing and the configured list is used as is (decision 87).
 */
object NamespaceDiscovery {
    /** Upper bound on namespaces taken from one context, so a huge tree cannot turn into thousands of reads. */
    const val MAX_NAMESPACES = 300

    private val STOP = setOf(
        KubeFailureKind.KUBECTL_MISSING, KubeFailureKind.CONTEXT_MISSING, KubeFailureKind.AUTH,
        KubeFailureKind.UNREACHABLE, KubeFailureKind.TIMEOUT, KubeFailureKind.UNSUPPORTED,
    )

    suspend fun discover(cli: KubectlCli, context: String, seeds: List<String>, now: Instant = Instant.now()): DiscoveredNamespaces {
        val parents = LinkedHashMap<String, List<String>>()
        val above = LinkedHashSet<String>()
        var failure: KubeFailure? = null
        suspend fun read(ns: String): NamespaceHierarchy? {
            val scope = KubeScope.of(context, ns) ?: return null
            return when (val r = cli.get(scope, KubeResource.HIERARCHY, HIERARCHY_NAME)) {
                is KubeCall.Ok -> NamespaceHierarchy.parse(r.value)
                is KubeCall.Failed -> { failure = r.failure; null }
            }
        }
        for (seed in seeds) {
            val h = read(seed)
            if (h == null) { if (failure?.kind in STOP) break else continue }
            if (h.children.isNotEmpty()) parents[seed] = h.children
            h.parent?.let { above += it }
        }
        if (failure?.kind !in STOP) {
            for (p in above) {
                if (p in parents) continue
                val h = read(p)
                if (h == null) { if (failure?.kind in STOP) break else continue }
                if (h.children.isNotEmpty()) parents[p] = h.children
            }
        }
        val capped = LinkedHashMap<String, List<String>>()
        var total = 0
        for ((p, c) in parents) {
            if (total >= MAX_NAMESPACES) break
            val take = c.take(MAX_NAMESPACES - total)
            capped[p] = take
            total += take.size
        }
        val why = if (capped.isEmpty()) failure ?: KubeFailure(KubeFailureKind.NOT_FOUND, "No namespace hierarchy (HNC) found for these namespaces") else null
        return DiscoveredNamespaces(context, seeds, now, capped, why)
    }

    const val HIERARCHY_NAME = "hierarchy"
}

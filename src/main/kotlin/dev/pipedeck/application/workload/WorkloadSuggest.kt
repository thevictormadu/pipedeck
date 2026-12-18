package dev.pipedeck.application.workload

import dev.pipedeck.infrastructure.kube.KubeCall
import dev.pipedeck.infrastructure.kube.KubeFailure
import dev.pipedeck.infrastructure.kube.KubeScope
import dev.pipedeck.infrastructure.kube.KubectlCli
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** A Helm release, or a Deployment without one, that may be what a pipeline deploys. Only a suggestion: linking still needs Verify and Save. */
data class WorkloadSuggestion(
    val context: String,
    val namespace: String,
    val deployment: String,
    /** Pipeline instance value the namespace ends with (e.g. `stable-it`), used as the environment label; null if none. */
    val environment: String?,
    val reasons: List<String>,
    val score: Int,
    /** The Deployment has the pipeline's own name (not just a shared prefix). */
    val exact: Boolean = false,
    /** Found in a namespace discovered through HNC, not one the user listed; linking it adds the namespace. */
    val discovered: Boolean = false,
    /** [deployment] names a Helm release, not a Deployment. */
    val release: Boolean = false,
) {
    val label: String get() = if (release) "Helm release $deployment" else "Deployment $deployment"
    val id: String get() = "$context|$namespace|$deployment"
}

/** The namespaces the user configured (settings), separated by commas, spaces or new lines; invalid entries dropped. */
object KubeNamespaces {
    fun parse(text: String?): List<String> =
        text.orEmpty().split(',', ' ', '\n', '\t', ';').map { it.trim() }.filter { it.isNotEmpty() && KubeScope.validNamespace(it) }.distinct()

    fun join(list: List<String>): String = list.distinct().joinToString(", ")
}

object WorkloadSuggest {
    /** Instance variables that name an environment; a namespace ending with that value ranks first. */
    val ENVIRONMENT_VARS = setOf("target", "env", "environment", "stage", "deployment_type", "deploy_target")

    /** A Deployment is suggested when its name starts with this many characters of the pipeline name (owner rule). */
    const val PREFIX_LENGTH = 7

    /** Name scores at or above this are exact matches, the only ones linked automatically (decision 87). */
    const val EXACT = 90

    private fun norm(s: String) = s.lowercase().replace('_', '-').trim('-')

    /** The pipeline-name prefix a suggested Deployment must start with (the whole name when shorter). */
    fun prefix(pipelineName: String) = norm(pipelineName).take(PREFIX_LENGTH)

    /**
     * Deployments in every configured namespace whose name starts with the first [PREFIX_LENGTH] characters of the
     * pipeline name. Ranked: same name, then pipeline name plus `-suffix` (or the reverse), then other prefix matches;
     * a namespace that is, or ends with `-`, the instance's environment (e.g. `target: stable-it`) ranks higher but
     * other namespaces are still offered. Suggestions only prefill the link dialog; the user verifies and saves.
     */
    fun rank(
        pipelineName: String,
        instanceVars: Map<String, String>,
        context: String,
        deployments: Map<String, List<String>>,
        /** Per namespace, which of the names are Helm releases. */
        releases: Map<String, Set<String>> = emptyMap(),
    ): List<WorkloadSuggestion> {
        val p = norm(pipelineName)
        if (p.isEmpty()) return emptyList()
        val start = prefix(pipelineName)
        val envValues = instanceVars.filterKeys { it.lowercase() in ENVIRONMENT_VARS }.values.map { norm(it) }.filter { it.isNotEmpty() }
        // "team_app" pipelines often deploy "app": the part after the first underscore counts as the same name.
        val tail = pipelineName.substringAfter('_', "").let(::norm).takeIf { it.length >= 3 && it != p }
        val out = mutableListOf<WorkloadSuggestion>()
        for ((ns, names) in deployments) {
            val nsNorm = norm(ns)
            val env = envValues.filter { nsNorm == it || nsNorm.endsWith("-$it") }.maxByOrNull { it.length }
            for (name in names) {
                val d = norm(name)
                if (!d.startsWith(start) && d != tail) continue
                val (nameScore, why) = when {
                    d == p -> 100 to "same name as the pipeline"
                    d == tail -> EXACT to "same name as the pipeline without \"${pipelineName.substringBefore('_')}_\""
                    d.startsWith("$p-") -> 60 to "name starts with ${pipelineName}-"
                    p.startsWith("$d-") -> 50 to "pipeline name starts with $name-"
                    else -> 20 to "name starts with \"$start\""
                }
                val reasons = listOfNotNull(why, env?.let { "namespace ends with $it" })
                out += WorkloadSuggestion(context, ns, name, env, reasons, nameScore + (if (env != null) 30 else 0), exact = nameScore >= EXACT,
                    release = releases[ns]?.contains(name) == true)
            }
        }
        return out.sortedWith(compareByDescending<WorkloadSuggestion> { it.score }.thenBy { it.namespace }.thenBy { it.deployment })
    }
}

/**
 * Lists Deployments in the configured namespaces for suggestions: one read-only `get deployments` per namespace,
 * cached for [TTL] and only when a pipeline tab without a matching link asks.
 */
class WorkloadFinder(
    private val scope: CoroutineScope,
    private val kube: () -> KubectlCli,
    private val onChange: () -> Unit,
    private val now: () -> Instant = Instant::now,
    private val listings: Cache = MemoryCache(),
) {
    /** [names]: releases and unlabelled Deployments; [releases]: which names are releases (null: listed before decision 92). */
    data class Listing(val at: Instant, val names: List<String>?, val failure: KubeFailure?, val releases: Set<String>? = emptySet())

    /** Where listings are kept; the IDE keeps them across restarts (see KubeDiscoveryService). */
    interface Cache {
        operator fun get(scope: KubeScope): Listing?
        operator fun set(scope: KubeScope, listing: Listing)
        fun clear()
    }

    class MemoryCache : Cache {
        private val map = ConcurrentHashMap<KubeScope, Listing>()
        override fun get(scope: KubeScope) = map[scope]
        override fun set(scope: KubeScope, listing: Listing) { map[scope] = listing }
        override fun clear() = map.clear()
    }

    private val loading = ConcurrentHashMap.newKeySet<KubeScope>()

    /** Cached listings for [namespaces]; missing or stale ones are (re)loaded in the background. */
    fun listings(context: String, namespaces: List<String>): Map<String, Listing?> = namespaces.associateWith { ns ->
        val s = KubeScope.of(context, ns) ?: return@associateWith null
        val l = listings[s]
        if ((l == null || l.releases == null || Duration.between(l.at, now()) > TTL) && loading.add(s)) {
            scope.launch {
                try {
                    listings[s] = when (val r = WorkloadVerifier.workloads(kube(), s)) {
                        is KubeCall.Ok -> Listing(now(), r.value.names, null, r.value.releases.keys)
                        is KubeCall.Failed -> Listing(now(), null, r.failure)
                    }
                } finally {
                    loading.remove(s)
                }
                onChange()
            }
        }
        l
    }

    fun loading(context: String, ns: String) = KubeScope.of(context, ns)?.let { it in loading } == true

    fun clear() = listings.clear()

    companion object {
        val TTL: Duration = Duration.ofMinutes(5)
    }
}

package dev.pipedeck.application.workload

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.util.Disposer
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.kube.KubeCall
import dev.pipedeck.infrastructure.kube.KubeFailure
import dev.pipedeck.infrastructure.kube.KubeFailureKind
import dev.pipedeck.infrastructure.kube.KubeScope
import dev.pipedeck.infrastructure.kube.KubectlCli
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Namespace discovery (HNC) and Deployment-name listings, kept across IDE restarts so the background scan runs only
 * when they are stale ([TREE_TTL], [LISTING_TTL]) or on "Rediscover now". Stores names only: namespaces, Deployment
 * names, times and failure reasons; never object contents (decision 87).
 */
@Service(Service.Level.APP)
@State(name = "PipeDeckKubeDiscovery", storages = [Storage("pipedeck-kube-cache.xml", roamingType = RoamingType.DISABLED)])
class KubeDiscoveryService(private val cs: CoroutineScope) : PersistentStateComponent<KubeDiscoveryService.State>, WorkloadFinder.Cache {
    class State {
        var trees: MutableList<TreeState> = mutableListOf()
        var listings: MutableList<ListingState> = mutableListOf()
    }

    class TreeState {
        var context: String = ""
        var seeds: MutableList<String> = mutableListOf()
        var atMillis: Long = 0
        /** Parent namespace to its children. */
        var parents: MutableMap<String, MutableList<String>> = mutableMapOf()
        var failureKind: String = ""
        var failureMessage: String = ""
    }

    class ListingState {
        var context: String = ""
        var namespace: String = ""
        var atMillis: Long = 0
        var names: MutableList<String> = mutableListOf()
        /** Which [names] are Helm releases; [releasesRead] false for listings stored before decision 92. */
        var releases: MutableList<String> = mutableListOf()
        var releasesRead: Boolean = false
        /** Blank when the listing succeeded. */
        var failureKind: String = ""
        var failureMessage: String = ""
    }

    /** Progress of the running scan; null when none runs. */
    data class Progress(val done: Int, val total: Int)

    private var state = State()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val running = AtomicBoolean(false)
    @Volatile var progress: Progress? = null
        private set

    /** Background reads go through their own runner, one at a time, so they never hold up what the user opened. */
    private val cli = KubectlCli(ProcessCommandRunner(maxConcurrent = 1)) { AppSettings.getInstance().state.kubectlPath }

    /** For verifying automatic links with the same low-priority runner. */
    fun backgroundKubectl(): KubectlCli = cli

    override fun getState(): State = state
    override fun loadState(state: State) { this.state = state }

    fun addListener(parent: Disposable, l: () -> Unit) {
        listeners += l
        Disposer.register(parent) { listeners -= l }
    }

    private fun changed() = listeners.forEach { runCatching { it() } }

    // ---- reads ------------------------------------------------------------------------------------------------

    @Synchronized
    fun discovered(context: String): DiscoveredNamespaces? = state.trees.firstOrNull { it.context == context }?.let { t ->
        DiscoveredNamespaces(
            t.context, t.seeds.toList(), Instant.ofEpochMilli(t.atMillis), t.parents.mapValues { it.value.toList() },
            t.failureKind.takeIf { it.isNotEmpty() }?.let { KubeFailure(kind(it), t.failureMessage) },
        )
    }

    @Synchronized
    override fun get(scope: KubeScope): WorkloadFinder.Listing? =
        state.listings.firstOrNull { it.context == scope.context && it.namespace == scope.namespace }?.let { l ->
            WorkloadFinder.Listing(
                Instant.ofEpochMilli(l.atMillis),
                l.names.toList().takeIf { l.failureKind.isEmpty() },
                l.failureKind.takeIf { it.isNotEmpty() }?.let { KubeFailure(kind(it), l.failureMessage) },
                l.releases.toSet().takeIf { l.releasesRead },
            )
        }

    @Synchronized
    override fun set(scope: KubeScope, listing: WorkloadFinder.Listing) {
        state.listings.removeIf { it.context == scope.context && it.namespace == scope.namespace }
        state.listings += ListingState().apply {
            context = scope.context; namespace = scope.namespace; atMillis = listing.at.toEpochMilli()
            names = listing.names.orEmpty().take(MAX_NAMES).toMutableList()
            releases = listing.releases.orEmpty().filter { it in names }.toMutableList(); releasesRead = listing.releases != null
            failureKind = listing.failure?.kind?.name.orEmpty(); failureMessage = listing.failure?.message.orEmpty()
        }
    }

    @Synchronized
    override fun clear() { state.listings.clear(); state.trees.clear() }

    /** Discovered namespaces for [context] that are not in [configured] (empty without HNC). */
    fun extraNamespaces(context: String, configured: List<String>): List<String> =
        discovered(context)?.namespaces.orEmpty().filter { it !in configured }

    // ---- background scan --------------------------------------------------------------------------------------

    /** True when discovery or any listing for these namespaces is missing or older than its TTL. */
    fun stale(context: String, configured: List<String>, now: Instant = Instant.now()): Boolean {
        val t = discovered(context)
        if (treeStale(t, configured, now)) return true
        return (configured + t!!.namespaces).distinct().any { ns -> listingStale(KubeScope.of(context, ns)?.let { get(it) }, now) }
    }

    @Volatile private var lastAttempt: Pair<String, Instant>? = null

    /** A scan that could not finish (signed out, offline) is not retried on every refresh, only after [RETRY_AFTER]. */
    private fun backingOff(context: String, now: Instant) =
        lastAttempt?.let { (c, at) -> c == context && Duration.between(at, now) < RETRY_AFTER } == true

    /**
     * Rediscovers the namespaces under [configured]'s HNC parents and lists Deployment names in all of them, skipping
     * what is still fresh unless [force]. One scan at a time; listeners hear about progress.
     */
    fun scan(
        context: String, configured: List<String>, force: Boolean = false,
        active: () -> Boolean = { AppSettings.getInstance().state.let { it.kubernetesEnabled && it.kubeContext == context } },
    ) {
        if (context.isBlank() || configured.isEmpty() || !active()) return
        val now = Instant.now()
        if (!force && (backingOff(context, now) || !stale(context, configured, now))) return
        if (!running.compareAndSet(false, true)) return
        lastAttempt = context to now
        cs.launch {
            try {
                val cached = discovered(context)
                val tree = if (cached != null && !force && !treeStale(cached, configured, now)) cached else
                    NamespaceDiscovery.discover(cli, context, configured, now).also { t ->
                        saveTree(t)
                        thisLogger().info("PipeDeck namespace discovery: ${t.namespaces.size} namespaces under ${t.parents.size} parents" +
                            (t.failure?.let { " (${it.kind})" } ?: ""))
                    }
                val todo = (configured + tree.namespaces).distinct().mapNotNull { KubeScope.of(context, it) }.filter { s ->
                    force || listingStale(get(s), Instant.now())
                }
                progress = Progress(0, todo.size)
                changed()
                var finished = tree.failure?.kind !in STOP
                for ((i, s) in todo.withIndex()) {
                    // Kubernetes turned off (or the context changed) mid-scan: stop at once.
                    if (!active()) { finished = false; break }
                    val r = WorkloadVerifier.workloads(cli, s)
                    set(s, when (r) {
                        is KubeCall.Ok -> WorkloadFinder.Listing(Instant.now(), r.value.names, null, r.value.releases.keys)
                        is KubeCall.Failed -> WorkloadFinder.Listing(Instant.now(), null, r.failure)
                    })
                    progress = Progress(i + 1, todo.size)
                    // Sign-in or network problems fail every namespace the same way: stop and retry next time.
                    if (r is KubeCall.Failed && r.failure.kind in STOP) { finished = false; break }
                    if ((i + 1) % 10 == 0) changed()
                }
                // The retry pause is only for scans that could not finish; a new namespace is picked up straight away.
                if (finished) lastAttempt = null
            } finally {
                progress = null
                running.set(false)
                changed()
            }
        }
    }

    val scanning: Boolean get() = running.get()

    @Synchronized
    private fun saveTree(t: DiscoveredNamespaces) {
        state.trees.removeIf { it.context == t.context }
        state.trees += TreeState().apply {
            context = t.context; seeds = t.seeds.toMutableList(); atMillis = t.at.toEpochMilli()
            parents = t.parents.mapValues { it.value.toMutableList() }.toMutableMap()
            failureKind = t.failure?.kind?.name.orEmpty(); failureMessage = t.failure?.message.orEmpty()
        }
    }

    private fun kind(name: String) = runCatching { KubeFailureKind.valueOf(name) }.getOrDefault(KubeFailureKind.UNKNOWN)

    companion object {
        val TREE_TTL: Duration = Duration.ofHours(24)
        val LISTING_TTL: Duration = Duration.ofHours(12)
        /** Failed listings (forbidden, timed out) are retried sooner than successful ones. */
        val FAILED_LISTING_TTL: Duration = Duration.ofHours(1)
        val RETRY_AFTER: Duration = Duration.ofMinutes(15)
        const val MAX_NAMES = 500

        /** A namespace the user added that discovery already covers (e.g. linked from a suggestion) needs no rediscovery. */
        fun treeStale(t: DiscoveredNamespaces?, configured: List<String>, now: Instant): Boolean =
            t == null || Duration.between(t.at, now) > TREE_TTL || configured.any { it !in t.seeds && it !in t.namespaces } ||
                (t.failure != null && Duration.between(t.at, now) > FAILED_LISTING_TTL)

        fun listingStale(l: WorkloadFinder.Listing?, now: Instant): Boolean =
            l == null || (l.failure == null && l.releases == null) || Duration.between(l.at, now) > (if (l.failure != null) FAILED_LISTING_TTL else LISTING_TTL)
        private val STOP = setOf(KubeFailureKind.KUBECTL_MISSING, KubeFailureKind.CONTEXT_MISSING, KubeFailureKind.AUTH, KubeFailureKind.UNREACHABLE)

        fun getInstance(): KubeDiscoveryService = ApplicationManager.getApplication().getService(KubeDiscoveryService::class.java)
    }
}

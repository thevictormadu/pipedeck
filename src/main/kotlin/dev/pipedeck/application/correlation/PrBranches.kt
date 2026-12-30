package dev.pipedeck.application.correlation

import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.domain.model.CiResult
import dev.pipedeck.domain.model.ResourceSnapshot
import dev.pipedeck.domain.model.ResourceVersionInfo
import dev.pipedeck.domain.model.PullRequest
import dev.pipedeck.domain.model.PullRequests
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * The branch a pull-request pipeline instance builds (decision 90). Concourse has no PR concept: teams set one
 * instance per PR with their own variable names, and a PR resource records the head branch in its version metadata
 * (`head_name` in telia-oss/github-pr-resource and compatible types, `source_branch` in GitLab merge-request ones).
 */
object PrBranches {
    private val HEAD_KEYS = listOf("head_name", "head_branch", "head_ref", "source_branch")
    private val TYPE_TOKENS = setOf("pr", "prs", "mr", "pull", "pulls", "pullrequest", "pullrequests", "merge")

    /** Resource types that may describe a pull or merge request, e.g. `pull-request`, `github-pr`, `gitlab-mr`. */
    fun isPrType(type: String): Boolean = type.lowercase().split(Regex("[^a-z0-9]+")).any { it in TYPE_TOKENS }

    fun headBranch(metadata: Map<String, String>): String? =
        HEAD_KEYS.firstNotNullOfOrNull { k -> metadata[k]?.trim()?.takeIf { it.isNotEmpty() } }
}

/**
 * Resolves and caches [PrBranches] per pipeline instance, read-only: `resources` for the instance, then the newest
 * version of each PR-like resource until one names a head branch. At most [CONCURRENCY] instances at a time.
 */
class PrBranchResolver(
    private val scope: CoroutineScope,
    private val resources: suspend (PipelineKey) -> CiResult<List<ResourceSnapshot>>,
    private val versions: suspend (PipelineKey, String) -> CiResult<List<ResourceVersionInfo>>,
    private val onChange: () -> Unit,
    private val clock: () -> Instant = Instant::now,
) {
    /** [activity]: the pipeline's last activity when read; newer activity may mean a new commit (decision 122). */
    private class Entry(val pr: PullRequest?, val at: Instant, val ttl: Duration, val activity: Instant?) {
        val branch: String? get() = pr?.head
    }

    private val cache = ConcurrentHashMap<String, Entry>()
    private val running = ConcurrentHashMap<String, Job>()
    private val gate = Semaphore(CONCURRENCY)

    /** Head branches by [PipelineKey.stableId], for instances where one was found. */
    fun branches(): Map<String, String> = cache.mapNotNull { (k, e) -> e.branch?.let { k to it } }.toMap()

    /** Resolved pull requests by [PipelineKey.stableId]. */
    fun pullRequests(): Map<String, PullRequest> = cache.mapNotNull { (k, e) -> e.pr?.let { k to it } }.toMap()

    /** The pull request of an instance as its PR resource reports it (decision 106), when resolved. */
    fun pullRequest(key: PipelineKey): PullRequest? = cache[key.stableId]?.pr

    /** True while some requested instance is still being resolved for the first time. */
    val resolving: Boolean get() = running.keys.any { !cache.containsKey(it) }

    fun clear() {
        running.values.forEach { it.cancel() }
        running.clear()
        cache.clear()
    }

    /**
     * Starts resolving the [keys] not cached or whose cache expired. A found pull request is also read again once its
     * pipeline has new [activity], so its last commit's author stays current.
     */
    fun request(keys: Collection<PipelineKey>, activity: (PipelineKey) -> Instant? = { null }) {
        val now = clock()
        keys.forEach { key ->
            val id = key.stableId
            val e = cache[id]
            val seen = activity(key)
            if (e != null) {
                val ttl = if (e.pr != null && seen != e.activity) minOf(e.ttl, ACTIVE_TTL) else e.ttl
                if (e.at.plus(ttl).isAfter(now)) return@forEach
            }
            if (running.containsKey(id)) return@forEach
            // Started only once registered: a read that ends at once must not leave itself marked as running.
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val entry = gate.withPermit { resolve(key, seen) }
                    val old = cache.put(id, entry)
                    if (old?.pr != entry.pr || old == null) onChange()
                } finally {
                    running.remove(id)
                }
            }
            running[id] = job
            job.start()
        }
    }

    private suspend fun resolve(key: PipelineKey, activity: Instant?): Entry {
        val list = when (val r = resources(key)) {
            is CiResult.Success -> r.data
            is CiResult.Partial -> r.data
            is CiResult.Failure -> return Entry(cache[key.stableId]?.pr, clock(), FAILED_TTL, activity)
        }
        val candidates = list.filter { PrBranches.isPrType(it.type) }.map { it.name }.sorted()
        val read = coroutineScope { candidates.map { name -> async { versions(key, name) } }.awaitAll() }
        val found = read.mapNotNull { r ->
            (r as? CiResult.Success)?.data?.firstOrNull()?.let { PullRequests.fromVersion(it.version, it.metadata) }
        }.sortedBy { it.head == null }.firstOrNull()
        // A failed read is not "no pull request": keep what was known.
        if (found == null && read.any { it is CiResult.Failure }) return Entry(cache[key.stableId]?.pr, clock(), FAILED_TTL, activity)
        return Entry(found, clock(), if (found != null) FOUND_TTL else NONE_TTL, activity)
    }

    companion object {
        const val CONCURRENCY = 2
        val FOUND_TTL: Duration = Duration.ofHours(6)
        /** How soon a pull request is read again when its pipeline has new activity. */
        val ACTIVE_TTL: Duration = Duration.ofMinutes(2)
        val NONE_TTL: Duration = Duration.ofHours(1)
        val FAILED_TTL: Duration = Duration.ofMinutes(15)
    }
}

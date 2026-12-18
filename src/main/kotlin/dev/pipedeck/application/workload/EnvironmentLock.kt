package dev.pipedeck.application.workload

import dev.pipedeck.domain.model.BuildCommit
import dev.pipedeck.domain.model.BuildSummary
import java.time.Duration
import java.time.Instant

/**
 * A Lease used as a lock on a test environment (decision 102): pipelines create one named after the app and hold it
 * with an identity such as `app-0.325.0-SNAPSHOT-314422fb` while their tests run. Unlike leader election, the holder
 * is not a pod. [holder] is null when the lock is free.
 */
data class EnvLock(
    val name: String,
    val holder: String?,
    val acquired: Instant?,
    val renewed: Instant?,
    val durationSeconds: Int?,
) {
    /** The commit at the end of the holder identity (7 to 40 hex characters), lower case. */
    val commit: String? get() = holder?.let { EnvLocks.commitOf(it) }

    /** Held, but not renewed within its duration: the holder may have stopped without releasing it. */
    fun stale(now: Instant): Boolean = holder != null && renewed != null && durationSeconds != null &&
        renewed.plusSeconds(durationSeconds.toLong()).isBefore(now)

    /** The holder identity without a leading lock name ("leas-ed-orchestrator-0.325.0-…" → "0.325.0-…"). */
    val version: String? get() = holder?.let { h -> h.removePrefix("$name-").takeIf { it.isNotEmpty() } ?: h }
}

object EnvLocks {
    private val COMMIT = Regex("""(?:^|[-_.:+/])([0-9a-fA-F]{7,40})$""")

    fun commitOf(holder: String): String? =
        COMMIT.find(holder)?.groupValues?.get(1)?.takeIf { s -> s.any { it.isDigit() } }?.lowercase()

    /**
     * Leases named after the release or one of its Deployments ([names]) whose holder is not one of [pods] (a pod
     * holder is leader election, shown on the pod instead).
     */
    fun locks(raw: List<RawLease>, names: Set<String>, pods: List<PodInfo>?): List<EnvLock> = raw
        .filter { it.name in names }
        .filter { l -> l.holder == null || pods.orEmpty().none { WorkloadRules.heldBy(l.holder, it.name) } }
        .map { EnvLock(it.name, it.holder, it.acquired, it.renewed, it.durationSeconds) }
        .sortedWith(compareBy({ it.holder == null }, { it.name }))

    /** The holder is the version running here: an image tag of [images] ends the holder identity or carries its commit. */
    fun deployedHere(lock: EnvLock, images: Collection<String>): Boolean {
        val holder = lock.holder ?: return false
        val tags = images.mapNotNull { img -> img.substringAfterLast('/').substringAfter(':', "").substringBefore('@').takeIf { it.length >= 5 } }
        return tags.any { holder.endsWith(it) } || lock.commit?.let { c -> tags.any { it.lowercase().contains(c) } } == true
    }

    /**
     * The build holding the lock among [candidates] (running builds with their commits): one whose commit starts with
     * the holder's. When several builds of that commit run (e.g. build and test jobs of one pull request), the one
     * that has been running longest is the likeliest holder; [preferJobs] (jobs seen holding before) win first.
     */
    fun holder(lock: EnvLock, candidates: List<Pair<BuildSummary, List<BuildCommit>>>, preferJobs: Set<String> = emptySet()): BuildSummary? {
        val c = lock.commit ?: return null
        val matching = candidates.filter { (_, commits) -> commits.any { it.sha.lowercase().startsWith(c) } }.map { it.first }
        return matching.sortedWith(compareBy({ it.key.job.name !in preferJobs }, { it.startedAt ?: Instant.MAX })).firstOrNull()
    }

    /** "PR #671 · stubbed_functional_tests #3": the instance (or pipeline name), job and build number. */
    fun holderLabel(b: BuildSummary): String {
        val p = b.key.job.pipeline
        val where = dev.pipedeck.application.presentation.PipelinePresentation.instanceTags(p.instanceVars).joinToString(" · ") { it.text }.ifEmpty { p.name }
        return "$where · ${b.key.job.name} #${b.key.number}"
    }

    /** The CI-side sentence for a running build (job row tooltip, log header). */
    fun noteText(environment: String, lock: EnvLock, holder: BuildSummary?, holds: Boolean, now: Instant): String {
        val held = (lock.acquired ?: lock.renewed)?.let { " for ${WorkloadRules.age(it, now)}" } ?: ""
        return if (holds) "Holds the $environment environment lock (Lease ${lock.name})$held"
        else "The $environment environment is locked by ${holder?.let { holderLabel(it) } ?: lock.version}$held; this build may be waiting for it"
    }

    /** "held 22m", "renewed 8s ago" style durations. */
    fun age(from: Instant, now: Instant): Duration = Duration.between(from, now).coerceAtLeast(Duration.ZERO)
}

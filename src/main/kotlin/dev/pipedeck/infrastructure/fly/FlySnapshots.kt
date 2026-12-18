package dev.pipedeck.infrastructure.fly

import dev.pipedeck.domain.model.*
import java.time.Instant

/**
 * Builds Fly `-p` / `-j` references from parsed identities, e.g. `checkout-api/phase:"ci",pr:"40"`. Values are
 * JSON-encoded (Fly reads them as YAML), so the string `"40"` is not mistaken for the number 40. The result is passed
 * as one argv element, never through a shell.
 */
object FlyRefs {
    private val PLAIN_KEY = Regex("[A-Za-z0-9_-]+")

    fun pipeline(name: String, vars: Map<String, JsonScalar>): String =
        if (vars.isEmpty()) name
        else name + "/" + vars.toSortedMap().entries.joinToString(",") { (k, v) ->
            (if (PLAIN_KEY.matches(k)) k else JsonScalar.Str(k).json) + ":" + v.json
        }

    fun pipeline(key: PipelineKey) = pipeline(key.name, key.instanceVars)

    fun job(key: JobKey) = pipeline(key.pipeline) + "/" + key.name

    /** Canonical server identity from a target URL: lower-case scheme and host, explicit default port dropped. */
    fun server(url: String): String {
        val u = try { java.net.URI(url.trim()) } catch (_: Exception) { return url.trim().trimEnd('/').lowercase() }
        val scheme = (u.scheme ?: "https").lowercase()
        val port = u.port.takeIf { it != -1 && !(scheme == "https" && it == 443) && !(scheme == "http" && it == 80) }
        return "$scheme://${(u.host ?: "").lowercase()}${port?.let { ":$it" } ?: ""}"
    }
}

/** Turns Fly listings into domain snapshots. Pure: all inputs are passed in, so it is unit-tested directly. */
object FlySnapshots {
    const val PROVIDER = "concourse"

    fun key(server: String, p: FlyPipeline) = PipelineKey(PROVIDER, server, p.team, p.id.toString(), p.name, p.instanceVars)

    fun summary(job: JobKey, b: FlyBuild, now: Instant): BuildSummary {
        val status = StatusNormalizer.build(b.status)
        return BuildSummary(
            BuildKey(job, b.id.toString(), b.number), status, b.start, b.end, now,
            rawStatus = b.status.takeIf { status == BuildStatus.UNKNOWN },
        )
    }

    /**
     * One pipeline. Jobs come from an exact `fly jobs` result when available ([jobs], making the snapshot complete);
     * otherwise only jobs seen in the recent-builds feed are known and the snapshot is marked incomplete, so the
     * summary says what is missing instead of implying success.
     */
    fun pipeline(server: String, p: FlyPipeline, feed: List<FlyBuild>, jobs: List<FlyJob>?, now: Instant): PipelineSnapshot {
        val key = key(server, p)
        val byJob = feed.filter { it.jobName != null }.groupBy { it.jobName!! }
        val configuredGroups = HashMap<String, MutableList<String>>()
        p.groups.forEach { (g, names) -> names.forEach { configuredGroups.getOrPut(it) { mutableListOf() } += g } }

        val names: List<String> = jobs?.map { it.name }
            ?: (p.groups.flatMap { it.second }.filter { it in byJob } + byJob.keys.sorted()).distinct()
        val snapshots = names.map { name ->
            val exact = jobs?.firstOrNull { it.name == name }
            val candidates = (listOfNotNull(exact?.next, exact?.finished) + byJob[name].orEmpty())
                .groupBy { it.id }
                // The same build seen twice: the most advanced copy is the newest. The cached `fly jobs` result can still
                // say pending (or started) after the feed has seen the build start (or finish).
                .map { (_, same) -> same.maxBy(::progress) }
            val jk = JobKey(key, name)
            val latest = candidates.maxByOrNull { it.id }
            val completed = candidates.filter { StatusNormalizer.build(it.status).isCompleted }.maxByOrNull { it.id }
            JobSnapshot(
                jk,
                groups = exact?.groups?.ifEmpty { null } ?: configuredGroups[name].orEmpty(),
                latest = latest?.let { summary(jk, it, now) },
                lastCompleted = completed?.let { summary(jk, it, now) },
                manualTriggerDisabled = exact?.disableManualTrigger == true,
                paused = exact?.paused == true,
                inputs = exact?.inputs.orEmpty(),
            )
        }
        return PipelineSnapshot(key, p.paused, p.archived, snapshots, jobsComplete = jobs != null, observedAt = now)
    }

    private fun progress(b: FlyBuild): Int {
        val s = StatusNormalizer.build(b.status)
        return when {
            s.isCompleted -> 3
            s == BuildStatus.RUNNING -> 2
            b.start != null -> 1
            else -> 0
        }
    }

    fun resource(pipeline: PipelineKey, r: FlyResource) = ResourceSnapshot(
        pipeline, r.name, r.type, r.lastChecked,
        r.build?.let { ResourceSnapshot.CheckBuild(it.id.toString(), StatusNormalizer.build(it.status), it.end) },
        r.pinnedVersion, r.pinComment, r.pinnedInConfig,
    )
}

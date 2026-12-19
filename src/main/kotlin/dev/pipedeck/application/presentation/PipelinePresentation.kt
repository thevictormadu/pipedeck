package dev.pipedeck.application.presentation

import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.BuildSummary
import dev.pipedeck.domain.model.JsonScalar
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.domain.model.PipelineSnapshot
import dev.pipedeck.domain.model.PipelineSummary
import java.time.Instant

enum class RowGrouping(val label: String) { NONE("None"), PIPELINE("Pipeline"), STATUS("Status"), TEAM("Team") }

/** How an instance-variable chip is styled. Meaning is always in the text; the kind only adds a tint. */
enum class TagKind { PHASE, PRODUCTION, ENVIRONMENT, PR, NEUTRAL }

data class InstanceTag(val key: String, val text: String, val kind: TagKind)

/** Display buckets for status grouping, in display order. */
enum class AttentionGroup(val label: String) {
    NEEDS_ATTENTION("Needs attention"), RUNNING("Running"), HEALTHY("Healthy"), OTHER("Other")
}

data class JobState(val name: String, val status: BuildStatus?)

/** [key] identifies the group across refreshes (e.g. for remembering collapsed groups). */
data class RowGroup<T>(val title: String?, val items: List<T>, val key: String? = title)

/** Pure helpers that decide what a pipeline row shows. No Swing here, so they are unit-tested. */
object PipelinePresentation {
    /** One entry per job: the active build's status if running, otherwise the last completed outcome. */
    fun jobStates(p: PipelineSnapshot): List<JobState> = p.jobs.map { j ->
        val active = j.latest?.takeIf { it.status.isActive }
        JobState(j.key.name, active?.status ?: j.lastCompleted?.status)
    }

    /** Longest-running active build (the one most worth watching), or null. */
    fun runningBuild(p: PipelineSnapshot): BuildSummary? =
        p.jobs.mapNotNull { j -> j.latest?.takeIf { it.status.isActive } }
            .minByOrNull { it.startedAt ?: Instant.MAX }

    fun runningCount(p: PipelineSnapshot): Int = p.jobs.count { it.latest?.status?.isActive == true }

    /**
     * The build a row leads with, next to its status badge: the latest failure when the pipeline status is a problem,
     * otherwise null (the running build leads). [earlierFailure] is the failure mentioned after a running build.
     */
    fun leadFailure(s: PipelineSummary, p: PipelineSnapshot): BuildSummary? = if (s.primary.isProblem) latestFailure(p) else null

    fun earlierFailure(s: PipelineSummary, p: PipelineSnapshot): BuildSummary? =
        if (!s.primary.isProblem && s.failureWhileRunning) latestFailure(p) else null

    /** Most recent completed build that failed or errored. */
    fun latestFailure(p: PipelineSnapshot): BuildSummary? =
        p.jobs.mapNotNull { j -> j.lastCompleted?.takeIf { it.status.isProblem } }.maxByOrNull { it.changedAt }

    fun attentionGroup(s: PipelineSummary): AttentionGroup = when {
        s.primary.isProblem || s.failureWhileRunning -> AttentionGroup.NEEDS_ATTENTION
        s.primary.isActive -> AttentionGroup.RUNNING
        s.primary == BuildStatus.SUCCEEDED -> AttentionGroup.HEALTHY
        else -> AttentionGroup.OTHER
    }

    /** Splits an already sorted list into groups, keeping the sort order inside each group. Empty groups are dropped. */
    fun <T> group(items: List<T>, by: RowGrouping, viewOf: (T) -> PipelineView): List<RowGroup<T>> = when (by) {
        RowGrouping.NONE -> listOf(RowGroup(null, items))
        RowGrouping.STATUS -> {
            val buckets = items.groupBy { attentionGroup(viewOf(it).summary) }
            AttentionGroup.values().mapNotNull { g -> buckets[g]?.let { RowGroup(g.label, it) } }
        }
        // Groups follow the sort (by their first instance); instances inside a group keep the Concourse order
        // (ci, et, prod, PRs…) so they do not reshuffle with every build.
        RowGrouping.PIPELINE -> items.groupBy { pipelineGroupKey(viewOf(it)) }
            .map { (k, list) ->
                val ordered = list.sortedWith(compareBy<T> { viewOf(it).snapshot.position }.thenBy { viewOf(it).key.displayName.lowercase() })
                RowGroup(viewOf(list.first()).key.name, ordered, k)
            }
        RowGrouping.TEAM -> items.groupBy { viewOf(it).key.team }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
            .map { (team, list) -> RowGroup(team, list) }
    }

    /** Instances of one pipeline (same name on the same server and team) share a group. */
    fun pipelineGroupKey(v: PipelineView): String = pipelineGroupKey(v.key)

    /** A pipeline across all its instances; favourites and project links are kept at this level. */
    fun pipelineGroupKey(k: dev.pipedeck.domain.model.PipelineKey): String = "${k.provider}|${k.serverIdentity}|${k.team}|${k.name}"

    private val PHASE_KEYS = setOf("phase", "stage")
    private val BRANCH_KEYS = setOf("branch", "git_branch", "branch_name")

    fun isBranchKey(key: String) = key.lowercase() in BRANCH_KEYS

    /**
     * The branch a pipeline builds: a branch instance variable wins, then the head branch of a pull-request instance
     * ([prBranches], decision 90), otherwise the branch the user gave when linking the pipeline. A PR instance whose
     * head branch is not known yet has none, because it does not build the linked branch. Null when unknown, so
     * "My branch" never guesses.
     */
    fun branchOf(v: PipelineView, links: Map<String, String>, prBranches: Map<String, String> = emptyMap()): String? =
        v.key.instanceVars.entries.firstOrNull { isBranchKey(it.key) }?.value?.display
            ?: prBranches[v.key.stableId]
            ?: links[pipelineGroupKey(v)]?.takeIf { it.isNotBlank() && v.key.instanceVars.keys.none(::isPrKey) }
    private val PR_KEYS = setOf("pr", "pr_number", "pull_request", "pullrequest", "pull")
    private val ENV_KEYS = setOf("env", "environment", "target", "tier")
    private val PROD_VALUES = setOf("prod", "production", "prd", "live")

    fun isPrKey(key: String) = key.lowercase() in PR_KEYS

    /**
     * Short chips for well-known instance variables ("CI", "PR #40", "PROD"); anything else stays "key: value".
     * Ordered so the most important chips survive when a narrow row drops tags from the end.
     */
    fun instanceTags(vars: Map<String, JsonScalar>): List<InstanceTag> = vars.toSortedMap().map { (k, v) ->
        val key = k.lowercase()
        val value = v.display
        when {
            key in PHASE_KEYS -> InstanceTag(k, value.uppercase(), TagKind.PHASE)
            key in PR_KEYS -> InstanceTag(k, "PR #" + value.removePrefix("#"), TagKind.PR)
            key in BRANCH_KEYS -> InstanceTag(k, value, TagKind.NEUTRAL)
            key in ENV_KEYS && value.lowercase() in PROD_VALUES -> InstanceTag(k, value.uppercase(), TagKind.PRODUCTION)
            key in ENV_KEYS -> InstanceTag(k, value.uppercase(), TagKind.ENVIRONMENT)
            else -> InstanceTag(k, "$k: $value", TagKind.NEUTRAL)
        }
    }.sortedBy { it.kind.ordinal }

    /** Compact tab title: "checkout-api · CI · PR #40" instead of the raw "[phase:ci, pr:40]" display name. */
    fun tabTitle(key: PipelineKey, maxChars: Int = 32): String {
        val tags = instanceTags(key.instanceVars).map { it.text }
        val full = (listOf(key.name) + tags).joinToString(" · ")
        if (full.length <= maxChars) return full
        val suffix = tags.joinToString(" · ")
        val room = maxChars - suffix.length - 3
        if (tags.isEmpty() || room < 8) return middleEllipsis(full) { it.length <= maxChars }
        return middleEllipsis(key.name) { it.length <= room } + " · " + suffix
    }

    /**
     * Shortens [text] by removing characters from the middle until [fits] accepts it, so both the prefix and the
     * distinguishing suffix of names like "payments-api-staging" stay visible.
     */
    fun middleEllipsis(text: String, fits: (String) -> Boolean): String {
        if (fits(text)) return text
        var lo = 0
        var hi = text.length - 1
        var best = "…"
        while (lo <= hi) {
            val keep = (lo + hi) / 2
            val head = (keep + 1) / 2
            val candidate = text.take(head) + "…" + text.takeLast(keep - head)
            if (fits(candidate)) { best = candidate; lo = keep + 1 } else hi = keep - 1
        }
        return best
    }
}

package dev.pipedeck.application.presentation

import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.BuildSummary
import dev.pipedeck.domain.model.PipelineSnapshot
import dev.pipedeck.domain.model.PipelineSummary
import java.time.Instant

enum class RowGrouping(val label: String) { NONE("None"), STATUS("Status"), TEAM("Team") }

/** Display buckets for status grouping, in display order. */
enum class AttentionGroup(val label: String) {
    NEEDS_ATTENTION("Needs attention"), RUNNING("Running"), HEALTHY("Healthy"), OTHER("Other")
}

data class JobState(val name: String, val status: BuildStatus?)

data class RowGroup<T>(val title: String?, val items: List<T>)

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
        RowGrouping.TEAM -> items.groupBy { viewOf(it).key.team }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
            .map { (team, list) -> RowGroup(team, list) }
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

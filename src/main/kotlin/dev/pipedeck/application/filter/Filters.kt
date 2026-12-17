package dev.pipedeck.application.filter

import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.PipelineSummary
import java.time.Duration
import java.time.Instant

enum class TimeRange(val label: String, val window: Duration?) {
    ANY("Any time", null),
    HOUR("Last hour", Duration.ofHours(1)),
    DAY("Last 24 hours", Duration.ofHours(24)),
    WEEK("Last 7 days", Duration.ofDays(7)),
}

/** What the user has favourited/subscribed to, by pipeline stable id. */
data class Attention(val favourites: Set<String>, val subscribed: Set<String>)

enum class PipelineStatusChoice(val label: String) {
    RUNNING("Running"), SUCCEEDED("Succeeded"), FAILED("Failed"), ERRORED("Errored"),
    ABORTED("Aborted"), UNKNOWN("Unknown"), PAUSED("Paused");

    fun matches(s: PipelineSummary): Boolean = when (this) {
        PAUSED -> s.paused
        RUNNING -> s.primary == BuildStatus.RUNNING || s.primary == BuildStatus.PENDING
        SUCCEEDED -> s.primary == BuildStatus.SUCCEEDED
        FAILED -> s.primary == BuildStatus.FAILED
        ERRORED -> s.primary == BuildStatus.ERRORED
        ABORTED -> s.primary == BuildStatus.ABORTED
        UNKNOWN -> s.primary == BuildStatus.UNKNOWN
    }
}

enum class PipelineSort(val label: String) {
    RECENT("Recently updated"), NAME("Name"), STATUS("Status (problems first)");

    fun comparator(): Comparator<PipelineView> = when (this) {
        RECENT -> compareByDescending<PipelineView, Instant?>(nullsFirst()) { it.summary.lastActivityAt }.thenBy { it.key.displayName.lowercase() }
        NAME -> compareBy { it.key.displayName.lowercase() }
        STATUS -> compareBy<PipelineView> { severity(it.summary.primary) }.thenBy { it.key.displayName.lowercase() }
    }

    private fun severity(s: BuildStatus) = when (s) {
        BuildStatus.FAILED -> 0
        BuildStatus.ERRORED -> 1
        BuildStatus.RUNNING, BuildStatus.PENDING -> 2
        BuildStatus.ABORTED -> 3
        BuildStatus.UNKNOWN -> 4
        BuildStatus.SUCCEEDED -> 5
    }
}

/** Which pipelines are in scope; one choice at a time. */
enum class PipelineScope(val label: String) { ALL("All"), FAVOURITES("Favourites"), SUBSCRIBED("Subscribed"), UNREAD("Unread") }

data class PipelineFilter(
    val search: String = "",
    val statuses: Set<PipelineStatusChoice> = emptySet(),
    val scope: PipelineScope = PipelineScope.ALL,
    val range: TimeRange = TimeRange.ANY,
    val sort: PipelineSort = PipelineSort.RECENT,
) {
    /** True when something narrows the list (sorting does not). */
    val isNarrowing: Boolean get() = copy(sort = PipelineSort.RECENT) != PipelineFilter()

    fun matches(view: PipelineView, attention: Attention, unread: Boolean, now: Instant): Boolean {
        val id = view.key.stableId
        val last = view.summary.lastActivityAt
        return matchesText(search, listOf(view.key.displayName) + view.jobNames) &&
            (statuses.isEmpty() || statuses.any { it.matches(view.summary) }) &&
            when (scope) {
                PipelineScope.ALL -> true
                PipelineScope.FAVOURITES -> id in attention.favourites
                PipelineScope.SUBSCRIBED -> id in attention.subscribed
                PipelineScope.UNREAD -> unread
            } &&
            (range.window == null || (last != null && last.isAfter(now.minus(range.window))))
    }
}

private fun matchesText(query: String, vararg haystack: String) = matchesText(query, haystack.toList())

private fun matchesText(query: String, haystack: List<String>): Boolean {
    val q = query.trim()
    return q.isEmpty() || haystack.any { it.contains(q, ignoreCase = true) }
}

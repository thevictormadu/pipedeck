package dev.pipedeck.application.filter

import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.application.presentation.PipelinePresentation
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.JsonScalar
import dev.pipedeck.domain.model.PipelineSummary
import java.time.Duration
import java.time.Instant

enum class TimeRange(val label: String, val window: Duration?) {
    ANY("Any time", null),
    HOUR("Last hour", Duration.ofHours(1)),
    DAY("Last 24 hours", Duration.ofHours(24)),
    WEEK("Last 7 days", Duration.ofDays(7)),
}

/**
 * Favourite pipelines (by pipeline group key: all instances), subscribed instances (by stable id), and which pipelines
 * they linked to this project:
 * pipeline group key (all instances of a pipeline) to the branch it builds, blank when unknown.
 */
data class Attention(val favourites: Set<String>, val subscribed: Set<String>, val links: Map<String, String> = emptyMap())

enum class PipelineStatusChoice(val label: String) {
    RUNNING("Running"), SUCCEEDED("Succeeded"), FAILED("Failed"), ERRORED("Errored"),
    ABORTED("Aborted"), UNKNOWN("No status / no recent activity"), PAUSED("Paused");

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
enum class PipelineScope(val label: String) { ALL("All"), FAVOURITES("Favourites"), PROJECT("This project"), SUBSCRIBED("Subscribed"), UNREAD("Unread") }

data class PipelineFilter(
    val search: String = "",
    val statuses: Set<PipelineStatusChoice> = emptySet(),
    val scope: PipelineScope = PipelineScope.ALL,
    val range: TimeRange = TimeRange.ANY,
    val sort: PipelineSort = PipelineSort.RECENT,
    /** Instance-variable facets, by variable name. */
    val vars: Map<String, VarChoice> = emptyMap(),
    /** "My branch": only linked pipelines known to build this branch. Only meaningful with [PipelineScope.PROJECT]. */
    val branch: String? = null,
    /** Concourse team, when more than one team is monitored. */
    val team: String? = null,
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
                PipelineScope.FAVOURITES -> PipelinePresentation.pipelineGroupKey(view) in attention.favourites
                PipelineScope.PROJECT -> PipelinePresentation.pipelineGroupKey(view) in attention.links
                PipelineScope.SUBSCRIBED -> id in attention.subscribed
                PipelineScope.UNREAD -> unread
            } &&
            (range.window == null || (last != null && last.isAfter(now.minus(range.window)))) &&
            vars.all { (k, c) -> c.matches(view.key.instanceVars[k]) } &&
            (branch == null || PipelinePresentation.branchOf(view, attention.links) == branch) &&
            (team == null || view.key.team == team)
    }
}

/** One option of an instance-variable facet. */
sealed interface VarChoice {
    fun matches(value: JsonScalar?): Boolean

    data class Is(val value: JsonScalar) : VarChoice {
        override fun matches(value: JsonScalar?) = value == this.value
    }

    data object Present : VarChoice {
        override fun matches(value: JsonScalar?) = value != null
    }

    data object Absent : VarChoice {
        override fun matches(value: JsonScalar?) = value == null
    }
}

data class VarFacet(val key: String, val options: List<VarChoice>) {
    fun label(c: VarChoice): String {
        val pr = PipelinePresentation.isPrKey(key)
        return when (c) {
            is VarChoice.Is -> c.value.display
            VarChoice.Present -> if (pr) "Has PR" else "Has $key"
            VarChoice.Absent -> if (pr) "No PR" else "No $key"
        }
    }
}

/** Filter chips derived from the instance variables actually present, so no team's naming is hardcoded. */
object InstanceFacets {
    /** Values are listed (with type-to-search) up to this many; beyond it only "has / no" is offered. */
    const val MAX_VALUES = 100
    const val MAX_FACETS = 3

    fun compute(views: List<PipelineView>): List<VarFacet> {
        val counts = views.flatMap { it.key.instanceVars.keys }.groupingBy { it }.eachCount()
        return counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .mapNotNull { (key, n) ->
                val values = views.mapNotNull { it.key.instanceVars[key] }.distinct()
                val someMissing = n < views.size
                // A facet that cannot narrow the list is noise.
                if (values.size <= 1 && !someMissing) return@mapNotNull null
                val options = if (values.size > MAX_VALUES || PipelinePresentation.isPrKey(key)) {
                    listOf(VarChoice.Present, VarChoice.Absent)
                } else {
                    values.sortedBy { it.display.lowercase() }.map { VarChoice.Is(it) } + if (someMissing) listOf(VarChoice.Absent) else emptyList()
                }
                VarFacet(key, options)
            }
            .take(MAX_FACETS)
    }
}

private fun matchesText(query: String, vararg haystack: String) = matchesText(query, haystack.toList())

private fun matchesText(query: String, haystack: List<String>): Boolean {
    val q = query.trim()
    return q.isEmpty() || haystack.any { it.contains(q, ignoreCase = true) }
}

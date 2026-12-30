package dev.pipedeck.application.filter

import dev.pipedeck.application.correlation.PrAuthors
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
/** [prBranches]: head branch of pull-request instances by [dev.pipedeck.domain.model.PipelineKey.stableId] (decision 90). */
data class Attention(
    val favourites: Set<String>,
    val subscribed: Set<String>,
    val links: Map<String, String> = emptyMap(),
    val prBranches: Map<String, String> = emptyMap(),
    val prAuthors: PrAuthors = PrAuthors(),
)

/** "Last commit by": me, or one author as the pull request reports them (decision 122). */
sealed interface AuthorChoice {
    data object Me : AuthorChoice
    data class Is(val author: String) : AuthorChoice

    fun matches(stableId: String, authors: PrAuthors): Boolean = when (this) {
        Me -> stableId in authors.mine
        is Is -> authors.byPipeline[stableId].equals(author, ignoreCase = true)
    }

    companion object {
        /** Me first (when known), then everyone else by name. */
        fun options(authors: PrAuthors): List<AuthorChoice> =
            listOfNotNull(Me.takeIf { authors.meLabel != null }) + authors.others.map(::Is)
    }
}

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
    RECENT("Recently updated"), CONCOURSE("Concourse order"), NAME("Name"), STATUS("Status (problems first)");

    /** Ties fall back to the server's order (as on the Concourse dashboard), then the name. */
    fun comparator(): Comparator<PipelineView> {
        val serverOrder = compareBy<PipelineView> { it.snapshot.position }.thenBy { it.key.displayName.lowercase() }
        return when (this) {
            RECENT -> compareByDescending<PipelineView, Instant?>(nullsFirst()) { it.summary.lastActivityAt }.then(serverOrder)
            CONCOURSE -> serverOrder
            NAME -> compareBy<PipelineView> { it.key.name.lowercase() }.then(serverOrder)
            STATUS -> compareBy<PipelineView> { severity(it.summary.primary) }.then(serverOrder)
        }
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
    /** Only pull-request instances whose last commit is by this author. Only meaningful with [PipelineScope.PROJECT]. */
    val author: AuthorChoice? = null,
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
            (branch == null || PipelinePresentation.branchOf(view, attention.links, attention.prBranches) == branch) &&
            (team == null || view.key.team == team) &&
            (author == null || author.matches(id, attention.prAuthors))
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

/**
 * Pipelines list view settings kept across restarts: sort, grouping and filter chips. Search text is never kept.
 * Unknown or stale values read back as defaults; instance-variable choices stay as tokens until their facets load.
 */
object PipelineViewStore {
    data class Saved(val filter: PipelineFilter, val grouping: String?, val varTokens: Map<String, String>, val layout: String? = null)

    fun write(f: PipelineFilter, grouping: String, varTokens: Map<String, String> = emptyMap(), layout: String? = null): Map<String, String> = buildMap {
        put("sort", f.sort.name)
        put("grouping", grouping)
        layout?.let { put("layout", it) }
        put("scope", f.scope.name)
        put("range", f.range.name)
        f.statuses.firstOrNull()?.let { put("status", it.name) }
        f.team?.let { put("team", it) }
        f.branch?.let { put("branch", it) }
        when (val a = f.author) {
            null -> {}
            AuthorChoice.Me -> put("author", "me")
            is AuthorChoice.Is -> put("author", "is:" + a.author)
        }
        (varTokens + f.vars.mapValues { token(it.value) }).forEach { (k, v) -> put("var.$k", v) }
    }

    fun read(m: Map<String, String>): Saved {
        fun <E : Enum<E>> enum(values: Array<E>, key: String, default: E) = values.firstOrNull { it.name == m[key] } ?: default
        val scope = enum(PipelineScope.values(), "scope", PipelineScope.ALL)
        val f = PipelineFilter(
            sort = enum(PipelineSort.values(), "sort", PipelineSort.RECENT),
            scope = scope,
            range = enum(TimeRange.values(), "range", TimeRange.ANY),
            statuses = PipelineStatusChoice.values().filter { it.name == m["status"] }.toSet(),
            team = m["team"]?.ifBlank { null },
            branch = m["branch"]?.ifBlank { null }?.takeIf { scope == PipelineScope.PROJECT },
            author = m["author"]?.takeIf { scope == PipelineScope.PROJECT }?.let { a ->
                if (a == "me") AuthorChoice.Me else a.removePrefix("is:").takeIf { it != a && it.isNotBlank() }?.let(AuthorChoice::Is)
            },
        )
        val vars = m.filterKeys { it.startsWith("var.") && it.length > 4 }.mapKeys { it.key.removePrefix("var.") }
        return Saved(f, m["grouping"], vars, m["layout"])
    }

    fun token(c: VarChoice): String = when (c) {
        VarChoice.Present -> "present"
        VarChoice.Absent -> "absent"
        is VarChoice.Is -> when (val v = c.value) {
            is JsonScalar.Str -> "s:" + v.value
            is JsonScalar.Num -> "n:" + v.text
            is JsonScalar.Bool -> "b:" + v.value
            JsonScalar.Null -> "null"
        }
    }
}

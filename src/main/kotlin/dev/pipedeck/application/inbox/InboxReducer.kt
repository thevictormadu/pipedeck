package dev.pipedeck.application.inbox

import dev.pipedeck.domain.model.*
import java.time.Duration
import java.time.Instant

enum class ActivityKind(val label: String) {
    RUNNING("Running"),
    SUCCEEDED("Succeeded"),
    RECOVERED("Recovered"),
    FAILED("Failed"),
    ERRORED("Errored"),
    ABORTED("Aborted"),
    UNKNOWN("Unknown"),
}

/** One record per build identity, updated over the build's lifecycle. */
data class InboxItem(
    val eventKey: String,
    val build: BuildSummary,
    val pipeline: PipelineKey,
    val kind: ActivityKind,
    val previousStatus: BuildStatus?,
    val changedAt: Instant,
    val changedAtIsObserved: Boolean,
    val unread: Boolean,
    val pipelinePaused: Boolean,
) {
    val status: BuildStatus get() = build.status
    val jobName: String get() = build.key.job.name
}

data class InboxState(
    val items: Map<String, InboxItem> = emptyMap(),
    val initialized: Boolean = false,
) {
    val ordered: List<InboxItem>
        get() = items.values.sortedWith(compareByDescending<InboxItem> { it.changedAt }.thenBy { it.eventKey })
}

data class ObservedBuild(
    val pipeline: PipelineKey,
    val pipelinePaused: Boolean,
    val build: BuildSummary,
    /** Status of the job's previous completed build, used to detect recovery. */
    val previousCompleted: BuildStatus?,
)

data class InboxUpdate(val state: InboxState, val changed: List<InboxItem>)

object InboxReducer {
    const val MAX_ITEMS = 200
    val MAX_AGE: Duration = Duration.ofDays(7)

    fun observe(snapshots: List<PipelineSnapshot>): List<ObservedBuild> =
        snapshots.flatMap { p ->
            p.jobs.mapNotNull { job ->
                val latest = job.latest ?: return@mapNotNull null
                val prev = if (job.lastCompleted?.key == latest.key) null else job.lastCompleted?.status
                ObservedBuild(p.key, p.paused, latest, prev)
            }
        }

    /**
     * The first call forms a baseline: items are recorded as read and never reported as changes. Later calls
     * create unread items only for new build identities or meaningful status transitions; unchanged polls are no-ops.
     */
    fun reduce(state: InboxState, observed: List<ObservedBuild>, now: Instant): InboxUpdate {
        val items = LinkedHashMap(state.items)
        val changed = ArrayList<InboxItem>()
        for (o in observed) {
            val key = o.build.key.stableId
            val existing = items[key]
            val kind = kindOf(o.build.status, o.previousCompleted)
            if (existing == null) {
                val item = InboxItem(
                    key, o.build, o.pipeline, kind, null, o.build.changedAt, o.build.changedAtIsObserved,
                    unread = state.initialized, o.pipelinePaused,
                )
                items[key] = item
                if (state.initialized) changed += item
            } else if (existing.status != o.build.status) {
                val item = existing.copy(
                    build = o.build, kind = kind, previousStatus = existing.status,
                    changedAt = o.build.changedAt, changedAtIsObserved = o.build.changedAtIsObserved,
                    unread = true, pipelinePaused = o.pipelinePaused,
                )
                items[key] = item
                changed += item
            } else if (existing.pipelinePaused != o.pipelinePaused || existing.build != o.build) {
                items[key] = existing.copy(build = o.build, pipelinePaused = o.pipelinePaused)
            }
        }
        return InboxUpdate(InboxState(retain(items, now), initialized = true), changed)
    }

    fun kindOf(status: BuildStatus, previousCompleted: BuildStatus?): ActivityKind = when (status) {
        BuildStatus.PENDING, BuildStatus.RUNNING -> ActivityKind.RUNNING
        BuildStatus.SUCCEEDED -> if (previousCompleted?.isProblem == true) ActivityKind.RECOVERED else ActivityKind.SUCCEEDED
        BuildStatus.FAILED -> ActivityKind.FAILED
        BuildStatus.ERRORED -> ActivityKind.ERRORED
        BuildStatus.ABORTED -> ActivityKind.ABORTED
        BuildStatus.UNKNOWN -> ActivityKind.UNKNOWN
    }

    fun markRead(state: InboxState, keys: Collection<String>, read: Boolean): InboxState {
        val set = keys.toSet()
        return state.copy(items = state.items.mapValues { (k, v) -> if (k in set && v.unread == read) v.copy(unread = !read) else v })
    }

    /** Drops items whose pipeline is no longer in scope, e.g. a target was removed. */
    fun retainScope(state: InboxState, inScope: (PipelineKey) -> Boolean): InboxState =
        state.copy(items = state.items.filterValues { inScope(it.pipeline) })

    private fun retain(items: Map<String, InboxItem>, now: Instant): Map<String, InboxItem> {
        val cutoff = now.minus(MAX_AGE)
        return items.values.filter { it.changedAt.isAfter(cutoff) || it.unread }
            .sortedWith(compareByDescending<InboxItem> { it.changedAt }.thenBy { it.eventKey })
            .take(MAX_ITEMS)
            .associateByTo(LinkedHashMap()) { it.eventKey }
    }
}

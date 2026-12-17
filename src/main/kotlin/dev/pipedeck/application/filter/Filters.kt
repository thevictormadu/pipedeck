package dev.pipedeck.application.filter

import dev.pipedeck.application.inbox.InboxItem
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.PipelineKey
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

data class InboxFilter(
    val search: String = "",
    val statuses: Set<BuildStatus> = emptySet(),
    val favouritesOnly: Boolean = false,
    val subscribedOnly: Boolean = false,
    val unreadOnly: Boolean = false,
    val range: TimeRange = TimeRange.ANY,
) {
    val isActive: Boolean get() = this != InboxFilter()

    fun matches(item: InboxItem, attention: Attention, now: Instant): Boolean {
        val id = item.pipeline.stableId
        return matchesText(search, item.pipeline.displayName, item.jobName) &&
            (statuses.isEmpty() || item.status in statuses) &&
            (!favouritesOnly || id in attention.favourites) &&
            (!subscribedOnly || id in attention.subscribed) &&
            (!unreadOnly || item.unread) &&
            (range.window == null || !item.changedAt.isBefore(now.minus(range.window)))
    }

    fun apply(items: List<InboxItem>, attention: Attention, now: Instant) = items.filter { matches(it, attention, now) }
}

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

data class PipelineFilter(
    val search: String = "",
    val statuses: Set<PipelineStatusChoice> = emptySet(),
    val favouritesOnly: Boolean = false,
    val subscribedOnly: Boolean = false,
) {
    val isActive: Boolean get() = this != PipelineFilter()

    fun matches(key: PipelineKey, jobNames: List<String>, summary: PipelineSummary, attention: Attention): Boolean {
        val id = key.stableId
        return matchesText(search, listOf(key.displayName) + jobNames) &&
            (statuses.isEmpty() || statuses.any { it.matches(summary) }) &&
            (!favouritesOnly || id in attention.favourites) &&
            (!subscribedOnly || id in attention.subscribed)
    }
}

private fun matchesText(query: String, vararg haystack: String) = matchesText(query, haystack.toList())

private fun matchesText(query: String, haystack: List<String>): Boolean {
    val q = query.trim()
    return q.isEmpty() || haystack.any { it.contains(q, ignoreCase = true) }
}

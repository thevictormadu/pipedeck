package dev.pipedeck.domain.model

import java.time.Duration
import java.time.Instant

data class BuildSummary(
    val key: BuildKey,
    val status: BuildStatus,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    val observedAt: Instant,
    val revision: String? = null,
    /** Raw provider status, kept for local diagnostics only when it could not be normalised. */
    val rawStatus: String? = null,
) {
    /** Never negative; null when timestamps are unavailable. */
    fun duration(now: Instant): Duration? {
        val start = startedAt ?: return null
        val end = finishedAt ?: if (status.isActive) now else return null
        return if (end.isBefore(start)) Duration.ZERO else Duration.between(start, end)
    }

    /** Best known time of the last change and whether it is a real server timestamp. */
    val changedAt: Instant get() = finishedAt ?: startedAt ?: observedAt
    val changedAtIsObserved: Boolean get() = finishedAt == null && startedAt == null
}

data class StepSnapshot(
    val id: String,
    val displayName: String,
    val type: String,
    val status: StepStatus,
    val children: List<StepSnapshot> = emptyList(),
    val startedAt: Instant? = null,
    val finishedAt: Instant? = null,
    val attempt: Int? = null,
) {
    fun firstFailed(): StepSnapshot? {
        children.firstNotNullOfOrNull { it.firstFailed() }?.let { return it }
        return if (status.isProblem) this else null
    }

    fun duration(now: Instant): Duration? {
        val start = startedAt ?: return null
        val end = finishedAt ?: if (status == StepStatus.RUNNING) now else return null
        return if (end.isBefore(start)) Duration.ZERO else Duration.between(start, end)
    }
}

data class JobSnapshot(
    val key: JobKey,
    val groups: List<String> = emptyList(),
    /** Most recent build of any status (possibly active). */
    val latest: BuildSummary?,
    /** Most recent completed build; equals [latest] when that has completed. */
    val lastCompleted: BuildSummary?,
    /** The job sets `disable_manual_trigger`: the server refuses manual builds. */
    val manualTriggerDisabled: Boolean = false,
)

data class PipelineSnapshot(
    val key: PipelineKey,
    val paused: Boolean,
    val archived: Boolean,
    val jobs: List<JobSnapshot>,
    /** False when job/build metadata could not be fetched for every job. */
    val jobsComplete: Boolean,
    val observedAt: Instant,
)

/** Derived, UI-oriented aggregate. Kept separate from raw server status. */
data class PipelineSummary(
    val primary: BuildStatus,
    val paused: Boolean,
    val archived: Boolean,
    val activeBuilds: Int,
    /** A failure exists on a job that is currently running again, or alongside a running job. */
    val failureWhileRunning: Boolean,
    val lastActivityAt: Instant?,
    val partial: Boolean,
    val reason: String?,
    val observedAt: Instant,
) {
    companion object {
        /**
         * Precedence (explicit UX rule): any active build -> RUNNING; otherwise the worst completed outcome
         * (failed > errored > aborted); SUCCEEDED only when every job has an inspected, succeeded outcome and the
         * snapshot is complete; otherwise UNKNOWN with a reason. Paused is an independent flag.
         */
        fun of(p: PipelineSnapshot): PipelineSummary {
            val active = p.jobs.count { it.latest?.status?.isActive == true }
            val outcomes = p.jobs.map { it.lastCompleted?.status }
            val problem = outcomes.any { it?.isProblem == true }
            val last = p.jobs.mapNotNull { it.latest?.changedAt }.maxOrNull()
            val missing = p.jobs.count { it.lastCompleted == null && it.latest?.status?.isActive != true }
            val partial = !p.jobsComplete || missing > 0
            val primary: BuildStatus
            var reason: String? = null
            when {
                active > 0 -> primary = BuildStatus.RUNNING
                outcomes.any { it == BuildStatus.FAILED } -> primary = BuildStatus.FAILED
                outcomes.any { it == BuildStatus.ERRORED } -> primary = BuildStatus.ERRORED
                outcomes.any { it == BuildStatus.ABORTED } -> primary = BuildStatus.ABORTED
                p.jobs.isEmpty() -> {
                    // An incomplete snapshot with no jobs means no builds were seen in the recent window.
                    primary = BuildStatus.UNKNOWN; reason = if (p.jobsComplete) "No jobs observed" else "No recent activity"
                }
                partial -> {
                    primary = BuildStatus.UNKNOWN
                    reason = if (!p.jobsComplete) "Job metadata incomplete" else "$missing job(s) have no builds yet"
                }
                outcomes.all { it == BuildStatus.SUCCEEDED } -> primary = BuildStatus.SUCCEEDED
                else -> {
                    primary = BuildStatus.UNKNOWN; reason = "Unrecognised build status"
                }
            }
            return PipelineSummary(primary, p.paused, p.archived, active, active > 0 && problem, last, partial, reason, p.observedAt)
        }
    }
}

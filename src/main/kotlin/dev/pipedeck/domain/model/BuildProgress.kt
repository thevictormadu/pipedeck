package dev.pipedeck.domain.model

/**
 * One rule for "which copy of a build is current" (decision 98). Fly reports the same build through several sources
 * that refresh at different times (the cached job list, the team builds feed, a job's history, the log stream). A build
 * only moves forward (pending → started → running → finished), so the most advanced copy is the newest.
 */
object BuildProgress {
    fun rank(b: BuildSummary): Int = when {
        b.status.isCompleted -> 3
        b.status == BuildStatus.RUNNING -> 2
        b.startedAt != null -> 1
        else -> 0
    }

    /** The newer of two summaries: for the same build the more advanced copy (later observation on a tie), else the higher build id. */
    fun newer(a: BuildSummary?, b: BuildSummary?): BuildSummary? {
        if (a == null || b == null) return a ?: b
        if (a.key.id == b.key.id) {
            val ra = rank(a); val rb = rank(b)
            return when {
                ra != rb -> if (ra > rb) a else b
                else -> if (b.observedAt.isAfter(a.observedAt)) b else a
            }
        }
        return if (id(b) > id(a)) b else a
    }

    /** [job] with its latest and last completed builds updated from a fresher [history] of the same job. */
    fun reconcile(job: JobSnapshot, history: List<BuildSummary>): JobSnapshot {
        if (history.isEmpty()) return job
        val mine = history.filter { it.key.job == job.key }
        if (mine.isEmpty()) return job
        val byId = mine.associateBy { it.key.id }
        fun same(b: BuildSummary?) = b?.let { newer(it, byId[it.key.id]) }
        val latest = mine.fold(same(job.latest)) { acc, b -> if (acc == null || id(b) > id(acc)) b else acc }
        val lastCompleted = (mine.filter { it.status.isCompleted } + listOfNotNull(same(job.lastCompleted), latest?.takeIf { it.status.isCompleted }))
            .maxByOrNull(::id)
        return if (latest == job.latest && lastCompleted == job.lastCompleted) job else job.copy(latest = latest, lastCompleted = lastCompleted)
    }

    /** A live log is streaming, so a build still reported as pending has in fact started. */
    fun streaming(b: BuildSummary): BuildSummary = if (b.status == BuildStatus.PENDING) b.copy(status = BuildStatus.RUNNING) else b

    private fun id(b: BuildSummary) = b.key.id.toLongOrNull() ?: Long.MIN_VALUE
}

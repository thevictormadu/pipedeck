package dev.pipedeck

import dev.pipedeck.domain.model.*
import java.time.Instant

object TestData {
    val T0: Instant = Instant.parse("2026-01-01T12:00:00Z")

    fun pipeline(name: String = "alpha", id: String? = null, vars: Map<String, JsonScalar> = emptyMap(), server: String = "srv-1") =
        PipelineKey("demo", server, "team-a", id, name, vars)

    fun build(job: JobKey, n: Int, status: BuildStatus, at: Instant = T0) =
        BuildSummary(BuildKey(job, "id-$n", n.toString()), status, at.minusSeconds(60), if (status.isCompleted) at else null, at)

    fun job(p: PipelineKey, name: String, vararg builds: Pair<Int, BuildStatus>): JobSnapshot {
        val k = JobKey(p, name)
        val list = builds.map { build(k, it.first, it.second) }
        return JobSnapshot(k, emptyList(), list.firstOrNull(), list.firstOrNull { it.status.isCompleted })
    }

    fun snapshot(p: PipelineKey, vararg jobs: JobSnapshot, paused: Boolean = false, complete: Boolean = true) =
        PipelineSnapshot(p, paused, false, jobs.toList(), complete, T0)
}

package dev.pipedeck.domain.model

/**
 * Explains why a job is not progressing (decision 84): paused pipeline or job, failing or missing input checks,
 * pinned inputs, or Concourse still scheduling a pending build. Pure, so every rule is unit-tested.
 * Only facts PipeDeck can see are stated; anything else is worded as a possibility.
 */
object StuckExplainer {
    enum class Level { BLOCKING, WARNING, INFO }

    enum class Kind { PIPELINE_PAUSED, JOB_PAUSED, CHECK_FAILED, NEVER_CHECKED, PINNED, PENDING }

    data class Finding(val level: Level, val text: String, val resource: String? = null, val kind: Kind? = null)

    /** [resources] is null while they have not been loaded; input findings are then omitted. */
    fun explain(pipelinePaused: Boolean, job: JobSnapshot, resources: List<ResourceSnapshot>?): List<Finding> {
        val pending = job.latest?.status == BuildStatus.PENDING
        val out = ArrayList<Finding>()
        if (pipelinePaused) out += Finding(Level.BLOCKING, "The pipeline is paused: no new builds start until it is unpaused.", kind = Kind.PIPELINE_PAUSED)
        if (job.paused) out += Finding(Level.BLOCKING, "This job is paused: new builds wait until it is unpaused.", kind = Kind.JOB_PAUSED)
        val byName = resources?.associateBy { it.name }
        for (input in job.inputs.distinctBy { it.resource }) {
            val r = byName?.get(input.resource) ?: continue
            val check = r.check
            when {
                check != null && check.status.isProblem -> out += Finding(
                    if (pending) Level.BLOCKING else Level.WARNING,
                    "The last check of ${r.name} ${check.status.label.lowercase()}: new versions are not being detected.",
                    r.name, Kind.CHECK_FAILED,
                )
                check == null && r.lastChecked == null && r.pinnedVersion == null ->
                    out += Finding(Level.WARNING, "${r.name} has not been checked yet, so the job has no version of it.", r.name, Kind.NEVER_CHECKED)
            }
            r.pinnedVersion?.let { v ->
                out += Finding(Level.INFO, "${r.name} is pinned to ${versionText(v)}: only that version is used.", r.name, Kind.PINNED)
            }
        }
        if (pending && out.none { it.level == Level.BLOCKING }) out += Finding(
            Level.INFO,
            "Pending: Concourse may be waiting for input versions that passed the upstream jobs, for a free worker, or for a serial slot.", kind = Kind.PENDING,
        )
        return out
    }

    private fun versionText(v: Map<String, String>): String =
        v["ref"]?.take(10) ?: v.entries.joinToString(", ") { "${it.key}: ${it.value}" }
}

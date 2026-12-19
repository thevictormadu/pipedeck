package dev.pipedeck.domain.model

/**
 * Stages from the jobs' `passed` constraints. A job's depth is 0 without upstream jobs, else one more than its deepest
 * upstream job, so jobs at the same depth never depend on each other and can run in parallel (serial groups and
 * max-in-flight live only in the pipeline config, which PipeDeck does not read). Without any `passed` links the
 * pipeline has no known stages and [order] keeps the given order.
 */
class JobStages(jobs: List<JobSnapshot>) {
    private val upstream: Map<String, List<String>> = jobs.associate { j ->
        j.key.name to j.inputs.flatMap { it.passed }.distinct()
    }
    private val names = upstream.keys
    val known: Boolean = upstream.values.any { ups -> ups.any { it in names } }
    private val depth = HashMap<String, Int>()

    fun depth(job: String): Int = depthOf(job, HashSet())

    private fun depthOf(job: String, visiting: MutableSet<String>): Int {
        depth[job]?.let { return it }
        if (!visiting.add(job)) return 0 // a cycle cannot happen in Concourse, but never loop
        val d = upstream[job].orEmpty().filter { it in names }.maxOfOrNull { depthOf(it, visiting) + 1 } ?: 0
        visiting.remove(job)
        depth[job] = d
        return d
    }

    /** Upstream jobs of [job] that exist in this pipeline. */
    fun after(job: String): List<String> = upstream[job].orEmpty().filter { it in names }

    /** Stable sort by stage; unchanged when stages are unknown. */
    fun <T> order(items: List<T>, name: (T) -> String): List<T> =
        if (!known) items else items.withIndex().sortedWith(compareBy({ depth(name(it.value)) }, { it.index })).map { it.value }

    /**
     * Position of each item in a run of consecutive same-stage items of an [order]ed list: null when alone (or stages
     * unknown), else FIRST/MIDDLE/LAST.
     */
    fun <T> marks(ordered: List<T>, name: (T) -> String): List<Mark?> {
        if (!known) return ordered.map { null }
        val d = ordered.map { depth(name(it)) }
        return d.indices.map { i ->
            val prev = i > 0 && d[i - 1] == d[i]
            val next = i < d.lastIndex && d[i + 1] == d[i]
            when {
                prev && next -> Mark.MIDDLE
                next -> Mark.FIRST
                prev -> Mark.LAST
                else -> null
            }
        }
    }

    enum class Mark { FIRST, MIDDLE, LAST }
}

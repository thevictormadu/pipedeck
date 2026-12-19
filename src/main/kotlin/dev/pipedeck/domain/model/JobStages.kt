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

    /** Job names by stage (the Concourse graph's columns), each in pipeline order; one column when stages are unknown. */
    fun columns(): List<List<String>> =
        names.groupBy { depth(it) }.toSortedMap().values.toList()

    /** Upstream jobs of [job] that exist in this pipeline. */
    fun after(job: String): List<String> = upstream[job].orEmpty().filter { it in names }

    /** Stable sort by stage; unchanged when stages are unknown. */
    fun <T> order(items: List<T>, name: (T) -> String): List<T> =
        if (!known) items else items.withIndex().sortedWith(compareBy({ depth(name(it.value)) }, { it.index })).map { it.value }

    /** Jobs in this pipeline that take [job]'s versions through `passed`. */
    fun hasDownstream(job: String): Boolean = upstream.values.any { job in it }

    /**
     * Blocks of an [order]ed list: consecutive same-stage jobs share a block (they run in parallel) when they follow
     * other jobs or feed later ones; unrelated jobs stay separate. [Cell.linkAbove] marks a block's first job when the
     * block takes versions from the block right above it.
     */
    fun <T> cells(ordered: List<T>, name: (T) -> String): List<Cell> {
        val n = ordered.map(name)
        if (!known) return n.map { Cell(Pos.SINGLE, false, emptyList()) }
        val d = n.map { depth(it) }
        fun joins(i: Int) = i > 0 && d[i] == d[i - 1] &&
            (d[i] > 0 || (hasDownstream(n[i]) && hasDownstream(n[i - 1])))
        val blockOf = IntArray(n.size)
        for (i in n.indices) blockOf[i] = if (joins(i)) blockOf[i - 1] else i
        return n.indices.map { i ->
            val members = n.indices.filter { blockOf[it] == blockOf[i] }
            val pos = when {
                members.size == 1 -> Pos.SINGLE
                i == members.first() -> Pos.FIRST
                i == members.last() -> Pos.LAST
                else -> Pos.MIDDLE
            }
            val prevBlock = if (blockOf[i] > 0) n.indices.filter { blockOf[it] == blockOf[blockOf[i] - 1] }.map { n[it] }.toSet() else emptySet()
            val link = i == members.first() && members.any { m -> after(n[m]).any { it in prevBlock } }
            Cell(pos, link, members.filter { it != i }.map { n[it] })
        }
    }

    /** A job's place in its block, whether a connector joins the block to the one above, and its parallel jobs. */
    data class Cell(val pos: Pos, val linkAbove: Boolean, val parallel: List<String>)

    enum class Pos { SINGLE, FIRST, MIDDLE, LAST }
}

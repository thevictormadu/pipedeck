package dev.pipedeck.ui.details

import dev.pipedeck.application.workload.PodInfo
import dev.pipedeck.application.workload.ReleaseSnapshot
import dev.pipedeck.application.workload.WorkloadBinding
import dev.pipedeck.application.workload.WorkloadHealth
import dev.pipedeck.application.workload.WorkloadSnapshot

/**
 * What the RUNTIME columns show (decision 95), built from snapshots only: column 1 lists the links, column 2 the
 * members of the selected link, column 3 the selected member. A Deployment link is a release of one: its only member
 * is itself.
 */
internal object RuntimeNav {
    sealed interface Member { val id: String }

    /** A Deployment: a Deployment link itself, or one Deployment of a release ([stub]: scaled to 0). */
    data class Deployment(val binding: WorkloadBinding, val snapshot: WorkloadSnapshot?, val stub: Boolean = false) : Member {
        override val id get() = binding.id
    }

    /** The folded group of Deployments scaled to 0; selecting it toggles the group. */
    data class Stubs(val linkId: String, val count: Int, val expanded: Boolean) : Member {
        override val id get() = "$linkId#stubs"
    }

    /** The release's Helm test pods (existing ones, newest first) and how many earlier ones Helm deleted. */
    data class Tests(val linkId: String, val pods: List<PodInfo>, val gone: Int) : Member {
        override val id get() = "$linkId#tests"
        val failed get() = pods.count { it.phase == "Failed" }
        val running get() = pods.count { it.phase == "Running" || it.phase == "Pending" }
    }

    fun members(link: WorkloadBinding, release: ReleaseSnapshot?, deployment: WorkloadSnapshot?, stubsExpanded: Boolean): List<Member> {
        if (!link.isRelease) return listOf(Deployment(link, deployment))
        val r = release ?: return emptyList()
        val out = mutableListOf<Member>()
        r.active.forEach { out += Deployment(it.binding, it) }
        if (r.scaledDown.isNotEmpty()) {
            out += Stubs(link.id, r.scaledDown.size, stubsExpanded)
            if (stubsExpanded) r.scaledDown.forEach { out += Deployment(it.binding, it, stub = true) }
        }
        val tests = r.tests.orEmpty()
        if (tests.isNotEmpty() || r.goneTests.isNotEmpty()) out += Tests(link.id, tests, r.goneTests.size)
        return out
    }

    /** The member to keep selected: [wanted] if still there, else the only member of a Deployment link, else none. */
    fun pick(link: WorkloadBinding, members: List<Member>, wanted: String?): Member? =
        members.firstOrNull { it.id == wanted && it !is Stubs } ?: members.singleOrNull()?.takeIf { !link.isRelease }

    /** The link to keep selected: [wanted] if still linked, else the first (problems are listed first). */
    fun pickLink(links: List<WorkloadBinding>, wanted: String?): WorkloadBinding? =
        links.firstOrNull { it.id == wanted } ?: links.firstOrNull()

    /**
     * Positions of [count] columns (3, or 2 for a Deployment link, which has no members column) that fit [width] and
     * which ones to show for the deepest opened position [depth]: always ending at the deepest one, so narrow panes
     * drill down one column at a time.
     */
    fun visible(width: Int, depth: Int, wide: Int, medium: Int, count: Int = 3): IntRange {
        val last = count - 1
        val n = minOf(count, when { width >= wide -> 3; width >= medium -> 2; else -> 1 })
        val end = maxOf(depth.coerceIn(0, last), n - 1).coerceAtMost(last)
        return (end - n + 1).coerceAtLeast(0)..end
    }

    fun healthRank(h: WorkloadHealth?) = when (h) {
        WorkloadHealth.DEGRADED -> 0
        WorkloadHealth.PROGRESSING -> 1
        WorkloadHealth.UNKNOWN, null -> 2
        WorkloadHealth.READY -> 3
        WorkloadHealth.SCALED_DOWN -> 4
    }
}

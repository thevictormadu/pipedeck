package dev.pipedeck.application.correlation

import dev.pipedeck.domain.model.PullRequest

/**
 * The IDE user as commit authors may name them (decision 122): the Concourse user name and the Git `user.email` of the
 * project's roots. GitHub's private addresses (`123+login@users.noreply.github.com`) also give the login.
 */
class Me private constructor(private val ids: Set<String>, private val name: String?) {
    val known: Boolean get() = ids.isNotEmpty()

    fun isAuthorOf(pr: PullRequest): Boolean =
        listOfNotNull(pr.author, pr.authorEmail).any { it.trim().lowercase() in ids }

    /** "Me (login)": the login on my own pull requests, else the Concourse user name. */
    fun label(mine: Collection<PullRequest>): String =
        (mine.firstNotNullOfOrNull { it.author } ?: name)?.let { "Me ($it)" } ?: "Me"

    companion object {
        private val NOREPLY = Regex("""^(?:\d+\+)?([^@+]+)@users\.noreply\..+$""")

        fun of(userName: String?, emails: Collection<String>): Me {
            val name = userName?.trim()?.takeIf { it.isNotEmpty() }
            val all = (listOfNotNull(name) + emails).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            return Me((all + all.mapNotNull { NOREPLY.find(it)?.groupValues?.get(1) }).toSet(), name)
        }
    }
}

/** Who made the last commit of each known pull-request instance, by [dev.pipedeck.domain.model.PipelineKey.stableId]. */
data class PrAuthors(val byPipeline: Map<String, String> = emptyMap(), val mine: Set<String> = emptySet(), val meLabel: String? = null) {
    /** Everyone but me, once each (logins ignore case), sorted. */
    val others: List<String> get() = byPipeline.filterKeys { it !in mine }.values.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

    companion object {
        fun of(prs: Map<String, PullRequest>, me: Me): PrAuthors {
            val mine = prs.filterValues(me::isAuthorOf)
            return PrAuthors(
                prs.mapNotNull { (id, pr) -> pr.lastCommitBy?.let { id to it } }.toMap(), mine.keys,
                if (me.known) me.label(mine.values) else null,
            )
        }
    }
}

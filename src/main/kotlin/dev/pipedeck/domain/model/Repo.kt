package dev.pipedeck.domain.model

/**
 * Credential-free repository identity: lower-case host and path without scheme, user, port or `.git`, so SSH and
 * HTTPS remotes of the same repository compare equal. Forks and mirrors are different identities.
 */
data class RepoId(val host: String, val path: String) {
    val display: String get() = "$host/$path"
    override fun toString() = display
}

object RepoUrls {
    private val SCHEME = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*)://([^/?#]*)([^?#]*)""")
    private val SCP = Regex("""^(?:[^@/\s]+@)?([^:/\s]+):(?!//)([^?#\s]+)$""")

    /** Null for local paths, `file://` URLs and anything unparsable; never returns user names or tokens. */
    fun normalize(raw: String): RepoId? {
        val url = raw.trim()
        if (url.isEmpty()) return null
        val (host, path) = SCHEME.find(url)?.let { m ->
            if (m.groupValues[1].lowercase() == "file") return null
            hostOf(m.groupValues[2]) to m.groupValues[3]
        } ?: SCP.find(url)?.let { m ->
            // "C:\repo" or "C:/repo" is a Windows path, not scp-like "host:path".
            if (m.groupValues[1].length == 1) return null
            hostOf(m.groupValues[1]) to m.groupValues[2]
        } ?: return null
        val cleanPath = path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            .joinToString("/").removeSuffix("/").removeSuffix(".git").lowercase()
        if (host.isEmpty() || cleanPath.isEmpty()) return null
        return RepoId(host, cleanPath)
    }

    private val COMMIT_SUFFIX = Regex("""/(?:-/)?commits?/[0-9a-fA-F]{7,40}/?$""")

    /** Repository of a web commit link such as `https://host/org/repo/commit/SHA` (GitHub, GitLab `/-/commit/`, Bitbucket `/commits/`). */
    fun fromCommitUrl(raw: String): RepoId? {
        val m = COMMIT_SUFFIX.find(raw.trim().substringBefore('?').substringBefore('#')) ?: return null
        return normalize(raw.trim().substring(0, m.range.first))
    }

    private fun hostOf(authority: String): String =
        authority.substringAfterLast('@').substringBefore(':').lowercase().removePrefix("www.")
}

data class RepoRemote(val name: String, val id: RepoId?)

/** Whether HEAD is on the upstream branch as last fetched or pushed. Says nothing about commits made since. */
enum class PushState(val label: String) {
    PUSHED("Pushed"),
    DIFFERS("Not the same as upstream (as last fetched)"),
    NO_UPSTREAM("No upstream branch"),
    DETACHED("Detached HEAD"),
    UNKNOWN("Unknown"),
}

/**
 * One Git root of the project. [head] and [upstreamHead] are full revisions. [upstream] is e.g. `origin/main`;
 * [upstreamRepo] is the repository that branch lives in (a fork's `origin` or an `upstream` remote).
 */
data class RepoState(
    val rootPath: String,
    val rootName: String,
    val branch: String?,
    val head: String?,
    val upstream: String? = null,
    val upstreamHead: String? = null,
    val upstreamRepo: RepoId? = null,
    val remotes: List<RepoRemote> = emptyList(),
) {
    val pushState: PushState get() = when {
        head == null -> PushState.UNKNOWN
        branch == null -> PushState.DETACHED
        upstream == null -> PushState.NO_UPSTREAM
        upstreamHead == null -> PushState.UNKNOWN
        upstreamHead == head -> PushState.PUSHED
        else -> PushState.DIFFERS
    }

    /** The commit known to exist on the remote: HEAD only when it equals the upstream branch. */
    val pushedHead: String? get() = head.takeIf { pushState == PushState.PUSHED }

    val repoIds: Set<RepoId> get() = remotes.mapNotNull { it.id }.toSet()
}

sealed interface RepoChange {
    val rootPath: String
    data class Added(override val rootPath: String) : RepoChange
    data class Removed(override val rootPath: String) : RepoChange
    data class BranchSwitched(override val rootPath: String, val from: String?, val to: String?) : RepoChange
    data class HeadMoved(override val rootPath: String, val from: String?, val to: String?) : RepoChange
    /**
     * The upstream branch moved to a HEAD that was already local: a push. A pull/fetch that moves HEAD to the
     * upstream is not reported, so a commit someone else pushed is never mistaken for the user's push.
     */
    data class Pushed(override val rootPath: String, val revision: String, val upstream: String) : RepoChange
}

object RepoChanges {
    fun diff(before: List<RepoState>, after: List<RepoState>): List<RepoChange> {
        val old = before.associateBy { it.rootPath }
        val new = after.associateBy { it.rootPath }
        val out = mutableListOf<RepoChange>()
        for (path in (old.keys + new.keys).sorted()) {
            val a = old[path]; val b = new[path]
            when {
                a == null -> out += RepoChange.Added(path)
                b == null -> out += RepoChange.Removed(path)
                else -> {
                    if (a.branch != b.branch) out += RepoChange.BranchSwitched(path, a.branch, b.branch)
                    if (a.head != b.head) out += RepoChange.HeadMoved(path, a.head, b.head)
                    val pushed = b.pushedHead
                    if (pushed != null && pushed != a.pushedHead && a.head == b.head && a.upstreamHead != b.upstreamHead) {
                        out += RepoChange.Pushed(path, pushed, b.upstream!!)
                    }
                }
            }
        }
        return out
    }
}

/** A Git resource of a pipeline; [repo] and [branch] come from its newest version's metadata when Concourse reports them. */
data class GitResource(val name: String, val repo: RepoId?, val branch: String?)

/** A version Concourse has detected for a Git resource (newest first). [revision] is the full commit SHA. */
data class ResourceVersion(val revision: String, val branch: String?, val authorDate: java.time.Instant?, val repo: RepoId?)

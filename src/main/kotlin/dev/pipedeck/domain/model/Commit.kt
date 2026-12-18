package dev.pipedeck.domain.model

import java.time.Instant

/** One input of a finished or running build as Concourse recorded it; [name] is the job's input name. */
data class BuildInput(val name: String, val version: Map<String, String>, val firstOccurrence: Boolean)

/** The commit a build used through one Git-like input. Metadata is null when Concourse did not report it. */
data class BuildCommit(
    val input: String,
    val resource: String,
    val sha: String,
    /** Another version field shown with the SHA, e.g. a tag (`ref`) or a pull request number (`pr`). */
    val label: String? = null,
    val author: String? = null,
    val date: Instant? = null,
    val message: String? = null,
    val url: String? = null,
    /** The pull request page when the input is a PR resource (its `url` metadata is the PR, not the commit). */
    val prUrl: String? = null,
) {
    val short: String get() = sha.take(8)
    val subject: String? get() = message?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
}

object BuildCommits {
    private val SHA = Regex("[0-9a-fA-F]{40}")
    private val COMMIT_TYPES = Regex("(?i)git|pull-request|github|gitlab|bitbucket")

    /** The full commit SHA of a version: its `commit` field, else a `ref` that is a SHA. */
    fun sha(version: Map<String, String>): String? =
        version["commit"]?.takeIf { SHA.matches(it) } ?: version["ref"]?.takeIf { SHA.matches(it) }

    /** Display label besides the SHA: a non-SHA `ref` (tag) or a `pr` number. */
    fun label(version: Map<String, String>): String? =
        version["pr"]?.let { "PR #$it" } ?: version["ref"]?.takeIf { !SHA.matches(it) && version["commit"] != null }

    /**
     * Inputs that carry a commit, most relevant first: the linked resource, then triggering inputs, then the job's
     * input order. Only resources whose type looks like a Git or pull request resource count, so a Git-backed lock
     * pool (whose versions are also SHAs) is not mistaken for the code; when the types are unknown none is skipped.
     */
    fun candidates(
        inputs: List<BuildInput>, jobInputs: List<JobInput>, resourceTypes: Map<String, String>?, linkedResource: String?,
    ): List<Pair<BuildInput, String>> {
        val byName = jobInputs.associateBy { it.name }
        val order = jobInputs.withIndex().associate { it.value.name to it.index }
        return inputs.asSequence()
            .filter { sha(it.version) != null }
            .map { it to (byName[it.name]?.resource ?: it.name) }
            .filter { (_, res) -> resourceTypes == null || resourceTypes[res]?.let { COMMIT_TYPES.containsMatchIn(it) } == true }
            .sortedWith(compareBy<Pair<BuildInput, String>> { it.second != linkedResource }
                .thenBy { byName[it.first.name]?.trigger != true }
                .thenBy { order[it.first.name] ?: Int.MAX_VALUE })
            .toList()
    }

    /** A commit from a version and its Concourse metadata (`author`, `author_date`, `message`, `url`). */
    fun commit(input: BuildInput, resource: String, metadata: Map<String, String>?): BuildCommit {
        val sha = sha(input.version)!!
        val web = metadata?.get("url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        val pr = web?.takeIf { input.version["pr"] != null || PullRequests.commitUrl(it, sha) != null }
        return BuildCommit(
        input = input.name,
        resource = resource,
        sha = sha,
        label = label(input.version),
        author = metadata?.get("author")?.takeIf { it.isNotBlank() },
        date = metadata?.get("author_date")?.let(::parseGitDate),
        message = metadata?.get("message")?.takeIf { it.isNotBlank() },
        url = if (pr != null) PullRequests.commitUrl(pr, sha) else web,
        prUrl = pr,
        )
    }

    private val GIT_DATE = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss Z")

    /** Git resource dates look like `2026-10-26 16:30:06 +0000`; ISO-8601 is accepted too. */
    fun parseGitDate(s: String): Instant? =
        runCatching { java.time.OffsetDateTime.parse(s.trim(), GIT_DATE).toInstant() }.getOrNull()
            ?: runCatching { Instant.parse(s.trim()) }.getOrNull()
}

package dev.pipedeck.domain.model

/**
 * The pull request a pipeline instance builds (decision 106). From the newest version of its PR resource when that
 * reports one; otherwise [guessed] from the instance's `pr` variable and the linked Git root's remote.
 */
data class PullRequest(
    val number: String?,
    val title: String? = null,
    val url: String? = null,
    val head: String? = null,
    /** Author of the newest commit, not necessarily who opened the pull request (github-pr-resource reports the tip's author). */
    val author: String? = null,
    val guessed: Boolean = false,
    val authorEmail: String? = null,
) {
    /** The login, or the commit's email when it belongs to no account. */
    val lastCommitBy: String? get() = author ?: authorEmail
    val label: String get() = number?.let { "PR #$it" } ?: "Pull request"
}

object PullRequests {
    private val NUMBER = Regex("""\d{1,9}""")
    private val NUMBER_KEYS = listOf("pr", "number", "pr_number", "iid")
    private val HEAD_KEYS = listOf("head_name", "head_branch", "head_ref", "source_branch")
    private val TITLE_KEYS = listOf("title", "pr_title")
    private val URL_KEYS = listOf("url", "pr_url", "web_url", "html_url")
    private val AUTHOR_KEYS = listOf("author", "user", "author_login")
    private val PR_PATH = Regex("""/(?:pull|pulls|merge_requests|pull-requests)/(\d+)/?$""")
    private val VAR_KEYS = setOf("pr", "pr_number", "pull_request", "pullrequest", "pull")

    /** From a PR resource version and its metadata; null when neither names a pull request. */
    fun fromVersion(version: Map<String, String>, metadata: Map<String, String>): PullRequest? {
        val url = URL_KEYS.firstNotNullOfOrNull { k -> metadata[k]?.trim()?.takeIf(::isWeb) }
        val number = NUMBER_KEYS.firstNotNullOfOrNull { k -> (version[k] ?: metadata[k])?.trim()?.removePrefix("#")?.takeIf { NUMBER.matches(it) } }
            ?: url?.let { PR_PATH.find(it.substringBefore('?').substringBefore('#'))?.groupValues?.get(1) }
        val head = HEAD_KEYS.firstNotNullOfOrNull { k -> metadata[k]?.trim()?.takeIf { it.isNotEmpty() } }
        if (number == null && url == null && head == null) return null
        return PullRequest(
            number = number,
            title = TITLE_KEYS.firstNotNullOfOrNull { k -> metadata[k]?.trim()?.takeIf { it.isNotEmpty() } },
            url = url?.takeIf { PR_PATH.containsMatchIn(it.substringBefore('?').substringBefore('#')) },
            head = head,
            author = AUTHOR_KEYS.firstNotNullOfOrNull { k -> metadata[k]?.trim()?.takeIf { it.isNotEmpty() } },
            authorEmail = metadata["author_email"]?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    /** The PR number in instance variables such as `pr: 671` or `pull_request: "#671"`. */
    fun numberOf(instanceVars: Map<String, JsonScalar>): String? = instanceVars.entries.firstNotNullOfOrNull { (k, v) ->
        if (k.lowercase() !in VAR_KEYS) null else v.display.trim().removePrefix("#").takeIf { NUMBER.matches(it) }
    }

    /** A best guess at the web address of pull request [number] in [repo], by host: GitLab, Bitbucket, else GitHub style. */
    fun guessUrl(repo: RepoId, number: String): String = when {
        "gitlab" in repo.host -> "https://${repo.host}/${repo.path}/-/merge_requests/$number"
        repo.host == "bitbucket.org" -> "https://${repo.host}/${repo.path}/pull-requests/$number"
        else -> "https://${repo.host}/${repo.path}/pull/$number"
    }

    /** `https://github.com/o/r/pull/7` → `https://github.com/o/r/commit/SHA` (GitLab `/-/commit/`); null for other URLs. */
    fun commitUrl(prUrl: String, sha: String): String? {
        val base = prUrl.substringBefore('?').substringBefore('#')
        val m = PR_PATH.find(base) ?: return null
        val repo = base.substring(0, m.range.first)
        return when {
            "/merge_requests/" in m.value -> "${repo.removeSuffix("/-")}/-/commit/$sha"
            "/pull-requests/" in m.value -> "$repo/commits/$sha"
            else -> "$repo/commit/$sha"
        }
    }

    private fun isWeb(s: String) = s.startsWith("https://") || s.startsWith("http://")
}

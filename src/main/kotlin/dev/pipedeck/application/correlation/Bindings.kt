package dev.pipedeck.application.correlation

import dev.pipedeck.domain.model.GitResource
import dev.pipedeck.domain.model.RepoState

/**
 * User-approved link of a pipeline (all its instances, by group key) to this project. Blank fields are unknown:
 * [branch] the branch it builds, [rootPath] the Git root (blank = the only root), [resource] the Concourse Git
 * resource that fetches this project's code.
 */
data class PipelineBinding(val branch: String = "", val rootPath: String = "", val resource: String = "")

/** A prefilled choice the user confirms by saving; [reason] is shown next to it. */
data class BindingSuggestion(val resource: String, val rootPath: String, val branch: String?, val reason: String)

object BindingSuggestions {
    /**
     * Suggests only when unambiguous: exactly one Git resource whose repository (from Concourse version metadata)
     * is a remote of a project root, or the pipeline's only Git resource when no repository is reported.
     * Forks and mirrors are different repositories, so they never match.
     */
    fun suggest(resources: List<GitResource>, roots: List<RepoState>): BindingSuggestion? {
        val matches = resources.mapNotNull { r ->
            val root = roots.filter { r.repo != null && r.repo in it.repoIds }
            root.takeIf { it.isNotEmpty() }?.let { r to it }
        }
        matches.singleOrNull()?.let { (r, rs) ->
            return BindingSuggestion(r.name, rs.singleOrNull()?.rootPath.orEmpty(), r.branch, "repository ${r.repo} matches this project's remote")
        }
        if (matches.isEmpty() && resources.singleOrNull()?.repo == null) {
            resources.singleOrNull()?.let { return BindingSuggestion(it.name, "", it.branch, "only Git resource of this pipeline") }
        }
        return null
    }
}

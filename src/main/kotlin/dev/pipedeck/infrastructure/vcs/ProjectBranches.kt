package dev.pipedeck.infrastructure.vcs

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsException
import dev.pipedeck.domain.model.RepoRemote
import dev.pipedeck.domain.model.RepoState
import dev.pipedeck.domain.model.RepoUrls
import git4idea.config.GitConfigUtil
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.repo.GitRepositoryManager

/** A Git root of the open project and its checked-out branch; [branch] is null on a detached HEAD. */
data class RepoBranch(val rootPath: String, val rootName: String, val branch: String?)

/**
 * Current Git roots and branches. Git support is an optional dependency, so the Git classes are only touched
 * (and loaded) when the bundled Git plugin is enabled; otherwise there are no roots and "My branch" stays hidden.
 */
object ProjectBranches {
    private val gitEnabled: Boolean by lazy {
        // Git4Idea is an optional dependency: its classes are visible to this plugin's class loader only when it is enabled.
        runCatching { Class.forName("git4idea.repo.GitRepository", false, ProjectBranches::class.java.classLoader) }.isSuccess
    }

    fun current(project: Project): List<RepoBranch> = states(project).map { RepoBranch(it.rootPath, it.rootName, it.branch) }

    /** Branch, HEAD, upstream and remotes of every Git root, sorted by path; empty without the Git plugin. */
    fun states(project: Project): List<RepoState> = if (gitEnabled) GitBranches.states(project) else emptyList()

    /** Git `user.email` of every root. Runs Git, so never on the EDT. */
    fun userEmails(project: Project): Set<String> = if (gitEnabled) GitBranches.userEmails(project) else emptySet()

    /** Calls [onChange] on the EDT when a repository changes (checkout, new root, detached HEAD). */
    fun subscribe(project: Project, parent: Disposable, onChange: () -> Unit) {
        if (gitEnabled) GitBranches.subscribe(project, parent) {
            ApplicationManager.getApplication().invokeLater({ onChange() }, project.disposed)
        }
    }
}

private object GitBranches {
    fun userEmails(project: Project): Set<String> =
        GitRepositoryManager.getInstance(project).repositories.mapNotNull { r ->
            try {
                GitConfigUtil.getValue(project, r.root, GitConfigUtil.USER_EMAIL)
            } catch (_: VcsException) {
                null
            }
        }.filter { it.isNotBlank() }.toSet()

    fun states(project: Project): List<RepoState> =
        GitRepositoryManager.getInstance(project).repositories.map { r ->
            val branch = r.currentBranch
            val tracked = branch?.findTrackedBranch(r)
            val trackRemote = branch?.let { r.getBranchTrackInfo(it.name)?.remote }
            RepoState(
                rootPath = r.root.path,
                rootName = r.root.name,
                branch = branch?.name,
                head = r.currentRevision,
                upstream = tracked?.name,
                upstreamHead = tracked?.let { r.branches.getHash(it)?.asString() },
                upstreamRepo = trackRemote?.firstUrl?.let(RepoUrls::normalize),
                remotes = r.remotes.map { RepoRemote(it.name, it.firstUrl?.let(RepoUrls::normalize)) }.sortedBy { it.name },
            )
        }.sortedBy { it.rootPath }

    fun subscribe(project: Project, parent: Disposable, onChange: () -> Unit) {
        project.messageBus.connect(parent).subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { onChange() })
    }
}

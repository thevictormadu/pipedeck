package dev.pipedeck.infrastructure.vcs

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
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

    fun current(project: Project): List<RepoBranch> = if (gitEnabled) GitBranches.current(project) else emptyList()

    /** Calls [onChange] on the EDT when a repository changes (checkout, new root, detached HEAD). */
    fun subscribe(project: Project, parent: Disposable, onChange: () -> Unit) {
        if (gitEnabled) GitBranches.subscribe(project, parent) {
            ApplicationManager.getApplication().invokeLater({ onChange() }, project.disposed)
        }
    }
}

private object GitBranches {
    fun current(project: Project): List<RepoBranch> =
        GitRepositoryManager.getInstance(project).repositories
            .map { RepoBranch(it.root.path, it.root.name, it.currentBranchName) }
            .sortedBy { it.rootPath }

    fun subscribe(project: Project, parent: Disposable, onChange: () -> Unit) {
        project.messageBus.connect(parent).subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { onChange() })
    }
}

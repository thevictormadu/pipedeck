package dev.pipedeck

import dev.pipedeck.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class RepoTest {
    private val a = "a".repeat(40)
    private val b = "b".repeat(40)

    @Test fun sshAndHttpsRemotesNormaliseToTheSameRepoWithoutCredentials() {
        val id = RepoId("github.example.com", "payments/payment-service")
        for (url in listOf(
            "git@github.example.com:payments/payment-service.git",
            "ssh://git@github.example.com:7999/payments/payment-service.git",
            "https://github.example.com/Payments/payment-service",
            "https://x-access-token:ghs_secret@github.example.com/payments/payment-service.git/",
            "https://user:p%40ss@WWW.GitHub.Example.com/payments//payment-service.git",
            "git://github.example.com/payments/payment-service",
        )) {
            val n = RepoUrls.normalize(url)
            assertEquals(url, id, n)
            assertFalse(n.toString(), "secret" in n.toString() || "user" in n.toString() || "@" in n.toString())
        }
    }

    @Test fun commitWebUrlsGiveTheRepository() {
        val id = RepoId("git.example.com", "acme/app")
        assertEquals(id, RepoUrls.fromCommitUrl("https://git.example.com/acme/app/commit/$a"))
        assertEquals(id, RepoUrls.fromCommitUrl("https://git.example.com/acme/app/-/commit/$a?view=parallel"))
        assertEquals(id, RepoUrls.fromCommitUrl("https://git.example.com/acme/app/commits/${a.take(12)}"))
        assertNull(RepoUrls.fromCommitUrl("https://git.example.com/acme/app/tree/main"))
    }

    @Test fun bindingSuggestionsOnlyWhenUnambiguous() {
        val app = RepoId("git.example.com", "acme/app")
        val fork = RepoId("git.example.com", "me/app")
        fun root(path: String, vararg ids: RepoId) = RepoState(path, path, "main", a, remotes = ids.map { RepoRemote("origin", it) })
        fun res(name: String, repo: RepoId?) = GitResource(name, repo, "main")
        val s = dev.pipedeck.application.correlation.BindingSuggestions
        // Repository match picks the resource and the single matching root.
        assertEquals("src" to "/p/app", s.suggest(listOf(res("tasks", RepoId("git.example.com", "acme/tasks")), res("src", app)), listOf(root("/p/app", app), root("/p/lib")))!!.let { it.resource to it.rootPath })
        // Two roots with the same remote: resource suggested, root left for the user.
        assertEquals("", s.suggest(listOf(res("src", app)), listOf(root("/p/a", app), root("/p/b", app)))!!.rootPath)
        // A fork is a different repository; two candidates or two unknowns are ambiguous.
        assertNull(s.suggest(listOf(res("src", app)), listOf(root("/p/app", fork))))
        assertNull(s.suggest(listOf(res("a", app), res("b", app)), listOf(root("/p/app", app))))
        assertNull(s.suggest(listOf(res("a", null), res("b", null)), listOf(root("/p/app", app))))
        // The only Git resource, repository unknown, is a weaker but still safe suggestion.
        assertEquals("only", s.suggest(listOf(res("only", null)), listOf(root("/p/app", app)))!!.resource)
        assertNull(s.suggest(emptyList(), listOf(root("/p/app", app))))
    }

    @Test fun localPathsAndForksAreNotTheSameRepo() {
        for (local in listOf("/Users/me/repo", "file:///Users/me/repo.git", "C:\\work\\repo", "C:/work/repo", "../repo", "", "  ")) {
            assertNull(local, RepoUrls.normalize(local))
        }
        assertNotEquals(RepoUrls.normalize("git@github.com:me/payment-service.git"), RepoUrls.normalize("git@github.com:payments/payment-service.git"))
        // Monorepo/sub-group paths keep every segment.
        assertEquals("gitlab.example.com/group/sub/repo", RepoUrls.normalize("https://gitlab.example.com/group/sub/repo.git")!!.display)
    }

    @Test fun pushStateNeverAssumesLocalCommitsArePushed() {
        val base = RepoState("/p", "p", "main", a, "origin/main", a)
        assertEquals(PushState.PUSHED, base.pushState); assertEquals(a, base.pushedHead)
        assertEquals(PushState.DIFFERS, base.copy(head = b).pushState); assertNull(base.copy(head = b).pushedHead)
        assertEquals(PushState.NO_UPSTREAM, base.copy(upstream = null, upstreamHead = null).pushState)
        assertEquals(PushState.UNKNOWN, base.copy(upstreamHead = null).pushState)
        val detached = base.copy(branch = null, upstream = null, upstreamHead = null)
        assertEquals(PushState.DETACHED, detached.pushState); assertNull(detached.pushedHead)
    }

    @Test fun forkTracksItsOwnOriginNotTheUpstreamRepo() {
        val fork = RepoUrls.normalize("git@github.com:me/payment-service.git")
        val upstream = RepoUrls.normalize("git@github.com:payments/payment-service.git")
        val s = RepoState("/p", "p", "feature", a, "origin/feature", a, fork,
            listOf(RepoRemote("origin", fork), RepoRemote("upstream", upstream)))
        assertEquals(fork, s.upstreamRepo)
        assertEquals(setOf(fork, upstream), s.repoIds)
    }

    @Test fun changesCoverMultiRootBranchSwitchDetachAndPush() {
        val api = RepoState("/w/api", "api", "main", a, "origin/main", a)
        val web = RepoState("/w/web", "web", "main", a, "origin/main", b)
        val lib = RepoState("/w/lib", "lib", "main", a)

        // Branch switch in one root only.
        val switched = api.copy(branch = "feature/x", head = b, upstream = null, upstreamHead = null)
        assertEquals(
            listOf(RepoChange.BranchSwitched("/w/api", "main", "feature/x"), RepoChange.HeadMoved("/w/api", a, b)),
            RepoChanges.diff(listOf(api, web), listOf(switched, web)),
        )
        // Detached HEAD: branch becomes null, nothing reported as pushed.
        val detached = api.copy(branch = null, head = b, upstream = null, upstreamHead = null)
        assertTrue(RepoChanges.diff(listOf(api), listOf(detached)).none { it is RepoChange.Pushed })
        // Commit then push in the second root: Pushed only once the upstream equals HEAD.
        val committed = web.copy(head = "c".repeat(40))
        assertTrue(RepoChanges.diff(listOf(web), listOf(committed)).none { it is RepoChange.Pushed })
        val pushed = committed.copy(upstreamHead = committed.head)
        assertEquals(listOf(RepoChange.Pushed("/w/web", "c".repeat(40), "origin/main")), RepoChanges.diff(listOf(committed), listOf(pushed)))
        // A pull moves HEAD to the upstream: not a push.
        val pulled = web.copy(head = b)
        assertTrue(RepoChanges.diff(listOf(web), listOf(pulled)).none { it is RepoChange.Pushed })
        // Roots added and removed.
        assertEquals(listOf(RepoChange.Removed("/w/api"), RepoChange.Added("/w/lib")), RepoChanges.diff(listOf(api), listOf(lib)))
    }
}

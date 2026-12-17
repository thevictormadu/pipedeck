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
        // Roots added and removed.
        assertEquals(listOf(RepoChange.Removed("/w/api"), RepoChange.Added("/w/lib")), RepoChanges.diff(listOf(api), listOf(lib)))
    }
}

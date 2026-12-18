package dev.pipedeck

import dev.pipedeck.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class PullRequestsTest {
    @Test fun readsGithubPrResourceVersions() {
        val pr = PullRequests.fromVersion(
            mapOf("pr" to "670", "commit" to "b17a5119" + "0".repeat(32)),
            mapOf("title" to "Fix lease renewal", "url" to "https://github.com/sky/orch/pull/670", "head_name" to "fix/lease", "author" to "ann"),
        )
        assertEquals(PullRequest("670", "Fix lease renewal", "https://github.com/sky/orch/pull/670", "fix/lease", "ann"), pr)
        assertEquals("PR #670", pr!!.label)
    }

    @Test fun numberFromTheAddressAndNonPrAddressesDropped() {
        assertEquals("12", PullRequests.fromVersion(emptyMap(), mapOf("url" to "https://gitlab.com/g/p/-/merge_requests/12"))?.number)
        val notPr = PullRequests.fromVersion(mapOf("pr" to "5"), mapOf("url" to "https://github.com/o/r/commit/abc"))
        assertEquals("5", notPr?.number); assertNull(notPr?.url)
        assertNull(PullRequests.fromVersion(mapOf("ref" to "abc"), mapOf("url" to "ftp://x/pull/1")))
        assertNull(PullRequests.fromVersion(mapOf("pr" to "not-a-number"), emptyMap()))
    }

    @Test fun numberFromInstanceVariables() {
        assertEquals("671", PullRequests.numberOf(mapOf("phase" to JsonScalar.Str("ci"), "pr" to JsonScalar.Str("#671"))))
        assertEquals("9", PullRequests.numberOf(mapOf("pull_request" to JsonScalar.Num("9"))))
        assertNull(PullRequests.numberOf(mapOf("branch" to JsonScalar.Str("42"))))
    }

    @Test fun guessedAddressesByHost() {
        assertEquals("https://github.sky.uk/o/r/pull/7", PullRequests.guessUrl(RepoId("github.sky.uk", "o/r"), "7"))
        assertEquals("https://gitlab.com/g/p/-/merge_requests/7", PullRequests.guessUrl(RepoId("gitlab.com", "g/p"), "7"))
        assertEquals("https://bitbucket.org/t/r/pull-requests/7", PullRequests.guessUrl(RepoId("bitbucket.org", "t/r"), "7"))
    }

    @Test fun prInputsKeepTheCommitAndThePullRequestApart() {
        val sha = "a".repeat(40)
        val c = BuildCommits.commit(BuildInput("pr", mapOf("pr" to "670", "commit" to sha), true), "pr",
            mapOf("url" to "https://github.com/o/r/pull/670", "message" to "m"))
        assertEquals("https://github.com/o/r/commit/$sha", c.url)
        assertEquals("https://github.com/o/r/pull/670", c.prUrl)
        val git = BuildCommits.commit(BuildInput("src", mapOf("ref" to sha), true), "src", mapOf("url" to "https://github.com/o/r/commit/$sha"))
        assertEquals("https://github.com/o/r/commit/$sha", git.url); assertNull(git.prUrl)
        assertEquals("https://gitlab.com/g/p/-/commit/$sha", PullRequests.commitUrl("https://gitlab.com/g/p/-/merge_requests/3", sha))
    }
}

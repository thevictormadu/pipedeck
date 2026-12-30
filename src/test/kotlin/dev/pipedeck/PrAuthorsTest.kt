package dev.pipedeck

import dev.pipedeck.TestData.T0
import dev.pipedeck.TestData.pipeline
import dev.pipedeck.TestData.snapshot
import dev.pipedeck.application.correlation.Me
import dev.pipedeck.application.correlation.PrAuthors
import dev.pipedeck.application.correlation.PrBranchResolver
import dev.pipedeck.application.filter.*
import dev.pipedeck.application.monitor.PipelineView
import dev.pipedeck.domain.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class PrAuthorsTest {
    private fun pr(author: String?, email: String? = null) = PullRequest("1", author = author, authorEmail = email)

    @Test fun meIsTheConcourseUserOrTheGitEmail() {
        assertTrue(Me.of("Ann", emptyList()).isAuthorOf(pr("ann")))
        assertTrue(Me.of("sso-id", listOf("Ann@Example.com")).isAuthorOf(pr("ann-gh", "ann@example.com")))
        assertTrue(Me.of(null, listOf("123+ann-gh@users.noreply.github.com")).isAuthorOf(pr("ann-gh")))
        assertFalse(Me.of("ann", listOf("ann@example.com")).isAuthorOf(pr("annie", "annie@example.com")))
        assertFalse(Me.of(" ", listOf("")).known)
        assertFalse(Me.of("ann", emptyList()).isAuthorOf(pr(null)))
    }

    @Test fun optionsPutMeFirstAndListEveryoneElseOnce() {
        val prs = mapOf("1" to pr("zed"), "2" to pr("ann-gh", "ann@example.com"), "3" to pr("Bob"), "4" to pr("bob"), "5" to pr(null, "no-account@example.com"), "6" to pr(null))
        val a = PrAuthors.of(prs, Me.of("sso-id", listOf("ann@example.com")))
        assertEquals(listOf(AuthorChoice.Me, AuthorChoice.Is("Bob"), AuthorChoice.Is("no-account@example.com"), AuthorChoice.Is("zed")), AuthorChoice.options(a))
        assertEquals("Me (ann-gh)", a.meLabel) // the login on the pull request, not the sign-in id
        assertEquals("Me (carl)", PrAuthors.of(prs, Me.of("carl", emptyList())).meLabel) // offered without pull requests too
        assertFalse(AuthorChoice.Me in AuthorChoice.options(PrAuthors.of(prs, Me.of(null, emptyList()))))
    }

    @Test fun filtersByLastCommitAuthor() {
        fun v(n: String) = snapshot(pipeline("orch", id = n, vars = mapOf("pr" to JsonScalar.Str(n)))).let { PipelineView(it, PipelineSummary.of(it)) }
        val mine = v("1"); val bobs = v("2"); val unknown = v("3")
        val group = dev.pipedeck.application.presentation.PipelinePresentation.pipelineGroupKey(mine)
        val authors = PrAuthors.of(mapOf(mine.key.stableId to pr("ann"), bobs.key.stableId to pr("bob")), Me.of("ann", emptyList()))
        val att = Attention(emptySet(), emptySet(), mapOf(group to ""), prAuthors = authors)
        fun f(a: AuthorChoice?) = listOf(mine, bobs, unknown).filter { PipelineFilter(scope = PipelineScope.PROJECT, author = a).matches(it, att, false, T0) }
        assertEquals(listOf(mine), f(AuthorChoice.Me))
        assertEquals(listOf(bobs), f(AuthorChoice.Is("BOB")))
        assertEquals(listOf(mine, bobs, unknown), f(null))
    }

    @Test fun choiceIsRememberedForThisProjectOnly() {
        listOf(AuthorChoice.Me, AuthorChoice.Is("me"), AuthorChoice.Is("bob")).forEach { a ->
            val saved = PipelineViewStore.write(PipelineFilter(scope = PipelineScope.PROJECT, author = a), "NONE")
            assertEquals(a, PipelineViewStore.read(saved).filter.author)
            assertNull(PipelineViewStore.read(saved + ("scope" to "ALL")).filter.author)
        }
        assertNull(PipelineViewStore.read(mapOf("scope" to "PROJECT", "author" to "junk")).filter.author)
    }

    @Test fun newActivityReadsTheAuthorAgainAndAFailedReadKeepsIt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val key = pipeline("orch", id = "1", vars = mapOf("pr" to JsonScalar.Str("1")))
        var now = T0
        var activity: Instant? = T0
        var author: String? = "ann"
        var reads = 0
        val r = PrBranchResolver(
            scope, { CiResult.Success(listOf(ResourceSnapshot(it, "pr", "pull-request", null, null)), T0) },
            { _, _ ->
                reads++
                author?.let { CiResult.Success(listOf(ResourceVersionInfo("1", mapOf("pr" to "1"), mapOf("author" to it), true)), T0) }
                    ?: CiResult.Failure(FailureReason.UNKNOWN, "offline")
            }, {}, { now },
        )
        fun poll() = r.request(listOf(key)) { activity }
        fun lastCommitBy() = r.pullRequest(key)?.lastCommitBy
        poll(); assertEquals("ann", lastCommitBy())
        now = T0.plusSeconds(600); author = "bob"
        poll(); assertEquals("nothing new: cached", "ann", lastCommitBy())
        activity = now
        poll(); assertEquals("bob", lastCommitBy())
        activity = now.plusSeconds(10); now = now.plusSeconds(30)
        poll(); assertEquals("not more often than every two minutes", 2, reads)
        now = now.plusSeconds(120); author = null
        poll(); assertEquals(3, reads)
        assertEquals("bob", lastCommitBy())
        scope.cancel()
    }
}

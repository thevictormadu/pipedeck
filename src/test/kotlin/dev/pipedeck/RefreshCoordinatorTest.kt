package dev.pipedeck

import dev.pipedeck.application.monitor.LastKnownCache
import dev.pipedeck.application.monitor.RefreshPolicy
import dev.pipedeck.application.monitor.RefreshPolicy.Activity
import dev.pipedeck.domain.model.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class RefreshCoordinatorTest {
    private val shown = Activity(visible = true, watching = false)
    private val hiddenWatching = Activity(visible = false, watching = true)
    private val hiddenIdle = Activity(visible = false, watching = false)

    @Test fun intervalDependsOnVisibilityAndSubscriptions() {
        assertEquals(30_000, RefreshPolicy.delayMs(30, shown, 0, 0.0))
        assertEquals("hidden with subscriptions still polls each minute", 60_000, RefreshPolicy.delayMs(30, hiddenWatching, 0, 0.0))
        assertEquals(300_000, RefreshPolicy.delayMs(30, hiddenIdle, 0, 0.0))
        assertEquals("a slower configured interval is respected", 120_000, RefreshPolicy.delayMs(120, hiddenWatching, 0, 0.0))
    }

    @Test fun backoffIsExponentialAndBounded() {
        assertEquals(60_000, RefreshPolicy.delayMs(30, shown, 1, 0.0))
        assertEquals(240_000, RefreshPolicy.delayMs(30, shown, 3, 0.0))
        assertEquals(300_000, RefreshPolicy.delayMs(30, shown, 20, 0.0))
        assertEquals("never below the idle interval", 300_000, RefreshPolicy.delayMs(30, hiddenIdle, 5, 0.0))
        assertEquals("jitter adds at most 10%", 33_000, RefreshPolicy.delayMs(30, shown, 0, 1.0))
        assertTrue(RefreshPolicy.dueOnShow(30, 31_000)); assertFalse(RefreshPolicy.dueOnShow(30, 5_000))
    }

    private fun snapshot(): PipelineSnapshot {
        val key = PipelineKey("concourse", "https://ci.example.invalid", "team-a", "102", "checkout-api",
            mapOf("pr" to JsonScalar.Str("40"), "n" to JsonScalar.Num("3"), "b" to JsonScalar.Bool(false), "z" to JsonScalar.Null))
        val job = JobKey(key, "build")
        val t = Instant.ofEpochSecond(1765900000)
        val failed = BuildSummary(BuildKey(job, "70003", "4"), BuildStatus.FAILED, t, t.plusSeconds(10), t.plusSeconds(20))
        val running = BuildSummary(BuildKey(job, "70009", "5"), BuildStatus.RUNNING, t.plusSeconds(30), null, t.plusSeconds(40), revision = "abc")
        return PipelineSnapshot(key, paused = true, archived = false,
            jobs = listOf(JobSnapshot(job, listOf("ci"), running, failed), JobSnapshot(JobKey(key, "lint"), emptyList(), null, null)),
            jobsComplete = false, observedAt = t.plusSeconds(40), position = 7)
    }

    @Test fun lastKnownRoundTripsAndIsScoped() {
        val dir = Files.createTempDirectory("pipedeck-cache")
        val cache = LastKnownCache(dir)
        val entry = LastKnownCache.Entry(Instant.ofEpochMilli(1765900123456), listOf(snapshot()))
        cache.save("fly|ci-main|", entry)

        val back = cache.load("fly|ci-main|")!!
        assertEquals(entry, back)
        assertEquals("identity survives, so favourites/subscriptions still match", snapshot().key.stableId, back.pipelines[0].key.stableId)
        assertNull("another target/team never sees this data", cache.load("fly|ci-main|team-b"))

        Files.list(dir).use { files -> files.forEach { Files.writeString(it, "{not json") } }
        assertNull("a corrupt file is ignored", cache.load("fly|ci-main|"))
    }

    @Test fun cacheHoldsNoUnexpectedFields() {
        val dir = Files.createTempDirectory("pipedeck-cache")
        LastKnownCache(dir).save("fly|t|", LastKnownCache.Entry(Instant.EPOCH, listOf(snapshot())))
        val text = Files.list(dir).use { it.findFirst().get() }.let(Files::readString)
        listOf("token", "log", "url", "fly ").forEach { assertFalse(it, text.contains(it, ignoreCase = true)) }
    }
}

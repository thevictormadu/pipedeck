package dev.pipedeck

import dev.pipedeck.application.logs.BuildCompare
import dev.pipedeck.domain.model.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class BuildCompareTest {
    private val pipeline = PipelineKey("concourse", "https://ci", "team", "1", "app", emptyMap())
    private val job = JobKey(pipeline, "unit")
    private val t0 = Instant.parse("2026-12-18T10:00:00Z")

    private fun build(n: Int, status: BuildStatus) =
        BuildSummary(BuildKey(job, "$n", "$n"), status, t0.plusSeconds(n * 600L), if (status.isActive) null else t0.plusSeconds(n * 600L + 95), t0)

    @Test
    fun `normalize masks times, durations and long ids but keeps ordinary words`() {
        assertEquals("‹time› starting", BuildCompare.normalize("2026-12-18T10:01:02.123Z starting"))
        assertEquals("at ‹time› done", BuildCompare.normalize("at 10:01:02 done"))
        assertEquals("ok in ‹duration› and ‹duration›", BuildCompare.normalize("ok in 12ms and 1m30s"))
        assertEquals("digest ‹id›", BuildCompare.normalize("digest " + "a1b2c3d4".repeat(8)))
        assertEquals("commit abc1234 on x86_64 with 3 tests", BuildCompare.normalize("commit abc1234 on x86_64 with 3 tests"))
    }

    @Test
    fun `a failure is compared with the last success, a success with the build before it`() {
        val history = listOf(build(7, BuildStatus.FAILED), build(6, BuildStatus.FAILED), build(5, BuildStatus.SUCCEEDED),
            build(4, BuildStatus.SUCCEEDED), build(8, BuildStatus.RUNNING))
        assertEquals("5", BuildCompare.baseline(build(7, BuildStatus.FAILED), history)?.key?.number)
        assertEquals("4", BuildCompare.baseline(build(5, BuildStatus.SUCCEEDED), history)?.key?.number)
        assertEquals("6", BuildCompare.baseline(build(7, BuildStatus.FAILED), history.filter { it.status != BuildStatus.SUCCEEDED })?.key?.number)
        assertNull(BuildCompare.baseline(build(4, BuildStatus.SUCCEEDED), history))
    }

    @Test
    fun `choices are other finished builds, newest first`() {
        val history = listOf(build(5, BuildStatus.SUCCEEDED), build(8, BuildStatus.RUNNING), build(7, BuildStatus.FAILED), build(6, BuildStatus.ERRORED))
        assertEquals(listOf("7", "5"), BuildCompare.choices(build(6, BuildStatus.ERRORED), history).map { it.key.number })
    }

    @Test
    fun `document has a summary header then the masked log`() {
        val b = build(5, BuildStatus.FAILED)
        val commits = listOf(BuildCommit("source", "source", "0123456789abcdef0123", null, "Ann", null, "Fix the thing\n\nmore"))
        val doc = BuildCompare.document(b, commits, listOf("took 3.2s", "boom"), truncated = true, mask = true, zone = ZoneOffset.UTC)
        val lines = doc.lines()
        assertEquals("# unit #5 failed", lines[0])
        assertEquals("# started 2026-12-18 10:50:00", lines[1])
        assertEquals("# took 1m 35s", lines[2])
        assertEquals("# source: 0123456789ab  Fix the thing", lines[3])
        assertTrue(lines[4].contains("masked"))
        assertTrue(lines[5].contains("first ${BuildCompare.MAX_LINES} lines"))
        assertEquals(listOf("", "took ‹duration›", "boom", ""), lines.drop(6))

        assertTrue(BuildCompare.document(b, null, emptyList(), false, false).contains("commits: not available"))
        val plain = BuildCompare.document(b, emptyList(), listOf("took 3.2s"), false, mask = false)
        assertTrue(plain.contains("# commits: none") && plain.contains("took 3.2s") && !plain.contains("masked"))
    }

    @Test
    fun `split handles every line ending and drops the trailing empty line`() {
        assertEquals(listOf("a", "b", "c", ""), BuildCompare.split("a\r\nb\nc\r\r\n"))
        assertEquals(emptyList<String>(), BuildCompare.split(""))
    }
}

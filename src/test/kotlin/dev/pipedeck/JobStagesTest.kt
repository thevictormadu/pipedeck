package dev.pipedeck

import dev.pipedeck.domain.model.*
import dev.pipedeck.domain.model.JobStages.Cell
import dev.pipedeck.domain.model.JobStages.Pos
import org.junit.Assert.*
import org.junit.Test

class JobStagesTest {
    private val pipeline = PipelineKey("concourse", "https://ci", "team", "1", "app", emptyMap())

    private fun job(name: String, vararg passed: String) =
        JobSnapshot(JobKey(pipeline, name), latest = null, lastCompleted = null, inputs = listOf(JobInput("src", "src", true, passed.toList())))

    // The cwt-ui shape: build → two stubbed test jobs in parallel → integration → promote.
    private val jobs = listOf(
        job("promote", "integration_tests"), job("build"),
        job("stubbed_nft_tests", "build"), job("integration_tests", "stubbed_nft_tests", "stubbed_functional_tests"),
        job("stubbed_functional_tests", "build"),
    )

    @Test fun ordersByStageAndBracketsParallelJobs() {
        val s = JobStages(jobs)
        val ordered = s.order(jobs) { it.key.name }
        assertEquals(listOf("build", "stubbed_nft_tests", "stubbed_functional_tests", "integration_tests", "promote"), ordered.map { it.key.name })
        assertEquals(listOf(
            Cell(Pos.SINGLE, false, emptyList()),
            Cell(Pos.FIRST, true, listOf("stubbed_functional_tests")),
            Cell(Pos.LAST, false, listOf("stubbed_nft_tests")),
            Cell(Pos.SINGLE, true, emptyList()),
            Cell(Pos.SINGLE, true, emptyList()),
        ), s.cells(ordered) { it.key.name })
        assertEquals(listOf("stubbed_nft_tests", "stubbed_functional_tests"), s.after("integration_tests"))
    }

    @Test fun columnsGroupJobsByStageForTheCardGraph() {
        assertEquals(listOf(
            listOf("build"), listOf("stubbed_nft_tests", "stubbed_functional_tests"), listOf("integration_tests"), listOf("promote"),
        ), JobStages(jobs).columns())
        assertEquals(listOf(listOf("b", "a")), JobStages(listOf(job("b"), job("a"))).columns())
    }

    @Test fun withoutPassedLinksNothingChanges() {
        val plain = listOf(job("b"), job("a"))
        val s = JobStages(plain)
        assertFalse(s.known)
        assertEquals(plain, s.order(plain) { it.key.name })
        assertEquals(listOf(Pos.SINGLE, Pos.SINGLE), s.cells(plain) { it.key.name }.map { it.pos })
    }

    @Test fun unrelatedRootJobsStaySeparateButRootsFeedingOneJobShareABlock() {
        // CLOUDGRID-like: root jobs with nothing downstream are not "parallel stages".
        val jobs = listOf(job("setup"), job("release"), job("lint"), job("unit"), job("build", "lint", "unit"))
        val s = JobStages(jobs)
        val ordered = s.order(jobs) { it.key.name }
        assertEquals(listOf(Pos.SINGLE, Pos.SINGLE, Pos.FIRST, Pos.LAST, Pos.SINGLE), s.cells(ordered) { it.key.name }.map { it.pos })
        assertEquals(listOf(false, false, false, false, true), s.cells(ordered) { it.key.name }.map { it.linkAbove })
    }

    @Test fun upstreamOutsideThePipelineAndCyclesAreSafe() {
        val s = JobStages(listOf(job("x", "missing"), job("a", "b"), job("b", "a"), job("c", "x")))
        assertEquals(0, s.depth("x"))
        assertEquals(1, s.depth("c"))
        s.depth("a"); s.depth("b") // terminates
    }
}

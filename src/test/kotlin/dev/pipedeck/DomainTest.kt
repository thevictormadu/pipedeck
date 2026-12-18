package dev.pipedeck

import dev.pipedeck.TestData.job
import dev.pipedeck.TestData.pipeline
import dev.pipedeck.TestData.snapshot
import dev.pipedeck.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class DomainTest {
    @Test fun numericAndStringInstanceVarsAreDistinct() {
        val a = pipeline("r", vars = mapOf("shard" to JsonScalar.Num("1")))
        val b = pipeline("r", vars = mapOf("shard" to JsonScalar.Str("1")))
        assertNotEquals(a.stableId, b.stableId)
    }

    @Test fun sameNameDifferentVarsDiffer() {
        val a = pipeline("r", vars = mapOf("x" to JsonScalar.Str("a")))
        val b = pipeline("r", vars = mapOf("x" to JsonScalar.Str("b")))
        assertNotEquals(a.stableId, b.stableId)
    }

    @Test fun varOrderDoesNotChangeIdentity() {
        val a = pipeline("r", vars = linkedMapOf("a" to JsonScalar.Str("1"), "b" to JsonScalar.Str("2")))
        val b = pipeline("r", vars = linkedMapOf("b" to JsonScalar.Str("2"), "a" to JsonScalar.Str("1")))
        assertEquals(a.stableId, b.stableId)
    }

    @Test fun serverIdentityIsPartOfIdentity() {
        assertNotEquals(pipeline("r", server = "s1").stableId, pipeline("r", server = "s2").stableId)
    }

    @Test fun buildNumberCollisionAcrossJobsKeepsDistinctIds() {
        val p = pipeline()
        val b1 = TestData.build(JobKey(p, "j1"), 5, BuildStatus.FAILED)
        val b2 = TestData.build(JobKey(p, "j2"), 5, BuildStatus.FAILED)
        assertNotEquals(b1.key.stableId, b2.key.stableId)
    }

    @Test fun unknownRawStatusIsUnknown() {
        assertEquals(BuildStatus.UNKNOWN, StatusNormalizer.build("weird"))
        assertEquals(BuildStatus.RUNNING, StatusNormalizer.build("started"))
        assertEquals(BuildStatus.UNKNOWN, StatusNormalizer.build(null))
    }

    @Test fun activeBuildWinsAndFlagsPriorFailure() {
        val p = pipeline()
        val j = job(p, "j", 3 to BuildStatus.RUNNING, 2 to BuildStatus.FAILED)
        val s = PipelineSummary.of(snapshot(p, j))
        assertEquals(BuildStatus.RUNNING, s.primary)
        assertTrue(s.failureWhileRunning)
    }

    @Test fun runningRowLeadsWithTheRunningBuildAndMentionsTheFailureAfter() {
        val p = pipeline()
        val running = snapshot(p, job(p, "build", 3 to BuildStatus.RUNNING), job(p, "nft", 2 to BuildStatus.FAILED))
        val s = PipelineSummary.of(running)
        assertEquals(BuildStatus.RUNNING, s.primary)
        assertNull(dev.pipedeck.application.presentation.PipelinePresentation.leadFailure(s, running))
        assertEquals("nft", dev.pipedeck.application.presentation.PipelinePresentation.earlierFailure(s, running)?.key?.job?.name)
        val failed = snapshot(p, job(p, "build", 3 to BuildStatus.SUCCEEDED), job(p, "nft", 2 to BuildStatus.FAILED))
        val f = PipelineSummary.of(failed)
        assertEquals("nft", dev.pipedeck.application.presentation.PipelinePresentation.leadFailure(f, failed)?.key?.job?.name)
        assertNull(dev.pipedeck.application.presentation.PipelinePresentation.earlierFailure(f, failed))
    }

    @Test fun failedBeatsSucceeded() {
        val p = pipeline()
        val s = PipelineSummary.of(snapshot(p, job(p, "a", 1 to BuildStatus.SUCCEEDED), job(p, "b", 1 to BuildStatus.FAILED)))
        assertEquals(BuildStatus.FAILED, s.primary)
    }

    @Test fun incompleteMetadataIsNeverSucceeded() {
        val p = pipeline()
        val s = PipelineSummary.of(snapshot(p, job(p, "a", 1 to BuildStatus.SUCCEEDED), complete = false))
        assertEquals(BuildStatus.UNKNOWN, s.primary)
        assertTrue(s.partial)
    }

    @Test fun jobWithoutBuildsIsPartialNotSucceeded() {
        val p = pipeline()
        val s = PipelineSummary.of(snapshot(p, job(p, "a", 1 to BuildStatus.SUCCEEDED), job(p, "b")))
        assertEquals(BuildStatus.UNKNOWN, s.primary)
    }

    @Test fun pausedIsIndependentOfStatus() {
        val p = pipeline()
        val s = PipelineSummary.of(snapshot(p, job(p, "a", 1 to BuildStatus.SUCCEEDED), paused = true))
        assertEquals(BuildStatus.SUCCEEDED, s.primary)
        assertTrue(s.paused)
    }
}

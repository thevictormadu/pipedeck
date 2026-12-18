package dev.pipedeck

import dev.pipedeck.domain.model.BuildKey
import dev.pipedeck.domain.model.CiResult
import dev.pipedeck.domain.model.JobKey
import dev.pipedeck.domain.model.PipelineSnapshot
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.fly.FlyCiProvider
import dev.pipedeck.infrastructure.fly.FlyCli
import dev.pipedeck.infrastructure.fly.FlyConnection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** `-Ppipedeck.liveBuild=TARGET/PIPELINE_ID/BUILD_ID`: the real target, ~/.flyrc and Concourse API; read-only. */
class ConcourseApiLiveTest {
    @Test fun commitsOfAnApprovedBuild() = runBlocking {
        val raw = System.getProperty("pipedeck.liveBuild")
        assumeTrue("set -Ppipedeck.liveBuild=TARGET/PIPELINE_ID/BUILD_ID", !raw.isNullOrBlank())
        val (target, pipelineId, buildId) = raw!!.split('/')
        val cli = FlyCli(ProcessCommandRunner()) { null }
        val p = FlyCiProvider(cli, FlyConnection(cli), { target }, { "" })
        val listed: List<PipelineSnapshot> = when (val r = p.pipelines()) {
            is CiResult.Success -> r.data
            is CiResult.Partial -> r.data
            is CiResult.Failure -> error(r.message)
        }
        val pipeline = listed.first { it.key.pipelineId == pipelineId }
        val r = p.buildCommits(BuildKey(JobKey(pipeline.key, "live"), buildId, "1"), emptyList(), null)
        println("live commits: " + when (r) {
            is CiResult.Success -> r.data.joinToString(" | ") { "${it.resource} ${it.short} label=${it.label} author=${it.author} date=${it.date} subject=${it.subject} url=${it.url != null}" }
            else -> r.toString()
        })
        assertTrue(r is CiResult.Success && r.data.isNotEmpty())
    }
}

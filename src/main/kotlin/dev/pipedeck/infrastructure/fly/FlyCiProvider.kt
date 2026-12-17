package dev.pipedeck.infrastructure.fly

import dev.pipedeck.domain.model.*
import dev.pipedeck.domain.ports.*
import kotlinx.coroutines.flow.flowOf
import java.time.Instant

/**
 * Concourse through the Fly CLI. This milestone (PD-022) verifies the connection only; pipeline discovery, build
 * history and logs follow in PD-023..027 and until then are reported as unavailable rather than invented.
 */
class FlyCiProvider(
    private val connection: FlyConnection,
    private val target: () -> String,
    private val team: () -> String,
    private val clock: () -> Instant = Instant::now,
) : CiProvider {
    override val displayName = "Fly CLI"
    override val capabilities = ProviderCapabilities(structuredSteps = false, stepLogAttribution = false)

    override suspend fun pipelines(): CiResult<List<PipelineSnapshot>> =
        when (val r = connection.check(target(), team())) {
            is FlyCall.Failed -> r.failure.toResult()
            is FlyCall.Ok -> CiResult.Partial(
                emptyList(),
                listOf("Connected to \"${r.value.target.name}\" (team ${r.value.team}) as ${r.value.user.userName}. Pipeline listing arrives in the next PipeDeck milestone."),
                clock(),
            )
        }

    override suspend fun builds(job: JobKey, limit: Int): CiResult<List<BuildSummary>> =
        CiResult.Failure(FailureReason.UNKNOWN, "Build history from Fly is not available yet.")

    override suspend fun steps(build: BuildKey): StepsResult =
        StepsResult.Unsupported("Fly does not report structured steps; use the full build log.")

    override fun logs(build: BuildKey): LogStreamInfo =
        LogStreamInfo(LogMode.HISTORICAL, flowOf(LogEvent.Unavailable("Build logs from Fly are not available yet.")))
}

fun <T> FlyFailure.toResult(): CiResult.Failure<T> = CiResult.Failure(reason, message, hint = hint)

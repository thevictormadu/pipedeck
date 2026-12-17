package dev.pipedeck.domain.ports

import dev.pipedeck.domain.model.*
import kotlinx.coroutines.flow.Flow

sealed interface LogEvent {
    /** Arbitrary chunk; may end mid-line. */
    data class Chunk(val text: String) : LogEvent
    data object Completed : LogEvent
    /** [retryable] false: reconnecting can't help until the user acts (e.g. expired login). */
    data class Disconnected(val reason: String, val retryable: Boolean = true) : LogEvent
    data class Unavailable(val reason: String, val retryable: Boolean = false) : LogEvent
}

enum class LogMode(val label: String) { LIVE("Live"), HISTORICAL("Historical") }

class LogStreamInfo(val mode: LogMode, val events: Flow<LogEvent>)

data class ProviderCapabilities(
    val structuredSteps: Boolean,
    val stepLogAttribution: Boolean,
)

interface CiProvider {
    val displayName: String
    val capabilities: ProviderCapabilities

    suspend fun pipelines(): CiResult<List<PipelineSnapshot>>
    /** Exact, complete state of one pipeline (used when a pipeline is opened). */
    suspend fun pipeline(key: PipelineKey): CiResult<PipelineSnapshot> = when (val r = pipelines()) {
        is CiResult.Success -> r.data.firstOrNull { it.key.stableId == key.stableId }?.let { CiResult.Success(it, r.fetchedAt) }
        is CiResult.Partial -> r.data.firstOrNull { it.key.stableId == key.stableId }?.let { CiResult.Partial(it, r.warnings, r.fetchedAt) }
        is CiResult.Failure -> CiResult.Failure(r.reason, r.message, hint = r.hint)
    } ?: CiResult.Failure(FailureReason.UNKNOWN, "This pipeline is no longer listed.")

    suspend fun builds(job: JobKey, limit: Int): CiResult<List<BuildSummary>>

    /** Git resources of a pipeline (names only from the pipeline; repository and branch from version metadata). */
    suspend fun gitResources(pipeline: PipelineKey): CiResult<List<GitResource>> =
        CiResult.Failure(FailureReason.UNKNOWN, "$displayName does not list resources.")

    /** Versions Concourse has detected for [resource], newest first. */
    suspend fun resourceVersions(pipeline: PipelineKey, resource: String, limit: Int): CiResult<List<ResourceVersion>> =
        CiResult.Failure(FailureReason.UNKNOWN, "$displayName does not list resource versions.")
    suspend fun steps(build: BuildKey): StepsResult
    fun logs(build: BuildKey): LogStreamInfo
}

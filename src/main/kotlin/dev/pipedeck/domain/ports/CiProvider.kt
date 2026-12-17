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
    /** Trigger, rerun and abort (decision 74); shown only when also enabled in settings. */
    val buildCommands: Boolean = false,
)

/**
 * The only changes PipeDeck makes to a CI server (owner decision 74), each on an exact job or build and only after the
 * user confirms. A rerun reuses the build's inputs; a trigger starts a new build with the latest inputs.
 */
sealed interface BuildCommand {
    val job: JobKey
    val title: String

    data class Trigger(override val job: JobKey) : BuildCommand {
        override val title get() = "Trigger New Build"
    }

    data class Rerun(val build: BuildKey) : BuildCommand {
        override val job get() = build.job
        override val title get() = "Rerun #${build.number} with Same Inputs"
    }

    data class Abort(val build: BuildKey) : BuildCommand {
        override val job get() = build.job
        override val title get() = "Abort #${build.number}"
    }
}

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
    /** Runs one confirmed [BuildCommand]; the result text says what the server did (e.g. "started #12.1"). */
    suspend fun run(command: BuildCommand): CiResult<String> =
        CiResult.Failure(FailureReason.UNKNOWN, "$displayName cannot start or abort builds.")

    suspend fun steps(build: BuildKey): StepsResult
    fun logs(build: BuildKey): LogStreamInfo
}

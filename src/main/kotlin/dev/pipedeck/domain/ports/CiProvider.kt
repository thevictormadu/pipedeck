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
 * The only changes PipeDeck makes to a CI server (owner decisions 74 and 83), each on an exact pipeline, job, build or
 * resource and only after the user confirms.
 */
sealed interface CiCommand {
    val pipeline: PipelineKey
    val title: String
}

/** A rerun reuses the build's inputs; a trigger starts a new build with the latest inputs. */
sealed interface BuildCommand : CiCommand {
    val job: JobKey
    override val pipeline: PipelineKey get() = job.pipeline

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

/** Pause or resume a pipeline or one job, check a resource now, or pin/unpin a resource version (decision 83). */
sealed interface PipelineCommand : CiCommand {
    data class SetPipelinePaused(override val pipeline: PipelineKey, val paused: Boolean) : PipelineCommand {
        override val title get() = if (paused) "Pause Pipeline" else "Unpause Pipeline"
    }

    data class SetJobPaused(val job: JobKey, val paused: Boolean) : PipelineCommand {
        override val pipeline get() = job.pipeline
        override val title get() = if (paused) "Pause Job" else "Unpause Job"
    }

    data class CheckResource(override val pipeline: PipelineKey, val resource: String) : PipelineCommand {
        override val title get() = "Check Resource"
    }

    /** Pins the version whose [versionKey] field equals [versionValue] (e.g. `ref` = a commit SHA); [label] is for display. */
    data class Pin(override val pipeline: PipelineKey, val resource: String, val versionKey: String, val versionValue: String, val label: String) : PipelineCommand {
        override val title get() = "Pin Version"
    }

    data class Unpin(override val pipeline: PipelineKey, val resource: String) : PipelineCommand {
        override val title get() = "Unpin Resource"
    }
}

interface CiProvider {
    val displayName: String
    val capabilities: ProviderCapabilities
    /** The signed-in user's name, once known. */
    val userName: String? get() = null

    suspend fun pipelines(): CiResult<List<PipelineSnapshot>>
    /** Pipelines (`provider|server|team|name`, all instances) whose details [pipelines] should load first, e.g. favourites. */
    fun prioritise(pipelineGroups: Set<String>) {}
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

    /**
     * The commits [build] used through Git-like inputs, most relevant first (decision 86). [jobInputs] maps input
     * names to resources; [linkedResource] is the resource the user linked to the project, ranked first.
     */
    suspend fun buildCommits(build: BuildKey, jobInputs: List<JobInput>, linkedResource: String?): CiResult<List<BuildCommit>> =
        CiResult.Failure(FailureReason.UNKNOWN, "$displayName does not report build inputs.")
    /** All resources of a pipeline with their last check and pin. */
    suspend fun resources(pipeline: PipelineKey): CiResult<List<ResourceSnapshot>> =
        CiResult.Failure(FailureReason.UNKNOWN, "$displayName does not list resources.")

    /** Detected versions of any resource type, newest first. */
    suspend fun versions(pipeline: PipelineKey, resource: String, limit: Int): CiResult<List<ResourceVersionInfo>> =
        CiResult.Failure(FailureReason.UNKNOWN, "$displayName does not list resource versions.")

    /** Runs one confirmed [CiCommand]; the result text says what the server did (e.g. "started #12.1"). */
    suspend fun run(command: CiCommand): CiResult<String> =
        CiResult.Failure(FailureReason.UNKNOWN, "$displayName cannot change pipelines.")

    suspend fun steps(build: BuildKey): StepsResult
    /** [timestamps]: prefix each line with its local time (`HH:MM:SS`), when the provider supports it. */
    fun logs(build: BuildKey, timestamps: Boolean = false): LogStreamInfo
}

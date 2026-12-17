package dev.pipedeck.domain.ports

import dev.pipedeck.domain.model.*
import kotlinx.coroutines.flow.Flow

sealed interface LogEvent {
    /** Arbitrary chunk; may end mid-line. */
    data class Chunk(val text: String) : LogEvent
    data object Completed : LogEvent
    data class Disconnected(val reason: String) : LogEvent
    data class Unavailable(val reason: String) : LogEvent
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
    suspend fun builds(job: JobKey, limit: Int): CiResult<List<BuildSummary>>
    suspend fun steps(build: BuildKey): StepsResult
    fun logs(build: BuildKey): LogStreamInfo
}

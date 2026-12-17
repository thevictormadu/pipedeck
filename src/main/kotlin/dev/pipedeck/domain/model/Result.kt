package dev.pipedeck.domain.model

import java.time.Instant

enum class FailureReason(val title: String) {
    CLI_MISSING("Fly CLI not found"),
    INCOMPATIBLE_CLI("Incompatible Fly version"),
    TARGET_MISSING("Target no longer exists"),
    AUTH_EXPIRED("Authentication expired"),
    UNAUTHORIZED("Not authorised"),
    OFFLINE("Server unreachable"),
    TIMEOUT("Request timed out"),
    UNKNOWN("Unexpected error"),
}

/** Never collapse auth/permission failures into an empty success. */
sealed interface CiResult<out T> {
    data class Success<T>(val data: T, val fetchedAt: Instant) : CiResult<T>
    data class Partial<T>(val data: T, val warnings: List<String>, val fetchedAt: Instant) : CiResult<T>
    /** [hint] is a command or instruction the user can copy and run themselves (e.g. `fly -t X login`). */
    data class Failure<T>(val reason: FailureReason, val message: String, val lastKnown: T? = null, val hint: String? = null) : CiResult<T>
}

sealed interface StepsResult {
    data class Available(val steps: List<StepSnapshot>, val observedAt: Instant) : StepsResult

    /** The provider cannot supply structured steps; full build logs remain available. */
    data class Unsupported(val reason: String) : StepsResult
    data class Unavailable(val reason: String) : StepsResult
}

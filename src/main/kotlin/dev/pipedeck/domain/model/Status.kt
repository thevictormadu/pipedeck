package dev.pipedeck.domain.model

enum class BuildStatus(val label: String) {
    PENDING("Pending"),
    RUNNING("Running"),
    SUCCEEDED("Succeeded"),
    FAILED("Failed"),
    ERRORED("Errored"),
    ABORTED("Aborted"),
    UNKNOWN("Unknown");

    val isActive: Boolean get() = this == PENDING || this == RUNNING
    val isCompleted: Boolean get() = this == SUCCEEDED || this == FAILED || this == ERRORED || this == ABORTED
    val isProblem: Boolean get() = this == FAILED || this == ERRORED
}

enum class StepStatus(val label: String) {
    PENDING("Pending"),
    RUNNING("Running"),
    SUCCEEDED("Succeeded"),
    FAILED("Failed"),
    ERRORED("Errored"),
    ABORTED("Aborted"),
    SKIPPED("Not run"),
    UNKNOWN("Unknown");

    val isProblem: Boolean get() = this == FAILED || this == ERRORED
}

/** Maps raw provider strings to our enums. Unrecognised values become UNKNOWN, never a guess. */
object StatusNormalizer {
    fun build(raw: String?): BuildStatus = when (raw?.trim()?.lowercase()) {
        "pending" -> BuildStatus.PENDING
        "started", "running" -> BuildStatus.RUNNING
        "succeeded" -> BuildStatus.SUCCEEDED
        "failed" -> BuildStatus.FAILED
        "errored" -> BuildStatus.ERRORED
        "aborted" -> BuildStatus.ABORTED
        else -> BuildStatus.UNKNOWN
    }

    fun step(raw: String?): StepStatus = when (raw?.trim()?.lowercase()) {
        "pending" -> StepStatus.PENDING
        "started", "running" -> StepStatus.RUNNING
        "succeeded" -> StepStatus.SUCCEEDED
        "failed" -> StepStatus.FAILED
        "errored" -> StepStatus.ERRORED
        "aborted" -> StepStatus.ABORTED
        "skipped" -> StepStatus.SKIPPED
        else -> StepStatus.UNKNOWN
    }
}

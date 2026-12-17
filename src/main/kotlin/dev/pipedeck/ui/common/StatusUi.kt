package dev.pipedeck.ui.common

import com.intellij.icons.AllIcons
import com.intellij.openapi.util.IconLoader
import com.intellij.util.ui.JBUI
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.StepStatus
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.Icon

/** Status is always conveyed by icon *and* text, never colour alone. */
object StatusUi {
    fun icon(s: BuildStatus): Icon = when (s) {
        BuildStatus.SUCCEEDED -> AllIcons.RunConfigurations.TestPassed
        BuildStatus.FAILED -> AllIcons.General.Error
        BuildStatus.ERRORED -> AllIcons.General.Error
        BuildStatus.ABORTED -> AllIcons.RunConfigurations.TestTerminated
        BuildStatus.RUNNING -> running
        BuildStatus.PENDING -> pending
        BuildStatus.UNKNOWN -> AllIcons.RunConfigurations.TestUnknown
    }

    fun icon(s: StepStatus): Icon = when (s) {
        StepStatus.SUCCEEDED -> AllIcons.RunConfigurations.TestPassed
        StepStatus.FAILED -> AllIcons.General.Error
        StepStatus.ERRORED -> AllIcons.General.Error
        StepStatus.ABORTED -> AllIcons.RunConfigurations.TestTerminated
        StepStatus.RUNNING -> running
        StepStatus.PENDING -> pending
        StepStatus.SKIPPED -> AllIcons.RunConfigurations.TestSkipped
        StepStatus.UNKNOWN -> AllIcons.RunConfigurations.TestUnknown
    }

    /** Concourse-style: amber clock for running (a static spinner would look stuck), grey dashed ring for pending. */
    val running: Icon get() = IconLoader.getIcon("/icons/running.svg", StatusUi::class.java)
    val pending: Icon get() = IconLoader.getIcon("/icons/pending.svg", StatusUi::class.java)
    val pipeDeckIcon: Icon get() = IconLoader.getIcon("/icons/pipedeck.svg", StatusUi::class.java)
    /** Outlined vs filled bell, so subscription state is carried by shape and not only by colour. */
    val bell: Icon get() = IconLoader.getIcon("/icons/bell.svg", StatusUi::class.java)
    val bellFilled: Icon get() = IconLoader.getIcon("/icons/bellFilled.svg", StatusUi::class.java)
    /** Own icon: the platform's AiIntentionBulb only exists from 2026.1. */
    val aiSummary: Icon get() = IconLoader.getIcon("/icons/aiSummary.svg", StatusUi::class.java)

    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val absolute = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z")
    private val timeOnly = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun relative(t: Instant, now: Instant = Instant.now()): String {
        val s = Duration.between(t, now).seconds
        return when {
            s < 0 -> "just now"
            s < 45 -> "just now"
            s < 3600 -> "${maxOf(1, s / 60)} min ago"
            s < 86_400 -> "${s / 3600} h ago"
            else -> "${s / 86_400} d ago"
        }
    }

    fun absolute(t: Instant): String = absolute.format(t.atZone(zone))
    fun clock(t: Instant): String = timeOnly.format(t.atZone(zone))

    fun duration(d: Duration?): String {
        if (d == null) return "unknown"
        val s = d.seconds
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "%dm%02ds".format(s / 60, s % 60)
            else -> "%dh%02dm".format(s / 3600, (s % 3600) / 60)
        }
    }

    fun gap() = JBUI.scale(6)
}

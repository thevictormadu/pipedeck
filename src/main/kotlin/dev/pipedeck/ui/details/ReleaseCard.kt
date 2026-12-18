package dev.pipedeck.ui.details

import com.intellij.icons.AllIcons
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.workload.*
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.infrastructure.kube.KubeAccess
import dev.pipedeck.ui.common.BadgeComponent
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.common.smallFont
import java.awt.BorderLayout
import java.awt.Component
import java.time.Instant
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Pieces of a Helm release link (decision 91) shown by the RUNTIME columns (decision 95): release-wide notices above its
 * members, and its Helm test pods with the ones Helm already deleted.
 */
internal object ReleaseCard {
    /** Release-wide problems: the release could not be read, or some resources could not. */
    fun notices(s: ReleaseSnapshot): List<JComponent> {
        val out = mutableListOf<JComponent>()
        s.failure?.let { out += WorkloadCard.notice(AllIcons.General.Error, "${it.kind.title}: ${it.message}") }
        for ((r, f) in s.unavailable) out += WorkloadCard.notice(AllIcons.General.Warning,
            "${r.label} could not be read${if (r in KubeAccess.REQUIRED) ", so pods are not shown" else ""}: ${f.kind.title.lowercase()}")
        return out
    }

    fun tests(s: ReleaseSnapshot, now: Instant, logs: (PodInfo) -> Unit, events: (PodInfo) -> Unit): List<JComponent> {
        val tests = s.tests ?: return emptyList()
        if (tests.isEmpty() && s.goneTests.isEmpty()) return emptyList()
        val out = mutableListOf<JComponent>(JBLabel("Helm tests").apply {
            font = smallFont().deriveFont(java.awt.Font.BOLD); foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.emptyTop(8)
            toolTipText = "Pods annotated helm.sh/hook: test. Helm usually deletes a test pod once it passes, so PipeDeck remembers the last ones it saw."
        })
        for (p in tests) {
            val c = p.app.firstOrNull { it.exitCode != null && it.exitCode != 0 } ?: p.app.firstOrNull()
            val text = listOfNotNull(
                p.name,
                phaseLabel(p.phase),
                c?.exitCode?.let { "exit $it" + (c.reason?.let { r -> " ($r)" } ?: "") },
                p.reason?.takeIf { c?.exitCode == null },
                p.finishedAt?.let { "finished ${StatusUi.clock(it)}" } ?: p.created?.let { "started ${StatusUi.relative(it, now)}" },
                p.labels["app.kubernetes.io/version"]?.let { "version $it" },
            ).joinToString("  ·  ")
            out += WorkloadCard.flow(
                JBLabel(text, phaseIcon(p.phase), JBLabel.LEFT),
                ActionLink("Logs") { logs(p) }.apply { font = smallFont() },
                ActionLink("Events") { events(p) }.apply { font = smallFont() },
            ).apply { border = JBUI.Borders.emptyTop(3) }
        }
        for (g in s.goneTests) {
            val phase = phaseLabel(g.pod.phase).lowercase()
            out += WorkloadCard.muted("${g.pod.name}: last seen $phase at ${StatusUi.clock(g.lastSeen)}, then deleted" +
                (if (g.pod.phase != "Failed") " (Helm deletes tests that pass)" else ""))
        }
        return out
    }

    private fun phaseLabel(phase: String) = when (phase) {
        "Succeeded" -> "Passed"
        "Failed" -> "Failed"
        "Running" -> "Running"
        "Pending" -> "Pending"
        else -> phase
    }

    private fun phaseIcon(phase: String) = when (phase) {
        "Succeeded" -> StatusUi.icon(BuildStatus.SUCCEEDED)
        "Failed" -> AllIcons.General.Error
        "Running" -> StatusUi.icon(BuildStatus.RUNNING)
        "Pending" -> StatusUi.icon(BuildStatus.PENDING)
        else -> StatusUi.icon(BuildStatus.UNKNOWN)
    }
}

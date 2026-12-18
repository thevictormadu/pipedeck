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

    fun tests(s: ReleaseSnapshot, now: Instant, logs: (PodInfo) -> Unit, events: (PodInfo) -> Unit, table: (() -> Unit)? = null): List<JComponent> {
        val tests = s.tests ?: return emptyList()
        if (tests.isEmpty() && s.goneTests.isEmpty()) return emptyList()
        val heading = JBLabel("HELM TESTS").apply {
            font = smallFont().deriveFont(java.awt.Font.BOLD); foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.emptyTop(8)
            toolTipText = "Pods annotated helm.sh/hook: test. Helm usually deletes a test pod once it passes, so PipeDeck remembers the last ones it saw."
        }
        val out = mutableListOf<JComponent>(if (table == null) heading else JPanel(java.awt.BorderLayout()).apply {
            isOpaque = false; alignmentX = 0f
            add(heading, java.awt.BorderLayout.WEST)
            add(JPanel(java.awt.BorderLayout()).apply {
                isOpaque = false; border = JBUI.Borders.emptyTop(8)
                add(com.intellij.ui.components.ActionLink("Open in table") { table() }.apply { font = smallFont(); toolTipText = "Helm test pods (current and remembered) in an editor tab" }, java.awt.BorderLayout.EAST)
            }, java.awt.BorderLayout.EAST)
        })
        // Same table as PODS: only the pod name shrinks (in the middle); the version is shown once when all tests share it.
        tests.mapNotNull { it.labels["app.kubernetes.io/version"] }.distinct().singleOrNull()?.let { out += WorkloadCard.muted("Version $it") }
        if (tests.isNotEmpty()) {
            val hint = UIUtil.getContextHelpForeground()
            fun small(t: String, color: java.awt.Color = hint) = JBLabel(t).apply { font = smallFont(); foreground = color }
            val grid = JPanel(dev.pipedeck.ui.common.ColumnsLayout(5, flexible = 0)).apply { isOpaque = false; alignmentX = 0f; border = JBUI.Borders.emptyTop(3) }
            listOf("Pod", "Result", "Exit", "Finished", "").forEach { grid.add(small(it).apply { font = font.deriveFont(java.awt.Font.BOLD) }) }
            for (p in tests) {
                val c = p.app.firstOrNull { it.exitCode != null && it.exitCode != 0 } ?: p.app.firstOrNull()
                val version = p.labels["app.kubernetes.io/version"]
                grid.add(dev.pipedeck.ui.common.MiddleText(p.name, phaseIcon(p.phase), color = UIUtil.getLabelForeground()).apply {
                    toolTipText = "<html><b>${WorkloadCard.esc(p.name)}</b>" + (version?.let { "<br>Version ${WorkloadCard.esc(it)}" } ?: "") +
                        (p.reason?.let { "<br>${WorkloadCard.esc(it)}" } ?: "") + "</html>"
                })
                grid.add(small(phaseLabel(p.phase), if (p.phase == "Failed") dev.pipedeck.ui.common.RowColors.failure else UIUtil.getLabelForeground()))
                grid.add(small(c?.exitCode?.let { "$it" + (c.reason?.let { r -> " ($r)" } ?: "") } ?: p.reason ?: "–"))
                grid.add(small(p.finishedAt?.let { StatusUi.clock(it) } ?: p.created?.let { "started ${StatusUi.relative(it, now)}" } ?: "–").apply {
                    p.finishedAt?.let { toolTipText = StatusUi.absolute(it) }
                })
                grid.add(WorkloadCard.flow(
                    ActionLink("Logs") { logs(p) }.apply { font = smallFont() },
                    ActionLink("Events") { events(p) }.apply { font = smallFont() },
                ))
            }
            out += grid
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

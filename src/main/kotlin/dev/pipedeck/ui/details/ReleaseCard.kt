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
 * A Helm release link (decision 91): one header with the release's overall health, then its running Deployments as
 * ordinary [WorkloadCard]s, the Deployments scaled to 0 folded into one line, and the Helm test pods with their last
 * known result.
 */
internal object ReleaseCard {
    class Actions(
        val refresh: () -> Unit,
        val more: (Component) -> Unit,
        val expanded: Boolean,
        val toggleExpanded: () -> Unit,
        val stubsExpanded: Boolean,
        val toggleStubs: () -> Unit,
        val watched: Boolean,
        val toggleWatched: () -> Unit,
        /** The card of one Deployment of the release. */
        val deployment: (WorkloadSnapshot) -> JComponent,
        val testLogs: (PodInfo) -> Unit,
        val testEvents: (PodInfo) -> Unit,
        val place: String? = null,
        val showName: Boolean = true,
    )

    fun build(b: WorkloadBinding, s: ReleaseSnapshot?, loading: Boolean, now: Instant, actions: Actions): JComponent {
        val card = JPanel(VerticalLayout(0)).apply { isOpaque = false; alignmentX = 0f; border = JBUI.Borders.empty(6, 0, 4, 0) }
        card.add(header(b, s, loading, now, actions))
        val body = JPanel(VerticalLayout(0)).apply { isOpaque = false; alignmentX = 0f; border = JBUI.Borders.emptyLeft(JBUI.scale(22)) }
        card.add(body)
        body.add(WorkloadCard.muted(listOfNotNull(
            s?.let { ReleaseRules.summary(it) } ?: if (loading) "Reading release…" else "Not observed yet",
            actions.place,
            b.job?.let { "job $it" },
            b.excluded.size.takeIf { it > 0 }?.let { "$it hidden" },
        ).joinToString("  ·  ")))
        if (s == null) return card
        s.failure?.let { body.add(WorkloadCard.notice(AllIcons.General.Error, "${it.kind.title}: ${it.message}")) }
        for ((r, f) in s.unavailable) body.add(WorkloadCard.notice(AllIcons.General.Warning,
            "${r.label} could not be read${if (r in KubeAccess.REQUIRED) ", so pods are not shown" else ""}: ${f.kind.title.lowercase()}"))
        val failed = s.tests.orEmpty().filter { it.phase == "Failed" }
        if (!actions.expanded) {
            if (failed.isNotEmpty()) body.add(WorkloadCard.notice(AllIcons.General.Error, "Helm test failed: ${failed.joinToString { it.name }}"))
            return card
        }
        s.active.forEach { body.add(actions.deployment(it)) }
        if (s.scaledDown.isNotEmpty()) {
            val names = s.scaledDown.joinToString { it.binding.name }
            body.add(ActionLink("${s.scaledDown.size} scaled to 0: $names") { actions.toggleStubs() }.apply {
                setIcon(if (actions.stubsExpanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight, false)
                font = smallFont(); border = JBUI.Borders.emptyTop(6)
                toolTipText = "Deployments of this release with 0 replicas, e.g. stubs that only run during tests. Not counted as unhealthy."
            })
            if (actions.stubsExpanded) s.scaledDown.forEach { body.add(actions.deployment(it)) }
        }
        tests(s, now, actions).forEach { body.add(it) }
        return card
    }

    private fun header(b: WorkloadBinding, s: ReleaseSnapshot?, loading: Boolean, now: Instant, actions: Actions): JPanel {
        val pill = BadgeComponent().apply { update(WorkloadCard.badge(s?.health ?: WorkloadHealth.UNKNOWN), false, false) }
        val chevron = WorkloadCard.icon(if (actions.expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight,
            if (actions.expanded) "Collapse" else "Expand") { actions.toggleExpanded() }
        val name = WorkloadCard.title(b.environment, b.name.takeIf { actions.showName }, "Helm release", "Links everything labelled ${b.releaseSelector}")
        val west = JPanel(BorderLayout(JBUI.scale(6), 0)).apply { isOpaque = false; add(WorkloadCard.flow(chevron, pill), BorderLayout.WEST); add(name, BorderLayout.CENTER) }
        val toggle = object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.button == java.awt.event.MouseEvent.BUTTON1) actions.toggleExpanded() }
        }
        for (c in listOf(west, pill, name) + name.components) { c.addMouseListener(toggle); c.cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR) }
        val observed = when {
            loading -> JBLabel(AnimatedIcon.Default.INSTANCE).apply { toolTipText = "Reading from the cluster…" }
            s != null -> JBLabel(StatusUi.relative(s.observedAt, now)).apply {
                font = smallFont(); foreground = UIUtil.getContextHelpForeground(); putClientProperty(WorkloadCard.OBSERVED, b.id)
                toolTipText = "Observed ${StatusUi.absolute(s.observedAt)} (read-only kubectl get)"
            }
            else -> null
        }
        val east = WorkloadCard.flow(*listOfNotNull<JComponent>(
            observed,
            WorkloadCard.icon(if (actions.watched) StatusUi.bellFilled else StatusUi.bell,
                if (actions.watched) "Health notifications on: click to stop" else "Notify me when a Deployment of this release changes health (reads it every minute)") { actions.toggleWatched() },
            WorkloadCard.icon(AllIcons.Actions.Refresh, "Refresh now (read-only)") { actions.refresh() },
            WorkloadCard.icon(AllIcons.Actions.More, "More actions") { actions.more(it) },
        ).toTypedArray())
        return JPanel(BorderLayout()).apply {
            isOpaque = false; alignmentX = 0f
            add(west, BorderLayout.CENTER)
            add(east, BorderLayout.EAST)
            toolTipText = "<html>Helm release <b>${WorkloadCard.esc(b.name)}</b>: everything labelled ${WorkloadCard.esc(b.releaseSelector)}" +
                "<br>Context ${WorkloadCard.esc(b.context)}<br>Namespace ${WorkloadCard.esc(b.namespace)}</html>"
        }
    }

    private fun tests(s: ReleaseSnapshot, now: Instant, actions: Actions): List<JComponent> {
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
                ActionLink("Logs") { actions.testLogs(p) }.apply { font = smallFont() },
                ActionLink("Events") { actions.testEvents(p) }.apply { font = smallFont() },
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

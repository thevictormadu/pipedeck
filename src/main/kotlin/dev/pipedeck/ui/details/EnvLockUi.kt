package dev.pipedeck.ui.details

import com.intellij.icons.AllIcons
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import dev.pipedeck.application.workload.EnvLock
import dev.pipedeck.application.workload.EnvLocks
import dev.pipedeck.application.workload.WorkloadRules
import dev.pipedeck.domain.model.BuildSummary
import java.time.Duration
import java.time.Instant
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Environment locks (decision 102): a Lease named after the release or Deployment that a pipeline holds while it tests
 * against this environment. Shown on the workload row and as a block above the members; read-only.
 */
internal object EnvLockUi {
    val ICON: javax.swing.Icon = AllIcons.Diff.Lock

    /** What the lock needs to be named: the build holding it, or why that is unknown. */
    data class Resolved(val lock: EnvLock, val holder: BuildSummary?, val deployedHere: Boolean, val commitsOff: Boolean)

    /** One short line for the workload row, or null when nothing holds a lock. */
    fun rowLine(locks: List<Resolved>, now: Instant): Pair<String, Boolean>? {
        val r = locks.firstOrNull { it.lock.holder != null } ?: return null
        val l = r.lock
        val held = (l.acquired ?: l.renewed)?.let { " · " + WorkloadRules.age(it, now) } ?: ""
        val who = r.holder?.let { EnvLocks.holderLabel(it) } ?: l.version
        val more = if (locks.count { it.lock.holder != null } > 1) " (+${locks.count { it.lock.holder != null } - 1})" else ""
        return if (l.stale(now)) "Lock not renewed · $who$more" to true else "Locked by $who$held$more" to false
    }

    fun block(r: Resolved, now: Instant, open: (BuildSummary) -> Unit, settings: () -> Unit): JComponent = JPanel(VerticalLayout(0)).apply {
        isOpaque = false
        border = JBUI.Borders.emptyBottom(4)
        val l = r.lock
        if (l.holder == null) {
            add(WorkloadCard.notice(ICON, "Environment lock free"))
            add(WorkloadCard.muted(listOfNotNull("Lease ${l.name}", l.renewed?.let { "last renewed ${WorkloadRules.age(it, now)} ago" }).joinToString(" · ")))
            return@apply
        }
        val title = "Locked by " + (r.holder?.let { EnvLocks.holderLabel(it) } ?: l.version)
        add(WorkloadCard.notice(ICON, title))
        r.holder?.let { b ->
            add(ActionLink("Open Build") { open(b) }.apply {
                font = JBUI.Fonts.smallFont(); border = JBUI.Borders.emptyLeft(20)
                toolTipText = "Open ${b.key.title} in its pipeline tab"
            })
        }
        val facts = listOfNotNull(
            "Lease ${l.name}",
            "holder ${l.holder}".takeIf { r.holder != null },
            "the version deployed here".takeIf { r.deployedHere },
            l.acquired?.let { "held ${WorkloadRules.age(it, now)}" },
            l.renewed?.let { "renewed ${WorkloadRules.age(it, now)} ago" },
        )
        add(WorkloadCard.muted(facts.joinToString(" · "), tooltip = WorkloadCard.esc("Holder identity ${l.holder}") +
            (l.durationSeconds?.let { "<br>Lease duration ${it}s" } ?: "")).apply { border = JBUI.Borders.empty(2, 20, 0, 0) })
        if (l.stale(now)) {
            val late = l.renewed?.let { Duration.between(it, now) }?.let { " for ${WorkloadRules.age(l.renewed, now)}" } ?: ""
            add(WorkloadCard.notice(AllIcons.General.Warning, "Not renewed$late (lease ${l.durationSeconds}s): the holder may have stopped without releasing it."))
        }
        if (r.holder == null) when {
            l.commit == null -> {}
            r.commitsOff -> add(ActionLink("Turn on build commits to name the build holding it") { settings() }.apply {
                font = JBUI.Fonts.smallFont(); border = JBUI.Borders.empty(2, 20, 0, 0)
            })
            else -> add(WorkloadCard.muted("No running build of this pipeline has commit ${l.commit!!.take(8)}.").apply { border = JBUI.Borders.empty(2, 20, 0, 0) })
        }
    }
}

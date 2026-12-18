package dev.pipedeck.ui.navigation

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.codeStyle.NameUtil
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.speedSearch.SpeedSearchUtil
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.toolwindow.PipeDeckNavigator
import javax.swing.JList

/** A pipeline, or one of its jobs, from the monitor's last known state (no Fly call). */
data class GotoTarget(val pipeline: PipelineKey, val job: String?, val status: BuildStatus, val paused: Boolean) {
    /** What the user types: `pipeline` or `pipeline/job`, instance variables included. */
    val text: String get() = pipeline.displayName + (job?.let { "/$it" } ?: "")

    fun open(project: Project) = PipeDeckNavigator.getInstance(project).openPipeline(pipeline, job, null)

    companion object {
        fun all(service: PipeDeckService): List<GotoTarget> = service.state.pipelines.flatMap { v ->
            listOf(GotoTarget(v.key, null, v.summary.primary, v.summary.paused)) +
                v.snapshot.jobs.map { j -> GotoTarget(v.key, j.key.name, j.latest?.status ?: BuildStatus.UNKNOWN, j.paused) }
        }

        /** Matches like Go to File: camel/word humps, `/` separated, anywhere in the text. */
        fun matching(targets: List<GotoTarget>, pattern: String): List<GotoTarget> {
            if (pattern.isBlank()) return targets
            val m = NameUtil.buildMatcher("*" + pattern.trim()).build()
            return targets.mapNotNull { t -> m.matchingDegree(t.text).takeIf { m.matches(t.text) }?.let { t to it } }
                .sortedWith(compareByDescending<Pair<GotoTarget, Int>> { it.second }.thenBy { it.first.job != null }.thenBy { it.first.text })
                .map { it.first }
        }
    }
}

internal class GotoTargetRenderer : ColoredListCellRenderer<Any>() {
    override fun customizeCellRenderer(list: JList<out Any>, value: Any?, index: Int, selected: Boolean, hasFocus: Boolean) {
        val t = value as? GotoTarget ?: return
        icon = StatusUi.icon(t.status)
        if (t.job == null) {
            append(t.pipeline.displayName, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
        } else {
            append(t.pipeline.displayName + "/", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            append(t.job)
        }
        append("  " + listOfNotNull(t.status.label.lowercase().takeIf { t.status != BuildStatus.UNKNOWN }, "paused".takeIf { t.paused }, t.pipeline.team)
            .joinToString(" · "), SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        SpeedSearchUtil.applySpeedSearchHighlighting(list, this, true, selected)
    }
}

/** Navigate › Concourse Pipeline or Job…: type to filter the known pipelines and jobs, Enter opens the detail tab. */
class GotoPipelineAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val service = PipeDeckService.getInstance(project)
        service.start()
        val targets = GotoTarget.all(service)
        if (targets.isEmpty()) {
            // Not loaded yet (or signed out): the tool window shows why and starts loading.
            PipeDeckNavigator.getInstance(project).showHome()
            return
        }
        createPopup(project, targets).showCenteredInCurrentWindow(project)
    }

    internal fun createPopup(project: Project, targets: List<GotoTarget>): JBPopup =
        JBPopupFactory.getInstance().createPopupChooserBuilder(targets)
            .setTitle("Go to Concourse Pipeline or Job")
            .setRenderer(GotoTargetRenderer())
            .setNamerForFiltering { it.text }
            .setFilterAlwaysVisible(true)
            .setVisibleRowCount(15)
            .setItemChosenCallback { it.open(project) }
            .createPopup()
}

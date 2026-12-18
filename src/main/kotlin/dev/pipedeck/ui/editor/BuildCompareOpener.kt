package dev.pipedeck.ui.editor

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import dev.pipedeck.application.logs.BuildCompare
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.domain.model.BuildSummary
import dev.pipedeck.domain.model.CiResult
import dev.pipedeck.domain.model.JobSnapshot
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** Opens two finished builds of a job side by side in the IDE's diff viewer (decision 104). Read-only. */
object BuildCompareOpener {
    /** [older] on the left, [newer] on the right. */
    fun open(project: Project, older: BuildSummary, newer: BuildSummary, job: JobSnapshot?) {
        val service = PipeDeckService.getInstance(project)
        val title = "Compare ${older.key.job.name} #${older.key.number} and #${newer.key.number}"
        object : Task.Backgroundable(project, "Reading logs of ${older.key.job.name} #${older.key.number} and #${newer.key.number}", true) {
            override fun run(indicator: ProgressIndicator) {
                val work = service.scope.async {
                    listOf(older, newer).map { b -> async { BuildCompare.fetch(service.provider, b) to commits(service, b, job) } }.awaitAll()
                }
                while (!work.isCompleted) {
                    if (indicator.isCanceled) { work.cancel(); return }
                    Thread.sleep(100)
                }
                val sides = runBlocking { work.await() }
                ApplicationManager.getApplication().invokeLater({ show(project, title, older, newer, sides) }, project.disposed)
            }
        }.queue()
    }

    /** Older of the two on the left. */
    fun compare(project: Project, a: BuildSummary, b: BuildSummary) {
        val (older, newer) = if ((a.key.number.toDoubleOrNull() ?: 0.0) <= (b.key.number.toDoubleOrNull() ?: 0.0)) a to b else b to a
        val job = PipeDeckService.getInstance(project).view(b.key.job.pipeline)?.snapshot?.jobs?.firstOrNull { it.key == b.key.job }
        open(project, older, newer, job)
    }

    /** A filterable list of [choices] to compare [target] with; the suggested baseline comes first. */
    fun choose(project: Project, target: BuildSummary, choices: List<BuildSummary>) {
        val base = BuildCompare.baseline(target, choices)
        val ordered = listOfNotNull(base) + choices.filter { it != base }
        if (ordered.isEmpty()) {
            NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck").createNotification(
                "No other finished build of ${target.key.job.name} to compare with", "", NotificationType.INFORMATION).notify(project)
            return
        }
        com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().createPopupChooserBuilder(ordered)
            .setTitle("Compare #${target.key.number} With")
            .setRenderer(com.intellij.ui.SimpleListCellRenderer.create { label, c, _ ->
                label.text = "#${c.key.number}  ${c.status.label.lowercase()}" +
                    (c.startedAt?.let { "  ·  ${dev.pipedeck.ui.common.StatusUi.relative(it, java.time.Instant.now())}" } ?: "") +
                    (if (c == base) "  ·  suggested" else "")
                label.icon = dev.pipedeck.ui.common.StatusUi.icon(c.status)
            })
            .setNamerForFiltering { "#${it.key.number} ${it.status.label}" }
            .setItemChosenCallback { compare(project, it, target) }
            .createPopup().showCenteredInCurrentWindow(project)
    }

    /** For the log tab: reads the job's recent builds, then [choose]. */
    fun chooseFromHistory(project: Project, target: BuildSummary) {
        val service = PipeDeckService.getInstance(project)
        service.scope.launch {
            val r = service.provider.builds(target.key.job, HISTORY)
            ApplicationManager.getApplication().invokeLater({
                when (r) {
                    is CiResult.Failure -> NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck").createNotification(
                        "Builds of ${target.key.job.name} could not be read", StringUtil.escapeXmlEntities(r.message), NotificationType.WARNING).notify(project)
                    is CiResult.Success -> choose(project, target, BuildCompare.choices(target, r.data))
                    is CiResult.Partial -> choose(project, target, BuildCompare.choices(target, r.data))
                }
            }, project.disposed)
        }
    }

    private const val HISTORY = 25

    private suspend fun commits(service: PipeDeckService, b: BuildSummary, job: JobSnapshot?) =
        service.cachedBuildCommits(b.key) ?: (service.buildCommits(b, job) as? CiResult.Success)?.data

    private fun show(project: Project, title: String, older: BuildSummary, newer: BuildSummary,
                     sides: List<Pair<BuildCompare.Log, List<dev.pipedeck.domain.model.BuildCommit>?>>) {
        val problems = sides.zip(listOf(older, newer)).mapNotNull { (s, b) -> s.first.problem?.let { "${b.key.title}: $it" } }
        if (sides.any { it.first.lines.isEmpty() && it.first.problem != null }) {
            NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck").createNotification(
                "Builds could not be compared", StringUtil.escapeXmlEntities(problems.joinToString("\n")), NotificationType.WARNING).notify(project)
            return
        }
        val factory = DiffContentFactory.getInstance()
        val (a, b) = sides.zip(listOf(older, newer)).map { (s, build) ->
            val text = BuildCompare.document(build, s.second, s.first.lines, s.first.truncated, mask = true) +
                (s.first.problem?.let { "\n# the log may be incomplete: $it\n" } ?: "")
            factory.create(project, text, PlainTextFileType.INSTANCE)
        }
        DiffManager.getInstance().showDiff(project, SimpleDiffRequest(title, a, b, BuildCompare.label(older), BuildCompare.label(newer)))
    }
}

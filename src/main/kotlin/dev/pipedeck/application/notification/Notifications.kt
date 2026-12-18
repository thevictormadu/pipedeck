package dev.pipedeck.application.notification

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import dev.pipedeck.application.inbox.InboxItem
import dev.pipedeck.application.settings.NotificationMode
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.ui.toolwindow.PipeDeckNavigator

object NotificationPolicy {
    fun shouldNotify(mode: NotificationMode, item: InboxItem): Boolean = when (mode) {
        NotificationMode.OFF -> false
        NotificationMode.FAILURES -> item.status == BuildStatus.FAILED || item.status == BuildStatus.ERRORED
        NotificationMode.ALL -> true
    }
}

/** One balloon: a single pipeline's changes, or (when many pipelines changed at once) a summary with no pipeline. */
data class NotificationBatch(val pipeline: dev.pipedeck.domain.model.PipelineKey?, val items: List<InboxItem>)

object NotificationCoalescer {
    const val MAX_BALLOONS = 3

    /** Groups one refresh's changes per pipeline, failures first; more than [MAX_BALLOONS] pipelines become one summary. */
    fun batches(items: List<InboxItem>): List<NotificationBatch> {
        if (items.isEmpty()) return emptyList()
        val groups = items.groupBy { it.pipeline.stableId }.values
            .map { g -> NotificationBatch(g.first().pipeline, g.sortedWith(compareBy<InboxItem> { !it.isFailure }.thenBy { it.jobName })) }
            .sortedWith(compareBy<NotificationBatch> { b -> b.items.none { it.isFailure } }.thenBy { it.pipeline!!.displayName })
        return if (groups.size > MAX_BALLOONS) listOf(NotificationBatch(null, items)) else groups
    }

    private val InboxItem.isFailure get() = status == BuildStatus.FAILED || status == BuildStatus.ERRORED
}

/**
 * Wording for builds related to the user's push (decision 54). Only EXACT evidence may say "your changes"; candidates
 * always say "possibly related" and why. Finished builds only, each at most once.
 */
object RelatedNotifications {
    fun due(related: List<dev.pipedeck.application.correlation.RelatedBuild>, done: Set<String>) =
        related.filter { it.build.status.isCompleted && it.build.key.stableId !in done }

    fun title(rb: dev.pipedeck.application.correlation.RelatedBuild): String {
        val what = "${rb.pipeline.displayName}: ${rb.build.key.title} ${rb.build.status.label.lowercase()}"
        return if (rb.confidence == dev.pipedeck.application.correlation.Confidence.EXACT) {
            if (rb.build.status == BuildStatus.SUCCEEDED) "Your changes built · $what" else "Build with your changes ${rb.build.status.label.lowercase()} · $what"
        } else "Possibly related to your push · $what"
    }

    fun content(rb: dev.pipedeck.application.correlation.RelatedBuild): String =
        if (rb.confidence == dev.pipedeck.application.correlation.Confidence.EXACT) "The CI provider reports this build used commit ${rb.track.short}."
        else "Started after Concourse detected ${rb.track.short} on ${rb.track.branch}. Fly does not report which commit a build used, so it may have built a different change."
}

object PipeDeckNotifier {
    private const val GROUP = "PipeDeck"

    /** One balloon per workload alert (PD-066), with the runtime section and the Deployment's events one click away. */
    fun notifyWorkload(project: Project, alert: dev.pipedeck.application.workload.WorkloadAlert, pipeline: dev.pipedeck.domain.model.PipelineKey?) {
        val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
        val b = alert.binding
        val esc = com.intellij.openapi.util.text.StringUtil::escapeXmlEntities
        // Cluster messages are untrusted text: escaped, never rendered as markup.
        val n = group.createNotification(esc(alert.title), esc(alert.content) + "<br>" + esc("${b.namespace} · ${b.context}"),
            if (alert.warning) NotificationType.WARNING else NotificationType.INFORMATION)
        pipeline?.let { key -> n.addAction(NotificationAction.createSimpleExpiring("Show runtime") { PipeDeckNavigator.getInstance(project).openPipeline(key) }) }
        if (alert.kind != dev.pipedeck.application.workload.WorkloadAlert.Kind.GONE) n.addAction(NotificationAction.createSimpleExpiring("Events") {
            dev.pipedeck.ui.editor.KubeEditorOpener.openEvents(project, dev.pipedeck.application.workload.EventScope.Deployment(b), pipeline)
        })
        n.notify(project)
    }

    /** One quiet balloon per automatic linking pass (decision 87), so the user knows where the links came from. */
    fun notifyAutoLinked(project: Project, made: List<String>) {
        val esc = com.intellij.openapi.util.text.StringUtil::escapeXmlEntities
        val list = made.take(5).joinToString("<br>") { esc(it) } + (if (made.size > 5) "<br>and ${made.size - 5} more" else "")
        NotificationGroupManager.getInstance().getNotificationGroup(GROUP).createNotification(
            "PipeDeck linked ${made.size} Deployment${if (made.size == 1) "" else "s"}",
            "Exact name matches in your namespaces:<br>$list<br>Remove any from the pipeline's RUNTIME ⋮ menu; PipeDeck will not link it again.",
            NotificationType.INFORMATION,
        ).notify(project)
    }

    fun notifyRelated(project: Project, items: List<dev.pipedeck.application.correlation.RelatedBuild>) {
        val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
        val nav = PipeDeckNavigator.getInstance(project)
        for (rb in items.take(NotificationCoalescer.MAX_BALLOONS)) {
            val type = if (rb.build.status.isProblem) NotificationType.WARNING else NotificationType.INFORMATION
            group.createNotification(RelatedNotifications.title(rb), RelatedNotifications.content(rb), type)
                .addAction(NotificationAction.createSimpleExpiring("View build") { nav.openPipeline(rb.pipeline, rb.build.key.job.name, rb.build.key.id) })
                .addAction(NotificationAction.createSimpleExpiring("View logs") { nav.openLogs(rb.build.key) })
                .notify(project)
        }
    }

    fun notify(project: Project, items: List<InboxItem>) {
        val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
        val nav = PipeDeckNavigator.getInstance(project)
        for (batch in NotificationCoalescer.batches(items)) {
            val failures = batch.items.count { it.status == BuildStatus.FAILED || it.status == BuildStatus.ERRORED }
            val type = if (failures > 0) NotificationType.WARNING else NotificationType.INFORMATION
            val pipeline = batch.pipeline
            if (pipeline == null) {
                val pipelines = batch.items.map { it.pipeline.stableId }.distinct().size
                val text = if (failures > 0) "$failures failed or errored in $pipelines subscribed pipelines." else "${batch.items.size} builds changed status in $pipelines subscribed pipelines."
                group.createNotification("PipeDeck", text, type)
                    .addAction(NotificationAction.createSimpleExpiring("Show pipelines") { nav.showHome() })
                    .notify(project)
                continue
            }
            val first = batch.items.first()
            val title = if (batch.items.size == 1) "${pipeline.displayName}: ${first.build.key.title} ${first.status.label.lowercase()}"
            else "${pipeline.displayName}: " + (if (failures > 0) "$failures jobs failed" else "${batch.items.size} jobs changed")
            val content = if (batch.items.size == 1) "Build status reported by the CI provider."
            else batch.items.joinToString(", ") { "${it.build.key.title} ${it.status.label.lowercase()}" }
            group.createNotification(title, content, type)
                .addAction(NotificationAction.createSimpleExpiring("View build") { nav.openPipeline(first.pipeline, first.jobName, first.build.key.id) })
                .addAction(NotificationAction.createSimpleExpiring("View logs") { nav.openLogs(first.build.key) })
                .notify(project)
        }
    }
}

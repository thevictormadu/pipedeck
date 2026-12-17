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

object PipeDeckNotifier {
    private const val GROUP = "PipeDeck"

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

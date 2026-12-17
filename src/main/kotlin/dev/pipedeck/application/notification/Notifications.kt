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

object PipeDeckNotifier {
    private const val GROUP = "PipeDeck"
    private const val MAX_INDIVIDUAL = 3

    fun notify(project: Project, items: List<InboxItem>) {
        val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
        val nav = PipeDeckNavigator.getInstance(project)
        if (items.size > MAX_INDIVIDUAL) {
            group.createNotification("PipeDeck", "${items.size} builds changed status.", NotificationType.INFORMATION)
                .addAction(NotificationAction.createSimpleExpiring("Show inbox") { nav.showHome() })
                .notify(project)
            return
        }
        for (item in items) {
            val type = if (item.status == BuildStatus.FAILED || item.status == BuildStatus.ERRORED) NotificationType.WARNING else NotificationType.INFORMATION
            val title = "${item.pipeline.displayName}: ${item.build.key.title} ${item.status.label.lowercase()}"
            group.createNotification(title, "Build status reported by the CI provider.", type)
                .addAction(NotificationAction.createSimpleExpiring("View build") { nav.openPipeline(item.pipeline, item.jobName, item.build.key.id) })
                .addAction(NotificationAction.createSimpleExpiring("View logs") { nav.openLogs(item.build.key) })
                .notify(project)
        }
    }
}

package dev.pipedeck.application.notification

import com.intellij.notification.Notification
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
            .map { g -> NotificationBatch(g.first().pipeline, order(g)) }
            .sortedWith(compareBy<NotificationBatch> { b -> b.items.none { it.isFailure } }.thenBy { it.pipeline!!.displayName })
        return if (groups.size > MAX_BALLOONS) listOf(NotificationBatch(null, items)) else groups
    }

    fun order(items: List<InboxItem>): List<InboxItem> = items.sortedWith(compareBy<InboxItem> { !it.isFailure }.thenBy { it.jobName })

    /** "web: 2 failed, 1 succeeded" style title for a pipeline balloon with several builds. */
    fun title(pipeline: String, items: List<InboxItem>): String {
        if (items.size == 1) return "$pipeline: ${items[0].build.key.title} ${items[0].status.label.lowercase()}"
        val counts = items.groupingBy { it.status }.eachCount().entries
            .sortedWith(compareBy<Map.Entry<BuildStatus, Int>> { !(it.key == BuildStatus.FAILED || it.key == BuildStatus.ERRORED) }.thenByDescending { it.value })
        if (counts.size == 1) return "$pipeline: ${items.size} jobs ${counts[0].key.label.lowercase()}"
        return "$pipeline: " + counts.joinToString(", ") { (s, n) -> "$n ${s.label.lowercase()}" }
    }

    /** Builds listed in a balloon, at most [MAX_LISTED]. */
    fun listing(items: List<InboxItem>): String =
        items.take(MAX_LISTED).joinToString(", ") { "${it.build.key.title} ${it.status.label.lowercase()}" } +
            if (items.size > MAX_LISTED) " and ${items.size - MAX_LISTED} more" else ""

    const val MAX_LISTED = 8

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

    /** Title for several related builds in one balloon; "your changes" only when every one is exact. */
    fun summaryTitle(all: List<dev.pipedeck.application.correlation.RelatedBuild>): String {
        val problems = all.count { it.build.status.isProblem }
        val exact = all.all { it.confidence == dev.pipedeck.application.correlation.Confidence.EXACT }
        val what = if (exact) "builds with your changes" else "builds related to your push"
        return "${all.size} $what finished" + if (problems > 0) " · $problems failed" else ""
    }
}

object PipeDeckNotifier {
    private const val GROUP = "PipeDeck"
    private val esc: (String) -> String = com.intellij.openapi.util.text.StringUtil::escapeXmlEntities

    /** Per project: the balloon showing for each pipeline / workload link, so later changes update it (decision 103). */
    private class Balloons {
        val builds = BalloonMerger<InboxItem, Notification>({ it.build.key.job.stableId }, { !it.isExpired })
        val workloads = BalloonMerger<dev.pipedeck.application.workload.WorkloadAlert, Notification>({ it.binding.id }, { !it.isExpired })
        val related = BalloonMerger<dev.pipedeck.application.correlation.RelatedBuild, Notification>({ it.build.key.stableId }, { !it.isExpired })
    }
    private val BALLOONS = com.intellij.openapi.util.Key.create<Balloons>("pipedeck.balloons")
    private fun balloons(project: Project): Balloons = project.getUserData(BALLOONS)
        ?: synchronized(this) { project.getUserData(BALLOONS) ?: Balloons().also { project.putUserData(BALLOONS, it) } }

    /** Shows [n] instead of [old] (expired first, so only the updated balloon stays in the list). */
    private fun replace(project: Project, old: Notification?, n: Notification): Notification {
        old?.expire()
        n.notify(project)
        return n
    }

    /**
     * Workload alerts (PD-066), one balloon per workload link: alerts of its Deployments within a few minutes update
     * the same balloon. The runtime section and the Deployment's events are one click away.
     */
    fun notifyWorkload(project: Project, alert: dev.pipedeck.application.workload.WorkloadAlert, pipeline: dev.pipedeck.domain.model.PipelineKey?) {
        val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
        val b = alert.binding
        val merger = balloons(project).workloads
        val key = b.linkId
        val (alerts, old) = merger.merge(key, listOf(alert), java.time.Instant.now())
        val warning = alerts.any { it.warning }
        // Cluster messages are untrusted text: escaped, never rendered as markup.
        val n = if (alerts.size == 1) group.createNotification(esc(alert.title), esc(alert.content) + "<br>" + esc("${b.namespace} · ${b.context}"),
            if (warning) NotificationType.WARNING else NotificationType.INFORMATION)
        else {
            val name = pipeline?.displayName ?: b.pipelineGroup.substringAfterLast('|')
            val ordered = alerts.sortedBy { !it.warning }
            group.createNotification(esc("$name: ${alerts.size} runtime changes in ${b.environment}"),
                ordered.joinToString("<br>") { esc(it.title.substringBeforeLast(" · ")) } + "<br>" + esc("${b.namespace} · ${b.context}"),
                if (warning) NotificationType.WARNING else NotificationType.INFORMATION)
        }
        pipeline?.let { k -> n.addAction(NotificationAction.createSimpleExpiring("Show runtime") { PipeDeckNavigator.getInstance(project).openPipeline(k) }) }
        val eventsFor = alerts.singleOrNull()?.takeIf { it.kind != dev.pipedeck.application.workload.WorkloadAlert.Kind.GONE }?.binding
        if (eventsFor != null) n.addAction(NotificationAction.createSimpleExpiring("Events") {
            dev.pipedeck.ui.editor.KubeEditorOpener.openEvents(project, dev.pipedeck.application.workload.EventScope.Deployment(eventsFor), pipeline)
        })
        merger.shown(key, replace(project, old, n))
    }

    /** One quiet balloon per automatic linking pass (decision 87), so the user knows where the links came from. */
    fun notifyAutoLinked(project: Project, made: List<String>) {
        val list = made.take(5).joinToString("<br>") { esc(it) } + (if (made.size > 5) "<br>and ${made.size - 5} more" else "")
        NotificationGroupManager.getInstance().getNotificationGroup(GROUP).createNotification(
            "PipeDeck linked ${made.size} Deployment${if (made.size == 1) "" else "s"}",
            "Exact name matches in your namespaces:<br>$list<br>Remove any from the pipeline's RUNTIME ⋮ menu; PipeDeck will not link it again.",
            NotificationType.INFORMATION,
        ).notify(project)
    }

    /** Builds related to the user's push: one balloon, updated while more of them finish. */
    fun notifyRelated(project: Project, items: List<dev.pipedeck.application.correlation.RelatedBuild>) {
        val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
        val nav = PipeDeckNavigator.getInstance(project)
        val merger = balloons(project).related
        val (all, old) = merger.merge("related", items, java.time.Instant.now())
        val rb = all.sortedBy { !it.build.status.isProblem }.first()
        val type = if (all.any { it.build.status.isProblem }) NotificationType.WARNING else NotificationType.INFORMATION
        val n = if (all.size == 1) group.createNotification(RelatedNotifications.title(rb), RelatedNotifications.content(rb), type)
        else group.createNotification(RelatedNotifications.summaryTitle(all),
            all.take(NotificationCoalescer.MAX_LISTED).joinToString("<br>") { esc(RelatedNotifications.title(it)) } +
                (if (all.size > NotificationCoalescer.MAX_LISTED) "<br>and ${all.size - NotificationCoalescer.MAX_LISTED} more" else ""), type)
        n.addAction(NotificationAction.createSimpleExpiring(if (all.size == 1) "View build" else "View ${rb.build.key.title}") { nav.openPipeline(rb.pipeline, rb.build.key.job.name, rb.build.key.id) })
            .addAction(NotificationAction.createSimpleExpiring("View logs") { nav.openLogs(rb.build.key) })
        merger.shown("related", replace(project, old, n))
    }

    /** Build status changes: one balloon per pipeline, updated while its jobs keep finishing (decisions 42, 103). */
    fun notify(project: Project, items: List<InboxItem>) {
        val group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
        val nav = PipeDeckNavigator.getInstance(project)
        val merger = balloons(project).builds
        val now = java.time.Instant.now()
        for (batch in NotificationCoalescer.batches(items)) {
            val pipeline = batch.pipeline
            val key = pipeline?.stableId ?: "*"
            val (merged, old) = merger.merge(key, batch.items, now)
            val all = NotificationCoalescer.order(merged)
            val failures = all.count { it.status == BuildStatus.FAILED || it.status == BuildStatus.ERRORED }
            val type = if (failures > 0) NotificationType.WARNING else NotificationType.INFORMATION
            if (pipeline == null) {
                val pipelines = all.map { it.pipeline.stableId }.distinct().size
                val text = if (failures > 0) "$failures failed or errored in $pipelines subscribed pipelines." else "${all.size} builds changed status in $pipelines subscribed pipelines."
                val n = group.createNotification("PipeDeck", text, type)
                    .addAction(NotificationAction.createSimpleExpiring("Show pipelines") { nav.showHome() })
                merger.shown(key, replace(project, old, n))
                continue
            }
            val first = all.first()
            val content = if (all.size == 1) "Build status reported by the CI provider." else esc(NotificationCoalescer.listing(all))
            val n = group.createNotification(esc(NotificationCoalescer.title(pipeline.displayName, all)), content, type)
                .addAction(NotificationAction.createSimpleExpiring("View build") { nav.openPipeline(first.pipeline, first.jobName, first.build.key.id) })
                .addAction(NotificationAction.createSimpleExpiring("View logs") { nav.openLogs(first.build.key) })
            merger.shown(key, replace(project, old, n))
        }
    }
}

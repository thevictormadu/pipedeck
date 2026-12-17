package dev.pipedeck.ui.ai

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import dev.pipedeck.application.ai.AiRequest
import dev.pipedeck.application.ai.AiSource
import dev.pipedeck.application.logs.LogSessionManager
import dev.pipedeck.application.logs.LogStreamKey
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.workload.EventScope
import dev.pipedeck.application.workload.KubeEventInfo
import dev.pipedeck.domain.model.BuildKey
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.editor.KubeEventsFile
import dev.pipedeck.ui.editor.KubeLogFile
import dev.pipedeck.ui.editor.LogEditorOpener
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The "Summarise with AI" entry points (decision 76); all hidden while the feature is off. */
object AiEntryPoints {
    const val TEXT = "Summarise with AI"
    val ICON = AllIcons.Actions.AiIntentionBulb
    private const val LOG_WAIT_MS = 90_000L

    /** Toolbar action for a log or events tab; disabled while there is nothing to send. */
    fun toolbarAction(description: String, hasText: () -> Boolean, run: () -> Unit): AnAction =
        action(TEXT, description, ICON, enabled = hasText, visible = { AiSummaryOpener.enabled() }) { run() }

    fun buildSource(build: BuildKey, status: BuildStatus?): AiSource.Build {
        val p = build.job.pipeline
        val vars = p.instanceVars.entries.joinToString(", ") { "${it.key}=${it.value}" }
        return AiSource.Build("${p.name} › ${build.title}", listOfNotNull(
            "Team" to p.team, "Pipeline" to p.name, (if (vars.isNotEmpty()) "Instance vars" to vars else null),
            "Job" to build.job.name, "Build" to "#${build.number}", status?.let { "Status" to it.label },
        ))
    }

    fun summariseBuildLog(project: Project, build: BuildKey, status: BuildStatus?, lines: () -> List<String>) {
        val source = buildSource(build, status)
        AiSummaryOpener.summarise(project, "build|${build.stableId}", build.title) { AiRequest.prepare(source, lines()) }
    }

    /** From a failed build row: opens its log (so the user sees the source), waits until it has fully loaded, then summarises. */
    fun summariseFinishedBuild(project: Project, build: BuildKey, status: BuildStatus) {
        if (!AiSummaryOpener.enabled()) return
        LogEditorOpener.open(project, build)
        val manager = LogSessionManager.getInstance(project)
        PipeDeckService.getInstance(project).scope.launch {
            val session = withTimeoutOrNull(LOG_WAIT_MS) {
                while (true) {
                    val s = manager.session(LogStreamKey(build))
                    if (s != null && !s.state.active) return@withTimeoutOrNull s
                    delay(250)
                }
                @Suppress("UNREACHABLE_CODE") null
            }
            ApplicationManager.getApplication().invokeLater({
                if (session == null) NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck").createNotification(
                    "Log of ${build.title} is still loading",
                    "Use $TEXT in the log tab once it has loaded.", NotificationType.INFORMATION).notify(project)
                else summariseBuildLog(project, build, status) { session.buffer.snapshot() }
            }, project.disposed)
        }
    }

    fun summarisePodLog(project: Project, file: KubeLogFile, lines: () -> List<String>) {
        val k = file.key
        val b = file.binding
        val source = AiSource.PodLog(
            if (k.allPods) "${b.name} (all pods)" else "${k.pod} / ${k.container}" + if (k.previous) " (previous)" else "",
            listOfNotNull(
                "Kubernetes context" to k.context, "Namespace" to k.namespace, "Deployment" to b.name,
                (if (k.allPods) "Pods" to "all pods of the deployment" else "Pod" to k.pod),
                "Container" to k.container, (if (k.previous) "Log" to "previous (crashed) container instance" else null),
            ),
        )
        AiSummaryOpener.summarise(project, "pod|${k}", source.title) { AiRequest.prepare(source, lines()) }
    }

    fun summariseEvents(project: Project, file: KubeEventsFile, events: () -> List<KubeEventInfo>) {
        val scope = file.scope
        val b = scope.binding
        val source = AiSource.Events("${scope.title} events", listOfNotNull(
            "Kubernetes context" to b.context, "Namespace" to b.namespace, "Deployment" to b.name,
            (scope as? EventScope.Pod)?.let { "Pod" to it.pod },
        ))
        AiSummaryOpener.summarise(project, "events|${b.context}|${b.namespace}|${scope.title}", source.title) {
            AiRequest.prepareEvents(source, events())
        }
    }
}

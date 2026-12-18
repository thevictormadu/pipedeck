package dev.pipedeck.ui.editor

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import dev.pipedeck.application.logs.LogSession
import dev.pipedeck.application.logs.LogSessionManager
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.workload.EventScope
import dev.pipedeck.application.workload.PodInfo
import dev.pipedeck.application.workload.WorkloadBinding
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.domain.ports.LogMode
import dev.pipedeck.domain.ports.LogStreamInfo
import dev.pipedeck.infrastructure.kube.KubeLogRequest
import java.beans.PropertyChangeListener
import javax.swing.JComponent

/**
 * Exact identity of a pod container log: context, namespace, pod (name and UID), container, current or previous instance.
 * With [selector] set it is the merged log of a Deployment's pods ([pod] then holds the Deployment name, [podUid] is empty).
 */
data class KubeLogKey(
    val context: String,
    val namespace: String,
    val pod: String,
    val podUid: String,
    val container: String,
    val previous: Boolean,
    val selector: String? = null,
) {
    val allPods: Boolean get() = selector != null
}

class KubeLogFile(
    val key: KubeLogKey,
    val binding: WorkloadBinding,
    val pipeline: PipelineKey?,
    /** App containers of the pod when the tab was opened, for switching (each is its own tab). */
    val containers: List<String>,
    override val title: String,
    override val scopeText: String,
) : LightVirtualFile(title, PlainTextFileType.INSTANCE, ""), PipeDeckTabFile {
    /** Display option, not identity: changing it reloads the same stream with `--timestamps`. */
    @Volatile var timestamps = false
    /** All-pods mode: how many pods kubectl may stream at once (set from the latest observation on each (re)connect). */
    @Volatile var podCount = 1

    init { isWritable = false }

    val tail: Int get() = if (key.allPods) ALL_PODS_TAIL else TAIL

    fun request(): KubeLogRequest = KubeLogRequest(key.pod, key.container, previous = key.previous, follow = !key.previous, tail = tail,
        timestamps = timestamps, selector = key.selector, maxRequests = podCount.coerceIn(MIN_STREAMS, MAX_STREAMS))

    companion object {
        const val TAIL = 1_000
        /** Per pod, so a 3-replica Deployment shows up to 900 recent lines. */
        const val ALL_PODS_TAIL = 300
        /** kubectl's default concurrency; the upper bound keeps a large Deployment from opening dozens of streams. */
        const val MIN_STREAMS = 5
        const val MAX_STREAMS = 20
    }
}

class KubeEventsFile(
    val scope: EventScope,
    val pipeline: PipelineKey?,
    override val title: String,
    override val scopeText: String,
) : LightVirtualFile(title, PlainTextFileType.INSTANCE, ""), PipeDeckTabFile {
    init { isWritable = false }
}

/** Pods tab identity (decision 99): one per Deployment member of a link, or the Helm tests of a release link ([member] null). */
data class KubePodsKey(val linkId: String, val member: String?)

class KubePodsFile(
    val key: KubePodsKey,
    val link: WorkloadBinding,
    /** The Deployment whose pods are shown (a release member or the link itself); for Helm tests, the release link. */
    val binding: WorkloadBinding,
    val pipeline: PipelineKey?,
    override val title: String,
    override val scopeText: String,
) : LightVirtualFile(title, PlainTextFileType.INSTANCE, ""), PipeDeckTabFile {
    val tests: Boolean get() = key.member == null

    init { isWritable = false }
}

/** One tab per exact identity: reopening focuses the existing tab and starts no second process. */
@Service(Service.Level.PROJECT)
class KubeFileRegistry {
    private val files = HashMap<Any, LightVirtualFile>()

    @Synchronized fun get(key: Any) = files[key]
    @Synchronized fun put(key: Any, f: LightVirtualFile) { files[key] = f }
    @Synchronized fun remove(key: Any) { files.remove(key) }

    companion object {
        fun getInstance(project: Project): KubeFileRegistry = project.getService(KubeFileRegistry::class.java)
    }
}

object KubeEditorOpener {
    fun openLogs(project: Project, binding: WorkloadBinding, pipeline: PipelineKey?, pod: PodInfo, container: String, previous: Boolean) =
        openLogs(project, binding, pipeline, pod.name, pod.uid, pod.app.map { it.name }, container, previous)

    fun openLogs(
        project: Project, binding: WorkloadBinding, pipeline: PipelineKey?, pod: String, podUid: String, containers: List<String>,
        container: String, previous: Boolean,
    ) {
        val key = KubeLogKey(binding.context, binding.namespace, pod, podUid, container, previous)
        val registry = KubeFileRegistry.getInstance(project)
        registry.get(key)?.let { com.intellij.openapi.fileEditor.OpenFileDescriptor(project, it).navigate(true); return }
        val service = PipeDeckService.getInstance(project)
        val title = "$pod · $container" + if (previous) " · previous" else ""
        val scope = "${binding.context} / ${binding.namespace} › pod $pod (uid ${podUid.take(8)}…) › container $container › " +
            (if (previous) "previous instance" else "current instance, live") + " · ${binding.environment} ${binding.name}"
        val file = KubeLogFile(key, binding, pipeline, containers, title, scope)
        val manager = LogSessionManager.getInstance(project)
        val session = manager.getOrCreate(key) { lines ->
            LogSession(key, title, {
                val r = file.request()
                LogStreamInfo(if (r.follow) LogMode.LIVE else LogMode.HISTORICAL, service.kubectl.logs(binding.scope, r))
            }, service.scope, lines, retryDelaysMs = emptyList())
        }
        if (session == null) {
            NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck")
                .createNotification("Too many active log streams", "Stop or close another live log tab first.", NotificationType.WARNING)
                .notify(project)
            return
        }
        registry.put(key, file)
        com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file).navigate(true)
    }

    /**
     * The [container] (the link's default, else each pod's first app container) of every pod matching the Deployment's
     * selector, merged and prefixed by pod. kubectl reads the pods present when the stream starts; Reconnect re-reads them.
     * Refused when the selector uses matchExpressions, since the labels alone could match other pods.
     */
    fun openDeploymentLogs(project: Project, binding: WorkloadBinding, pipeline: PipelineKey?, snapshot: dev.pipedeck.application.workload.WorkloadSnapshot?) {
        val d = snapshot?.deployment
        val selector = d?.takeIf { !it.selectorHasExpressions }?.let { dev.pipedeck.infrastructure.kube.KubeScope.selector(it.selector) }
        val pods = snapshot?.pods.orEmpty().filter { !it.deleting }
        val container = binding.container ?: pods.firstNotNullOfOrNull { it.app.firstOrNull()?.name }
        val problem = when {
            d == null -> "The Deployment has not been read yet. Refresh it and try again."
            selector == null -> "This Deployment's selector uses expressions, so PipeDeck cannot read all its pods safely. Open logs per pod instead."
            pods.isEmpty() -> "${binding.name} has no running pods."
            container == null -> "No container found in the pods of ${binding.name}."
            else -> null
        }
        if (problem != null) {
            NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck")
                .createNotification("Logs of all pods could not be read", problem, NotificationType.INFORMATION).notify(project)
            return
        }
        val key = KubeLogKey(binding.context, binding.namespace, binding.name, "", container!!, previous = false, selector = selector)
        val registry = KubeFileRegistry.getInstance(project)
        registry.get(key)?.let { com.intellij.openapi.fileEditor.OpenFileDescriptor(project, it).navigate(true); return }
        val service = PipeDeckService.getInstance(project)
        val title = "${binding.name} · all pods"
        val scopeText = "${binding.context} / ${binding.namespace} › Deployment ${binding.name} › pods matching $selector › container $container › live · ${binding.environment}"
        val file = KubeLogFile(key, binding, pipeline, listOf(container), title, scopeText)
        val manager = LogSessionManager.getInstance(project)
        val session = manager.getOrCreate(key) { lines ->
            LogSession(key, title, {
                file.podCount = service.workloads.snapshot(binding.id)?.pods?.count { !it.deleting } ?: pods.size
                LogStreamInfo(LogMode.LIVE, service.kubectl.logs(binding.scope, file.request()))
            }, service.scope, lines, retryDelaysMs = emptyList())
        }
        if (session == null) {
            NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck")
                .createNotification("Too many active log streams", "Stop or close another live log tab first.", NotificationType.WARNING)
                .notify(project)
            return
        }
        registry.put(key, file)
        com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file).navigate(true)
    }

    /** Pods of [member] (a Deployment of [link], or [link] itself), or with [member] null the Helm tests of release [link]. */
    fun openPods(project: Project, link: WorkloadBinding, member: WorkloadBinding?, pipeline: PipelineKey?) {
        val key = KubePodsKey(link.id, member?.id)
        val registry = KubeFileRegistry.getInstance(project)
        registry.get(key)?.let { com.intellij.openapi.fileEditor.OpenFileDescriptor(project, it).navigate(true); return }
        val b = member ?: link
        val title = if (member == null) "Helm tests · ${link.name}" else "Pods · ${b.name}"
        val text = "${b.context} / ${b.namespace} › " + (if (member == null) "Helm release ${link.name} › test pods" else "Deployment ${b.name} › pods") +
            " · ${link.environment}"
        val file = KubePodsFile(key, link, b, pipeline, title, text)
        registry.put(key, file)
        com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file).navigate(true)
    }

    fun openEvents(project: Project, scope: EventScope, pipeline: PipelineKey?) {
        val registry = KubeFileRegistry.getInstance(project)
        registry.get(scope)?.let { com.intellij.openapi.fileEditor.OpenFileDescriptor(project, it).navigate(true); return }
        val b = scope.binding
        val title = "Events · " + when (scope) { is EventScope.Deployment -> b.name; is EventScope.Pod -> scope.pod }
        val text = "${b.context} / ${b.namespace} › ${scope.title}" +
            (if (scope is EventScope.Deployment) " (with its ReplicaSets and current pods)" else "") + " · ${b.environment}"
        val file = KubeEventsFile(scope, pipeline, title, text)
        registry.put(scope, file)
        com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file).navigate(true)
    }
}

/** A ConfigMap read once into a read-only YAML tab (owner decision 71). Identity: context, namespace, name. */
data class KubeConfigMapKey(val context: String, val namespace: String, val name: String, val secret: Boolean = false)

object KubeConfigMapOpener {
    /** Reads [name] (a ConfigMap, or a Secret with [secret]) in the background, then shows it in a read-only YAML tab; reopening reads it again. */
    fun open(project: Project, binding: WorkloadBinding, name: String, usages: List<String>, secret: Boolean = false) {
        val kind = if (secret) "Secret" else "ConfigMap"
        val service = PipeDeckService.getInstance(project)
        object : com.intellij.openapi.progress.Task.Backgroundable(project, "Reading $kind $name", true) {
            override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                val r = com.intellij.openapi.progress.runBlockingCancellable {
                    dev.pipedeck.application.workload.WorkloadConfigMaps.load(service.kubectl, binding.scope, name, secret)
                }
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater({ show(project, binding, name, usages, secret, r) }, project.disposed)
            }
        }.queue()
    }

    private fun show(
        project: Project, binding: WorkloadBinding, name: String, usages: List<String>, secret: Boolean,
        r: dev.pipedeck.infrastructure.kube.KubeCall<dev.pipedeck.application.workload.ConfigMapData>,
    ) {
        val cm = when (r) {
            is dev.pipedeck.infrastructure.kube.KubeCall.Failed -> {
                NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck").createNotification(
                    "${if (secret) "Secret" else "ConfigMap"} $name could not be read",
                    com.intellij.openapi.util.text.StringUtil.escapeXmlEntities("${r.failure.kind.title}: ${r.failure.message}"), NotificationType.WARNING,
                ).notify(project)
                return
            }
            is dev.pipedeck.infrastructure.kube.KubeCall.Ok -> r.value
        }
        val key = KubeConfigMapKey(binding.context, binding.namespace, name, secret)
        val registry = KubeFileRegistry.getInstance(project)
        val manager = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
        registry.get(key)?.let { manager.closeFile(it) }
        val type = com.intellij.openapi.fileTypes.FileTypeManager.getInstance().getFileTypeByExtension("yaml")
            .takeUnless { it is com.intellij.openapi.fileTypes.UnknownFileType } ?: PlainTextFileType.INSTANCE
        val text = dev.pipedeck.application.workload.WorkloadConfigMaps.render(cm, binding.scope, java.time.Instant.now(), usages)
        val file = LightVirtualFile(if (secret) "$name.secret.yaml" else "$name.configmap.yaml", type, text).apply { isWritable = false }
        registry.put(key, file)
        com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file).navigate(true)
    }
}

class KubeEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is KubeLogFile || file is KubeEventsFile || file is KubePodsFile

    override fun createEditor(project: Project, file: VirtualFile): FileEditor = when (file) {
        is KubeLogFile -> KubeLogEditor(project, file)
        is KubePodsFile -> KubePodsEditor(project, file)
        else -> KubeEventsEditor(project, file as KubeEventsFile)
    }

    override fun getEditorTypeId() = "pipedeck-kube"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

private abstract class SimpleEditor(private val vFile: VirtualFile, private val editorName: String) : UserDataHolderBase(), FileEditor {
    override fun getName() = editorName
    override fun getFile(): VirtualFile = vFile
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
}

/** Read-only pod log tab. Closing it stops the local `kubectl logs` process only. */
private class KubeLogEditor(private val project: Project, private val vFile: KubeLogFile) : SimpleEditor(vFile, "PipeDeck Pod Log"), Disposable {
    private val manager = LogSessionManager.getInstance(project)
    private val panel: KubeLogPanel

    init {
        manager.attach(vFile.key)
        val session = manager.session(vFile.key) ?: error("Log session missing for ${vFile.name}")
        panel = KubeLogPanel(project, vFile, session)
        Disposer.register(this, panel)
    }

    override fun getComponent(): JComponent = panel.component
    override fun getPreferredFocusedComponent(): JComponent = panel.preferredFocus

    override fun dispose() {
        if (manager.release(vFile.key)) KubeFileRegistry.getInstance(project).remove(vFile.key)
    }
}

private class KubeEventsEditor(private val project: Project, private val vFile: KubeEventsFile) : SimpleEditor(vFile, "PipeDeck Events"), Disposable {
    private val panel = KubeEventsPanel(project, vFile)

    init { Disposer.register(this, panel) }

    override fun getComponent(): JComponent = panel.component
    override fun getPreferredFocusedComponent(): JComponent = panel.preferredFocus

    override fun dispose() {
        KubeFileRegistry.getInstance(project).remove(vFile.scope)
    }
}

private class KubePodsEditor(private val project: Project, private val vFile: KubePodsFile) : SimpleEditor(vFile, "PipeDeck Pods"), Disposable {
    private val panel = KubePodsPanel(project, vFile)

    init { Disposer.register(this, panel) }

    override fun getComponent(): JComponent = panel.component
    override fun getPreferredFocusedComponent(): JComponent = panel.preferredFocus

    override fun dispose() {
        KubeFileRegistry.getInstance(project).remove(vFile.key)
    }
}

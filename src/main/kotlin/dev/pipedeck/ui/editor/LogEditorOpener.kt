package dev.pipedeck.ui.editor

import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.testFramework.LightVirtualFile
import dev.pipedeck.application.logs.LogSessionManager
import dev.pipedeck.application.logs.LogStreamKey
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.domain.model.BuildKey

/** A PipeDeck main-editor tab: readable [title], full identity in [scopeText] (tooltip). */
interface PipeDeckTabFile {
    val title: String
    val scopeText: String
}

/** Virtual file standing for one exact log stream. Equality is by stream identity. */
class LogVirtualFile(val key: LogStreamKey, override val title: String, override val scopeText: String) :
    LightVirtualFile(title, PlainTextFileType.INSTANCE, ""), PipeDeckTabFile {
    init {
        isWritable = false
    }
}

/** One virtual file per stream, so reopening the same stream focuses the existing tab and starts no second process. */
@Service(Service.Level.PROJECT)
class LogFileRegistry {
    private val files = HashMap<LogStreamKey, LogVirtualFile>()

    @Synchronized fun get(key: LogStreamKey) = files[key]
    @Synchronized fun put(f: LogVirtualFile) { files[f.key] = f }
    @Synchronized fun remove(key: LogStreamKey) { files.remove(key) }
}

object LogEditorOpener {
    fun open(project: Project, build: BuildKey) {
        val key = LogStreamKey(build)
        val registry = project.getService(LogFileRegistry::class.java)
        val manager = LogSessionManager.getInstance(project)
        val existing = registry.get(key)
        if (existing != null) {
            FileEditorManager.getInstance(project).openFile(existing, true)
            return
        }
        val title = "${build.title} · Logs"
        if (manager.getOrCreate(key, title) == null) {
            com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck")
                .createNotification("Too many active log streams", "Stop or close another live log tab first.", com.intellij.notification.NotificationType.WARNING)
                .notify(project)
            return
        }
        val p = build.job.pipeline
        val scope = build.checkedResource?.let { "${p.team} › ${p.displayName} › resource $it › check build (id ${build.id})" }
            ?: "${p.team} › ${p.displayName} › ${build.job.name} › build #${build.number} (id ${build.id})"
        val file = LogVirtualFile(key, title, scope)
        registry.put(file)
        FileEditorManager.getInstance(project).openFile(file, true)
        PipeDeckService.getInstance(project) // ensure the monitor is running
    }
}

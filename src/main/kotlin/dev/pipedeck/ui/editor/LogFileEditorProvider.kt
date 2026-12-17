package dev.pipedeck.ui.editor

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.*
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import dev.pipedeck.application.logs.LogSessionManager
import java.beans.PropertyChangeListener
import javax.swing.JComponent

class LogFileEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is LogVirtualFile

    override fun createEditor(project: Project, file: VirtualFile): FileEditor = LogFileEditor(project, file as LogVirtualFile)

    override fun getEditorTypeId() = "pipedeck-log"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/** Read-only log tab in the main editor area. Closing it stops the local stream. */
class LogFileEditor(private val project: Project, private val vFile: LogVirtualFile) : UserDataHolderBase(), FileEditor {
    private val manager = LogSessionManager.getInstance(project)
    private val panel: LogEditorPanel

    init {
        manager.attach(vFile.key)
        val session = manager.session(vFile.key) ?: error("Log session missing for ${vFile.name}")
        panel = LogEditorPanel(project, vFile, session)
        // The panel's listeners are its Disposer children, so it must be disposed through the Disposer tree.
        com.intellij.openapi.util.Disposer.register(this, panel)
    }

    override fun getComponent(): JComponent = panel.component
    override fun getPreferredFocusedComponent(): JComponent = panel.preferredFocus
    override fun getName() = "PipeDeck Log"
    override fun getFile(): VirtualFile = vFile
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}

    override fun dispose() {
        if (manager.release(vFile.key)) project.getService(LogFileRegistry::class.java).remove(vFile.key)
    }
}

/** Tab title is the readable build title; the tooltip carries the full scope. */
class LogTabTitleProvider : EditorTabTitleProvider {
    override fun getEditorTabTitle(project: Project, file: VirtualFile): String? = (file as? PipeDeckTabFile)?.title
    override fun getEditorTabTooltipText(project: Project, virtualFile: VirtualFile): String? = (virtualFile as? PipeDeckTabFile)?.scopeText

    // Explicit so no super call to this 2026.1+ default method is compiled in; older IDEs just never call it.
    override fun getEditorTabTooltipHtml(project: Project, virtualFile: VirtualFile): HtmlChunk? =
        getEditorTabTooltipText(project, virtualFile)?.let { HtmlChunk.text(it) }
}

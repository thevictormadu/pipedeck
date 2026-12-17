package dev.pipedeck.ui.ai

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
import dev.pipedeck.application.ai.AiRequest
import dev.pipedeck.infrastructure.ai.AiConfig
import dev.pipedeck.ui.editor.PipeDeckTabFile
import java.beans.PropertyChangeListener
import javax.swing.JComponent

/** One AI summary tab per source; [request] and [config] are replaced on a new request for the same source. Never saved. */
class AiSummaryFile(val sourceKey: String, var request: AiRequest, var config: AiConfig) :
    LightVirtualFile("AI summary", PlainTextFileType.INSTANCE, ""), PipeDeckTabFile {
    init { isWritable = false }
    override val title: String get() = "AI: ${request.source.title}"
    override val scopeText: String get() = "AI summary of ${request.source.title} (${config.preset.label}, ${config.modelLabel})"
    /** Set by the open editor so a repeated request restarts it in place. */
    internal var restart: (() -> Unit)? = null
}

class AiSummaryEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is AiSummaryFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = AiSummaryEditor(project, file as AiSummaryFile)
    override fun getEditorTypeId() = "pipedeck-ai-summary"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

private class AiSummaryEditor(project: Project, private val vFile: AiSummaryFile) : UserDataHolderBase(), FileEditor {
    private val panel = AiSummaryPanel(project, vFile).also { Disposer.register(this, it) }
    override fun getComponent(): JComponent = panel.component
    override fun getPreferredFocusedComponent(): JComponent = panel.preferredFocus
    override fun getName() = "PipeDeck AI Summary"
    override fun getFile(): VirtualFile = vFile
    override fun setState(state: FileEditorState) {}
    override fun isModified() = false
    override fun isValid() = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() { AiSummaryOpener.closed(vFile) }
}

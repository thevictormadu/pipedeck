package dev.pipedeck.ui.toolwindow

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.presentation.PipelinePresentation
import dev.pipedeck.domain.model.BuildKey
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.ui.details.PipelineDetailPanel
import dev.pipedeck.ui.editor.LogEditorOpener

/**
 * Single entry point for navigation. Pipeline details open as closable tabs of the PipeDeck tool window;
 * only logs open in the main editor.
 */
@Service(Service.Level.PROJECT)
class PipeDeckNavigator(private val project: Project) {

    fun showHome() = withToolWindow { tw ->
        tw.contentManager.contents.firstOrNull { it.getUserData(HOME_KEY) == true }?.let { tw.contentManager.setSelectedContent(it) }
    }

    /** Opens, or focuses the existing, detail tab for this pipeline and optionally selects an exact job/build. */
    fun openPipeline(key: PipelineKey, jobName: String? = null, buildId: String? = null) = withToolWindow { tw ->
        PipeDeckService.getInstance(project).markPipelinesRead(setOf(key.stableId))
        val cm = tw.contentManager
        val existing = cm.contents.firstOrNull { it.getUserData(PIPELINE_KEY) == key.stableId }
        if (existing != null) {
            cm.setSelectedContent(existing, true)
            (existing.getUserData(PANEL_KEY))?.select(jobName, buildId)
            return@withToolWindow
        }
        val panel = PipelineDetailPanel(project, key, jobName, buildId)
        val content = cm.factory.createContent(panel.component, PipelinePresentation.tabTitle(key), false)
        content.isCloseable = true
        content.description = "${key.team} / ${key.displayName}"
        content.putUserData(PIPELINE_KEY, key.stableId)
        content.putUserData(PANEL_KEY, panel)
        content.setDisposer(panel)
        cm.addContent(content)
        cm.setSelectedContent(content, true)
    }

    fun closePipeline(key: PipelineKey) {
        val tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        val cm = tw.contentManager
        cm.contents.firstOrNull { it.getUserData(PIPELINE_KEY) == key.stableId }?.let { cm.removeContent(it, true) }
    }

    fun openLogs(build: BuildKey) = LogEditorOpener.open(project, build)

    private fun withToolWindow(block: (ToolWindow) -> Unit) {
        val tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        tw.activate { block(tw) }
    }

    /** Open pipeline detail tab count, used by tests. */
    fun detailTabs(): List<String> =
        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.contentManager?.contents
            ?.mapNotNull { it.getUserData(PIPELINE_KEY) } ?: emptyList()

    companion object {
        const val TOOL_WINDOW_ID = "PipeDeck"
        val HOME_KEY = Key.create<Boolean>("pipedeck.home")
        val PIPELINE_KEY = Key.create<String>("pipedeck.pipeline")
        val PANEL_KEY = Key.create<PipelineDetailPanel>("pipedeck.panel")
        fun getInstance(project: Project): PipeDeckNavigator = project.getService(PipeDeckNavigator::class.java)
    }
}

package dev.pipedeck

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.pipedeck.ui.editor.LogVirtualFile
import dev.pipedeck.ui.editor.LogEditorOpener
import dev.pipedeck.domain.model.BuildKey
import dev.pipedeck.domain.model.JobKey

/** PD-017 smoke: logs go to the main editor, exactly once per stream. */
class NavigationSmokeTest : BasePlatformTestCase() {
    fun testLogsOpenInMainEditorAndAreDeduplicated() {
        val build = BuildKey(JobKey(TestData.pipeline("smoke"), "job"), "b-1", "7")
        LogEditorOpener.open(project, build)
        LogEditorOpener.open(project, build)
        val open = FileEditorManager.getInstance(project).openFiles.filterIsInstance<LogVirtualFile>()
        assertEquals(1, open.size)
        assertTrue(open.single().title.contains("#7"))
    }

    fun testDetailPanelLoadsBuildAndSteps() {
        val service = dev.pipedeck.application.monitor.PipeDeckService.getInstance(project)
        service.refreshNow()
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("pipelines", { service.state.pipelines.isNotEmpty() }, 20)
        val view = service.state.pipelines.first { it.snapshot.jobs.isNotEmpty() }
        val panel = dev.pipedeck.ui.details.PipelineDetailPanel(project, view.key, null, null)
        try {
            com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("build", { panel.selectedBuildId() != null }, 20)
            val until = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < until) com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            // Paint offscreen at a narrow and a wide size so the custom row renderers actually run.
            for (w in listOf(320, 900)) paint(panel.component, w)
        } finally {
            com.intellij.openapi.util.Disposer.dispose(panel)
        }
        val list = dev.pipedeck.ui.pipelines.PipelinesPanel(project)
        try {
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            paint(list.component, 320)
        } finally {
            com.intellij.openapi.util.Disposer.dispose(list)
        }
    }

    private fun paint(c: javax.swing.JComponent, width: Int) {
        // Lightweight peers for lists only, so their cell renderers get laid out when painted headlessly.
        com.intellij.util.ui.UIUtil.uiTraverser(c).filter(javax.swing.JList::class.java).forEach { if (!it.isDisplayable) it.addNotify() }
        c.setSize(width, 900)
        repeat(2) {
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            com.intellij.util.ui.UIUtil.uiTraverser(c).forEach { it.doLayout() }
        }
        val img = java.awt.image.BufferedImage(width, 900, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try { c.paint(g) } finally { g.dispose() }
        System.getProperty("pipedeck.snapshotDir")?.let { dir ->
            javax.imageio.ImageIO.write(img, "png", java.io.File(dir, "${c.javaClass.simpleName}-${c.hashCode()}-$width.png"))
        }
    }
}

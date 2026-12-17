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

    fun testLogTabShowsLinesHeaderAndBanner() {
        val service = dev.pipedeck.application.monitor.PipeDeckService.getInstance(project)
        service.refreshNow()
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("pipelines", { service.state.pipelines.isNotEmpty() }, 20)
        val failed = service.state.pipelines.flatMap { it.snapshot.jobs }.mapNotNull { it.latest }.first { it.status.isProblem }
        LogEditorOpener.open(project, failed.key)
        val file = FileEditorManager.getInstance(project).openFiles.filterIsInstance<LogVirtualFile>().single()
        val session = dev.pipedeck.application.logs.LogSessionManager.getInstance(project).session(file.key)!!
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("log lines", { !session.state.active && session.buffer.lineCount > 0 }, 20)
        // The light test editor manager does not use custom providers, so build the log editor directly.
        val editor = dev.pipedeck.ui.editor.LogFileEditor(project, file)
        try {
            val until = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < until) com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val viewer = com.intellij.util.ui.UIUtil.uiTraverser(editor.component)
                .filter(com.intellij.openapi.editor.impl.EditorComponentImpl::class.java).first()!!.editor
            assertTrue("log text was written to the viewer", viewer.document.textLength > 0)
            for (w in listOf(420, 900)) paint(editor.component, w, "log")
        } finally {
            com.intellij.openapi.util.Disposer.dispose(editor)
            FileEditorManager.getInstance(project).closeFile(file)
        }
    }

    fun testDetailPanelLoadsBuildAndSteps() {
        val service = dev.pipedeck.application.monitor.PipeDeckService.getInstance(project)
        service.refreshNow()
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("pipelines", { service.state.pipelines.isNotEmpty() }, 20)
        // A plain pipeline and an instanced one (instance-variable chips in the header).
        val plain = service.state.pipelines.first { it.snapshot.jobs.isNotEmpty() && it.key.instanceVars.isEmpty() }
        val instanced = service.state.pipelines.first { it.snapshot.jobs.isNotEmpty() && it.key.instanceVars.size > 1 }
        for ((label, view) in listOf("detail" to plain, "instanced" to instanced)) {
            val panel = dev.pipedeck.ui.details.PipelineDetailPanel(project, view.key, null, null)
            try {
                com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching("build", { panel.selectedBuildId() != null }, 20)
                val until = System.currentTimeMillis() + 1500
                while (System.currentTimeMillis() < until) com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                // Paint offscreen at a narrow and a wide size so the custom row renderers actually run.
                for (w in listOf(320, 900)) paint(panel.component, w, label)
            } finally {
                com.intellij.openapi.util.Disposer.dispose(panel)
            }
        }
        val list = dev.pipedeck.ui.pipelines.PipelinesPanel(project)
        try {
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            for (w in listOf(320, 600)) paint(list.component, w, "list")
        } finally {
            com.intellij.openapi.util.Disposer.dispose(list)
        }
        val settings = dev.pipedeck.application.settings.AppSettings.getInstance().state
        val before = settings.dataSource
        settings.dataSource = dev.pipedeck.application.settings.DataSource.FLY
        val configurable = dev.pipedeck.ui.settings.PipeDeckConfigurable()
        try {
            val c = configurable.createComponent()!! as javax.swing.JComponent
            configurable.reset()
            paint(c, 600, "settings")
        } finally {
            configurable.disposeUIResources()
            settings.dataSource = before
        }
        // Full-page sign-in state (demo has no target, so the button is disabled; layout is what matters).
        val login = dev.pipedeck.ui.common.LoginRequiredPanel(service) {}
        try {
            for (w in listOf(320, 600)) paint(login.component, w, "login")
        } finally {
            com.intellij.openapi.util.Disposer.dispose(login)
        }
    }

    private fun paint(c: javax.swing.JComponent, width: Int, label: String) {
        c.setSize(width, 900)
        repeat(2) {
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            // Lightweight peers for lists only (some are added on resize), so their renderers get laid out headlessly.
            com.intellij.util.ui.UIUtil.uiTraverser(c).filter(javax.swing.JList::class.java).forEach { if (!it.isDisplayable) it.addNotify() }
            com.intellij.util.ui.UIUtil.uiTraverser(c).forEach { it.doLayout() }
        }
        val img = java.awt.image.BufferedImage(width, 900, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try { c.paint(g) } finally { g.dispose() }
        System.getProperty("pipedeck.snapshotDir")?.let { dir ->
            javax.imageio.ImageIO.write(img, "png", java.io.File(dir, "$label-$width.png"))
        }
    }
}

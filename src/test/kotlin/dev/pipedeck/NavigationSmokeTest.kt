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
}

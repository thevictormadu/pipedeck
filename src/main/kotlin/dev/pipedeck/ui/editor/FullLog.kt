package dev.pipedeck.ui.editor

import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.logs.LogBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JPanel

/**
 * The whole log on disk for logs longer than the in-memory limit (decision 101): the header row that says so, and
 * opening or saving that copy.
 */
internal object FullLog {
    /** Opens the on-disk copy in an editor tab (outside the project, so the IDE warns before any edit), at [line] (0-based) when given. */
    fun open(project: Project, buffer: LogBuffer, line: Long? = null): Boolean {
        val info = buffer.fullLog() ?: return false
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(info.path) ?: return false
        vf.refresh(false, false)
        OpenFileDescriptor(project, vf, (line ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(), 0).navigate(true)
        return true
    }

    /** Saves the whole log when it is on disk, else the lines in memory; always asks first, since logs can hold secrets. */
    fun save(project: Project, title: String, buffer: LogBuffer) {
        val full = buffer.fullLog()
        val what = if (full != null) "the full log (${full.lines} lines)" else "the displayed lines"
        val ok = Messages.showYesNoDialog(project, "Logs can contain sensitive data. Save $what to a local file?", "Save Log", null)
        if (ok != Messages.YES) return
        val wrapper = FileChooserFactory.getInstance()
            .createSaveFileDialog(FileSaverDescriptor("Save Log", "Save log lines", "log", "txt"), project)
            .save(null as VirtualFile?, title.replace(Regex("[^A-Za-z0-9._ #-]"), "_") + ".log") ?: return
        val target = wrapper.file.toPath()
        val again = buffer.fullLog()
        if (again != null) Files.copy(again.path, target, StandardCopyOption.REPLACE_EXISTING)
        else Files.writeString(target, buffer.snapshot().joinToString("\n", postfix = "\n"))
    }

    /** "Showing the last N lines…" with Open Full Log and Save Full Log…; hidden while nothing was dropped or cut. */
    class Row(project: Project, private val buffer: LogBuffer, title: () -> String) : JPanel() {
        private val label = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); font = JBUI.Fonts.smallFont() }
        private val openLink = ActionLink("Open Full Log") { open(project, buffer) }.apply {
            toolTipText = "Open the whole log from its temporary file in an editor tab"
        }
        private val saveLink = ActionLink("Save Full Log…") { save(project, title(), buffer) }

        init {
            layout = BoxLayout(this, BoxLayout.X_AXIS); isOpaque = false
            add(label); add(Box.createHorizontalStrut(JBUI.scale(10))); add(openLink)
            add(Box.createHorizontalStrut(JBUI.scale(10))); add(saveLink); add(Box.createHorizontalGlue())
            update()
        }

        fun update() {
            isVisible = buffer.truncated
            if (!isVisible) return
            val full = buffer.fullLog()
            openLink.isVisible = full != null
            saveLink.isVisible = full != null
            label.text = when {
                full != null -> "Showing the last ${buffer.lineCount} of ${full.lines} lines. The full log is in a temporary file, deleted when this tab closes" +
                    (if (full.capped) " (stopped at ${dev.pipedeck.application.logs.LogSpill.DEFAULT_MAX_BYTES / (1024 * 1024 * 1024)} GB)." else ".")
                buffer.totalDropped == 0L -> "Very long lines were shortened to ${LogBuffer.MAX_LINE_LENGTH} characters."
                else -> "Older lines were dropped to stay within the memory limit." + (buffer.spillFailure?.let { " $it" } ?: "")
            }
        }
    }
}
